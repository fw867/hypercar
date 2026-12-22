package io.github.hypercar.carui

internal class CarUiFrameWatchdog {
    private var lastSource = -1L
    private var sourceBaseline = 0L
    private var writtenBaseline = 0L
    private var lastProgressAt = 0L
    private var probedPage: CarTouchPage.Stamp? = null
    private var probedAt = 0L
    private var hasWritten = false
    private var retryAt = 0L
    private var failedRestarts = 0

    fun observe(now: Long, eligible: Boolean, source: Long, written: Long,
                mapPage: CarTouchPage.Stamp? = null, redraw: () -> Unit = {}): Boolean {
        if (!eligible || lastSource < 0 || source < lastSource || written < writtenBaseline) {
            lastSource = if (eligible) source else -1
            sourceBaseline = source
            writtenBaseline = written
            hasWritten = false
            probedPage = null
            lastProgressAt = now
            return false
        }
        if (source > sourceBaseline && written > writtenBaseline && !hasWritten) {
            hasWritten = true
            lastProgressAt = now
        }
        if (source > lastSource || (probedPage != null && probedPage != mapPage)) {
            lastSource = source
            lastProgressAt = now
            probedPage = null
        }
        // A codec can ignore the repeat-frame hint. Probe with the current map texture
        // before treating idle navigation as a dead source.
        if (mapPage != null && hasWritten && now - lastProgressAt >= STALL_MS - PROBE_WAIT_MS) {
            if (probedPage != mapPage) {
                probedPage = mapPage
                probedAt = now
                redraw()
            }
            if (now - probedAt < PROBE_WAIT_MS) return false
        }
        return hasWritten && now >= retryAt && now - lastProgressAt >= STALL_MS
    }

    fun powerChanged(now: Long) {
        lastProgressAt = now
        probedPage = null
    }

    fun restarted(now: Long) {
        restartFinished(now, rebuilt = true)
    }

    fun restartFinished(now: Long, rebuilt: Boolean) {
        lastSource = -1L
        retryAt = now + COOLDOWN_MS
        failedRestarts = if (rebuilt) 0 else failedRestarts + 1
    }

    fun shouldRetry(now: Long): Boolean =
        failedRestarts in 1 until MAX_RESTARTS && now >= retryAt

    private companion object {
        const val STALL_MS = 8_000L
        const val PROBE_WAIT_MS = 3_000L
        const val COOLDOWN_MS = 30_000L
        const val MAX_RESTARTS = 3
    }
}

/** Cold start has no progress baseline. Count only continuous, online silence on one output. */
internal class FirstVideoFrameWatchdog {
    enum class Action { WAIT, REDRAW, REBUILD }
    private var owner: Any? = null
    private var since = 0L
    private var probedAt: Long? = null
    private var queued: Any? = null
    private var rebuilt = false

    @Synchronized fun observe(now: Long, current: Any?, source: Long, written: Long): Action {
        val eligible = current.takeIf { !rebuilt && source == 0L && written == 0L }
        if (owner != eligible || eligible == null) {
            owner = eligible
            since = now
            queued = null
            probedAt = null
            return Action.WAIT
        }
        val probe = probedAt
        if (probe != null) return if (now - probe >= 3_000) Action.REBUILD else Action.WAIT
        if (queued != null || now - since < 5_000) return Action.WAIT
        queued = current
        return Action.REDRAW
    }

    // The UI thread can be busy mounting the home window. Time the grace interval
    // from dispatch, not from enqueue. Identity excludes retired but equal samples.
    @Synchronized fun pending(sample: Any) = queued === sample

    @Synchronized fun dispatched(now: Long, sample: Any, valid: Boolean) {
        if (queued !== sample) return
        queued = null
        if (valid) probedAt = now else owner = null
    }

    // Called only after the lifecycle lock and a final live-frame check. A replacement
    // source which still draws nothing must not cause a restart loop in the same engine.
    @Synchronized fun claim(now: Long, current: Any): Boolean {
        val probe = probedAt ?: return false
        if (rebuilt || owner != current || now - probe < 3_000) return false
        rebuilt = true
        return true
    }
}
