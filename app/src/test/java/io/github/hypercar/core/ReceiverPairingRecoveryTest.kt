package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class ReceiverPairingRecoveryTest {
    private val receiver = "00:11:22:33:44:55"
    private val recovery = ReceiverPairingRecovery(7, receiver, "BMW")

    @Test fun onlyIdentityProofFailuresOfferPairingRecovery() {
        assertTrue(ReceiverPairingRecovery.isIdentityFailure("pair-verify M2 receiver signature mismatch"))
        assertFalse(ReceiverPairingRecovery.isIdentityFailure("pair-verify M2 timeout"))
        assertTrue(ReceiverPairingRecovery.isIdentityFailure("invalid receiver identity proof"))
        assertTrue(ReceiverPairingRecovery.isIdentityFailure("pair-setup: saved receiver public key mismatch"))
        assertFalse(ReceiverPairingRecovery.isIdentityFailure("pair-verify timeout"))
    }

    @Test fun currentIdentityFailureReplacesOnlyTheGenericWaitHint() {
        val waiting = SessionSnapshot(connectionAttemptId = 7, link = LinkState.Negotiating("等待车机开启 CarPlay"),
            receiverPairingRecovery = recovery)
        assertEquals(LinkState.Negotiating("车机身份校验失败"), waiting.homeLink)
        assertEquals(waiting.link, waiting.copy(connectionAttemptId = 8).homeLink)
        val next = LinkState.Negotiating("Rust 核心层协商 AirPlay 会话")
        assertEquals(next, waiting.copy(link = next).homeLink)
    }

    @Test fun resetRequiresTheSameAttemptAndAStoppedSession() {
        val waiting = SessionSnapshot(connectionAttemptId = 7, link = LinkState.Negotiating("waiting"),
            receiverPairingRecovery = recovery)
        assertFalse(waiting.canResetPairing(recovery))
        val stopped = waiting.copy(link = LinkState.Idle)
        assertTrue(stopped.canResetPairing(recovery))
        assertFalse(stopped.copy(connectionAttemptId = 8).canResetPairing(recovery))
        assertFalse(stopped.copy(receiverPairingRecovery = null).canResetPairing(recovery))
        assertFalse(stopped.canResetPairing(recovery.copy(receiver = "00:11:22:33:44:66")))
        val unknown = recovery.copy(receiver = null)
        assertFalse(stopped.copy(receiverPairingRecovery = unknown).canResetPairing(unknown))
    }
}
