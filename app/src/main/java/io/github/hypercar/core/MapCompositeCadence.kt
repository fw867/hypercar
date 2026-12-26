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

// Virtual displays normally use a monotonic clock. Allow predicted presentation timestamps.
private const val MAX_PREDICTION_NS = 50_000_000L
private fun mapFrameTime(timestampNs: Long, arrivedAtNs: Long) = if (timestampNs > 0L &&
    timestampNs >= arrivedAtNs - 1_000_000_000L && timestampNs <= arrivedAtNs + MAX_PREDICTION_NS
) timestampNs else arrivedAtNs

/** A reused texture may still contain the previous display, even after a late redraw. */
internal class ClusterSourceFrame {
    @Volatile private var retiredAt = Long.MIN_VALUE
    private var attachedAt: Long? = null
    private var lastTimestamp = 0L
    val ready get() = retiredAt == Long.MIN_VALUE

    fun readySince(floorNs: Long) = ready &&
        (floorNs == Long.MIN_VALUE || lastTimestamp > floorNs + MAX_PREDICTION_NS)

    fun retire(nowNs: Long, requireTimestamp: Boolean = false) {
        retiredAt = nowNs
        attachedAt = nowNs.takeIf { requireTimestamp }
    }

    fun latched(timestampNs: Long, arrivedAtNs: Long) {
        attachedAt?.let { start ->
            // An old callback can arrive late, and its producer can have predicted
            // a future presentation time. Only share pixels demonstrably newer
            // than this attachment. Untimed producers keep UID-filtered capture.
            val fresh = timestampNs > start + MAX_PREDICTION_NS &&
                timestampNs <= arrivedAtNs + MAX_PREDICTION_NS
            retiredAt = if (fresh) Long.MIN_VALUE else start
            lastTimestamp = timestampNs
            return
        }
        // A pending draw from the previous attachment must not consume the timestamp
        // of the first buffer delivered to the new attachment.
        if (arrivedAtNs <= retiredAt) return
        // Unlike touch pacing, a delayed callback cannot date an unseen buffer.
        // Only producers without a timestamp need the callback-time fallback.
        if (!ready && (timestampNs <= 0L || timestampNs > retiredAt && timestampNs != lastTimestamp)) {
            retiredAt = Long.MIN_VALUE
        }
        lastTimestamp = timestampNs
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
        val frameAtNs = mapFrameTime(timestampNs, arrivedAtNs)
        if (frameAtNs >= checkNotNull(requestedAtNs)) clear()
    }

    fun clear() {
        requestedAtNs = null
    }
}
