package io.github.hypercar.webcast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.hypercar.carui.CarConsoleKey
import io.github.hypercar.carui.MapController
import io.github.hypercar.carui.CarTouchFrame
import io.github.hypercar.R
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.VideoEncodingPlan
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import org.json.JSONObject
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 「浏览器投屏」的总控：HTTP/WebSocket 服务 + 画面源 + 输入。
 *
 * 设计取舍：
 *  - **服务常驻、画面按需**：没人连浏览器时不启动编码器和虚拟屏（省电、省发热），
 *    第一个浏览器连上才拉起画面源；最后一个断开就拆掉。
 *  - 画面源走 `CarUiCaster.startForBrowserCast`（和雅迪仪表同一条独立 sink 路径），
 *    这样 shell 建屏、地图投影、MapController 都按正常流程初始化。
 *  - 触摸注入走 `CarUiCaster.dispatchIndependentTouch`（与雅迪仪表同一条 app 侧通路）：
 *    首页交给 `CarHomeWindow.dispatchCarTouch`，全屏地图交给 `MapController.onTouch`。
 *    不能用 `SpikeShell.touchEvent` 注入虚拟屏——那样首页 Compose 按钮收不到（见 injectTouch 注释）。
 */
internal object BrowserCastController {

    private const val ASSET_ROOT = "webcast"

    /**
     * 画面源必须在**后台线程**启动：`CarUiCaster.start()` 内部要调
     * `ShizukuTools.exec("am start …")` 去拉起 CarHomeActivity，而它明确禁止主线程调用
     * （主线程同步等 shell 会卡 UI，日志里的「主线程调用 shell」就是这个）。
     * 雅迪投屏也是从 `YadeaProjectionService` 的后台协程进来的，这里保持一致。
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var session: BrowserCastSession? = null
    @Volatile private var input: BrowserCastInput? = null
    private val secureRandom = SecureRandom()

    /** 服务端对浏览器 `keyframe` 请求 / 缺口恢复请求的限流时间戳。 */
    @Volatile private var lastKeyframeRequestMs = 0L

    /** 最近一次 start() 的 applicationContext：视口变化重建画面源时要用。 */
    @Volatile private var appForSession: Context? = null

    /**
     * 会话代际状态机（见 [BrowserCastSessionGeneration]）。
     *
     * 所有在途启动/停止/重建都经它判定：旧代际收尾不会清掉新启动的「启动中」（避免并发拉起
     * 两套 CarUiCaster），也不会把已停止的会话装回 [session]。
     */
    private val sessionGen = BrowserCastSessionGeneration()

    /**
     * 会话槽位（[session] / sessionPlanW/H）的原子读写锁。
     *
     * 「检查代际 → 安装会话」「停止 → 推进代际并摘除会话」都必须在同一把锁内完成，
     * 否则 stop 恰好发生在检查之后、赋值之前时，会把已停止的会话装回去（R3-P2-2）。
     */
    private val sessionLock = Any()

    /**
     * 浏览器上报的**屏幕**尺寸（`{"t":"hello","w":…,"h":…}`，物理像素）。
     *
     * 为什么用屏幕而不是浏览器可视区域：进出全屏只改可视区域、不改屏幕尺寸，
     * 按屏幕定画布就不用为全屏切换重建编码器（闪屏的根源）。窗口模式下画面
     * 按屏幕比例留黑边，触控映射已经按视频实际显示矩形换算，不受影响。
     */
    @Volatile private var viewportWidth = 0
    @Volatile private var viewportHeight = 0

    /** 正在运行的会话实际使用的编码画布（用于判断 hello 晚到时要不要重建，见 updateViewport）。 */
    @Volatile private var sessionPlanW = 0
    @Volatile private var sessionPlanH = 0

    /**
     * 按浏览器上报的屏幕尺寸算一个低延迟编码计划：
     *  - 宽高比对齐屏幕（16:9 车机屏幕就是 1920×1080）
     *  - 高不超过 1080、长边不超过 1920
     *  - 帧率上限 30
     *  - 没有屏幕信息时回退到 1280×720
     */
    fun viewportPlan(base: VideoEncodingPlan): VideoEncodingPlan {
        val vw = viewportWidth
        val vh = viewportHeight
        if (vw < 320 || vh < 240) {
            return base.browserCastPlan()
        }
        // 视口高 = 编码高；宽按比例对齐，偶数对齐（H.264 4:2:0 要求）
        val height = vh.coerceIn(360, 1080) and 0xFFFFFFFE.toInt()
        val rawWidth = (height.toLong() * vw / vh).toInt()
        // 下限放到 480：竖屏 1080×1920 的屏幕按 16:9 折算宽度是 607，
        // 原来的 640 下限会把比例压变形。
        val width = rawWidth.coerceIn(480, 1920) and 0xFFFFFFFE.toInt()
        val fps = base.fps.coerceAtMost(30)
        return VideoEncodingPlan(width = width, height = height, fps = fps, densityDpi = base.densityDpi)
    }

    private val teardownLock = Any()

    /**
     * 最后一个浏览器断开后不是立刻拆画面源，而是等这么久。
     *
     * 为什么：车机浏览器刷新、切前后台、网络抖动都会短暂断开，而重建画面源要
     * 重新 `SpikeShell.createDisplay` + 拉起地图任务，代价是好几秒和一次地图重载。
     */
    private const val TEARDOWN_GRACE_MS = 20_000L
    private var pendingTeardown: Runnable? = null

    /**
     * 首客户端连上后「等 hello 再启动画面源」的延时任务。
     *
     * 必须像 pendingTeardown 一样保存引用并能在 stop()/onLastClient() 取消：否则用户在这 400ms 内
     * 点停止，任务仍会触发 startSession 反向拉起 CarUiCaster（无服务、无通知，且 browserCastActive
     * 会永久拦截 CarPlay/雅迪）。
     */
    private var pendingStart: Runnable? = null

