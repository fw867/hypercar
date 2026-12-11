package io.github.hypercar.spike

/** Counts frames handed off by the encoder while this source is selected. */
internal class VideoOutputStatistics {
    data class Period(val elapsedNs: Long, val frames: Long, val bytes: Long) {
        val seconds: Double get() = elapsedNs / 1e9
        val fps: Double get() = if (elapsedNs > 0) frames / seconds else 0.0
        val kbps: Double get() = if (elapsedNs > 0) bytes * 8.0 / seconds / 1_000 else 0.0
    }

    var frames = 0L
        private set
    private var bytes = 0L
    private var activeSinceNs: Long? = null
    private var activeDurationNs = 0L
    private var windowStartNs = 0L
    private var windowStartFrames = 0L
    private var windowStartBytes = 0L

    fun start(nowNs: Long, active: Boolean) {
        frames = 0L
        bytes = 0L
        activeSinceNs = null
        activeDurationNs = 0L
        setActive(nowNs, active)
    }

    fun setActive(nowNs: Long, active: Boolean) {
        val since = activeSinceNs
        if (active == (since != null)) return
        if (since != null) activeDurationNs += nowNs - since
        activeSinceNs = nowNs.takeIf { active }
        resetWindow(nowNs)
    }

    // An exact submission from the active projection can share the activation microsecond.
    fun acceptsPresentation(presentationTimeUs: Long, matchingProjectionSubmission: Boolean = false): Boolean =
        activeSinceNs?.let { matchingProjectionSubmission || presentationTimeUs >= (it + 999) / 1_000 } == true

    fun record(nowNs: Long, size: Int): Period? {
        if (activeSinceNs == null) return null
        frames++
        bytes += size
        val elapsed = nowNs - windowStartNs
        if (elapsed < 1_000_000_000L) return null
        val period = Period(elapsed, frames - windowStartFrames, bytes - windowStartBytes)
        resetWindow(nowNs)
        return period
    }

    fun total(nowNs: Long): Period {
        val elapsed = activeSinceNs?.let { nowNs - it } ?: 0L
        return Period(activeDurationNs + elapsed, frames, bytes)
    }

    private fun resetWindow(nowNs: Long) {
        windowStartNs = nowNs
        windowStartFrames = frames
        windowStartBytes = bytes
    }
}
