package io.github.hypercar.carui

/** Observations use uptime, the same clock as the map surface timestamps. */
internal class MapLockRecovery(initiallyBlocked: Boolean = false) {
    enum class Window { MAP, KEYGUARD, OTHER }
    data class Sample(val at: Long, val window: Window)

    private var blocked = initiallyBlocked
    private var lockedAt: Long? = null
    private var unlockedAt: Long? = null
    private var wasProducingFrames = false

    fun invalidateEvidence() {
        lockedAt = null
        unlockedAt = null
        wasProducingFrames = false
    }

    fun restored() {
        blocked = false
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
            val frameStalled = checkFrameStall && wasProducingFrames && now - start >= FRAME_STALL_MS &&
                (frameAt == null || now - frameAt >= FRAME_STALL_MS)
            blocked = blocked || displayOn == false || keyguardOnMap || frameStalled
        } else {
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

    private companion object {
        const val FRAME_STALL_MS = 2_000L
        const val WINDOW_MAX_AGE_MS = 3_000L
    }
}
