package io.github.hypercar.yadea

/**
 * Keeps only the newest JPEG and admits at most [maxFps] frame starts per second.
 * A slow send never creates a later burst because the next slot is measured from
 * the admitted frame's monotonic timestamp.
 */
internal class MaxFpsFrameSink(
    maxFps: Int,
    private val clock: () -> Long = System::nanoTime,
) {
    private val intervalNs = 1_000_000_000L / maxFps.coerceIn(1, 30)
    private var nextAllowedNs = Long.MIN_VALUE
    private var pending: ByteArray? = null

    @Synchronized
    fun offer(frame: ByteArray) {
        pending = frame
    }

    @Synchronized
    fun take(): ByteArray? {
        val now = clock()
        if (now < nextAllowedNs) return null
        val frame = pending ?: return null
        pending = null
        nextAllowedNs = now + intervalNs
        return frame
    }

    @Synchronized
    fun clear() {
        pending = null
    }
}