    val serving: Boolean get() = WebCastHub.running
    val viewers: Int get() = WebCastHub.clientCount
    val sessionRunning: Boolean get() = session?.runningNow == true

    /**
     * 启动内置 HTTP/WS 服务（不启动前台服务；UI 侧请用 [startWithService]）。
     *
     * @return `null` 表示启动成功；否则返回可直接展示的本地化错误文本。
     * 端口占用等异常在这里消化，绝不把 `IOException` 抛给 UI 主线程。
     */
    fun start(context: Context, port: Int = DEFAULT_PORT): String? {
        val app = context.applicationContext
        appForSession = app
        if (WebCastHub.running) return app.getString(R.string.webcast_error_already_running, port)
        // 每次启动服务都轮换 PIN（旧实现只在 pin 为空时生成，进程存活期间反复启停 PIN 不变）。
        pin = newPin()
        browserBitrate = BITRATE_MAX
        resetLinkState()
        // 新会话：清掉上一会话遗留的音频协商状态（浏览器解不了的编码/升档连胜），再按设置初始化档位。
        resetAudioNegotiation()
        applyAudioPreference()
        // 切流/新客户端/INIT 变化后需要关键帧：让当前画面源（首页或全屏地图）立刻出一个 IDR。
        WebCastHub.onNeedsKeyframe = { CarUiCaster.requestKeyFrame() }
        // 首页 ↔ 全屏地图 换编码器时，让服务端只转发新源的关键帧（旧源 P 帧不能跨源解码，否则花屏/绿屏）。
        CarUiCaster.onVideoSourceSwitch = { reason -> WebCastHub.awaitKeyframe(reason) }
        val bridge = BrowserCastInput(
            videoSize = { session?.takeIf { it.runningNow }?.canvasSize },
            inject = ::injectTouch,
            onKey = ::injectKey,
            log = { HyperCarRepo.log("WEBCAST: $it") },
        )
        input = bridge
        try {
            WebCastHub.start(
                port = port,
                assets = { path -> readAsset(app, path) },
                listener = object : WebCastServer.Listener {
                    // 统一走 onClientJoined（WebCastHub 在每次客户端注册时都会回调）；onFirstClient 只作兼容入口。
                    override fun onFirstClient() = Unit

                    override fun onClientJoined(continued: Boolean) {
                        cancelTeardown()
                        val running = session?.runningNow == true
                        if (running || sessionGen.starting) {
                            // 刷新/接管/宽限期重连：会话已经在跑（或正在起）。新页面默认未静音，编码能力
                            // 以当前浏览器为准 → 复位音频协商状态并按设置重新下发档位。关键帧由
                            // WebCastHub 在客户端注册回调里立即请求（含全屏地图强制刷帧）。
                            HyperCarRepo.log(
                                "WEBCAST: 新浏览器接入（continued=$continued，会话${if (running) "运行中" else "启动中"}）→ 同步音频状态",
                            )
                            resetAudioNegotiation()
                            // 新浏览器接入：当前档位仍在设置范围内则沿用（不重启音频编码器）；否则回默认档。
                            alignAudioPreferenceForClient()
                        } else {
                            HyperCarRepo.log(
                                if (continued) "WEBCAST: 新浏览器接入（宽限期内重连），启动画面源"
                                else "WEBCAST: 首个浏览器已连接，启动画面源",
                            )
                            // 等 hello（视口尺寸）到达再定编码画布；最多等 400ms，浏览器不发也不卡住
                            scheduleSessionStart(app)
                        }
                    }

                    override fun onLastClient() {
                        // 400ms 等待期内就断开：取消待启动任务，避免无客户端时反向拉起画面源
                        cancelPendingStart()
                        HyperCarRepo.log("WEBCAST: 浏览器全部断开，${TEARDOWN_GRACE_MS / 1000}s 后停止画面源")
                        scheduleTeardown()
                    }

                    override fun onText(json: String) {
                        onClientMessage(json)
                    }
                },
                log = { HyperCarRepo.log("WEBCAST: $it") },
                authorize = ::matchesPin,
            )
        } catch (error: Exception) {
            input = null
            appForSession = null
            HyperCarRepo.log("WEBCAST: 服务启动失败（端口 $port）：${error.javaClass.simpleName} ${error.message ?: ""}")
            return app.getString(R.string.webcast_error_port_bind, port)
        }
        HyperCarRepo.log("WEBCAST: 访问 PIN 已生成（6 位）")
        registerMdns(app, port)
        return null
    }

    /** UI 统一入口：先起服务，成功后再生效前台保活服务；失败时返回错误文本且不启动保活服务。 */
    fun startWithService(context: Context, port: Int = DEFAULT_PORT): String? {
        val error = start(context, port)
        if (error != null) return error
        BrowserCastService.start(context)
        return null
    }

    /** UI 统一停止入口：先停服务，再撤掉前台保活服务。 */
    fun stopWithService(context: Context) {
        stop()
        BrowserCastService.stop(context)
    }

    fun stop() {
        cancelTeardown()
        cancelPendingStart()
        // 作废所有已排队的视口重建/延时启动（restartSession 的 token 校验会拦住旧任务）
        viewportRebuildToken.incrementAndGet()
        stopSession()
        WebCastHub.stop()
        CarUiCaster.onVideoSourceSwitch = null
        input = null
        appForSession = null
        browserBitrate = BITRATE_MAX
        resetLinkState()
        resetAudioNegotiation()
        // 换设备/重开服务时不能沿用上一台浏览器的尺寸与 PIN。
        viewportWidth = 0
        viewportHeight = 0
        sessionPlanW = 0
        sessionPlanH = 0
        pin = ""
        unregisterMdns()
    }

