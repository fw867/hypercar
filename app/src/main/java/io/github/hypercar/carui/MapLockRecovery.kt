package io.github.hypercar.carui

/** Observations use uptime, the same clock as the map surface timestamps. */
internal class MapLockRecovery(initiallyBlocked: Boolean = false) {
    enum class Window { MAP, KEYGUARD, OTHER }
    data class Sample(val at: Long, val window: Window)

    private var blocked = initiallyBlocked
    private var lockedAt: Long? = null
    private var unlockedAt: Long? = null
    private var wasProducingFrames = false
    private var lastOff: Long? = null
    val waitingForPower get() = lastOff != null

    fun invalidateEvidence(sameDisplayAndCycle: Boolean = false) {
        // A fullscreen fallback attaches a new card surface on the same virtual display.
        if (!sameDisplayAndCycle) lastOff = null
        lockedAt = null
        unlockedAt = null
        wasProducingFrames = false
    }

    fun restored() {
        blocked = false
        lastOff = null
        unlockedAt = null
    }

    fun observe(now: Long, locked: Boolean, displayOn: Boolean?, frameAt: Long?, window: Sample?,
                checkFrameStall: Boolean = true): Boolean {
        val recentWindow = window?.takeIf { now - it.at in 0..WINDOW_MAX_AGE_MS }
        if (locked) {
            unlockedAt = null
            val start = lockedAt ?: now.also {
                lockedAt = it
                wasProducingFrames = frameAt != null && now - frameAt in 0 until FRAME_STALL_MS
            }
            val keyguardOnMap = recentWindow?.let { it.at >= start && it.window == Window.KEYGUARD } == true
            // A stationary map may stop submitting buffers. Cover the 5 s interval between
            // window probes, without relaxing keyguard, OFF or power recovery checks.
            val visibleMap = displayOn == true && window?.window == Window.MAP && window.at >= start &&
                now - window.at in 0..6_500L
            val frameStalled = checkFrameStall && !visibleMap && wasProducingFrames && now - start >= FRAME_STALL_MS &&
                (frameAt == null || now - frameAt >= FRAME_STALL_MS)
            // Only a power loss is reversible while locked. A stalled surface during
            // that outage is expected, but a real keyguard must always latch.
            if (keyguardOnMap || (frameStalled && !waitingForPower && displayOn != false)) {
                lastOff = null
                blocked = true
            } else if (displayOn == false && (!blocked || waitingForPower)) {
                lastOff = now
                blocked = true
            }
            if (waitingForPower && displayOn == true &&
                powerRestored(now, frameAt, recentWindow)) return false
        } else {
            lastOff = null
            lockedAt = null
            if (blocked) {
                val start = unlockedAt ?: now.also { unlockedAt = it }
                if (displayOn == true && recentWindow?.let { it.at >= start && it.window == Window.MAP } == true &&
                    frameAt != null && frameAt > start && now - frameAt in 0 until FRAME_STALL_MS) {
                    return false
                }
            }
        }
        return blocked
    }

    fun powerRestored(now: Long, frameAt: Long?, window: Sample?): Boolean {
        val since = maxOf(lastOff ?: return false, lockedAt ?: return false)
        return window?.window == Window.MAP && window.at >= since && now - window.at in 0..WINDOW_MAX_AGE_MS &&
            frameAt != null && frameAt > since && now - frameAt in 0 until FRAME_STALL_MS
    }

    private companion object {
        const val FRAME_STALL_MS = 2_000L
        const val WINDOW_MAX_AGE_MS = 3_000L
    }
}
