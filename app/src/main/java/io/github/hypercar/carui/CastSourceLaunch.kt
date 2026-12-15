package io.github.hypercar.carui

/**
 * 独立 sink 投屏（浏览器投屏 / 雅迪仪表）启动流程的异常安全包装。
 *
 * 为什么需要：`CarUiCaster.start()` 在全部编码候选失败时会抛 `EncoderFallbackExhausted`。
 * 调用方（`startForBrowserCast` / `startForYadea`）在调用 `start()` **之前**就设置了
 * `browserCastActive` / `independentFrameSink` / `independentAudioSink`，若只靠
 * 「start 正常返回后 `if (!running)` 收尾」，异常路径会跳过收尾 → 标志与 sink 永久残留，
 * 之后 CarPlay / 雅迪启动都会被互斥守卫拒绝，且没有任何会话可停。
 *
 * 约定：无论 [start] 抛异常还是返回后 [isRunning] 为 false，[cleanup] 都一定执行且只执行一次；
 * 正常启动（running=true）时不清理。
 */
internal object CastSourceLaunch {
    suspend fun run(
        start: suspend () -> String,
        isRunning: () -> Boolean,
        cleanup: () -> Unit,
    ): String {
        val result = try {
            start()
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
        if (!isRunning()) cleanup()
        return result
    }
}