    /** 等 hello 的最长等待（400ms）后拉起画面源；任务可被 stop()/onLastClient() 取消。 */
    private fun scheduleSessionStart(app: Context) {
        synchronized(teardownLock) {
            pendingStart?.let { main.removeCallbacks(it) }
            val task = Runnable {
                synchronized(teardownLock) { pendingStart = null }
                // 等待期间服务被停/客户端全断开：绝不能反向启动画面源（旧实现会泄漏 CarUiCaster）。
                if (!sessionWanted()) return@Runnable
                startSession(app)
            }
            pendingStart = task
            main.postDelayed(task, VIEWPORT_WAIT_MS)
        }
    }

    private fun cancelPendingStart() {
        synchronized(teardownLock) {
            pendingStart?.let { main.removeCallbacks(it) }
            pendingStart = null
        }
    }

    /** 画面源现在还该不该跑：服务在监听且至少有一个浏览器（含 20s 拆除宽限期内的连接）。 */
    private fun sessionWanted(): Boolean = WebCastHub.running && WebCastHub.clientCount > 0

    private fun scheduleTeardown() {
        // 两个回调分别来自 server 的 accept 线程和读线程，必须串行化，否则
        // 「刚排上拆除、新客户端又连上」时会把 pendingTeardown 覆盖成孤儿 Runnable。
        val task = Runnable {
            synchronized(teardownLock) { pendingTeardown = null }
            if (WebCastHub.clientCount > 0) return@Runnable   // 等待期间又有人连上了
            HyperCarRepo.log("WEBCAST: 宽限期结束，停止画面源")
            stopSession()
        }
        synchronized(teardownLock) {
            pendingTeardown?.let { main.removeCallbacks(it) }
            pendingTeardown = task
        }
        main.postDelayed(task, TEARDOWN_GRACE_MS)
    }

    private fun cancelTeardown() {
        synchronized(teardownLock) {
            pendingTeardown?.let { main.removeCallbacks(it) }
            pendingTeardown = null
        }
    }

