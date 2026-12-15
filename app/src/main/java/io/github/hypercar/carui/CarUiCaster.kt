package io.github.hypercar.carui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import io.github.hypercar.R
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.settings.HardwareVideoSupport
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.VideoEncodingSelection
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeCaster
import io.github.hypercar.spike.SpikeDisplay
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The self-rendered home uses the isolated shell display or an app-owned private display.
 * Home touch events go directly to its views. The separate map display continues to use shell input.
 */
object CarUiCaster {

    private const val TAG = "HyperCar-CarUI"
    private var width = 1920
    private var height = 720
    @Volatile var plan = io.github.hypercar.settings.VideoEncodingPlan.fit(2560, 744)
        private set
    val DPI: Int get() = plan.densityDpi

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var touchListener: CastTouchListener? = null

    private var caster: SpikeCaster? = null
    @Volatile private var displayId = -1
    private var shellHomeDisplayId = -1
    @Volatile private var privateHome: CarHomePresentation? = null
    private var privateFallbackTicket = -1L
    @Volatile private var displayService: IBinder? = null
    private var cpuLock: PowerManager.WakeLock? = null
    @Volatile private var independentFrameSink: ((ByteArray, Long, Int) -> Unit)? = null
    /** 浏览器投屏的「会话还活着」标志，等价于雅迪的 `HyperCarRepo.yadeaSourceOwned`。 */
    @Volatile internal var browserCastActive = false
    @Volatile private var independentPageChanged: (() -> Unit)? = null
    private val yadeaTouchGesture = CarTouchGesture()
    @Volatile private var independentAudioSink: ((ShortArray, Int, Int) -> Unit)? = null

    /** 浏览器投屏：视频源切换通知（首页 ↔ 全屏地图 / 首页恢复）；Controller 注入 WebCastHub.awaitKeyframe。 */
    @Volatile internal var onVideoSourceSwitch: ((String) -> Unit)? = null
    private val homeRestorePending = AtomicBoolean(false)
    private val homeRestoreToken = AtomicInteger(0)

    @Volatile
    var running: Boolean = false
        private set
    @Volatile internal var videoEncoding: VideoEncodingSelection? = null
        private set

    val currentDisplayId: Int get() = displayId
    internal val isYadeaSource: Boolean get() = independentFrameSink != null

    private val lifecycle = SessionResourceLifecycle()
    private enum class RecoveryResult { SKIPPED, FAILED, REBUILT }
    private data class ActivitySample(
        val displayId: Int, val sampledForMs: Long, val uptime: Long, val state: String,
        val map: MapPreview.ProjectionDisplay?, val mapState: String?, val details: Boolean,
        val output: MapPreview.ProjectionOutput?, val screenCycle: Long,
    )
    private data class MapWindow(val output: MapPreview.ProjectionOutput, val screenCycle: Long, val sample: MapLockRecovery.Sample)
    private data class HomeWindow(val displayId: Int, val screenCycle: Long, val keyguard: Boolean)
    internal class EncoderFallbackExhausted(cause: Exception?) : IllegalStateException("所有主屏编码档都无法启动", cause)

    suspend fun start(
        context: Context,
        attempt: Long = 0,
        current: () -> Boolean = { true },
        fromBrowserCast: Boolean = false,
    ): String {
        // 浏览器投屏占用独立的编码/建屏链路：其它来源（CarPlay 会话、雅迪）不能同时启动。
        // 档案切换与投屏目标切换在 UI 侧已有互斥拦截，这里是最后一道防线。
        if (browserCastActive && !fromBrowserCast) {
            return context.getString(R.string.webcast_error_browser_cast_running)
        }
        val ticket = lifecycle.ticket()
        return lifecycle.start(ticket, current, { stopLocked() }) {
            startLocked(context.applicationContext, ticket, attempt) { lifecycle.isCurrent(ticket) && current() }
        } ?: "会话已停止，取消界面启动"
    }

    suspend fun startForYadea(
        context: Context,
        onVideo: (ByteArray, Long, Int) -> Unit,
        onAudio: (ShortArray, Int, Int) -> Unit,
        onPageChanged: () -> Unit,
    ): String {
        if (browserCastActive) return context.getString(R.string.webcast_error_browser_cast_running)
        independentPageChanged = onPageChanged
        independentFrameSink = onVideo
        independentAudioSink = onAudio
        // start() 可能在全部编码候选失败时抛 EncoderFallbackExhausted：异常路径也必须清掉半初始化的
        // sink，否则后续启动会看到残留的独立输出（browserCast 路径同理，见 startForBrowserCast）。
        return CastSourceLaunch.run(
            start = { start(context, current = { io.github.hypercar.session.HyperCarRepo.yadeaSourceOwned }) },
            isRunning = { running },
            cleanup = {
                independentFrameSink = null
                independentAudioSink = null
                independentPageChanged = null
            },
        )
    }

