package io.github.hypercar.carui

import android.media.session.PlaybackState
import android.view.KeyEvent

internal object CarMediaKeys {
    /**
     * Consumer Pause (0xB1) emitted by a parsed AirPlay HID descriptor whose receiver
     * never declares Play/Pause Toggle (0xCD). Resumes via Play when the selected player
     * is already in STATE_PAUSED and advertises ACTION_PLAY (or via Play/Pause toggle when
     * it only advertises ACTION_PLAY_PAUSE, or when no MediaController is available).
     */
    const val PAUSE_NO_TOGGLE = 0x400B1

    fun isToggle(usage: Int) = usage == 0xCD || usage == 0xE2

    fun playbackKey(usage: Int) = isToggle(usage) || usage == 0xB0 || usage == 0xB9 || usage == 0xB1 || usage == PAUSE_NO_TOGGLE

    data class Receipt(val generation: Long, val selection: Long, val timeMs: Long, val engine: Long,
                       val video: ShortVideoKeys.Request? = null) {
        fun acceptsOwner(owner: Long) = engine == 0L || engine == owner
        fun matches(session: Long, revision: Long) = generation == session && selection == revision
    }

    // Convert a monotonic interval, not the absolute clock: elapsedRealtime includes sleep.
    fun trackTimeMs(receivedNs: Long, targetSinceNs: Long, nowNs: Long, elapsedMs: Long): Long? {
        val age = nowNs - receivedNs
        if (receivedNs < targetSinceNs || age !in 0L until 1_000_000_000L) return null
        return elapsedMs - age / 1_000_000L
    }

    // HID already filters held buttons per transport. Only merge copies arriving
    // on another transport, never a second press on the same one.
    class SkipEdges<T> {
        private class Press<T>(val usage: Int, val receipt: Receipt, val target: T, source: String) {
            val sources = mutableSetOf(source)
            var first = receipt.timeMs
            var last = receipt.timeMs
        }
        private val pending = ArrayDeque<Press<T>>()

        // A1 A2 B1 B2 are two presses. Match each mirror to the oldest compatible
        // press missing that source, without extending the window for later copies.
        fun duplicate(usage: Int, receipt: Receipt, source: String, target: T,
                      sameTarget: (T, T) -> Boolean = { a, b -> a == b }): Boolean {
            // Replayed iAP2 reports may precede the latest HID press. Keep the
            // bounded history and require all mirrors to fit one 60 ms window.
            for (press in pending) {
                val previous = press.receipt
                if (press.usage == usage && previous.engine == receipt.engine &&
                    previous.matches(receipt.generation, receipt.selection) &&
                    receipt.timeMs in (press.last - 60L)..(press.first + 60L) && source !in press.sources &&
                    sameTarget(press.target, target)) {
                    press.first = minOf(press.first, receipt.timeMs)
                    press.last = maxOf(press.last, receipt.timeMs)
                    press.sources.add(source)
                    return true
                }
            }
            if (pending.size == 8) pending.removeFirst()
            pending.addLast(Press(usage, receipt.copy(video = null), target, source))
            return false
        }
    }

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
        usage == 0xB0 || usage == 0xB9 ||
            (isToggle(usage) && (state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED)) ||
            (usage == PAUSE_NO_TOGGLE && state == PlaybackState.STATE_PAUSED)

    // Only the combined button (0xCD / iAP2 MediaPlaybackRemote Mute 0xE2, or a no-0xCD
    // receiver's paused-state / sessionless 0xB1 fallback) needs a decision. Explicit
    // discrete 0xB1 is never inverted, and sessions that expose only ACTION_PLAY_PAUSE
    // keep receiving the original Android toggle event.
    fun resolve(usage: Int, state: Int?, actions: Long, hasSession: Boolean = true): Int {
        if (usage == PAUSE_NO_TOGGLE) {
            return when {
                !hasSession -> 0xCD
                state == PlaybackState.STATE_PAUSED && actions and PlaybackState.ACTION_PLAY != 0L -> 0xB0
                state == PlaybackState.STATE_PAUSED && actions and PlaybackState.ACTION_PLAY_PAUSE != 0L -> 0xCD
                else -> PAUSE_NO_TOGGLE
            }
        }
        if (!isToggle(usage)) return usage
        return when {
            state == PlaybackState.STATE_PLAYING && actions and PlaybackState.ACTION_PAUSE != 0L -> 0xB1
            requestsPlayback(usage, state) && actions and PlaybackState.ACTION_PLAY != 0L -> 0xB0
            else -> 0xCD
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
        0xB1, PAUSE_NO_TOGGLE -> KeyEvent.KEYCODE_MEDIA_PAUSE
        0xB3 -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        0xB4 -> KeyEvent.KEYCODE_MEDIA_REWIND
        0xB5 -> KeyEvent.KEYCODE_MEDIA_NEXT
        0xB6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        0xB7 -> KeyEvent.KEYCODE_MEDIA_STOP
        0xCD, 0xE2 -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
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
