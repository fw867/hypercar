package io.github.hypercar.session

import io.github.hypercar.core.LinkState
import io.github.hypercar.iap2.RfcommClose
import org.junit.Assert.*
import org.junit.Test

class WaitingInvitationRetryPolicyTest {
    @Test fun retryMarksTheCapturedSocketOnlyWhenItCommitsToTeardown() {
        val events = mutableListOf<String>()
        val request = WaitingInvitationRetryPolicy.Request(9, RfcommClose({ events += "mark" }) { events += "close" })
        assertFalse(request.mayCommit(10, true, true, false, false, LinkState.Negotiating("wait")))
        assertTrue(request.mayCommit(9, false, true, false, false, LinkState.Failed("x")))
        assertFalse(request.mayCommit(9, true, true, true, false, LinkState.Negotiating("wait")))
        // CTRL already published the invitation, but the endpoint polling loop still says waiting.
        assertFalse(request.mayCommit(9, true, true, false, true, LinkState.Negotiating("wait")))
        assertTrue(events.isEmpty())
        if (request.mayCommit(9, true, true, false, false, LinkState.Negotiating("wait"))) {
            val close = request.markLocalStop()
            events += "restart"
            close!!.close()
        }
        assertEquals(listOf("mark", "restart", "close"), events)
    }

    @Test fun manualInviteWaitRestarts() {
        val wait = LinkState.Negotiating("wait")
        assertTrue(WaitingInvitationRetryPolicy.shouldSoftRestart(true, true, true, false, wait))
        assertFalse(WaitingInvitationRetryPolicy.shouldSoftRestart(false, true, true, false, wait))
        assertFalse(WaitingInvitationRetryPolicy.shouldSoftRestart(true, false, true, false, wait))
        assertFalse(WaitingInvitationRetryPolicy.shouldSoftRestart(true, true, false, false, wait))
        assertFalse(WaitingInvitationRetryPolicy.shouldSoftRestart(true, true, true, true, wait))
    }

    @Test fun manualFailedOrIdleSessionRestarts() {
        assertTrue(WaitingInvitationRetryPolicy.shouldSoftRestart(true, false, true, false, LinkState.Failed("x")))
        assertTrue(WaitingInvitationRetryPolicy.shouldSoftRestart(true, false, true, false, LinkState.Idle))
        assertFalse(WaitingInvitationRetryPolicy.shouldSoftRestart(true, false, true, false, LinkState.Negotiating("wait")))
    }
}