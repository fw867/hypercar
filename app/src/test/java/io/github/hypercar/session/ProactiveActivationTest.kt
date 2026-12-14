package io.github.hypercar.session

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProactiveActivationTest {
    @Test fun pinCommitBeforeVideoStillRequiresVideo() = runBlocking {
        val activation = ProactiveActivation()
        assertTrue(activation.awaitPairingCommit())
        assertFalse(activation.awaitPairingCommit())
        activation.connected()
        assertFalse(activation.result.isCompleted)
        activation.videoReady()
        assertNull(activation.result.await())
        assertFalse(activation.awaitPairingCommit())
    }

    @Test fun failureBetweenVideoAndPinCommitRejectsLateSuccess() = runBlocking {
        val activation = ProactiveActivation()
        assertTrue(activation.awaitPairingCommit())
        activation.videoReady()
        assertTrue(activation.interceptTerminal("invalid receiver identity proof"))
        activation.connected()
        activation.videoReady()
        assertTrue(activation.rejected)
        assertEquals("invalid receiver identity proof", activation.result.await())
    }

    @Test fun failureRequiresAnInvitationAndRepeatedClosureCannotUndoIt() = runBlocking {
        val activation = ProactiveActivation()
        activation.interceptTerminal("control EOF")
        activation.interceptTerminal("event closed")
        assertTrue(activation.requiresFreshInvitation)
        assertFalse(activation.pairingInterrupted)
        assertEquals("control EOF", activation.result.await())
    }

    @Test fun rejectedReplacementKeepsPairingHelpUntilTheNextActivation() {
        val failed = ProactiveActivation()
        assertTrue(failed.awaitPairingCommit())
        assertTrue(failed.interceptTerminal("pair-setup failed"))
        failed.connected()
        assertTrue(failed.pairingInterrupted)
        val lost = ProactiveActivation()
        assertTrue(lost.awaitPairingCommit())
        lost.interceptWifiLoss(null, 1)
        assertFalse(lost.pairingInterrupted)
    }

    @Test fun transportFailureBeforeRecordAndMediaFailureAfterResourcesRequireNewInvitation() {
        val before = ProactiveActivation()
        before.interceptTerminal("connect failed")
        assertTrue(before.requiresFreshInvitation)
        val after = ProactiveActivation()
        after.interceptTerminal("screen SETUP failed")
        assertTrue(after.requiresFreshInvitation)
    }

    @Test fun repeatedClosureCannotEscapeDuringCleanupOrEraseFirstReason() = runBlocking {
        val activation = ProactiveActivation()
        assertTrue(activation.interceptTerminal("control EOF"))
        assertTrue(activation.interceptTerminal("event closed"))
        activation.videoReady() // Late callback from the rejected engine.
        assertTrue(activation.rejected)
        assertEquals("control EOF", activation.result.await())
    }

    @Test fun establishedVideoUsesNormalDisconnectionHandling() = runBlocking {
        val activation = ProactiveActivation()
        activation.videoReady()
        assertNull(activation.result.await())
        assertFalse(activation.interceptTerminal("later EOF"))
        assertFalse(activation.rejected)
    }
}
