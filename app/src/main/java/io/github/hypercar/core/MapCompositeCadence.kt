package io.github.hypercar.core

/** Monotonic pacing for the fullscreen map's regular GPU submissions. */
internal class MapCompositeCadence(fps: Int) {
    private val intervalNs = (1_000_000_000L + fps - 1) / fps
    private var nextFrameNs: Long? = null

    fun waitNs(nowNs: Long): Long = nextFrameNs?.let { (it - nowNs).coerceAtLeast(0) } ?: 0L

    fun presented(nowNs: Long, immediate: Boolean = false) {
        val scheduled = nextFrameNs
        nextFrameNs = if (scheduled == null || immediate || nowNs < scheduled || nowNs - scheduled > intervalNs / 4) {
            nowNs + intervalNs
        } else {
            // Keep the fractional-millisecond cadence when a handler wakes slightly late.
            scheduled + intervalNs
        }
    }
}

internal class MapTouchFramePriority {
    private var requestedAtNs: Long? = null

    fun request(issuedAtNs: Long) {
        if (issuedAtNs >= (requestedAtNs ?: Long.MIN_VALUE)) requestedAtNs = issuedAtNs
    }

    fun isPending(arrivedAtNs: Long, nowNs: Long): Boolean {
        val requested = requestedAtNs ?: return false
        if (nowNs - requested > 200_000_000L) {
            clear()
            return false
        }
        return arrivedAtNs >= requested
    }

    fun onPresented(timestampNs: Long, arrivedAtNs: Long, nowNs: Long) {
        if (!isPending(arrivedAtNs, nowNs)) return
        // Virtual-display buffers normally carry a monotonic timestamp. Accept small
        // differences from callback delivery time, including predicted presentation.
        val frameAtNs = if (timestampNs > 0L &&
            timestampNs >= arrivedAtNs - 1_000_000_000L && timestampNs <= arrivedAtNs + 50_000_000L
        ) timestampNs else arrivedAtNs
        if (frameAtNs >= checkNotNull(requestedAtNs)) clear()
    }

    fun clear() {
        requestedAtNs = null
    }
}
