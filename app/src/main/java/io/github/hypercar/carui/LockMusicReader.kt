package io.github.hypercar.carui

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController as SessionController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 锁屏界面用的极简播放信息（不依赖投屏会话）。 */
internal data class LockMusic(
    val title: String = "",
    val artist: String = "",
    val albumArt: android.graphics.Bitmap? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val available: Boolean = false,
) {
    val hasArt get() = albumArt != null
}

/**
 * 直接从 MediaSession 读播放状态（2026-12-04）。
 *
 * 之前锁屏用的是 [MusicBridge.state]，而 MusicBridge 只在"有投屏会话/允许自动连接"时才订阅，
 * 于是没连车机时锁屏永远是"未在播放"。这里改成直接向系统要活动会话：
 * 只要通知使用权还在，就能拿到当前音乐 App 的元数据与控制权，和投屏会话无关。
 */
internal object LockMusicReader {
    private const val TAG = "HyperCar-LockMusic"

    private fun controller(context: Context): SessionController? = runCatching {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return null
        val component = ComponentName(context, MusicNotificationListener::class.java)
        val sessions = manager.getActiveSessions(component)
        // 优先"正在播放"的会话，其次任一有元数据的会话
        sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: sessions.firstOrNull { it.metadata != null }
            ?: sessions.firstOrNull()
    }.getOrNull()

    suspend fun read(context: Context): LockMusic = withContext(Dispatchers.IO) {
        val session = controller(context) ?: return@withContext LockMusic()
        runCatching {
            val metadata = session.metadata
            val state = session.playbackState
            val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            LockMusic(
                title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
                artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
                albumArt = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART),
                playing = state?.state == PlaybackState.STATE_PLAYING,
                positionMs = state?.position ?: 0L,
                durationMs = duration,
                available = metadata != null,
            )
        }.getOrElse { LockMusic() }
    }

    fun toggle(context: Context) = withController(context) { session ->
        if (session.playbackState?.state == PlaybackState.STATE_PLAYING) {
            session.transportControls.pause()
        } else {
            session.transportControls.play()
        }
    }

    fun next(context: Context) = withController(context) { it.transportControls.skipToNext() }

    fun previous(context: Context) = withController(context) { it.transportControls.skipToPrevious() }

    private fun withController(context: Context, block: (SessionController) -> Unit) {
        runCatching { controller(context)?.let(block) }
    }
}
