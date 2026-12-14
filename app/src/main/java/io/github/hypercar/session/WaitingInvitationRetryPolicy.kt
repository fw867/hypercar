package io.github.hypercar.session

import io.github.hypercar.core.LinkState
import io.github.hypercar.iap2.RfcommClose

/** Manual retry may restart a stuck or invite-wait round; ACL flaps only rediscover, never pause. */
internal object WaitingInvitationRetryPolicy {
    fun shouldSoftRestart(
        manual: Boolean,
        awaitingInvitation: Boolean,
        sessionActive: Boolean,
        streaming: Boolean,
        link: LinkState,
    ): Boolean = manual && sessionActive && !streaming && when {
        awaitingInvitation -> true
        link is LinkState.Failed || link is LinkState.Idle -> true
        else -> false
    }

    /** Captured at the tap. Commit under the session-control mutex, before waiting for old jobs. */
    class Request(val attempt: Long, private val captured: RfcommClose?) {
        fun mayCommit(current: Long, awaiting: Boolean, active: Boolean, streaming: Boolean,
                      hasValidInvitation: Boolean, link: LinkState): Boolean {
            if (attempt != current || !shouldSoftRestart(true, awaiting, active, streaming, link)) return false
            if (awaiting && hasValidInvitation) return false
            return true
        }

        fun markLocalStop(): RfcommClose? {
            captured?.noteLocalStop()
            return captured
        }
    }
}
