package io.github.hypercar.iap2

internal class Iap2DtmfCallScope(private val changedAtMillis: Long) {
    fun accepts(startedAtMillis: Long, nowMillis: Long): Boolean =
        startedAtMillis > changedAtMillis && nowMillis - startedAtMillis in 0L until 1_000L
}

/** Serializes short DTMF pulses on the InCallService handler. */
internal class Iap2DtmfPlayer<T>(
    private val schedule: (Runnable, Long) -> Boolean,
    private val cancel: (Runnable) -> Unit,
    private val play: (T, Char) -> Unit,
    private val stop: (T) -> Unit,
) {
    private data class Digit<T>(val call: T, val digit: Char, val current: () -> Boolean)

    private val waiting = ArrayDeque<Digit<T>>()
    private var playing: Digit<T>? = null
    private var timer: Runnable? = null

    fun submit(call: T, digit: Char, current: () -> Boolean): Boolean {
        discardInvalid()
        if (waiting.size >= MAX_PENDING_DIGITS || !current()) return false
        waiting.addLast(Digit(call, digit, current))
        if (timer == null) playNext()
        return true
    }

    fun discardInvalid() {
        waiting.removeAll { !it.current() }
        if (playing?.current?.invoke() == false) {
            cancelTimer()
            stopPlaying()
            scheduleGap()
        }
    }

    fun clear() {
        waiting.clear()
        cancelTimer()
        stopPlaying()
    }

    private fun playNext() {
        while (waiting.isNotEmpty()) {
            val next = waiting.removeFirst()
            if (!next.current()) continue
            playing = next
            if (runCatching { play(next.call, next.digit) }.isFailure) {
                stopPlaying()
                scheduleGap()
            } else {
                scheduleTimer(TONE_MS) {
                    stopPlaying()
                    scheduleGap()
                }
            }
            return
        }
    }

    private fun scheduleGap() = scheduleTimer(GAP_MS, ::playNext)

    private fun scheduleTimer(delay: Long, action: () -> Unit) {
        val task = Runnable {
            timer = null
            action()
        }
        timer = task
        if (!schedule(task, delay)) clear()
    }

    private fun cancelTimer() {
        timer?.let(cancel)
        timer = null
    }

    private fun stopPlaying() {
        val tone = playing ?: return
        playing = null
        runCatching { stop(tone.call) }
    }

    companion object {
        private const val MAX_PENDING_DIGITS = 4
        private const val TONE_MS = 150L
        private const val GAP_MS = 70L
    }
}
