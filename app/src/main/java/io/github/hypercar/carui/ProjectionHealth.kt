package io.github.hypercar.carui

/** One recovery budget per lock cycle. Evidence is local to a single output and page. */
internal class LockedFrameCheck {
    private var cycle = -1L
    private var source: Any? = null
    private var lastFrame = 0L
    private var lastDraw = 0L
    private var nextSample = 0L
    private var consecutive = 0
    private var lastBlackAt = 0L
    private var confirmed = false
    private var repairs = 0
    private var retryAfter = 0L

    fun resetEvidence() {
        source = null
        consecutive = 0
        confirmed = false
    }

    fun due(now: Long, lockCycle: Long, target: Any, frames: Long, draw: Long): Boolean {
        if (cycle != lockCycle) {
            cycle = lockCycle
            repairs = 0
            retryAfter = 0
            resetEvidence()
        }
        if (target != source || frames < lastFrame || draw < lastDraw) {
            source = target
            consecutive = 0
            confirmed = false
            lastFrame = frames
            lastDraw = draw
            nextSample = now + 400
        }
        // KEY_REPEAT_PREVIOUS_FRAME_AFTER may advance the encoder on a single frozen buffer.
        if (now < nextSample || frames <= lastFrame || draw <= lastDraw) return false
        lastFrame = frames
        lastDraw = draw
        nextSample = now + 500
        return true
    }

    fun observe(now: Long, target: Any, black: Boolean?): Boolean {
        if (target != source) return false
        confirmed = false
        if (black != true) {
            consecutive = 0
            nextSample = now + 5_000
            return false
        }
        // A locked map may only draw every few seconds. due() still requires both
        // a new source draw and a new encoded frame for each independent reading.
        if (now - lastBlackAt !in 0..MAX_SAMPLE_GAP_MS) consecutive = 0
        lastBlackAt = now
        if (++consecutive < 3) return false
        consecutive = 0
        nextSample = now + 2_000
        if (repairs >= 2 || now < retryAfter) return false
        confirmed = true
        return true
    }

    // Only spend the lock-cycle budget after acquiring the page transition mutex.
    fun claim(now: Long, target: Any, current: () -> Boolean): Boolean {
        if (!confirmed || target != source) return false
        confirmed = false
        if (!current()) return false
        repairs++
        retryAfter = now + 8_000
        return true
    }

    companion object {
        private const val MAX_SAMPLE_GAP_MS = 6_000L

        // Only a nearly uniform neutral black qualifies. Keep faint roads and night colors.
        fun blackPixels(pixels: IntArray): Boolean? {
            if (pixels.isEmpty()) return null
            var low = 255
            var high = 0
            for (pixel in pixels) {
                if (pixel ushr 24 != 255) return null
                val r = pixel ushr 16 and 255
                val g = pixel ushr 8 and 255
                val b = pixel and 255
                low = minOf(low, minOf(r, g, b))
                high = maxOf(high, maxOf(r, g, b))
                if (high > 6 || high - low > 1) return false
            }
            return true
        }
    }
}

/** Give normal Activity recreation a chance before trying the same shell display once. */
internal class MissingHomeCheck {
    private var display = -1
    private var owner: Any? = null
    private var missingSince = 0L
    private var attempted = false
    private var retryAfter = 0L
    private var waitUntil = 0L

    fun awaitingWindow(now: Long) = display > 0 && attempted && now < waitUntil

    fun observe(now: Long, id: Int, missing: Boolean, page: Any? = null): Boolean {
        if (!missing || id <= 0) {
            display = -1
            return false
        }
        if (owner != page) {
            owner = page
            display = -1
            retryAfter = 0L
        }
        if (display != id) {
            display = id
            missingSince = now
            attempted = false
        }
        if (attempted || now - missingSince < 1_000 || now < retryAfter) return false
        attempted = true
        waitUntil = now + 3_000
        retryAfter = now + 10_000
        return true
    }
}
