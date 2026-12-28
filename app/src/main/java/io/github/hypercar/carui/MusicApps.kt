package io.github.hypercar.carui

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/**
 * 已安装的音乐 App 列表（只列装了的，按常用顺序）。
 *
 * 不遍历所有 App：音乐卡片左上角只放用户真正会用来放歌的几个，
 * 避免把系统播放器/视频 App 混进来。
 */
object MusicApps {

    data class Entry(
        val packageName: String,
        val label: String,
        val icon: Bitmap?,
    )

    private val CANDIDATES = listOf(
        "com.tencent.qqmusic",      // QQ 音乐
        "com.luna.music",           // 汽水音乐
        KUGOU_PACKAGE,             // 酷狗音乐
        KUGOU_LITE_PACKAGE,        // 酷狗概念版
        "com.netease.cloudmusic",   // 网易云音乐
        "cn.kuwo.player",           // 酷我音乐
        "com.spotify.music",        // Spotify
        "com.apple.android.music",  // Apple Music
        "com.google.android.apps.youtube.music", // YouTube Music
        "ru.yandex.music",          // Yandex 音乐
        "cmccwm.mobilemusic",       // 咪咕音乐
        "com.huawei.music",         // 华为音乐
    )

    // Serialize the check and launch with a simultaneous automatic music-card projection.
    private class Launch {
        val mutex = Mutex()
        var unconfirmedAtNs: Long? = null
    }
    private val launches = CANDIDATES.associateWith { Launch() }

    internal suspend fun <T> withLaunchLock(pkg: String, action: suspend () -> T): T {
        val launch = launches[pkg] ?: return action()
        return launch.mutex.withLock { action() }
    }

    // Called under the package lock. An admitted start may become visible only after
    // its caller has timed out or disconnected. Moving an existing task is still safe.
    internal fun noteUnconfirmedLaunch(pkg: String, nowNs: Long = System.nanoTime()) {
        launches[pkg]?.unconfirmedAtNs = nowNs
    }

    internal fun canColdStart(pkg: String, nowNs: Long = System.nanoTime()): Boolean {
        val started = launches[pkg]?.unconfirmedAtNs ?: return true
        return nowNs - started !in 0L until 3_000_000_000L
    }

    internal fun isKnownPlayer(packageName: String) = packageName in CANDIDATES

    internal fun idlePlayer(installed: List<String>, selected: String?, default: String): String? =
        selected?.takeIf { it in installed } ?: default.takeIf { it in installed } ?: installed.singleOrNull()

    fun installed(context: Context): List<Entry> = installedEntries(context, CANDIDATES)

    internal fun installedEntries(context: Context, packages: List<String>): List<Entry> {
        val pm = context.packageManager
        return packages.mapNotNull { pkg ->
            runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                // 没有 Launcher 入口的（组件被禁用/仅服务）不算可切换
                if (pm.getLaunchIntentForPackage(pkg) == null) return@runCatching null
                Entry(
                    packageName = pkg,
                    label = pm.getApplicationLabel(ai).toString(),
                    icon = drawableToBitmap(pm.getApplicationIcon(ai), 96),
                )
            }.getOrNull()
        }
    }

    fun iconFor(context: Context, packageName: String): Bitmap? {
        if (packageName.isBlank()) return null
        val pm = context.packageManager
        return runCatching {
            drawableToBitmap(pm.getApplicationIcon(packageName), 96)
        }.getOrNull()
    }

    private fun drawableToBitmap(drawable: Drawable, size: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            if (src.width == size && src.height == size) return src
            return Bitmap.createScaledBitmap(src, size, size, true)
        }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bitmap
    }
}
