package io.github.hypercar.spike

/** One Samsung mono writer. Bound the wait for a single microphone packet once
 * AudioTrack stops accepting data. Partial writes must not extend its deadline. */
internal class SamsungMonoWriteBudget(private val now: () -> Long) {
    private var blockedAt = -1L
    private var backoff = 5L

    fun beginFrame() {
        blockedAt = -1L
        backoff = 5L
    }

    fun expired() = blockedAt >= 0L && now() - blockedAt >= TIMEOUT_MS

    /** Delay for a zero write, zero for progress, null to retire this offer. */
    fun afterWrite(written: Int): Long? {
        if (written > 0) return if (expired()) null else 0L
        val at = now()
        if (blockedAt < 0L) blockedAt = at
        val wait = minOf(backoff, TIMEOUT_MS - (at - blockedAt))
        if (wait <= 0L) return null
        backoff = minOf(backoff * 2, 20L)
        return wait
    }

    private companion object {
        // Match the music-track stall and native socket write budgets.
        const val TIMEOUT_MS = 100L
    }
}

/**
 * One confirmed track, confined to its PCM writer. Only actual write results enter these
 * counters. Playback progress is a diagnostic, never evidence of routing or mute eligibility.
 */
internal class CallUplinkProgress(
    private val frameBytes: Int,
    initialHead: Int? = null,
    primedFrames: Int = 0,
    private val readHead: () -> Int?,
    private val log: (String) -> Unit,
) {
    private var lastHead = initialHead?.toUInt()?.toLong()
    private var prime = primedFrames.toLong()
    private var nextSample = -1L
    private var windowStart = -1L
    private var written = 0L
    private var lastWritten = 0L
    private var zeroWrites = 0L

    fun record(bytes: Int, nowMs: Long) {
        if (bytes < 0) return
        val first = bytes > 0 && written == 0L
        if (bytes == 0) zeroWrites++ else written += bytes
        if (first) sample(nowMs, true) else idle(nowMs)
    }

    fun idle(nowMs: Long) {
        if (nextSample < 0L) {
            windowStart = nowMs
            nextSample = nowMs + 1_000L
        }
        if (nowMs >= nextSample) sample(nowMs, false)
    }

    private fun sample(nowMs: Long, first: Boolean) {
        nextSample = nowMs + if (first) 1_000L else 10_000L
        val head = runCatching { readHead()?.toUInt()?.toLong() }.getOrNull()
        val previous = lastHead
        // The playback head is an unsigned 32-bit frame counter. Never attribute a
        // remaining tail of priming silence to the car microphone.
        val advanced = if (head == null || previous == null) null else {
            val delta = (head - previous) and 0xffff_ffffL
            if (delta > Int.MAX_VALUE) null else (delta - (prime - previous).coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        if (head != null && head >= prime) prime = 0L
        val event = when {
            first -> "first_write"
            written != lastWritten -> "writes"
            zeroWrites > 0 -> "write_blocked"
            else -> "no_write"
        }
        runCatching {
            log("event=$event written_bytes=$written written_frames=${written / frameBytes} " +
                "delta_bytes=${written - lastWritten} window_ms=${if (windowStart < 0L) 0L else nowMs - windowStart} " +
                "zero_writes=$zeroWrites " +
                "playback_head_frames=${head ?: "unknown"} data_delta_frames=${advanced ?: "unknown"}")
        }
        lastHead = head
        windowStart = nowMs
        lastWritten = written
        zeroWrites = 0L
    }
}
