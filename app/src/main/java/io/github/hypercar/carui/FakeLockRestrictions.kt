package io.github.hypercar.carui

import android.content.Context
import io.github.hypercar.shizuku.ShizukuTools
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking

/**
 * 假锁屏期间的"本机活动削减"（2026-12-05）。
 *
 * 只做一件**不影响虚显**的事：把物理屏刷新率降到 60Hz。
 *  - `peak_refresh_rate` 只作用于默认（物理）显示；虚显的帧节奏由编码器 fps 决定，不会被连带影响。
 *  - 反过来 `window_animation_scale` 会作用于所有显示（虚显上的转场也会消失），所以刻意不碰。
 *
 * 安全约定：任何退出路径（上滑解锁、置后台自动退出、进程被杀后重启）都必须还原。
 * 用 SharedPreferences 记"原始值 + 已应用"标记，[recover] 负责崩溃后的兜底还原。
 */
internal object FakeLockRestrictions {
    private const val PREFS = "hypercar_fake_lock"
    private const val KEY_SAVED = "refresh_saved"
    private const val KEY_APPLIED = "refresh_applied"
    private const val LOW_HZ = "60"

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fakelock-restrictions").apply { isDaemon = true }
    }

    @Volatile private var applied = false

    fun applyLowRefresh(context: Context) {
        if (applied) return
        applied = true
        val prefs = prefs(context)
        io.execute {
            runCatching {
                runBlocking {
                    val current = ShizukuTools.exec("settings get system peak_refresh_rate", 3_000).out.trim()
                    prefs.edit().putString(KEY_SAVED, current).putBoolean(KEY_APPLIED, true).apply()
                    ShizukuTools.exec("settings put system peak_refresh_rate $LOW_HZ", 3_000)
                }
            }
        }
    }

    fun restore(context: Context) {
        if (!applied) { clearMarker(context); return }
        applied = false
        val saved = prefs(context).getString(KEY_SAVED, null)
        io.execute {
            runCatching { runBlocking { putBack(saved) } }
            clearMarker(context)
        }
    }

    fun recover(context: Context) {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_APPLIED, false)) return
        val saved = prefs.getString(KEY_SAVED, null)
        io.execute {
            runCatching { runBlocking { putBack(saved) } }
            clearMarker(context)
        }
    }

    private suspend fun putBack(saved: String?) {
        if (saved.isNullOrBlank() || saved == "null") {
            ShizukuTools.exec("settings delete system peak_refresh_rate", 3_000)
        } else {
            ShizukuTools.exec("settings put system peak_refresh_rate $saved", 3_000)
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun clearMarker(context: Context) {
        prefs(context).edit().remove(KEY_APPLIED).apply()
    }
}