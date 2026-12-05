package io.github.hypercar.carui

import android.media.session.PlaybackState
import android.view.KeyEvent

internal object CarMediaKeys {
    fun scanPosition(positionMs: Long, durationMs: Long, usage: Int): Long {
        val limit = durationMs.coerceAtLeast(0)
        val position = positionMs.coerceIn(0L, limit)
        return when (usage) {
            0xb3 -> position + minOf(5_000L, limit - position)
            0xb4 -> (position - 5_000L).coerceAtLeast(0L)
            else -> position
        }
    }
    fun requestsPlayback(usage: Int, state: Int?): Boolean =
        usage == 0xB0 || usage == 0xB9 || (usage == 0xCD && (state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED))

    fun keyCode(usage: Int): Int = when (usage) {
        // The reference box treats Consumer B9 as Play (rather than Stop).
        0xB0, 0xB9 -> KeyEvent.KEYCODE_MEDIA_PLAY
        0xB1 -> KeyEvent.KEYCODE_MEDIA_PAUSE
        0xB3 -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        0xB4 -> KeyEvent.KEYCODE_MEDIA_REWIND
        0xB5 -> KeyEvent.KEYCODE_MEDIA_NEXT
        0xB6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        0xB7 -> KeyEvent.KEYCODE_MEDIA_STOP
        0xCD -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        else -> 0
    }

    fun dispatch(usage: Int, session: (Int) -> Boolean, system: (Int) -> Unit): String {
        val code = keyCode(usage)
        if (code == 0) return "unsupported"
        if (runCatching { session(code) }.getOrDefault(false)) return "selected-session"
        system(code)
        return "system-active-session"
    }
}
