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
    private var epoch = 0L
    private var listenerFence = false
    private var previousBuffer = 0L
    private var pendingConfirmation = 0L
    val ready get() = retiredAt == Long.MIN_VALUE

    fun readySince(floorNs: Long) = ready &&
        (floorNs == Long.MIN_VALUE || lastTimestamp > floorNs + MAX_PREDICTION_NS)

    fun retire(nowNs: Long, requireTimestamp: Boolean = false) {
        retiredAt = nowNs
        attachedAt = nowNs.takeIf { requireTimestamp }
        listenerFence = false
        pendingConfirmation = 0L
    }

    // Called BEFORE the display/layout RPC. Its only frame may arrive before
    // the RPC returns. The new listener identifies callbacks queued for this
    // attachment, independently of a producer's predicted presentation time.
    fun beginAttachment(nowNs: Long, queuedTimestamp: Long = lastTimestamp): Long {
        retire(nowNs, requireTimestamp = true)
        previousBuffer = queuedTimestamp
        listenerFence = true
        return ++epoch
    }

    // Leave a prior listener's main draw intact until the new listener reports.
    // After that, even a frame still waiting on cadence owns its callback time.
    fun acceptsCallback(callback: Long, latest: Long) = callback >= latest && callback <= epoch

    fun confirmPending(timestampNs: Long, arrivedAtNs: Long, callback: Long) {
        // updateTexImage may already have consumed the new buffer on behalf
        // of an old pending draw. Only its own callback can confirm that latch.
        if (!ready && timestampNs > 0L && pendingConfirmation == timestampNs) {
            latched(timestampNs, arrivedAtNs, callback)
        }
    }

    fun latched(timestampNs: Long, arrivedAtNs: Long, callback: Long = epoch) {
        pendingConfirmation = 0L
        if ((listenerFence && callback != epoch) || arrivedAtNs <= retiredAt) {
            pendingConfirmation = timestampNs
            attachedAt?.let { retiredAt = it }
            return
        }
        attachedAt?.let { start ->
            // A grant/window change without a listener handoff (Baidu) still
            // needs the full prediction margin. Untimed buffers use UID capture.
            val fresh = timestampNs <= arrivedAtNs + MAX_PREDICTION_NS &&
                if (listenerFence) timestampNs > start && timestampNs != previousBuffer
                else timestampNs > start + MAX_PREDICTION_NS
            retiredAt = if (fresh) Long.MIN_VALUE else start
            lastTimestamp = timestampNs
            return
        }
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
