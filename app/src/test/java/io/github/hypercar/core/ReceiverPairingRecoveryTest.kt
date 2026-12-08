package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class ReceiverPairingRecoveryTest {
    private val receiver = "00:11:22:33:44:55"
    private val recovery = ReceiverPairingRecovery(7, receiver, "BMW")

    @Test fun onlyIdentityProofFailuresOfferPairingRecovery() {
        assertTrue(ReceiverPairingRecovery.isIdentityFailure("invalid receiver identity proof"))
        assertTrue(ReceiverPairingRecovery.isIdentityFailure("pair-setup: saved receiver public key mismatch"))
        assertFalse(ReceiverPairingRecovery.isIdentityFailure("pair-verify timeout"))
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
