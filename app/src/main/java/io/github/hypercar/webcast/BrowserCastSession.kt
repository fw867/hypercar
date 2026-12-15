package io.github.hypercar.webcast

import android.content.Context
import io.github.hypercar.R
import io.github.hypercar.carui.CarUiCaster

/**
 * 「浏览器投屏」的画面源：**复用自绘 UI 的完整启动链**。
 *
 * 这条路径和「雅迪仪表投屏」是同一个机制——`CarUiCaster.startForBrowserCast` 走标准的
 * `start()`：`SpikeShell.connect`（Shizuku）→ `MapPreview.prepareProjection` →
 * `SpikeShell.createDisplay` → `MapController.init`，然后把编码好的 H.264 帧
 * 通过 independentOutput 交给 [WebCastHub]。
 *
 * 早先的实现用 app 自有的 `createVirtualDisplay` + Presentation（不需要 Shizuku 也能出画面），
 * 但那样会跳过 shell 建屏和地图初始化，地图卡片永远停在「正在打开地图…」。所以改成这条。
 *
 * 依赖：**Shizuku 必须已授权**（建屏、地图投影都靠它）；未授权时画面源根本起不来，由
 * Controller 在启动前校验并提示。`start()` 会挂起等待 Shizuku/建屏，必须在**后台线程**调用
 * （Controller 在 IO 协程里调用；不能在主线程同步等 shell）。
 */
internal class BrowserCastSession(
    private val context: Context,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var running = false

    val runningNow: Boolean get() = running

    /** 编码画布尺寸，用于把浏览器的归一化坐标换算成像素。 */
    val canvasSize: Pair<Int, Int> get() = CarUiCaster.browserCanvasSize()

    /** 挂起启动（后台线程调用）：Shizuku 建屏/地图投影可能要数秒。 */
    suspend fun start(): String {
        if (running) return context.getString(R.string.webcast_error_source_running)
        val result = CarUiCaster.startForBrowserCast(
            context,
            onVideo = { data, ptsUs, codecId -> WebCastHub.onFrame(data, ptsUs, codecId) },
            onAudio = { samples, rate, channels -> WebCastHub.onAudio(samples, rate, channels) },
        )
        // 只认「本路径启动成功」的会话：若 CarUiCaster 正被雅迪等其它来源占用（互斥守卫返回错误），
        // 不能把别人的 running 当成浏览器投屏会话（否则会把雅迪的独立 sink 帧送进浏览器）。
        running = CarUiCaster.browserCastActive && CarUiCaster.running
        if (!running) {
            log("浏览器投屏画面源启动失败：$result")
            return result
        }
        val (width, height) = canvasSize
        log("浏览器投屏画面源已启动 ${width}x$height | $result")
        return result
    }

    suspend fun stop() {
        // 不只看 running：start() 抛异常/失败时 running 还是 false，但 CarUiCaster 侧可能仍持有
        // browserCastActive / 独立 sink（半初始化状态）。只要任一侧还在，就做一次显式清理。
        val owned = running || CarUiCaster.browserCastActive
        running = false
        if (owned) runCatching { CarUiCaster.stopForBrowserCast() }
    }
}
