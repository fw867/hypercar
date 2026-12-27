package io.github.hypercar.spike

import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.shellQuote

/** Shell launch helpers used by the production car UI. */
object SpikeDisplay {
    internal const val HOME_RECOVERY = "hypercar_home_recovery"
    internal data class LaunchResult(val ok: Boolean, val detail: String, val unconfirmed: Boolean = false)

    internal suspend fun amStartComponentOnDisplay(
        displayId: Int,
        component: String,
        clearTask: Boolean = false,
        recovery: Long? = null,
        canStart: () -> Boolean = { true },
    ): LaunchResult {
        val flag = if (clearTask) "--activity-clear-task " else ""
        val extra = recovery?.let { " --el $HOME_RECOVERY $it" }.orEmpty()
        val command = "am start $flag-n ${shellQuote(component)} --display $displayId$extra"
        return amStart(command, canStart)
    }

    internal fun launcherCommand(
        displayId: Int, component: String, freeform: Boolean = false, newFullscreenTask: Boolean = false,
    ): String =
        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
            "-n ${shellQuote(component)} --display $displayId" + when {
                newFullscreenTask -> " --windowingMode 1 -f 0x18000000"
                freeform -> " --windowingMode 5"
                else -> ""
            }

    internal suspend fun amStartLauncherOnDisplay(
        displayId: Int, component: String, freeform: Boolean = false,
        newFullscreenTask: Boolean = false, retry: Boolean = true, canStart: () -> Boolean = { true },
    ): LaunchResult = amStart(launcherCommand(displayId, component, freeform, newFullscreenTask), canStart, retry,
        trackDispatch = true)

    private suspend fun amStart(command: String, canStart: () -> Boolean, retry: Boolean = true,
                                trackDispatch: Boolean = false): LaunchResult {
        if (!ShizukuTools.isReady) return LaunchResult(false, "Shizuku 未就绪——跳过 shell 启动")
        return launchWithRetry(command, canStart, retry) {
            if (trackDispatch) ShizukuTools.execLaunch(command, 12_000, canStart)
            else ShizukuTools.exec(command, 12_000, canStart)
        }
    }

    internal suspend fun launchWithRetry(command: String, canStart: () -> Boolean, retry: Boolean,
                                        run: suspend () -> io.github.hypercar.shizuku.ExecResult): LaunchResult {
        var last = ""
        // HyperOS 上第一条 shell 命令偶尔被 Shizuku 以 "s0 was cancelled" 取消（服务刚唤醒），
        // 重试一次基本必成；不要因为一次抖动就判 D2 启动失败。
        for (attempt in 0..1) {
            if (!canStart()) return LaunchResult(false, "display launch retired")
            val r = runCatching { run() }
            if (r.isSuccess) {
                val out = r.getOrThrow()
                last = "$command → exit=${out.code} " +
                    "out=${out.out.take(700)} err=${out.err.take(300)}"
                if (out.unconfirmed) return LaunchResult(false, "$last dispatch=unconfirmed", unconfirmed = true)
                if (out.ok) return LaunchResult(true, last)
            } else {
                r.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                last = "am start 异常（第 ${attempt + 1} 次）: ${r.exceptionOrNull()?.message}"
            }
            if (!retry || attempt == 1) break
            kotlinx.coroutines.delay(400)
        }
        return LaunchResult(false, last)
    }
}