    suspend fun stopForYadea() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
        independentFrameSink = null
        independentAudioSink = null
        independentPageChanged = null
        main.post { yadeaTouchGesture.cancelIfRetired() }
    }

    /**
     * 浏览器投屏：和雅迪仪表同一条「独立 sink」路径——**完整复用自绘 UI 的启动链**
     * （shell 建屏、地图投影、MapController），只是把编码帧交给 WebSocket 而不是车机。
     *
     * 为什么不另建一套 app 自有虚拟屏（试过了，不行）：那样会跳过
     * `SpikeShell.connect` / `MapPreview.prepareProjection` / `MapController.init`，
     * 地图卡片永远停在「正在打开地图…」，即使 Shizuku 已授权。
     */
    suspend fun startForBrowserCast(
        context: Context,
        onVideo: (ByteArray, Long, Int) -> Unit,
        onAudio: ((ShortArray, Int, Int) -> Unit)? = null,
    ): String {
        // 与 startForYadea 对称的纵深防御：雅迪自绘来源正持有会话时不能抢占（UI/Repo 已有互斥拦截）。
        // 只认 yadeaSourceOwned：isYadeaSource 等价于「independentFrameSink != null」，浏览器投屏自己也用独立 sink，
        // 不能拿它判断雅迪是否在跑（否则会误报「雅迪投屏仍在运行」）。
        if (HyperCarRepo.yadeaSourceOwned) {
            return context.getString(R.string.webcast_error_yadea_running)
        }
        browserCastActive = true
        independentFrameSink = onVideo
        independentAudioSink = onAudio
        // 异常安全：start() 抛异常（编码候选全失败）或返回未运行时都必须清掉 browserCastActive +
        // 独立 sink；否则互斥守卫会永久拒绝 CarPlay/雅迪，且没有任何会话可停（R3-P1-2）。
        return CastSourceLaunch.run(
            start = { start(context, current = { browserCastActive }, fromBrowserCast = true) },
            isRunning = { running },
            cleanup = ::clearBrowserCastSinks,
        )
    }

    /** 清掉浏览器投屏的会话标志与独立 sink；失败/停止收尾共用（幂等）。 */
    private fun clearBrowserCastSinks() {
        browserCastActive = false
        independentFrameSink = null
        independentAudioSink = null
        independentPageChanged = null
    }

    suspend fun stopForBrowserCast() {
        // 幂等：无论当前是否 running 都清标志与 sink，确保失败/异常后的半状态可重试。
        clearBrowserCastSinks()
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
        clearBrowserCastSinks()
    }

    /** 当前编码画布尺寸；浏览器端用它把归一化坐标换算成像素。 */
    internal fun browserCanvasSize(): Pair<Int, Int> = width to height

    /** 当前编码画布宽度（地图副屏按它定密度，见 MapApps.projectionDensityDpi）。 */
    internal val canvasWidth: Int get() = width

    /**
     * 浏览器投屏的码率上限：延迟优先，宁可降码率也不让编码/传输拖慢。
     * 2026-12-15 从 4 Mbps 降到 2.8 Mbps：实测 960×540~1280×720 平均才 1.4–1.8 Mbps，
     * 4M 只是给每秒 IDR 突发（峰值 5–7 Mbps）留的，反而在弱网/热点下制造拥塞。
     */
    internal fun browserBitrateCap(bitrate: Int): Int =
        if (browserCastActive) minOf(bitrate, 2_800_000) else bitrate

    /** 运行期调整浏览器投屏码率（自适应码率：延迟高了就降码率）。 */
    internal fun setBrowserBitrate(bitrate: Int) {
        if (!browserCastActive) return
        val target = bitrate.coerceIn(800_000, 2_800_000)
        runCatching { caster?.setBitrate(target) }
        runCatching { MapController.setBitrate(target) }
    }

    internal fun yadeaVideoPageChanged() {
        independentPageChanged?.invoke()
    }

    internal fun offerYadeaVideo(data: ByteArray, ptsUs: Long, codec: io.github.hypercar.settings.VideoCodec) {
        independentFrameSink?.invoke(data, ptsUs, codec.wireId)
    }

    internal fun yadeaCanvasSize(): Pair<Int, Int> = width to height

    /** Observe and recover the source owned by this engine. The native screen gate still controls video. */
    suspend fun monitor(context: Context, attempt: Long, engine: Long, current: () -> Boolean,
                        onVideoStatus: (VideoEncodingSelection?, Boolean) -> Unit) = coroutineScope {
        val app = context.applicationContext
        val ticket = lifecycle.ticket()
        fun active() = lifecycle.isCurrent(ticket) && current()
        suspend fun stopForRecovery(keepAudio: Boolean = false) {
            if (active()) onVideoStatus(null, false)
            stopLocked(keepAudio, preserveAudioRecovery = true)
        }
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        val events = Channel<Pair<String, Long>>(Channel.BUFFERED)
        fun recordScreenChange(): Long {
            val cycle = MapController.advanceScreenCycle()
            cancelRetiredHomeTouches()
            MapController.cancelRetiredFullscreenTouch()
            return cycle
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!active()) return
                recordScreenChange()
                events.trySend(intent.action.orEmpty() to SystemClock.elapsedRealtime())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { HyperCarRepo.log("CARUI-LIFECYCLE: attempt=$attempt screen receiver unavailable: ${it.message}") }.isSuccess
        var event: Pair<String, Long>? = "monitor_start" to SystemClock.elapsedRealtime()
        var previous = ""
        var pending = false
        var retryAt = 0L
        var recovery: Deferred<RecoveryResult>? = null
        var frameRecovery = false
        val watchdog = CarUiFrameWatchdog()
        var lastSnapshot: PipelineDiagnostics? = null
        val snapshotAt = AtomicLong()
        fun videoOnline(pipeline: PipelineDiagnostics, now: Long): Boolean =
            pipeline.active && pipeline.screenOwned == true && pipeline.videoChannelReady &&
                pipeline.videoStream == "READY" && pipeline.tcpState == 1 &&
                (pipeline.tcpSampleAgeMs ?: Long.MAX_VALUE) <= 3_000 &&
                now - snapshotAt.get() <= 3_000
        fun log(message: String) = HyperCarRepo.log(
            "CARUI-LIFECYCLE: attempt=$attempt engine=$engine elapsedMs=${SystemClock.elapsedRealtime()} " +
                "uptimeMs=${SystemClock.uptimeMillis()} $message")
        val activitySamples = Channel<ActivitySample>(Channel.CONFLATED)
        val mapWindow = AtomicReference<MapWindow?>()
        val homeWindow = AtomicReference<HomeWindow?>()
        // The shell dump can outlive cancellation briefly. Keep its wait out of
        // the session monitor's child jobs so it cannot delay reconnect cleanup.
        val activityDiagnostics = scope.launch {
            for (sample in activitySamples) {
                fun currentDisplay() = isActive && active() && displayId == sample.displayId
                if (!currentDisplay()) continue
                fun logVisibility(event: String, describe: (Int) -> String) {
                    log("event=$event displayId=${sample.displayId} sampledForMs=${sample.sampledForMs} ${sample.state} ${describe(sample.displayId)}")
                    val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() } ?: return
                    log("event=$event displayRole=map displayId=${map.id} sampledForMs=${sample.sampledForMs} ${sample.mapState} ${describe(map.id)}")
                }
                if (sample.details && SettingsStore.debugLogEnabled) {
                    val configuration = SpikeShell.status()
                    if (!currentDisplay()) continue
                    log("event=display_configuration sampledForMs=${sample.sampledForMs} $configuration")
                }
                val windows = ShizukuTools.exec("timeout 2 dumpsys window windows", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() }
                if (windows.ok && sample.screenCycle == MapController.screenCycle) {
                    val home = ProjectedActivityDiagnostics.visibleWindow(windows.out, sample.displayId)
                    homeWindow.set(HomeWindow(sample.displayId, sample.screenCycle, home?.isKeyguard == true))
                    val output = sample.output
                    if (map != null && output != null && output === MapPreview.currentProjectionOutput()) {
                        val window = ProjectedActivityDiagnostics.visibleWindow(windows.out, map.id)
                        val kind = when {
                            window?.isKeyguard == true -> MapLockRecovery.Window.KEYGUARD
                            window != null && window.owner == MapPreview.diagnosticMapPackage() -> MapLockRecovery.Window.MAP
                            else -> MapLockRecovery.Window.OTHER
                        }
                        mapWindow.set(MapWindow(output, sample.screenCycle, MapLockRecovery.Sample(sample.uptime, kind)))
                    }
                }
                if (!sample.details) continue
                logVisibility("window_visibility") { id -> if (windows.ok) ProjectedActivityDiagnostics.describeWindow(windows.out, id)
                    else "topWindow=unknown queryExit=${windows.code}"
                }
                val result = ShizukuTools.exec("timeout 2 dumpsys activity -a activities", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                logVisibility("activity_visibility") { id -> if (result.ok) ProjectedActivityDiagnostics.describe(result.out, id)
                    else "topActivity=unknown visibility=unknown queryExit=${result.code}"
                }
            }
        }
        var previousActivityState: String? = null
        var observedOutput: MapPreview.ProjectionOutput? = null
        var observedMap: MapPreview.ProjectionDisplay? = null
        var observedScreenCycle = 0L
        val lockRecovery = MapLockRecovery(MapController.mapPausedForLock)
        val homePower = ProjectionPowerRecovery()
        val mapPower = ProjectionPowerRecovery()
        val unlockRecovery = MapUnlockRecovery()
        var retryRequest = MapController.mapUnlockRetryRequest
        fun phoneUnlocked() = keyguard?.isKeyguardLocked == false && !keyguard.isDeviceLocked
        var nextMapWindowProbe = 0L
        var lockProbeUntil = 0L
        var previousKeyguard = false
        var previousUnlocked: Boolean? = null
        var lastLockState: String? = null
        var lastMapMode: MapPresentation? = null
        var followUpFrameAt = 0L
        fun displayState(id: Int, display: Display?): String {
            val state = when (display?.state) {
                Display.STATE_ON -> "ON"
                Display.STATE_OFF -> "OFF"
                Display.STATE_DOZE -> "DOZE"
                Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                null -> if (id > 0) "REMOVED" else "NONE"
                else -> display.state.toString()
            }
            val flags = display?.let { "0x${it.flags.toString(16)}" } ?: "unknown"
            return "displayState=$state displayFlags=$flags"
        }
        fun mapMode(map: MapPreview.ProjectionDisplay) =
            if (MapController.fullscreenDisplayId == map.id) MapPresentation.FULLSCREEN else MapPresentation.CARD
        fun mapFrameTime(mode: MapPresentation) = if (mode == MapPresentation.FULLSCREEN)
            MapController.lastFullscreenFrameAtMs else MapPreview.lastCardFrameAtMs()
        fun logMapFrame(map: MapPreview.ProjectionDisplay, reason: String, lockState: String) {
            if (map !== MapPreview.diagnosticDisplay()) return
            val mode = mapMode(map)
            val lastFrame = mapFrameTime(mode)
            val age = lastFrame?.let { (SystemClock.uptimeMillis() - it).coerceAtLeast(0) }
            log("event=map_frame displayId=${map.id} reason=$reason mode=$mode " +
                "$lockState surfaceFrameAgeMs=${age ?: "unknown"}")
        }
        try {
            while (active()) {
                recovery?.takeIf { it.isCompleted }?.let {
                    val result = it.await()
                    val now = SystemClock.elapsedRealtime()
                    pending = !frameRecovery && result != RecoveryResult.REBUILT
                    retryAt = now + 5_000
                    if (frameRecovery && result != RecoveryResult.SKIPPED) {
                        watchdog.restartFinished(now, rebuilt = result == RecoveryResult.REBUILT)
                    } else if (result == RecoveryResult.REBUILT) {
                        watchdog.restarted(now)
                    }
                    recovery = null
                }
                val mainAlive = ShizukuTools.isReady
                val userService = SpikeShell.userServiceBinder
                val id = displayId
                val display = displays?.getDisplay(id)
                val homeState = displayState(id, display)
                val pipeline = HyperCarRepo.snapshots.value.pipeline
                val now = SystemClock.elapsedRealtime()
                if (pipeline !== lastSnapshot) {
                    if (lastSnapshot?.let { it.generation != pipeline.generation || it.rebuilds != pipeline.rebuilds } == true) {
                        watchdog.observe(now, false, pipeline.sourceUnits, pipeline.writtenFrames)
                    }
                    lastSnapshot = pipeline
                    snapshotAt.set(now)
                }
                val screenOwner = when (pipeline.screenOwned) {
                    true -> "phone"
                    false -> "receiver"
                    null -> "unknown"
                }
                val keyguardShowing = keyguard?.isKeyguardLocked == true
                val interactive = power?.isInteractive
                val lockState = "interactive=$interactive locked=${keyguard?.isDeviceLocked} keyguard=$keyguardShowing"
                val state = "$lockState shizukuMain=$mainAlive shizukuUser=${userService != null} " +
                    "displayId=$id $homeState screenOwner=$screenOwner video=${pipeline.videoStream}"
                if (event != null || state != previous) {
                    log("event=${event?.first ?: "state_changed"} eventElapsedMs=${event?.second ?: SystemClock.elapsedRealtime()} $state")
                    previous = state
                }
                val activityState = "$lockState $homeState"
                val map = MapPreview.diagnosticDisplay()
                val output = MapPreview.currentProjectionOutput()
                output?.cardFirstFrame?.let { probe ->
                    if (active() && output === MapPreview.currentProjectionOutput()) probe.timeout(SystemClock.uptimeMillis())
                }
                val mode = map?.let(::mapMode)
                val mapState = map?.let { "$lockState mode=$mode ${displayState(it.id, displays?.getDisplay(it.id))}" }
                val activityKey = "$id $mainAlive $activityState map=${map?.id} $mapState"
                val uptime = SystemClock.uptimeMillis()
                if (!active()) break
                val unlocked = phoneUnlocked()
                var observedCycle = MapController.screenCycle
                if (previousUnlocked?.let { it != unlocked } == true && observedCycle == observedScreenCycle) {
                    observedCycle = recordScreenChange()
                }
                previousUnlocked = unlocked
                val screenCycleChanged = observedCycle != observedScreenCycle
                val outputChanged = output !== observedOutput || screenCycleChanged
                if (outputChanged || map !== observedMap) {
                    lockRecovery.invalidateEvidence(sameDisplayAndCycle = !screenCycleChanged && map === observedMap)
                    observedMap = map
                    observedOutput = output
                    observedScreenCycle = observedCycle
                    nextMapWindowProbe = 0L
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                }
                if (keyguardShowing != previousKeyguard) {
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                    nextMapWindowProbe = 0L
                    previousKeyguard = keyguardShowing
                }
                MapController.updateMapPhoneLock(!unlocked, screenCycleChanged)
                // Try the actual attached outputs before latching the lock fallback. Never power
                // a parked display, private Presentation, or a different UserService's display.
                if ((keyguardShowing || interactive == false) && running && mainAlive && userService != null &&
                    displayService === userService && displays != null && recovery == null) {
                    fun stillCurrent() = active() && running && displayId == id && displayService === userService &&
                        MapController.screenCycle == observedCycle && ShizukuTools.isReady &&
                        SpikeShell.userServiceBinder === userService &&
                        (keyguard?.isKeyguardLocked == true || power?.isInteractive == false)
                    fun requestPower(target: Int) = SpikeShell.restoreProjectionDisplayPower(userService, target)
                    val homeResult = if (privateHome == null) homePower.restoreIfOff(id, observedCycle,
                        { display?.state }, { privateHome == null && stillCurrent() }, ::requestPower) else null
                    val mapResult = if (map != null && output?.display === map) mapPower.restoreIfOff(map.id, observedCycle,
                        { displays.getDisplay(map.id)?.state },
                        { MapPreview.currentProjectionOutput() === output && stillCurrent() }, ::requestPower) else null
                    if (homeResult != null) log("event=projection_power role=home $homeResult")
                    if (mapResult != null) log("event=projection_power role=map $mapResult")
                    // Re-sample state and window evidence after a power transition.
                    if (homeResult != null || mapResult != null || MapController.screenCycle != observedCycle) continue
                }
                val mapRecoveryTarget = MapController.recoveryTarget()
                var readyToRestore = false
                if (map != null && output != null && output.display === map) {
                    val displayOn = displays?.getDisplay(map.id)?.let { it.state == Display.STATE_ON }
                    fun currentWindow() = mapWindow.get()?.takeIf { it.output === output && it.screenCycle == observedCycle }?.sample
                    fun currentFrame() = mapFrameTime(output.mode)?.takeIf { it >= output.attachedAt }
                    val window = currentWindow()
                    val frameAt = currentFrame()
                    val blocked = lockRecovery.observe(uptime, keyguardShowing, displayOn, frameAt, window,
                        checkFrameStall = !output.alwaysUnlocked)
                    readyToRestore = !blocked && MapController.mapPausedForLock
                    if (blocked != MapController.mapPausedForLock) {
                        log("event=map_lock_transition displayId=${map.id} paused=$blocked mode=${output.mode} " +
                            "window=${window?.window} displayOn=$displayOn frameAgeMs=${frameAt?.let { uptime - it }}")
                        MapController.updateLockFallback(blocked,
                            current = { active() && displayId == id && MapPreview.diagnosticDisplay() === map },
                            evidenceCurrent = { output === MapPreview.currentProjectionOutput() &&
                                MapController.screenCycle == observedCycle && SystemClock.uptimeMillis() - uptime <= 1_000 &&
                                (blocked || !keyguardShowing ||
                                    lockRecovery.powerRestored(SystemClock.uptimeMillis(), currentFrame(), currentWindow())) },
                            locked = { keyguard?.isKeyguardLocked == true },
                            canRestore = {
                                MapController.screenCycle == observedCycle && if (!keyguardShowing) phoneUnlocked()
                                else keyguard?.isKeyguardLocked == true && ShizukuTools.isReady &&
                                    MapPreview.diagnosticDisplay() === map && displays?.getDisplay(map.id)?.state == Display.STATE_ON &&
                                    lockRecovery.waitingForPower && currentWindow()?.window == MapLockRecovery.Window.MAP
                            },
                            expectedRecovery = mapRecoveryTarget)
                    }
                    if (!blocked && !MapController.mapPausedForLock) {
                        lockRecovery.restored()
                    }
                }
                val requestedRetry = MapController.mapUnlockRetryRequest
                if (requestedRetry != retryRequest) {
                    retryRequest = requestedRetry
                    unlockRecovery.retryNow(uptime)
                }
                val action = unlockRecovery.next(uptime, unlocked, MapController.mapPausedForLock,
                    visible = mapRecoveryTarget != null, ready = readyToRestore, screenCycle = observedCycle, target = mapRecoveryTarget)
                if (action != null && MapController.recoverMapAfterUnlock(action) {
                        active() && id > 0 && displayId == id && MapController.screenCycle == observedCycle &&
                            phoneUnlocked() && MapController.recoveryTarget() == mapRecoveryTarget
                    }) {
                    unlockRecovery.finished(action, SystemClock.uptimeMillis())
                }
                if (unlocked && mapRecoveryTarget != null &&
                    output?.surfaceRebind?.isDue(uptime, MapPreview.lastCardFrameAtMs()) == true) {
                    MapController.rebindRetainedCard(output, mapRecoveryTarget,
                        sessionCurrent = { active() && displayId == id },
                        unlocked = { MapController.screenCycle == observedCycle && phoneUnlocked() })
                }
                val changed = activityKey != previousActivityState
                val probeMap = output != null && uptime >= nextMapWindowProbe &&
                    (outputChanged || keyguardShowing != MapController.mapPausedForLock ||
                        (lockRecovery.waitingForPower && displays?.getDisplay(output.display.id)?.state == Display.STATE_ON))
                if (mainAlive && id > 0 && (changed || probeMap)) {
                    previousActivityState = activityKey
                    val quickly = MapController.mapLockState.value != MapController.LockState.RETRY &&
                        (!keyguardShowing || uptime <= lockProbeUntil)
                    nextMapWindowProbe = uptime + if (quickly) 1_500 else 5_000
                    activitySamples.trySend(ActivitySample(id, now, uptime, activityState, map, mapState, changed, output, observedCycle))
                }
                if (SettingsStore.debugLogEnabled && (lockState != lastLockState || mode != lastMapMode)) {
                    followUpFrameAt = 0L
                    if (lastLockState != null && map != null) {
                        logMapFrame(map, if (lockState != lastLockState) "lock_changed" else "map_mode_changed", lockState)
                        followUpFrameAt = now + 2_000
                    }
                    lastLockState = lockState
                    lastMapMode = mode
                } else if (SettingsStore.debugLogEnabled && followUpFrameAt != 0L && now >= followUpFrameAt) {
                    followUpFrameAt = 0L
                    if (map != null) logMapFrame(map, "follow_up", lockState)
                }
                val originalService = displayService
                val sourcePage = MapController.touchPageStamp()
                val privateDisplayLost = privateHome?.active == false
                val homeMissing = displays != null && id > 0 && display == null
                val privateHomeUnavailable = privateHome != null && (privateDisplayLost || homeMissing)
                if (recovery == null && originalService != null &&
                    (originalService !== userService || (homeMissing && privateHome == null) ||
                        (privateHomeUnavailable && !sourcePage.map))) {
                    pending = true
                }
                val online = videoOnline(pipeline, now)
                val homeCovered = homeWindow.get()?.let { it.displayId == id && it.screenCycle == observedCycle && it.keyguard } == true
                val watchFrames = !MapController.switchingVideoSource &&
                    !(keyguardShowing && (homeCovered || privateHome == null && MapController.mapPausedForLock))
                val stalled = watchdog.observe(now, running && recovery == null && online && watchFrames,
                    pipeline.sourceUnits, pipeline.writtenFrames)
                val retryFrame = !running && online && watchFrames && watchdog.shouldRetry(now)
                val deferHomeRepair = privateHomeUnavailable && sourcePage.map && originalService === userService && pending
                if ((pending || stalled || retryFrame) && recovery == null && mainAlive && now >= retryAt &&
                    !MapController.switchingVideoSource && !deferHomeRepair) {
                    val stalledSource = !pending
                    frameRecovery = stalledSource
                    recovery = async {
                        var frameRestartStarted = false
                        try {
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (!ShizukuTools.isReady) {
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val bind = SpikeShell.connect(app)
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (SpikeShell.userServiceBinder == null) {
                                log("recovery waiting for user service bind=$bind")
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val result = if (stalledSource) {
                                lifecycle.start(ticket, ::active, { stopForRecovery(keepAudio = true) }) {
                                    val latest = HyperCarRepo.snapshots.value.pipeline
                                    val checkedAt = SystemClock.elapsedRealtime()
                                    if (running == retryFrame || displayId != id || !videoOnline(latest, checkedAt) ||
                                        MapController.switchingVideoSource || MapController.touchPageStamp() != sourcePage ||
                                        latest.generation != pipeline.generation ||
                                        latest.rebuilds != pipeline.rebuilds ||
                                        latest.sourceUnits != pipeline.sourceUnits) return@start null
                                    if (privateHome != null && !keyguardShowing && !sourcePage.map) {
                                        privateFallbackTicket = ticket
                                    }
                                    frameRestartStarted = true
                                    log("recovery rebuilding source reason=frame_stall retry=$retryFrame oldDisplayId=$id sourceUnits=${latest.sourceUnits} writtenFrames=${latest.writtenFrames}")
                                    stopForRecovery(keepAudio = true)
                                    startLocked(app, ticket, attempt, keepAudio = true, current = ::active)
                                }
                            } else {
                                log("recovery rebuilding source oldDisplayId=$id")
                                lifecycle.restart(ticket, ::active, { stopForRecovery() }) {
                                    if (privateHomeUnavailable) privateFallbackTicket = ticket
                                    startLocked(app, ticket, attempt, preserveAudioRecovery = true, current = ::active)
                                }
                            }
                            val rebuilt = result != null && running
                            if (rebuilt && active()) onVideoStatus(videoEncoding, false)
                            if (active()) log("recovery rebuilt=$rebuilt displayId=$displayId result=$result")
                            when {
                                rebuilt -> RecoveryResult.REBUILT
                                frameRestartStarted || !stalledSource -> RecoveryResult.FAILED
                                else -> RecoveryResult.SKIPPED
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is EncoderFallbackExhausted && active()) onVideoStatus(null, true)
                            if (active()) log("recovery failed: ${error.message}")
                            if (frameRestartStarted || retryFrame || !stalledSource) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                        }
                    }
                }
                event = withTimeoutOrNull(500) { events.receive() }
            }
        } finally {
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) app.unregisterReceiver(receiver)
        }
    }

    private suspend fun startLocked(
        context: Context,
        ticket: Long,
        attempt: Long,
        keepAudio: Boolean = false,
        preserveAudioRecovery: Boolean = keepAudio,
        current: () -> Boolean,
    ): String {
        if (!current()) return "会话已停止，取消界面启动"
        val engineToken = if (independentFrameSink == null) RustCoreBridge.nativeVoiceKeyToken() else 0L
        if (!current() || (independentFrameSink == null && engineToken == 0L)) return "会话已停止，取消界面启动"
        // 浏览器端只吃 H.264（MSE 对 HEVC 支持太差）。用户设置里偏好 HEVC 时也必须降档，
        // 否则编出来的每一帧都会被 WebCastHub 丢掉，表现为「连上了但永远黑屏」。
        val desiredCodec = if (browserCastActive) {
            io.github.hypercar.settings.VideoCodec.H264
        } else {
            SettingsStore.preferredVideoCodec
        }
        val configuredFps = SettingsStore.videoFps
        val requested = if (browserCastActive) {
            // 浏览器这条链路要的是低延迟：把画布压到 1080p 以内、帧率上限 30。
            // 码率由 VideoEncodingPlan 从 长×宽×fps/5 推导，压完画布自然从 8 Mbps 降到 5 Mbps 左右，
            // 编码器负载更低，端到端延迟也就更短。
            io.github.hypercar.webcast.BrowserCastController.viewportPlan(SettingsStore.encodingPlan)
        } else {
            SettingsStore.encodingPlan
        }
        val limited = SettingsStore.receiverMaxFps != null
        if (running && (caster?.preferredCodec != desiredCodec || videoEncoding?.requested != requested ||
                caster?.receiverRateLimited != limited)) {
            HyperCarRepo.log("CARUI: rebuilding home/map encoders codec=$desiredCodec target=${requested.width}x${requested.height}@${requested.fps}")
            // The encoder changes, but playback capture and its mix fallback still belong to this session.
            stopLocked(keepAudio = true)
        }
        if (running) {
            val home = checkNotNull(caster)
            val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = true)
            if (!MapController.rebindVideoEngine(home, engineToken, trace, current)) {
                return "会话已停止，取消界面启动"
            }
            trace?.log("home_reused", "homeDisplay=$displayId mapActive=${MapController.mapActive} canvas=${width}x$height")
            // A new native engine also needs the touch callback again.
            if (independentFrameSink == null) {
                installTouchListener(engineToken)
                main.post {
                    if (current() && caster === home && !MapController.mapActive) CarHomeWindow.current?.refreshFrame()
                }
            }
            if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
            scope.launch {
                kotlinx.coroutines.delay(900)
                MapController.refreshVideoSize(home, engineToken, current)
            }
            return "已经在跑（display=$displayId，已重新上报 ${width}x$height）"
        }
        var lastError: Exception? = null
        var encoder = ""
        var realtimeGuaranteed = false
        for ((candidate, codec, mode, support) in requested.encoderAttempts(desiredCodec, VideoHardwareCapabilities::encoderSupport)) {
            if (!current()) return "会话已停止，取消编码启动"
            val next = SpikeCaster(width = candidate.width, height = candidate.height, fps = candidate.fps,
                bitrate = browserBitrateCap(candidate.bitrate), tag = TAG, preferredCodec = desiredCodec, receiverRateLimited = limited,
                independentOutput = if (isYadeaSource) ::offerYadeaVideo else null,
                // 浏览器投屏也把帧率钉到 30：独立输出路径以前不设 KEY_MAX_FPS_TO_ENCODER，
                // 虚拟屏 90~120Hz 时实测最高 100fps，车机浏览器根本解不动。
                capFpsAtEncoder = limited || !isYadeaSource || browserCastActive,
                // 浏览器投屏：IDR 2s 一次（从 1s 放宽），减少每秒大关键帧突发；缺口/切流时仍靠 requestKeyFrame 现出 IDR。
                iFrameIntervalSec = if (browserCastActive) 2 else 1,
                encoderMode = mode, engineToken = engineToken, projectionTimestamps = true)
            try {
                encoder = if (support == null) next.startEncoder() else next.startHardwareEncoder(codec, support)
            } catch (e: Exception) {
                next.stop()
                lastError = e
                HyperCarRepo.log("CARUI: encoder rejected ${candidate.width}x${candidate.height}@${candidate.fps} mode=$mode codec=$codec support=$support error=${e.message}")
                continue
            }
            caster = next
            realtimeGuaranteed = support == HardwareVideoSupport.GUARANTEED
            plan = candidate
            width = candidate.width
            height = candidate.height
            break
        }
        val c = caster ?: throw EncoderFallbackExhausted(lastError)
        val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = false)
        c.traceFirstFrame(trace)
        HyperCarRepo.log("CARUI: requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=${SettingsStore.videoFps} declared_max_fps=${SettingsStore.receiverMaxFps} effective_fps=${requested.fps} encoder_fps=${plan.fps} dpi=$DPI $encoder")
        val surface = c.encoderSurface ?: run {
            c.stop()
            caster = null
            return "编码器没有 InputSurface"
        }
        val bind = SpikeShell.connect(context)
        val boundService = SpikeShell.userServiceBinder
        if (!current() || boundService == null) {
            c.stop()
            caster = null
            return "shell 建屏取消（bind=$bind）"
        }
        // Reclaim dead encoder displays without destroying the retained navigation task.
        MapPreview.init(context)
        MapPreview.prepareProjection(ticket, trace)
        // Probe the shell display capabilities before any display can feed this encoder.
        val created = SpikeShell.createDisplay(null, width, height, DPI, 0, "hypercar-d1")
        shellHomeDisplayId = homeId(created)
        displayService = boundService
        val launch = startHomeDisplay(context, c, surface, created, ticket, current)
        if (launch == null) {
            trace?.log("home_attach_failed", "shellDisplay=$shellHomeDisplayId")
            stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
            return "shell 建屏失败: $created（bind=$bind）"
        }
        if (!current()) {
            trace?.log("home_cancelled", "homeDisplay=$displayId")
            stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
            return "首页启动已取消"
        }
        trace?.log("home_attached", "homeDisplay=$displayId canvas=${width}x$height")
        MapController.init(context, c)
        if (independentFrameSink == null && current()) installTouchListener(engineToken)

        // 会话期 CPU 常醒 + 虚拟屏独立显示组：锁屏/息屏后车机 UI 仍保持 60fps，
        // 这是防冻结的关键，不能再删。
        runCatching {
            cpuLock = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hypercar:carui-cpu")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(2 * 60 * 60 * 1000L)
                }
        }

        videoEncoding = VideoEncodingSelection(requested, plan, c.encoderMode, configuredFps, realtimeGuaranteed)
        running = true
        if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
        // 引擎刚起时 nativeSetVideoSize 可能落在 ENGINE 句柄安装之前；延迟补报一次
        scope.launch {
            kotlinx.coroutines.delay(900)
            MapController.refreshVideoSize(c, engineToken, current)
        }
        val msg = "启动 ok display=$displayId | ${width}x${height} | $encoder | bind=$bind | create=$created | launch=$launch"
        HyperCarRepo.log("CARUI: $msg")
        return msg
    }

    private suspend fun startHomeDisplay(context: Context, encoder: SpikeCaster, surface: android.view.Surface,
                                         result: String, ticket: Long, current: () -> Boolean): String? {
        var shellId = shellHomeDisplayId
        if (current() && privateFallbackTicket != ticket && !SpikeShell.hasHomeDisplayIsolation(result)) {
            encoder.setPushing(false)
            val before = encoder.encodedFrameCount
            val presentation = withContext(Dispatchers.Main.immediate) {
                if (!current()) return@withContext null
                try {
                    CarHomePresentation.open(context.applicationContext, surface, width, height, DPI).also {
                        privateHome = it
                        displayId = it.displayId
                    }
                } catch (error: Exception) {
                    HyperCarRepo.log("CARUI: 私有首页启动失败 ${error.message}")
                    null
                }
            }
            if (presentation != null) {
                val rendered = awaitProjectionFirstFrame(
                    current = { current() && presentation.active },
                    drawn = { presentation.hasDrawn },
                    encoded = { encoder.encodedFrameCount > before },
                )
                if (rendered && current() && presentation.active) {
                    if (shellId > 0 && SpikeShell.releaseDisplay(shellId).startsWith("OK")) shellHomeDisplayId = -1
                    encoder.setPushing(true)
                    encoder.requestSyncFrame()
                    return "private Presentation"
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    release("private home trial") { presentation.close() }
                }
                privateHome = null
                displayId = -1
                HyperCarRepo.log("CARUI: 私有首页未取得首帧，尝试原首页输出")
            }
            privateFallbackTicket = ticket
        }
        if (!current()) return null
        if (shellId <= 0 || !SpikeShell.updateDisplaySurface(shellId, surface, 0, 0, 0).startsWith("OK")) {
            if (shellId > 0 && !SpikeShell.releaseDisplay(shellId).startsWith("OK")) return null
            if (!current()) return null
            val replacement = SpikeShell.createDisplay(surface, width, height, DPI, 0, "hypercar-d1")
            shellId = homeId(replacement)
            shellHomeDisplayId = shellId
            if (shellId <= 0) HyperCarRepo.log("CARUI: shell 首页副屏恢复失败 $replacement")
        }
        if (shellId <= 0 || !current()) return null
        displayId = shellId
        encoder.setPushing(true)
        encoder.requestSyncFrame()
        val component = "io.github.hypercar/" + CarHomeActivity::class.java.name
        val launch = SpikeDisplay.amStartComponentOnDisplay(shellId, component, clearTask = false)
        if (launch.contains(" → exit=0 ")) return launch
        HyperCarRepo.log("CARUI: 首页启动失败 $launch")
        return null
    }

    private fun homeId(result: String): Int =
        result.takeIf { it.startsWith("OK id=") }?.removePrefix("OK id=")?.substringBefore(' ')?.toIntOrNull() ?: -1

    fun requestKeyFrame() {
        main.post {
            if (MapController.mapActive) MapController.requestKeyFrame()
            else {
                caster?.requestSyncFrame()
                CarHomeWindow.current?.refreshFrame()
                // 首页窗口丢失时只 requestSyncFrame 不会有新帧（浏览器会一直等首帧/重连）：顺带恢复首页。
                if (browserCastActive) ensureHomeWindow("关键帧请求")
            }
        }
    }

    /** 通知上层视频源正在切换（随后由调用方 requestSyncFrame/refreshFrame 让新源尽快出 IDR）。 */
    internal fun notifyVideoSourceSwitch(reason: String) {
        HyperCarRepo.log("CARUI: 视频源切换（$reason）")
        runCatching { onVideoSourceSwitch?.invoke(reason) }
    }

    /** 首页 Activity 被销毁（系统回收/异常 finish）时调用：投屏仍在跑就恢复首页窗口，避免画面源无帧。 */
    internal fun onHomeActivityDestroyed(activityDisplayId: Int, finishing: Boolean) {
        if (!browserCastActive || !running || activityDisplayId <= 0 || activityDisplayId != displayId) return
        // 主动 finish（display 被移除/收尾）不恢复：那是正常停止路径，重拉只会在失效副屏上失败。
        if (finishing) {
            HyperCarRepo.log("CARUI: 首页 Activity 主动结束（display=$activityDisplayId），不自动恢复")
            return
        }
        HyperCarRepo.log("CARUI: 首页窗口被销毁（display=$activityDisplayId），准备恢复首页")
        ensureHomeWindow("首页 Activity 被销毁")
    }

    /**
     * 确保浏览器投屏的首页窗口存在；缺失时通过 shell 重新拉起 CarHomeActivity（防抖 + 代际校验 + 有限重试）。
     *
     * 首页窗口在全屏应用切换/系统回收/误 BACK 等情况下丢失后，虚拟屏上不再有新帧；此时浏览器会一直等首帧
     * 并触发重连（2026-12-16 中午实测 home=null、KEYREQ firstframe 循环）。恢复后由 CarHomeWindow 心跳 /
     * refreshFrame + requestSyncFrame 让新首页出 IDR；若当前是全屏地图，只恢复窗口、不触发源切换（避免地图 P 帧
     * 被当成新源 P 帧丢弃到下一个自然 IDR）。
     */
    internal fun ensureHomeWindow(reason: String, attempt: Int = 0) {
        if (!browserCastActive || !running) return
        val id = displayId
        if (id <= 0) return
        val window = CarHomeWindow.current
        if (window != null && window.displayId == id && window.root.isAttachedToWindow) return
        if (!homeRestorePending.compareAndSet(false, true)) return
        val token = homeRestoreToken.incrementAndGet()
        main.postDelayed({
            if (!browserCastActive || !running || displayId != id || token != homeRestoreToken.get()) {
                homeRestorePending.set(false)
                return@postDelayed
            }
            val current = CarHomeWindow.current
            if (current != null && current.displayId == id && current.root.isAttachedToWindow) {
                homeRestorePending.set(false)
                return@postDelayed
            }
            val component = "io.github.hypercar/" + CarHomeActivity::class.java.name
            scope.launch {
                val launch = runCatching { SpikeDisplay.amStartComponentOnDisplay(id, component, clearTask = false) }
                    .getOrElse { "异常 ${it.javaClass.simpleName} ${it.message ?: ""}" }
                homeRestorePending.set(false)
                HyperCarRepo.log("CARUI: 恢复首页窗口（$reason，第 ${attempt + 1} 次）display=$id → $launch")
                if (!launch.contains(" → exit=0 ")) {
                    retryHomeRestore(reason, attempt, id, token)
                    return@launch
                }
                main.postDelayed({
                    if (!running || !browserCastActive || displayId != id || token != homeRestoreToken.get()) return@postDelayed
                    val restored = CarHomeWindow.current
                    if (restored == null || restored.displayId != id || !restored.root.isAttachedToWindow) {
                        // 拉起成功但窗口尚未 attach：有限重试（系统慢/Activity 被再次回收）。
                        retryHomeRestore(reason, attempt, id, token)
                        return@postDelayed
                    }
                    // 全屏地图期间：只恢复窗口，不切换视频源（地图编码器仍在推流）。
                    if (!MapController.mapActive) {
                        notifyVideoSourceSwitch("首页恢复")
                        caster?.requestSyncFrame()
                        restored.refreshFrame()
                    }
                }, 700)
            }
        }, 250)
    }

    /** 首页恢复失败/超时：最多重试 2 次（共 3 次尝试）；token 变化（stop/新恢复）立即放弃。 */
    private fun retryHomeRestore(reason: String, attempt: Int, id: Int, token: Int) {
        if (attempt >= 2) {
            HyperCarRepo.log("CARUI: 恢复首页窗口失败（$reason，已重试 ${attempt + 1} 次）display=$id")
            return
        }
        main.postDelayed({
            if (!running || !browserCastActive || displayId != id || token != homeRestoreToken.get()) return@postDelayed
            ensureHomeWindow(reason, attempt + 1)
        }, 500)
    }

    internal fun onConsoleKey(key: CarConsoleKey) {
        val receiver = CarReceiverUi.state.value
        if (!running || (receiver.allowsFocusTransfer && receiver.phoneFocus == false)) return
        val target = if (MapController.mapActive) {
            if (key == CarConsoleKey.BACK) {
                MapController.requestExit()
                return
            }
            if (!MapController.fullscreenInputActive) return
            if (MapController.overlayKey(key) || CarReceiverUi.state.value.limits.blockMapApp) return
            MapController.fullscreenDisplayId
        } else {
            if (key == CarConsoleKey.BACK && MapController.cancelPendingFullscreen()) return
            privateHome?.let { home ->
                val expectedId = displayId
                val expectedPage = MapController.touchPageStamp()
                main.post {
                    val current = CarReceiverUi.state.value
                    if (running && privateHome === home && expectedId == displayId && !MapController.mapActive &&
                        expectedPage == MapController.touchPageStamp() &&
                        current.screenOwned != false && (!current.allowsFocusTransfer || current.phoneFocus != false)) {
                        home.dispatchConsoleKey(key)
                    }
                }
                return
            }
            // 浏览器投屏：首页在 shell 建的虚拟屏上，经 shell 注入的按键到不了 Activity
            // （2026-12-14 实测：设置页里按「主页」没反应，方向键也不动）。窗口就在本进程里，
            // 直接走 app 侧分发：BACK → Activity 的 onBackPressedDispatcher，方向/确认 → Compose 焦点。
            if (browserCastActive) {
                val home = CarHomeWindow.current
                if (home != null && home.displayId == displayId && home.root.isAttachedToWindow) {
                    HyperCarRepo.log("CARUI: 浏览器按键 $key → app 侧 home=${home.displayId} cur=$displayId")
                    main.post {
                        val current = CarReceiverUi.state.value
                        if (running && home === CarHomeWindow.current && displayId == home.displayId &&
                            !MapController.mapActive && current.screenOwned != false &&
                            (!current.allowsFocusTransfer || current.phoneFocus != false)) {
                            home.dispatchConsoleKey(key)
                        }
                    }
                    return
                }
                HyperCarRepo.log("CARUI: 浏览器按键 $key 无首页窗口 home=${home?.displayId} cur=$displayId attached=${home?.root?.isAttachedToWindow}")
                ensureHomeWindow("浏览器按键 $key")
            }
            displayId
        }
        if (target <= 0) return
        val result = SpikeShell.consoleKey(target, key.keyCode, key.metaState)
        if (result != "OK") HyperCarRepo.log("CARUI: console input $key display=$target $result")
    }

    /**
     * Install the input callback for the currently owned display. Lifecycle changes
     * serialize listener installation with old-display teardown.
     */
    private fun installTouchListener(engineToken: Long) {
        touchListener?.retire()
        val next = CastTouchListener(engineToken, width, height)
        touchListener = next
        RustCoreBridge.setTouchListener(next)
    }

    private class CastTouchListener(
        private val engineToken: Long,
        private val width: Int,
        private val height: Int,
    ) : RustCoreBridge.TouchListener {
        @Volatile private var retired = false
        private val gesture = CarTouchGesture()

        override fun onTouchFrame(engineGeneration: Long, screenGrant: Long, canvasWidth: Int, canvasHeight: Int,
                                  action: Int, pointers: IntArray) {
            if (retired || engineGeneration != engineToken) return
            val frame = CarTouchFrame.fromNative(action, pointers) ?: return
            if (frame.masked != MotionEvent.ACTION_CANCEL && (canvasWidth != width || canvasHeight != height)) return
            val page = MapController.touchPageStamp()
            val grant = CarTouchGesture.Grant(engineGeneration, screenGrant, page)
            fun grantCurrent() = !retired && RustCoreBridge.nativeTouchGrantCurrent(engineGeneration, screenGrant)
            main.post {
                if (retired) return@post
                gesture.dispatch(frame, grant, grantCurrent() && MapController.touchPageStamp() == page) {
                    targetForDown(page, ::grantCurrent) { CarReceiverUi.state.value.screenOwned != false }
                }
            }
        }

        fun retire() {
            retired = true
            main.post { gesture.cancel() }
        }

        fun cancelRetiredGesture() {
            if (Looper.myLooper() == Looper.getMainLooper()) gesture.cancelIfRetired()
            else main.post { gesture.cancelIfRetired() }
        }

    }

    internal fun dispatchYadeaTouch(action: Int, x: Int, y: Int, sessionCurrent: () -> Boolean): Boolean {
        val frame = CarTouchFrame.fromNative(action, intArrayOf(0, x, y)) ?: return false
        return dispatchIndependentTouch(frame, sessionCurrent)
    }

    /**
     * 独立输出（雅迪仪表 / 浏览器投屏）的触摸分发：app 侧直接派发，不经过 shell 注入虚拟屏。
     *
     * 首页 → `CarHomeWindow.dispatchCarTouch`（`decorView.dispatchTouchEvent`，Compose 按钮才收得到）；
     * 全屏地图 → `MapController.onTouch`（带 page 校验与 map 显示的 admission）。
     * 2026-12-14 实测：浏览器投屏原来走 `SpikeShell.touchEvent` 注入虚拟屏，AMap 窗口和地图卡片能收到，
     * 但首页 Compose 的 Dock/卡片按钮点不动（只有地图卡片能点进全屏）——所以浏览器投屏也必须走这条通路。
     */
    internal fun dispatchIndependentTouch(frame: CarTouchFrame, sessionCurrent: () -> Boolean): Boolean {
        val sink = independentFrameSink ?: return false
        val ticket = lifecycle.ticket()
        val page = MapController.touchPageStamp()
        val grant = CarTouchGesture.Grant(ticket, 0, page)
        fun current() = independentFrameSink === sink && lifecycle.isCurrent(ticket) &&
            !MapController.switchingVideoSource && sessionCurrent()
        fun dispatch() {
            yadeaTouchGesture.dispatch(frame, grant, current() && MapController.touchPageStamp() == page) {
                targetForDown(page, ::current, ::current)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else main.post(::dispatch)
        return true
    }

    private fun targetForDown(
        page: CarTouchPage.Stamp, grantCurrent: () -> Boolean, screenAllowed: () -> Boolean,
    ): CarTouchGesture.Target? {
        if (!screenAllowed()) return null
        fun samePage() = MapController.touchPageStamp() == page
        if (page.map) {
            if (!MapController.fullscreenInputActive) return null
            val mapDisplay = MapController.fullscreenDisplayId.takeIf { it > 0 } ?: return null
            fun sameMap() = samePage() && MapController.fullscreenInputActive &&
                mapDisplay == MapController.fullscreenDisplayId
            return CarTouchGesture.Target(
                isCurrent = { sameMap() && screenAllowed() },
                send = { MapController.onTouch(it, page, grantCurrent) },
                cancel = { frame ->
                    if (sameMap()) MapController.onTouch(frame, page, grantCurrent)
                    else MapController.cancelRetiredFullscreenTouch()
                },
            )
        }
        val home = CarHomeWindow.current?.takeIf { it.displayId == displayId && it.root.isAttachedToWindow } ?: return null
        return CarTouchGesture.Target(
            isCurrent = {
                home === CarHomeWindow.current && samePage() && home.root.isAttachedToWindow &&
                    home.displayId == displayId && screenAllowed()
            },
            send = home::dispatchCarTouch,
        )
    }

    /** Retire the page stamp immediately, then cancel a retired gesture on the UI thread. */
    internal fun cancelHomeLayoutTouches() {
        if (!MapController.invalidateHomeLayoutTouch()) return
        cancelRetiredHomeTouches()
    }

    internal fun cancelRetiredHomeTouches() {
        touchListener?.cancelRetiredGesture()
        if (isYadeaSource) {
            if (Looper.myLooper() == Looper.getMainLooper()) yadeaTouchGesture.cancelIfRetired()
            else main.post { yadeaTouchGesture.cancelIfRetired() }
        }
        MapPreview.cancelRetiredCardGesture()
    }

    /** Retire synchronously; all cleanup stays off the UI thread. */
    fun stopAsync(routeInProgress: (() -> Boolean?)? = null) {
        val retired = lifecycle.retire()
        val idleDisplay = if (running && routeInProgress != null)
            MapPreview.idleDisplayAtDisconnect(retired - 1, routeInProgress) else null
        scope.launch { lifecycle.stop(retired) { stopLocked(idleDisplay = idleDisplay) } }
    }

    private inline fun release(resource: String, block: () -> Unit) {
        runCatching(block).onFailure { HyperCarRepo.log("CARUI: 释放 $resource 失败 ${it.message}") }
    }

    private suspend fun stopLocked(
        keepAudio: Boolean = false,
        idleDisplay: MapPreview.ProjectionDisplay? = null,
        preserveAudioRecovery: Boolean = false,
    ) {
        if (!keepAudio) release("audio") { CarAudioCapture.stop(resetRecovery = !preserveAudioRecovery) }
        if (!running && displayId < 0 && caster == null) return
        // Await surface detachment before destroying encoders; keep the map/navigation alive.
        release("map") { MapController.stop() }
        if (touchListener != null) release("touch") {
            touchListener?.retire()
            touchListener = null
            RustCoreBridge.setTouchListener(null)
        }
        privateHome?.let { home -> release("private home") { withContext(NonCancellable + Dispatchers.Main.immediate) { home.close() } } }
        privateHome = null
        if (shellHomeDisplayId > 0) release("display") { SpikeShell.releaseDisplay(shellHomeDisplayId) }
        shellHomeDisplayId = -1
        if (idleDisplay != null && displayService != null && displayService == SpikeShell.userServiceBinder)
            release("parked displays") {
                MapPreview.parkAfterProjection(idleDisplay) { lifecycle.isCurrent(idleDisplay.ticket + 1) }
            }
        displayId = -1
        displayService = null
        release("encoder") { caster?.stop() }
        caster = null
        running = false
        videoEncoding = null

        release("wake lock") { cpuLock?.takeIf { it.isHeld }?.release() }
        cpuLock = null
        HyperCarRepo.log("CARUI: 投屏已停止（地图任务与导航保留，首页显示/编码器已释放）")
    }

    /** Source changes explicitly relinquish the self-drawn map instead of retaining two navigators. */
    suspend fun releaseForCarWith() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
    }
}
