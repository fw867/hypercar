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
    data class Frame(val bytes: ByteArray, val generation: Long)

    private val intervalNs = 1_000_000_000L / maxFps.coerceIn(1, 30)
    private var nextAllowedNs = Long.MIN_VALUE
    private var pending: ByteArray? = null
    @Volatile private var generation = 0L

    @Synchronized
    fun offer(frame: ByteArray) {
        pending = frame
    }

    @Synchronized
    fun take(): Frame? {
        val now = clock()
        if (now < nextAllowedNs) return null
        val frame = pending ?: return null
        pending = null
        nextAllowedNs = now + intervalNs
        return Frame(frame, generation)
    }

    fun isCurrent(frame: Frame): Boolean = generation == frame.generation

    @Synchronized
    fun clear() {
        generation++
        pending = null
    }
}
