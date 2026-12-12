package io.github.hypercar.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** The instrument sampler submits one draw at a time. A callback can precede eglSwapBuffers returning. */
internal class ClusterMapSamples {
    private val ready = ArrayBlockingQueue<ByteArray>(1)
    private var pending: Long? = null
    private var clockOffset: Long? = null
    private var lastAcceptedPts = Long.MIN_VALUE
    @Volatile var discarded = 0L
        private set

    @Synchronized fun begin(pts: Long) {
        ready.clear()
        pending = pts
    }

    @Synchronized fun offer(bytes: ByteArray, pts: Long) {
        val expected = pending
        val offset = clockOffset
        // A clear and the following IDR can fall inside the same rounding tolerance.
        // This encoder submits in order without B-frames, so never reuse an output PTS.
        if (expected == null || pts <= lastAcceptedPts ||
            (offset != null && kotlin.math.abs(pts - offset - expected) > 1000L)) {
            discarded++
            return
        }
        if (offset == null) clockOffset = pts - expected
        lastAcceptedPts = pts
        pending = null
        ready.offer(bytes)
    }

    fun await(timeoutMs: Long): ByteArray? = try {
        ready.poll(timeoutMs, TimeUnit.MILLISECONDS)
    } finally {
        clear()
    }

    @Synchronized fun clear() {
        // A timed-out or canceled first draw must not calibrate the next draw's clock.
        if (pending != null && clockOffset == null) clockOffset = 0L
        pending = null
        ready.clear()
    }
}