    /**
     * 触摸注入：坐标已经是编码画布像素，直接交给 `CarUiCaster` 的独立输出来分发。
     */
    private fun injectTouch(action: Int, points: IntArray, downTime: Long): Boolean {
        // 走 CarUiCaster 独立输出的 app 侧触摸分发（与雅迪仪表同一条路）：
        // 首页 → CarHomeWindow.dispatchCarTouch（Compose 按钮才收得到）；
        // 全屏地图 → MapController.onTouch（自动处理地图副屏与 page 校验）。
        // 之前用 SpikeShell.touchEvent 注入虚拟屏：地图卡片/AMap 能收到，但首页 Dock、音乐卡片等
        // Compose 按钮点不动（2026-12-14 截图时发现），所以换到这条通路。
        val frame = CarTouchFrame.fromNative(action, points) ?: return false
        return try {
            CarUiCaster.dispatchIndependentTouch(frame) { true }
        } catch (error: Throwable) {
            HyperCarRepo.log("WEBCAST: 触摸注入异常 ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    /**
     * 浏览器按键 → 自绘 UI 的按键通路。
     *
     * `CarUiCaster.onConsoleKey` 就是车机方向盘/旋钮按键走的那条路：BACK 会交给
     * `MapController.requestExit()`（退出全屏地图），方向键/确认交给当前焦点页。
     */
    private fun injectKey(name: String): Boolean {
        val key = when (name) {
            // 主页：全屏地图时 onConsoleKey(BACK) 会调用 MapController.requestExit() 回到首页卡片；
            // 其它页面（应用页/设置/投屏）走 BackHandler 逐级回主页；在主页按则是空操作（被 BackHandler 消费）。
            "home", "back" -> CarConsoleKey.BACK
            "select", "enter", "ok" -> CarConsoleKey.SELECT
            "up" -> CarConsoleKey.UP
            "down" -> CarConsoleKey.DOWN
            "left" -> CarConsoleKey.LEFT
            "right" -> CarConsoleKey.RIGHT
            "previous", "prev" -> CarConsoleKey.PREVIOUS
            "next" -> CarConsoleKey.NEXT
            else -> return false
        }
        return runCatching {
            CarUiCaster.onConsoleKey(key)
            HyperCarRepo.log("WEBCAST: 注入按键 $name → $key")
            true
        }.getOrElse { error ->
            HyperCarRepo.log("WEBCAST: 按键注入异常 ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    private fun startSession(app: Context) {
        if (!sessionWanted()) return
        // 入口去重与代际推进在锁内完成：避免两个 onClientJoined 同时通过检查拉起两套画面源。
        val gen: Int
        synchronized(sessionLock) {
            if (session?.runningNow == true || sessionGen.starting) return
            gen = sessionGen.begin()
        }
        // 自绘 UI 要 shell 建屏，必须有 Shizuku 授权。这里主动请求一次：
        // 不请求的话 bindUserService 直接失败，用户只会看到「画面源启动失败」却不知道要去授权。
        //
        // 上游重构后 requestPermissionIfNeeded() 不再带回调（fire-and-forget + 全局状态流），
        // 所以这里改成「请求 → 挂起等状态变 Ready」，超时就当没授权。
        scope.launch {
            if (!ShizukuTools.isReady) {
                // requestPermission 内部要操作 UI 授权弹窗，放主线程调（老 API 也是主线程调的）
                withContext(Dispatchers.Main) { runCatching { ShizukuTools.requestPermissionIfNeeded() } }
                val ready = withTimeoutOrNull(SHIZUKU_GRANT_WAIT_MS) {
                    ShizukuTools.status.first { it == ShizukuState.Ready }
                }
                if (ready == null) {
                    // 只清自己这一代的「启动中」；若期间 stop()/新启动推进了代际，静默收尾、不误报错。
                    val stillCurrent: Boolean
                    synchronized(sessionLock) {
                        sessionGen.finishStarting(gen)
                        stillCurrent = sessionGen.isCurrent(gen)
                    }
                    if (stillCurrent) {
                        val reason = app.getString(R.string.webcast_need_shizuku)
                        HyperCarRepo.log("WEBCAST: $reason")
                        if (sessionWanted()) WebCastHub.notifyError(reason)
                    }
                    return@launch
                }
            }
            startSessionGranted(app, gen)
        }
    }

    private fun startSessionGranted(app: Context, gen: Int) {
        // 入口校验：代际/启动槽位/服务与客户端；过时则只清理自己的启动标记（不影响新启动）。
        val startCurrent: Boolean
        synchronized(sessionLock) {
            startCurrent = sessionGen.isCurrent(gen) && sessionGen.isStarting(gen) && sessionWanted()
            if (!startCurrent) sessionGen.finishStarting(gen)
        }
        if (!startCurrent) return
        // 换画面源等于换编码器，旧的 SPS/PPS 可能已经不同：先换 muxer，再让新编码器出帧。
        WebCastHub.reset()
        val next = BrowserCastSession(app, log = { HyperCarRepo.log("WEBCAST: $it") })
        scope.launch {
            // 记录实际启动用的画布（hello 可能在启动过程中到达，启动完要再比对一次）。
            val planUsed = viewportPlan(io.github.hypercar.settings.SettingsStore.encodingPlan)
            val result = runCatching { next.start() }.getOrElse { error ->
                // 失败回收：先清启动标记并判断是否仍需要，再回收会话（含 CarUiCaster 异常残留清理）。
                val stillWanted: Boolean
                synchronized(sessionLock) {
                    sessionGen.finishStarting(gen)
                    stillWanted = sessionGen.isCurrent(gen) && sessionWanted()
                }
                runCatching { next.stop() }
                if (!stillWanted) {
                    HyperCarRepo.log("WEBCAST: 画面源启动被取消/已无客户端：${error.javaClass.simpleName} ${error.message ?: ""}")
                    return@launch
                }
                val detail = "${error.javaClass.simpleName} ${error.message ?: ""}".trim()
                val reason = app.getString(R.string.webcast_error_session_failed, detail)
                HyperCarRepo.log("WEBCAST: $reason")
                WebCastHub.notifyError(reason)
                return@launch
            }
            if (!next.runningNow) {
                // CarUiCaster 的多数失败是「返回错误文本」而不是抛异常（如建屏/编码器尝试失败）。
                // 不把未运行的会话装进 session；只对仍当前且仍有客户端的启动报错。
                val stillWanted: Boolean
                synchronized(sessionLock) {
                    sessionGen.finishStarting(gen)
                    stillWanted = sessionGen.isCurrent(gen) && sessionWanted()
                }
                HyperCarRepo.log("WEBCAST: 画面源未启动：$result")
                runCatching { next.stop() }
                if (stillWanted) WebCastHub.notifyError(result)
                return@launch
            }
            // 关键：在锁内做最终代际校验并安装会话；stop() 若在检查后发生会推进代际，这里必然失败并回收。
            val installed: Boolean
            synchronized(sessionLock) {
                installed = sessionGen.isCurrent(gen) && sessionGen.isStarting(gen) &&
                    sessionWanted() && session == null
                if (installed) {
                    session = next
                    sessionPlanW = planUsed.width
                    sessionPlanH = planUsed.height
                }
                sessionGen.finishStarting(gen)
            }
            if (!installed) {
                // 启动期间浏览器断开/用户停止/服务已停/已开始新的启动：这个会话已经过时，自己收尾，不要装回去。
                HyperCarRepo.log("WEBCAST: 启动完成但会话已作废，回收 $result")
                runCatching { next.stop() }
                return@launch
            }
            logLinkBaseline()
            HyperCarRepo.log("WEBCAST: $result")
            // 新客户端需要尽快拿到关键帧，否则要等下一个自然 GOP（走 requestKeyFrame：全屏地图也能出 IDR）
            CarUiCaster.requestKeyFrame()
            WebCastHub.notifyAudioMode()
            // 启动期间 hello 到了：画布与目标不一致就按新尺寸重建（修复回退画布残留）。
            val desired = viewportPlan(io.github.hypercar.settings.SettingsStore.encodingPlan)
            if (desired.width != planUsed.width || desired.height != planUsed.height) {
                HyperCarRepo.log("WEBCAST: 启动期间屏幕尺寸变化 ${planUsed.width}x${planUsed.height} → ${desired.width}x${desired.height}，重建画面源")
                scheduleViewportRebuild()
            }
        }
    }

    private fun stopSession() {
        // 先作废在途启动/延时重建，再在同一把锁内摘掉会话（避免会话在 stop 之后被装回来）。
        viewportRebuildToken.incrementAndGet()
        val current: BrowserCastSession? = synchronized(sessionLock) {
            sessionGen.invalidate()
            val active = session
            session = null
            sessionPlanW = 0
            sessionPlanH = 0
            active
        }
        if (current == null) return
        scope.launch {
            runCatching { current.stop() }
            runCatching { input?.release() }
        }
    }

    /** 诊断摘要：设置页/日志里显示。 */
    fun diagnosticLine(): String =
        "serving=${WebCastHub.running} viewers=$viewers source=${sessionRunning} ${WebCastHub.diagnosticLine()}"

    /** 浏览器端只要三个静态文件；找不到就返回 null（server 回 404）。 */
    private fun readAsset(context: Context, path: String): ByteArray? {
        val name = when (path) {
            "/", "/index.html" -> "index.html"
            "/app.js" -> "app.js"
            "/style.css" -> "style.css"
            else -> return null
        }
        return runCatching {
            context.assets.open("$ASSET_ROOT/$name").use { it.readBytes() }
        }.getOrNull()
    }

    /**
     * 访问 PIN：每次启动服务时随机生成 6 位。
     *
     * 为什么必须有：服务是明文 HTTP，同网段任何人都能连上来**看屏幕并操作手机**。
     * 页面本身（HTML/JS/CSS）不设限，只有 WebSocket 数据通道要校验 PIN。
     */
    @Volatile private var pin: String = ""

    /** 供主界面显示：**不带 PIN** 的访问地址（浏览器打开后自己输 PIN）。 */
    fun accessUrl(host: String, port: Int = DEFAULT_PORT): String = "http://$host:$port/"

    /** 当前 PIN（显示在主界面上，不放进 URL）。 */
    fun currentPin(): String = pin

    /** 主界面展示用：列出所有局域网 IPv4 的可访问地址（**不带 PIN**；PIN 在卡片上单独显示）。 */
    fun accessUrls(port: Int = DEFAULT_PORT): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { card -> card.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
            .map { accessUrl(it, port) }
    }.getOrDefault(emptyList())

    /** mDNS 域名地址（若车机浏览器支持 .local 解析，可少输入 IP）。 */
    fun mdnsUrl(port: Int = DEFAULT_PORT): String = "http://$MDNS_HOST:$port/"

    private fun newPin(): String = (secureRandom.nextInt(900_000) + 100_000).toString()

    /** 只接受 `pin=<6 位>` 且用常量时间比较；没有有效 PIN 时一律拒绝。 */
    private fun matchesPin(query: String): Boolean {
        val expected = pin
        val candidate = query.split('&').firstOrNull { it.startsWith("pin=") }?.removePrefix("pin=") ?: return false
        return WebCastJson.pinEquals(expected, candidate)
    }

    // 浏览器投屏自适应参数（2026-12-15 校准：上限 2.8M，链路停顿冷却后缓升）
    private const val BITRATE_MIN = 800_000
    private const val BITRATE_MAX = 2_800_000
    // rVFC 帧间隔阈值：静止界面 2–4fps（250–500ms 间隔）不算停顿；>1.5s 才是真卡。
    // 前端做 source-idle 识别后，静止全屏地图不产生帧也不会被计成 rvmax/rvs；不用 div 判停顿。
    private const val FRAME_STALL_MS = 1_500
    private const val STALL_QUIET_MS = 8_000L
    private const val BITRATE_UPGRADE_COOLDOWN_MS = 12_000L
    private const val CLIENT_KEY_REQUEST_GAP_MS = 5_000L

    // ---- 自适应码率 / 音频：延迟 + 链路信号 ----
    // 2026-12-15 重做（18:21 实测：链路停顿 2–12s、写阻塞 5.6s、队列 176 片，而自适应只看平滑 lag → 锯齿）：
    //  - 上限 4 Mbps → 2.8 Mbps（实测 960×540~1280×720 平均才 1.4–1.8 Mbps，4M 只是给 IDR 突发留的）；
    //  - 「链路停顿」信号（服务端写阻塞/切流丢帧 + 浏览器 diag 的 div/冻结/缺口）出现后：
    //    立即降一档并暂停升档 12–20s，不再被单个低 lag 样本拉回满码率；
    //  - 升档更慢（+8% / 3s），降档 25%（或平滑 lag>450 时 12%）。
    @Volatile private var browserBitrate = BITRATE_MAX
    @Volatile private var lastBitrateAdjustMs = 0L
    @Volatile private var lastStallAt = 0L
    @Volatile private var lastStallCutAt = 0L
    private var lastSeenWriteStalls = 0L
    private var lastSeenCuts = 0L

    // ---- 音频档位自适应 ----
    // 阶梯（从省到费）：OPUS_24 → 48 → 96 → 160 → FLAC（无损）。
    // 「自动」只用 Opus 48k–160k（不升 FLAC；FLAC 只在设置里明确选「无损优先」时使用），
    // 升档同样受链路停顿冷却约束。
    private val audioLadder = listOf(
        BrowserAudioEncoder.AudioMode.OPUS_24,
        BrowserAudioEncoder.AudioMode.OPUS_48,
        BrowserAudioEncoder.AudioMode.OPUS_96,
        BrowserAudioEncoder.AudioMode.OPUS_160,
        BrowserAudioEncoder.AudioMode.FLAC,
    )
    @Volatile private var lagSmoothMs = -1
    /** 当前允许的档位下标范围（自动 1..3=Opus 48k–160k / 无损 4..4=FLAC / 省流 0..1=Opus 24–48k）。 */
    @Volatile private var audioIndexRange = 1..3
    @Volatile private var lastAudioAdjustMs = 0L
    /** 设置页切换音频档位后即时生效（投屏运行中不必重启投屏）。 */
    fun onAudioPreferenceChanged() {
        if (!serving) return
        applyAudioPreference()
    }

    /** 浏览器解不了的编码（codecId）：不再升到这些档位。 */
    @Volatile private var audioUnsupported: Set<Int> = emptySet()

    /**
     * 清掉「浏览器解不了」的编码。
     *
     * 这些状态属于「当前浏览器」而不是进程：新会话/新浏览器接入时必须清空，否则一次 audioFail
     * 之后即使换成支持 FLAC/Opus 的浏览器也永久无法升回目标档位（R3-P1-3）。
     */
    private fun resetAudioNegotiation() {
        audioUnsupported = emptySet()
    }

    /** 读取设置里的音频档位并套用（新会话/用户切换设置时用；会按需重建音频编码器）。 */
    private fun applyAudioPreference() {
        val pref = BrowserCastAudioPolicy.preference(io.github.hypercar.settings.SettingsStore.webcastAudioMode)
        audioIndexRange = pref.range
        setAudioLadder(pref.defaultIndex, "设置：${pref.label}")
    }

    /**
     * 新浏览器接入（刷新/接管/宽限期重连）：按当前设置校正档位。
     *
     * 若当前档位仍在允许范围内则**沿用**，只重新下发标签，不重建音频编码器——每次重连都重置到默认档
     * 会造成一次断音（实测重连频繁时尤其明显）；若范围外（例如设置刚切到无损/省流）才回默认档。
     */
    private fun alignAudioPreferenceForClient() {
        val pref = BrowserCastAudioPolicy.preference(io.github.hypercar.settings.SettingsStore.webcastAudioMode)
        audioIndexRange = pref.range
        val current = WebCastHub.audioMode
        val currentIndex = current?.let { audioLadder.indexOf(it) } ?: -1
        val index = BrowserCastAudioPolicy.alignIndex(pref, currentIndex)
        if (index == currentIndex && current != null) {
            WebCastHub.setAudioMode(current)
            HyperCarRepo.log("WEBCAST: 新浏览器接入，沿用音频档位 ${current.label}（${pref.label}）")
        } else {
            setAudioLadder(index, "设置：${pref.label}")
        }
    }

    /** 记录链路信号的基线：新会话开始时不要拿上一会话的累计值当成「刚停顿」。 */
    private fun logLinkBaseline() {
        lastSeenWriteStalls = WebCastHub.writeStallEvents
        lastSeenCuts = WebCastHub.cutEvents
        lastStallAt = 0L
        lastStallCutAt = 0L
        lagSmoothMs = -1
    }

    private fun resetLinkState() {
        lastStallAt = 0L
        lastStallCutAt = 0L
        lastSeenWriteStalls = 0L
        lastSeenCuts = 0L
        lastBitrateAdjustMs = 0L
        lastAudioAdjustMs = 0L
        lagSmoothMs = -1
        lastKeyframeRequestMs = 0L
    }

    /** 记一次链路停顿（8s 内只算一次，避免一次卡顿被多个信号重复放大）。 */
    private fun noteLinkStall(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val wasHealthy = lastStallAt == 0L || now - lastStallAt >= STALL_QUIET_MS
        lastStallAt = now
        if (wasHealthy) {
            HyperCarRepo.log("WEBCAST: 链路停顿信号（$reason）→ 降档并暂停升档")
        }
    }

    /** 从服务端累计量里采样链路信号（写阻塞事件 / 队列积压切流）。 */
    private fun sampleLinkSignals() {
        val stalls = WebCastHub.writeStallEvents
        if (stalls > lastSeenWriteStalls) {
            lastSeenWriteStalls = stalls
            noteLinkStall("服务端写阻塞事件 #$stalls")
        }
        // 只看「积压切流」次数，不看 droppedFrames：新客户端等关键帧时丢的非关键帧也算 droppedFrames，
        // 拿它当链路信号会在每次页面连接/INIT 变化时误降码率。
        val cuts = WebCastHub.cutEvents
        if (cuts > lastSeenCuts) {
            lastSeenCuts = cuts
            noteLinkStall("服务端积压切流 #$cuts 次")
        }
    }

    /**
     * 音频档位自适应（2026-12-16 重做）。
     *
     * 不再按视频 lag 频繁升降档：音频带宽只占视频 ~1–5%，但每次换档都要重建音频 MediaCodec，
     * 实测（Sony XQ-DQ72）按 lag 切换 10 分钟重启 9 次，每次近百毫秒断音 → 用户听到「音频断断续续」。
     * 现在只在**真实链路停顿**（服务端写阻塞/积压切流）时降一档，20s 冷却，不自动升档；
     * 需要升档由用户显式选择「无损优先/省流优先」或重启投屏。
     */
    private fun adaptAudio(stalled: Boolean, now: Long) {
        if (!stalled) return
        val currentMode = WebCastHub.audioMode ?: return
        val currentIndex = audioLadder.indexOf(currentMode)
        if (currentIndex < 0) return
        val next = BrowserCastAudioPolicy.downgradeIndex(
            audioIndexRange, currentIndex, now, lastAudioAdjustMs,
        ) ?: return
        if (audioLadder[next].codecId in audioUnsupported) return
        lastAudioAdjustMs = now
        setAudioLadder(next, "链路停顿")
    }

    private fun setAudioLadder(index: Int, reason: String) {
        val mode = audioLadder[index]
        WebCastHub.setAudioMode(mode)
        HyperCarRepo.log("WEBCAST: 自适应音频 $reason → ${mode.label}")
    }

    /**
     * 浏览器 → 手机文本消息的统一入口：JSONObject 解析 + 按 `t` 精确分发。
     *
     * 不再用 `json.contains("\"t\":\"key\"")` 之类的子串判断：`{"t":"key","k":"home"}` 与关键帧
     * 请求曾共用 `key`，导致主页 / 返回 / 方向键全部被吞（P0-1 回归）。现在关键帧请求是独立类型 `keyframe`，
     * 按键 / 触摸交给 [BrowserCastInput] 状态机。
     */
    private fun onClientMessage(raw: String) {
        val message = BrowserCastProtocol.parse(raw) ?: return
        when (BrowserCastProtocol.kind(message)) {
            BrowserCastProtocol.Kind.HELLO -> updateViewport(message.optInt("w", 0), message.optInt("h", 0))
            BrowserCastProtocol.Kind.LAG -> adaptBitrate(message.optInt("ms", -1))
            BrowserCastProtocol.Kind.AUDIO_FAIL -> onAudioDecodeFailed(message.optInt("codec", -1))
            BrowserCastProtocol.Kind.MUTE -> {
                val on = message.optBoolean("on", false)
                WebCastHub.setAudioSuspended(on)
                HyperCarRepo.log("WEBCAST: 浏览器${if (on) "静音，停发音频" else "取消静音，恢复音频"}")
            }
            BrowserCastProtocol.Kind.DIAG -> onClientDiag(message, raw)
            BrowserCastProtocol.Kind.LOG -> HyperCarRepo.log("WEBCAST-CLIENT: ${message.optString("m").take(180)}")
            BrowserCastProtocol.Kind.KEYFRAME -> requestKeyframe(
                BrowserCastProtocol.KEYFRAME_MIN_INTERVAL_MS, "浏览器请求关键帧（keyframe）",
            )
            BrowserCastProtocol.Kind.KEY, BrowserCastProtocol.Kind.TOUCH -> input?.handleText(message)
            BrowserCastProtocol.Kind.PING, BrowserCastProtocol.Kind.UNKNOWN -> Unit
        }
    }

    /** 请求编码器出一个 IDR（按 [minIntervalMs] 限流；统一走会按全屏地图 / 首页选 caster 的入口）。 */
    private fun requestKeyframe(minIntervalMs: Long, reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (!BrowserCastProtocol.allowKeyframe(now, lastKeyframeRequestMs, minIntervalMs)) return
        lastKeyframeRequestMs = now
        HyperCarRepo.log("WEBCAST: $reason")
        CarUiCaster.requestKeyFrame()
    }

    /**
     * 浏览器端诊断（每 3s 一条）：落到手机日志，并作为链路停顿信号参与自适应。
     * 字段见 app.js 的 reportDiag()：lean/alen=音视频领先、br=buffered 段数、df=解码丢帧、
     * fr/fms=卡顿次数/累计时长、div=距上次分片、recv=收流 kbps、wsb=WS 待发字节、pq=待 append 队列、
     * rvmax=requestVideoFrameCallback 最大帧间隔(ms)、rvs=帧间隔>1s 次数、kt=关键帧数。
     */
    private fun onClientDiag(message: JSONObject, raw: String) {
        HyperCarRepo.log("WEBCAST-CLIENT: diag " + BrowserCastProtocol.diagBody(raw))
        val now = SystemClock.elapsedRealtime()
        sampleLinkSignals()
        val frozen = message.optInt("fz", 0) == 1
        val ranges = message.optInt("br", 0)
        val rvmax = message.optInt("rvmax", 0)
        // 注意：`div`（距上次视频分片）不能单独判链路停顿——全屏地图静止时编码器合法地不出帧，
        // div 天然 >1.5s；真正的网络写阻塞由 sampleLinkSignals 的 writeStallEvents/cutEvents
        // 覆盖，画面健康度由前端 source-idle 识别后的 `fz`、`br`、`rvc` 指标覆盖。
        when {
            ranges > 1 -> noteLinkStall("buffered 区间缺口 $ranges 段")
            frozen -> noteLinkStall("浏览器画面冻结（fz=1）")
            rvmax >= FRAME_STALL_MS -> noteLinkStall("视频帧间隔 ${rvmax}ms（rVFC）")
        }
        // 浏览器侧出现时间轴缺口时请求关键帧（5s 限流）；纯数据迟到由服务端切流逻辑请求 IDR。
        if (ranges > 1) requestKeyframe(CLIENT_KEY_REQUEST_GAP_MS, "浏览器 buffered 有缺口 ${ranges} 段 → 请求关键帧")
    }

    private fun onAudioDecodeFailed(codec: Int) {
        if (codec < 0) return
        audioUnsupported = audioUnsupported + codec
        HyperCarRepo.log("WEBCAST: 浏览器无法解码该音频编码 codec=$codec，退回 Opus/PCM")
        WebCastHub.onAudioDecodeFailed(codec)
        // 当前档位不是这个编码（例如在 Opus 档时浏览器上报 FLAC 不可用）：只记录能力，不换档、不重建音频编码器。
        val current = WebCastHub.audioMode
        if (current != null && current.codecId != codec) {
            HyperCarRepo.log("WEBCAST: 当前音频档位 ${current.label} 不受影响，保持不变")
            return
        }
        // 选一个仍可用的 Opus 档（优先当前设置范围内）：无损档 FLAC 失败时回 Opus 96k，而不是留在不可用编解码上。
        val fallback = (audioIndexRange.toList() + listOf(2, 1, 3, 0))
            .distinct()
            .map { it to audioLadder[it] }
            .firstOrNull { (_, mode) ->
                mode.codecId != BrowserAudioEncoder.AudioMode.PCM.codecId &&
                    mode.codecId != BrowserAudioEncoder.AudioMode.FLAC.codecId &&
                    mode.codecId !in audioUnsupported
            }
        if (fallback != null) {
            setAudioLadder(fallback.first, "浏览器不支持 codec=$codec，降级")
        } else {
            HyperCarRepo.log("WEBCAST: 无可用 Opus 档，退回 PCM")
        }
    }

    private fun adaptBitrate(lag: Int) {
        if (lag < 0) return
        // 平滑：单个样本受分片节奏影响抖动很大（实测 110~470ms 都出现过），EMA 才能反映真实水位
        val smoothed = if (lagSmoothMs < 0) lag else (lagSmoothMs * 2 + lag) / 3
        lagSmoothMs = smoothed
        val now = SystemClock.elapsedRealtime()
        sampleLinkSignals()
        val stalled = lastStallAt > 0L && now - lastStallAt < STALL_QUIET_MS
        if (now - lastBitrateAdjustMs < 3_000L) return
        lastBitrateAdjustMs = now
        val current = browserBitrate
        val target: Int = when {
            stalled && now - lastStallCutAt >= 3_000L -> {
                // 链路刚停顿过：立即降一档（不再因为下一个低 lag 样本就回满），3s 内不重复降
                lastStallCutAt = now
                (current * 75 / 100).coerceAtLeast(BITRATE_MIN)
            }
            stalled -> current
            // 阈值按当前追平策略（>1.5s 才 playbackRate 加速、>4s 才 seek）下的稳态 lead（实测 0.6–1.3s）校准：
            // 旧值 700/450/300 会把稳态当拥塞，一路把码率降到下限（Mi 10 上实测 2800→909）。
            // smoothed>1000 在稳态高端可能轻微降档，但 3s 限频 + 12s 升档冷却下未观察到持续抖动。
            smoothed > 1400 -> (current * 70 / 100).coerceAtLeast(BITRATE_MIN)
            smoothed > 1000 -> (current * 85 / 100).coerceAtLeast(BITRATE_MIN)
            now - lastStallAt >= BITRATE_UPGRADE_COOLDOWN_MS && smoothed < 700 ->
                (current * 108 / 100).coerceAtMost(BITRATE_MAX)
            else -> current
        }
        adaptAudio(stalled, now)
        if (target == current) return
        browserBitrate = target
        val tag = if (stalled && now - lastStallCutAt < 3_000L) "链路停顿" else "lag=${lag}ms"
        HyperCarRepo.log("WEBCAST: 自适应码率 $tag ${current / 1000}kbps → ${target / 1000}kbps")
        CarUiCaster.setBrowserBitrate(target)
    }

    // ---- 局域网本地域名（mDNS） ----
    // 车机浏览器里打 `hypercar.local:18080` 比记 IP 短，也避免 DHCP 换地址后失效。
    // 注意：能不能解析取决于车机浏览器/系统是否支持 mDNS，所以 IP 地址仍会同时显示。
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    private fun registerMdns(app: Context, port: Int) {
        runCatching {
            unregisterMdns()
            val manager = app.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = MDNS_NAME
                serviceType = "_http._tcp"
                this.port = port
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    HyperCarRepo.log("WEBCAST: mDNS 已注册 ${info.serviceName}.local")
                }
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    HyperCarRepo.log("WEBCAST: mDNS 注册失败 code=$errorCode（仍可用 IP 访问）")
                }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            nsdListener = listener
        }
    }

    private fun unregisterMdns() {
        val listener = nsdListener ?: return
        nsdListener = null
        runCatching { nsdManager?.unregisterService(listener) }
        nsdManager = null
    }

    /** 本地域名（可能解析失败，仅作为 IP 之外的便捷入口）。 */
    const val MDNS_HOST = "hypercar.local"

    private val viewportRebuildToken = java.util.concurrent.atomic.AtomicInteger(0)

    private fun updateViewport(w: Int, h: Int) {
        if (w < 320 || h < 240) return
        val previousW = viewportWidth
        val previousH = viewportHeight
        viewportWidth = w
        viewportHeight = h
        val desired = viewportPlan(io.github.hypercar.settings.SettingsStore.encodingPlan)
        val running = session?.runningNow == true
        val rebuild = BrowserCastViewport.shouldRebuild(
            previousW = previousW,
            previousH = previousH,
            runningW = if (running) sessionPlanW else 0,
            runningH = if (running) sessionPlanH else 0,
            newW = w,
            newH = h,
            desiredW = desired.width,
            desiredH = desired.height,
        )
        HyperCarRepo.log("WEBCAST: 浏览器屏幕 ${w}x$h" + if (rebuild) "（变化，准备重建画面源）" else "")
        if (rebuild) scheduleViewportRebuild()
    }

    /**
     * 浏览器上报的**屏幕尺寸**变化后重建画面源（进出全屏不改变屏幕尺寸，不会触发这里）。
     *
     * 编码画布尺寸在建屏那一刻定死（虚拟屏 + 编码器 + 地图投影都按它初始化），改尺寸只能重来一遍。
     * 防抖 400ms，只认最后一次上报。
     */
    private fun scheduleViewportRebuild() {
        val token = viewportRebuildToken.incrementAndGet()
        main.postDelayed({
            if (token != viewportRebuildToken.get()) return@postDelayed
            restartSession("屏幕尺寸变化")
        }, VIEWPORT_REBUILD_DEBOUNCE_MS)
    }

    private fun restartSession(reason: String) {
        val app = appForSession ?: return
        if (!WebCastHub.running) return
        val token = viewportRebuildToken.incrementAndGet()
        val (current, rebuildGen) = synchronized(sessionLock) {
            val active = session
            if (active == null || !active.runningNow) {
                // 还没跑起来：在途的启动会直接读新的 viewportWidth/Height，不用重建
                return
            }
            // 先让在途启动作废并摘掉旧会话；等旧会话真正停完才起新的，避免撞上 CarUiCaster 的停止流程。
            val gen = sessionGen.invalidate()
            session = null
            sessionPlanW = 0
            sessionPlanH = 0
            active to gen
        }
        HyperCarRepo.log("WEBCAST: $reason，重建画面源 ${viewportWidth}x$viewportHeight")
        scope.launch {
            runCatching { current.stop() }
            runCatching { input?.release() }
            delay(VIEWPORT_REBUILD_SETTLE_MS)
            // 期间若 stop()/再次重建/新启动推进了 token 或代际，这个延时任务不得再拉起画面源。
            if (viewportRebuildToken.get() != token || !sessionGen.isCurrent(rebuildGen) || !sessionWanted()) {
                return@launch
            }
            startSession(app)
        }
    }

    private const val MDNS_NAME = "hypercar"

    /** 等浏览器 hello 的最长时间：超过就用默认画布。 */
    private const val VIEWPORT_WAIT_MS = 400L

    /** 等用户在 Shizuku 授权弹窗上点「允许」的最长时间。 */
    private const val SHIZUKU_GRANT_WAIT_MS = 30_000L

    /** 视口变化防抖：全屏切换时会连发几次 resize，只认最后一次。 */
    private const val VIEWPORT_REBUILD_DEBOUNCE_MS = 400L

    /** 重建前给旧画面源留的收尾时间（释放虚拟屏/编码器）。 */
    private const val VIEWPORT_REBUILD_SETTLE_MS = 350L

    /** 默认端口：避开常见占用（8080/8443/7000 等）。 */
    const val DEFAULT_PORT = 18080
}
