package io.github.hypercar.carui

/** Observations use uptime, the same clock as the map surface timestamps. */
internal class MapLockRecovery(initiallyBlocked: Boolean = false) {
    enum class Window { MAP, KEYGUARD, OTHER }
    // Keep the request time to reject pre-handoff queries. The reply time, rather
    // than the next watchdog tick, decides whether a static frame was still fresh.
    data class Sample(val at: Long, val window: Window, val confirmedAt: Long = at,
                      private val previousMap: Sample? = null) {
        fun following(previous: Sample?): Sample =
            if (window == Window.MAP && previous?.window == Window.MAP &&
                confirmedAt - previous.confirmedAt in 0..POLL_ALLOWANCE_MS)
                copy(previousMap = previous.copy(previousMap = null))
            else this

        fun confirmedFrame(start: Long, frame: Long, now: Long): Boolean {
            fun timely(sample: Sample) = sample.at >= start && now - sample.at in 0..WINDOW_MAX_AGE_MS &&
                sample.confirmedAt >= sample.at && sample.confirmedAt - frame in 0..FRAME_STALL_MS &&
                now - sample.confirmedAt in 0..POLL_ALLOWANCE_MS
            return timely(this) || (previousMap != null && timely(previousMap))
        }
    }

    private var blocked = initiallyBlocked
    private var lockedAt: Long? = null
    private var unlockedAt: Long? = null
    private var rebuiltBaiduCard = false
    private var wasProducingFrames = false
    private var lastOff: Long? = null
    val waitingForPower get() = lastOff != null

    fun invalidateEvidence(sameDisplayAndCycle: Boolean = false, cardAttachedAt: Long? = null,
                           waitingForCardSince: Long? = null, baiduCard: Boolean = false) {
        // A fullscreen fallback attaches a new card surface on the same virtual display.
        if (!sameDisplayAndCycle) lastOff = null
        lockedAt = null
        // A static card can publish its only frame after the handoff but before our
        // next poll. Preserve the observed unlock, never its old frames or window.
        val knownUnlock = unlockedAt.takeIf { sameDisplayAndCycle }
        // A deferred card can already be attached at unlock. Its first eligible
        // frame and query must then both belong to the newly observed unlock.
        rebuiltBaiduCard = baiduCard && blocked && cardAttachedAt != null
        unlockedAt = when {
            !blocked -> null
            waitingForCardSince != null -> knownUnlock ?: waitingForCardSince
            cardAttachedAt != null && knownUnlock != null -> maxOf(knownUnlock, cardAttachedAt)
            else -> null
        }
        wasProducingFrames = false
    }

    fun restored() {
        blocked = false
        rebuiltBaiduCard = false
        lastOff = null
        unlockedAt = null
    }

    fun observe(now: Long, locked: Boolean, displayOn: Boolean?, frameAt: Long?, window: Sample?,
                checkFrameStall: Boolean = true): Boolean {
        val recentWindow = window?.takeIf { now - it.at in 0..WINDOW_MAX_AGE_MS }
        if (locked) {
            unlockedAt = null
            rebuiltBaiduCard = false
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
                if (unlockedAt == null) unlockedAt = now
                if (unlockedReady(now, displayOn, frameAt, window)) return false
            }
        }
        return blocked
    }

    /** Safe to recheck after waiting for a transition lock, without advancing the watchdog. */
    fun unlockedReady(now: Long, displayOn: Boolean?, frameAt: Long?, window: Sample?): Boolean {
        val start = unlockedAt ?: return false
        if (displayOn != true || window?.window != Window.MAP || window.at < start ||
            now - window.at !in 0..WINDOW_MAX_AGE_MS || window.confirmedAt !in window.at..now ||
            frameAt == null || frameAt <= start) return false
        return now - frameAt in 0 until FRAME_STALL_MS ||
            (rebuiltBaiduCard && window.confirmedFrame(start, frameAt, now))
    }

    fun powerRestored(now: Long, frameAt: Long?, window: Sample?): Boolean {
        val since = maxOf(lastOff ?: return false, lockedAt ?: return false)
        return window?.window == Window.MAP && window.at >= since && now - window.at in 0..WINDOW_MAX_AGE_MS &&
            frameAt != null && frameAt > since && now - frameAt in 0 until FRAME_STALL_MS
    }

    private companion object {
        const val FRAME_STALL_MS = 2_000L
        const val POLL_ALLOWANCE_MS = 1_000L
        const val WINDOW_MAX_AGE_MS = 3_000L
    }
}
