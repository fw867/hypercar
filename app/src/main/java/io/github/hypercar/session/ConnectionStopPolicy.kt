package io.github.hypercar.session

import io.github.hypercar.core.LinkState

/** Evaluate after acquiring the session-control mutex, before changing persisted cooldown. */
internal object ConnectionStopPolicy {
    enum class Decision { IGNORE_STALE, IGNORE_INACTIVE, STOP, STOP_AND_PAUSE }

    // Only created for a tap accepted while the connection was live. Transport
    // cleanup may finish before the queued stop gets the connection mutex.
    class AcceptedPause(val attempt: Long, val ticket: ProjectionTargetEpoch.ServiceStart) {
        fun mayFinishAfterLoss(current: Long, active: Boolean, automatic: Boolean, paused: Boolean) =
            current == attempt && !active && automatic && !paused
    }

    fun decide(
        userInitiated: Boolean,
        expectedAttempt: Long,
        currentAttempt: Long,
        sessionActive: Boolean,
        link: LinkState,
        autoConnect: Boolean,
    ): Decision = when {
        expectedAttempt != currentAttempt -> Decision.IGNORE_STALE
        userInitiated && (expectedAttempt <= 0 || !sessionActive ||
            (link !is LinkState.Negotiating && link !is LinkState.Connected)) -> Decision.IGNORE_INACTIVE
        userInitiated && autoConnect -> Decision.STOP_AND_PAUSE
        else -> Decision.STOP
    }
}
