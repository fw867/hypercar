package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class CtrlNetworkProofTest {
    @Test fun verifiedCtrlClientBlocksOfflineProbeWhileReadingOnlyOnItsOwnNetwork() {
        val proof = CtrlNetworkProof<String>()
        proof.select("wifi")
        assertTrue(proof.confirm("wifi", proof.revision(), "old"))
        val first = CtrlNetworkProof.Connection {}
        assertTrue(proof.attach(proof.ticket("wifi"), first))
        assertTrue(proof.hasClient("wifi"))
        assertFalse(proof.hasClient("other"))
        assertTrue(proof.confirm("wifi", proof.revision(), "new"))
        assertFalse(proof.hasClient("wifi"))
        val second = CtrlNetworkProof.Connection {}
        assertTrue(proof.attach(proof.ticket("wifi"), second))
        proof.detach(first)
        assertTrue(proof.hasClient("wifi"))
        proof.detach(second)
        assertFalse(proof.hasClient("wifi"))
    }

    @Test fun newCredentialsInvalidateRegistrationAndAckOnSameNetwork() {
        val proof = CtrlNetworkProof<String>()
        proof.select("bmw")
        val revision = proof.revision()
        assertTrue(proof.confirm("bmw", revision))
        val old = checkNotNull(proof.ticket("bmw"))
        proof.revoke()
        assertFalse(proof.isCurrent(old))
        assertFalse(proof.confirm("bmw", revision))
        assertNull(proof.revisionForBoundCredentials("bmw", revision))
        assertTrue(proof.confirm("bmw", proof.revision()))
        assertFalse(proof.isCurrent(old))
    }

    @Test fun lateLossCannotRevokeTheReplacementNetwork() {
        val proof = CtrlNetworkProof<String>()
        proof.select("old")
        assertTrue(proof.confirm("old", proof.revision()))
        val old = proof.ticket("old")
        proof.select("new")
        val revision = proof.revision()
        assertTrue(proof.confirm("new", revision))
        val replacement = proof.ticket("new")
        proof.revoke("old")
        assertEquals(revision, proof.revision())
        assertTrue(proof.isCurrent(replacement))
        assertFalse(proof.isCurrent(old))
        proof.revoke("new")
        assertFalse(proof.isCurrent(replacement))
    }

    @Test fun aReturnToTheSameHandleNeedsNewEvidence() {
        val proof = CtrlNetworkProof<String>()
        val initial = proof.revision()
        proof.select("old")
        assertTrue(proof.confirm("old", initial))
        val replacementVerification = proof.revision()
        proof.select(null)
        proof.select("new")
        assertTrue(proof.confirm("new", replacementVerification))
        proof.select("old")
        assertFalse(proof.confirm("old", replacementVerification))
        assertNull(proof.revisionForBoundCredentials("old", replacementVerification))
        assertTrue(proof.confirm("old", proof.revision()))
    }

    @Test fun revokedConnectionCannotUseReplacementProofAndPendingWritesAreCancelled() {
        val cancellations = mutableListOf<() -> Unit>()
        val proof = CtrlNetworkProof<String> { cancellations.add(it) }
        proof.select("wifi")
        assertTrue(proof.confirm("wifi", proof.revision(), "car-a"))
        val old = checkNotNull(proof.ticket("wifi"))
        var oldClosed = false
        val oldConnection = CtrlNetworkProof.Connection { oldClosed = true }
        assertTrue(proof.attach(old, oldConnection))
        assertTrue(proof.commit(old, oldConnection))

        proof.revoke("wifi")
        assertFalse(proof.commit(old))
        assertFalse(proof.commit(old, oldConnection))
        assertTrue(proof.confirm("wifi", proof.revision(), "car-b"))
        val replacement = checkNotNull(proof.ticket("wifi"))
        var replacementClosed = false
        val replacementConnection = CtrlNetworkProof.Connection { replacementClosed = true }
        assertTrue(proof.attach(replacement, replacementConnection))
        assertFalse(proof.attach(old, CtrlNetworkProof.Connection { fail("late old accept") }))
        assertFalse(proof.commit(replacement, oldConnection))
        cancellations.single().invoke()
        assertTrue(oldClosed)
        assertFalse(replacementClosed)
        assertTrue(proof.commit(replacement, replacementConnection))
    }

    @Test fun switchingReceiverOnTheSameNetworkWithdrawsOldCommitRights() {
        val proof = CtrlNetworkProof<String>()
        proof.select("wifi")
        val revision = proof.revision()
        assertTrue(proof.confirm("wifi", revision, "car-a"))
        val old = proof.ticket("wifi")
        assertTrue(proof.confirm("wifi", revision, "car-b"))
        assertFalse(proof.commit(old))
        assertFalse(proof.confirm("wifi", revision, "car-a"))
        assertNull(proof.revisionForBoundCredentials("wifi", revision))
        assertEquals("car-b", proof.ticket("wifi")?.receiver)
    }

    @Test fun targetPublicationBlocksOldCommitsAndEvidenceCapturedDuringTheChange() {
        val proof = CtrlNetworkProof<String>()
        proof.select("wifi")
        val oldRevision = proof.revision()
        assertTrue(proof.confirm("wifi", oldRevision, "car-a"))
        val oldTicket = proof.ticket("wifi")
        var publishingRevision = 0L
        proof.changeReceiver {
            publishingRevision = proof.revision()
            assertFalse(proof.commit(oldTicket))
            assertFalse(proof.confirm("wifi", publishingRevision, "car-a"))
            assertFalse(proof.confirm("wifi", publishingRevision, "car-b"))
            assertNull(proof.revisionForBoundCredentials("wifi", publishingRevision))
        }
        assertFalse(proof.confirm("wifi", oldRevision, "car-a"))
        assertFalse(proof.confirm("wifi", publishingRevision, "car-a"))
        assertNull(proof.revisionForBoundCredentials("wifi", oldRevision))
        assertNull(proof.revisionForBoundCredentials("wifi", publishingRevision))
        assertTrue(proof.confirm("wifi", proof.revision(), "car-b"))
    }

    @Test fun aNewRadioObservationInvalidatesAnInFlightRefresh() {
        val proof = CtrlNetworkProof<String>()
        proof.select("wifi")
        val credentialRevision = proof.revision()
        proof.revokeObservation("wifi")
        val firstRefresh = checkNotNull(proof.revisionForBoundCredentials("wifi", credentialRevision))
        proof.revokeObservation("wifi")
        assertFalse(proof.confirm("wifi", firstRefresh, "car"))
        val latestRefresh = checkNotNull(proof.revisionForBoundCredentials("wifi", credentialRevision))
        assertTrue(proof.confirm("wifi", latestRefresh, "car"))

        proof.revoke("wifi")
        assertNull(proof.revisionForBoundCredentials("wifi", credentialRevision))
    }
}
