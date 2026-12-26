package io.github.hypercar.carui

import java.util.concurrent.atomic.AtomicReference

/** One recovery budget per lock cycle. Evidence is local to a single output and page. */
internal class LockedFrameCheck {
    data class Stream<T : Any>(val generation: Long, val rebuilds: Long, val surface: T) {
        fun matches(generation: Long, rebuilds: Long, surface: T?) =
            this.generation == generation && this.rebuilds == rebuilds && this.surface === surface
    }

    private data class Dispatch(val at: Long, val frames: Long)
    private var pending: AtomicReference<Dispatch>? = null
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
    private var verifyAfter = -1L
    val verifying get() = verifyAfter >= 0
    val reconnectHome get() = confirmed && verifying

    fun resetEvidence() {
        source = null
        pending = null
        consecutive = 0
        confirmed = false
        verifyAfter = -1L
    }

    fun due(now: Long, lockCycle: Long, target: Any, frames: Long, draw: Long): Boolean {
        if (cycle != lockCycle) {
            cycle = lockCycle
            repairs = 0
            retryAfter = 0
            resetEvidence()
        }
        if (target != source || frames < lastFrame || draw < lastDraw) {
            resetEvidence()
            source = target
            lastFrame = frames
            lastDraw = draw
            nextSample = now + 400
        }
        if (now < nextSample) return false
        // The next sample is at least 2 s later, beyond the 1.5 s redraw deadline.
        // Only an accepted UI/GL redraw can start verification, never a queued or rejected one.
        pending?.get()?.let {
            verifyAfter = it.at
            lastFrame = maxOf(it.frames, lastFrame)
        }
        pending = null
        // KEY_REPEAT_PREVIOUS_FRAME_AFTER may advance the encoder on a single frozen buffer.
        if (frames <= lastFrame || draw <= lastDraw || draw <= verifyAfter) return false
        lastFrame = frames
        lastDraw = draw
        nextSample = now + 500
        return true
    }

    fun observe(now: Long, target: Any, black: Boolean?): Boolean {
        if (target != source) return false
        confirmed = false
        if (black != true) {
            if (black == false) verifyAfter = -1L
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
        nextSample = now + if (repairs >= 2) 5_000 else 2_000
        if (repairs >= 2 || now < retryAfter) return false
        confirmed = true
        return true
    }

    // Only spend the lock-cycle budget after acquiring the page transition mutex.
    fun claim(now: Long, target: Any, current: () -> Boolean): ((Long, Long) -> Unit)? {
        if (!confirmed || target != source) return null
        confirmed = false
        if (now - lastBlackAt !in 0..1_500L || !current()) return null
        repairs++
        verifyAfter = -1L
        retryAfter = now + 8_000
        // A retired page's callback can only complete its own receipt.
        val receipt = AtomicReference<Dispatch>()
        pending = receipt
        return { at, frames -> receipt.compareAndSet(null, Dispatch(at, frames)) }
    }

    companion object {
        private const val MAX_SAMPLE_GAP_MS = 6_000L

        // Direct home has no virtual display of its own. Only its current map clock may be queried.
        inline fun directReady(clockId: Int?, mapId: Int?, isOn: (Int) -> Boolean): Boolean =
            mapId != null && mapId > 0 && clockId == mapId && isOn(mapId)

        // The fullscreen display can go OFF independently while a repair is waiting for the page lock.
        inline fun displaysReady(homeId: Int, fullscreen: Boolean, mapId: Int?, isOn: (Int) -> Boolean): Boolean =
            homeId > 0 && isOn(homeId) && (!fullscreen || (mapId != null && mapId > 0 && isOn(mapId)))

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
