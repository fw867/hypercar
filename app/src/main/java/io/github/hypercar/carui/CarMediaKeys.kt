package io.github.hypercar.carui

import android.media.session.PlaybackState
import android.view.KeyEvent

internal object CarMediaKeys {
    fun playbackKey(usage: Int) = usage == 0xCD || usage == 0xB0 || usage == 0xB9 || usage == 0xB1

    data class Receipt(val generation: Long, val selection: Long, val timeMs: Long, val engine: Long) {
        fun acceptsOwner(owner: Long) = engine == 0L || engine == owner
        fun matches(session: Long, revision: Long) = generation == session && selection == revision
    }

    // HID already filters held buttons per transport. Only merge copies arriving
    // on another transport, never a second press on the same one.
    class ToggleEdges {
        private var first: Receipt? = null
        private var owner = 0L
        private val sources = mutableSetOf<String>()

        fun reset() {
            first = null
            sources.clear()
        }

        fun duplicate(engine: Long, receipt: Receipt, source: String): Boolean {
            val previous = first
            if (previous != null && owner == engine && previous.matches(receipt.generation, receipt.selection) &&
                receipt.timeMs - previous.timeMs in -180L..180L && sources.add(source)) return true
            reset()
            first = receipt
            owner = engine
            sources.add(source)
            return false
        }
    }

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

    // Only the combined button needs a decision. Some sessions expose only
    // ACTION_PLAY_PAUSE and must receive the original Android toggle event.
    fun resolve(usage: Int, state: Int?, actions: Long): Int {
        if (usage != 0xCD) return usage
        return when {
            state == PlaybackState.STATE_PLAYING && actions and PlaybackState.ACTION_PAUSE != 0L -> 0xB1
            requestsPlayback(usage, state) && actions and PlaybackState.ACTION_PLAY != 0L -> 0xB0
            else -> usage
        }
    }

    fun resumeTargetMatches(player: String?, configured: String, preferred: String?, saved: String?): Boolean {
        val expected = configured.takeIf { it.isNotBlank() } ?: preferred ?: saved
        return player != null && (expected == null || player == expected)
    }

    fun canDeferResume(usage: Int, state: Int?, ageMs: Long): Boolean =
        ageMs in 0 until 1_000 && state == PlaybackState.STATE_PAUSED && requestsPlayback(usage, state)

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

    fun dispatch(usage: Int, session: (Int) -> Boolean, system: (Int) -> Unit, selectedOnly: Boolean = false): String {
        val code = keyCode(usage)
        if (code == 0) return "unsupported"
        if (runCatching { session(code) }.getOrDefault(false)) return "selected-session"
        if (selectedOnly) return "selected-session-rejected"
        system(code)
        return "system-active-session"
    }
}
