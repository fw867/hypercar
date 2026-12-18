package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import org.junit.Assert.*
import org.junit.Test

class CarHotspotPhasePolicyTest {
    private val t113 = HeadUnitProfiles.LANTONDA_T113_ID
    private val peer = "AA:BB:CC:DD:EE:FF"

    @Test fun onlyManualRestartOfSameBondedT113GetsShortWait() {
        val gate = T113Reconnect()
        gate.begin(t113, true, 1, 10)
        assertNull(gate.outbound(peer))
        for (id in HeadUnitProfiles.builtin.map { it.id }) {
            for (origin in listOf("app_stop", "app_retry", "failure", "target_change")) {
                gate.stopped(id, origin, peer)
                gate.begin(id, true, 2, 20)
                assertEquals("$id $origin", id == t113 && origin in setOf("app_stop", "app_retry"),
                    gate.outbound(peer.lowercase()) != null)
                assertNull(gate.outbound("01:02:03:04:05:06"))
            }
        }
        gate.stopped(t113, "app_stop", null)
        gate.begin(t113, true, 3, 30)
        assertNull(gate.outbound(peer))
        gate.stopped(t113, "app_stop", peer)
        gate.begin(t113, false, 4, 40)
        assertNull(gate.outbound(peer))
        gate.begin(t113, true, 5, 50)
        assertNull(gate.outbound(peer))
    }

    @Test fun t113SlowFirstPacketFromIssue373StillNegotiates() {
        val guard = T113Reconnect.FirstByte(T113Reconnect.Round(1, peer, 0))
        assertFalse(guard.expire(4000, 0))
        assertFalse(guard.expire(4945, 0))
        guard.received()
        assertFalse(guard.expire(8020, 0))
        assertFalse(guard.expire(90000, 0))
    }

    private fun timedOut(): T113Reconnect.Round {
        val round = T113Reconnect.Round(1, peer, 0)
        assertTrue(round.beginDial(1, 0))
        assertTrue(round.claimOutbound(1))
        assertTrue(round.silent(1, timeoutAt = 8020))
        return round
    }

    @Test fun onlyOneDelayedDialEvenWithEarlyWakeAndDuplicateTimeout() {
        val round = timedOut()
        assertFalse(round.silent(1, 8030))
        assertFalse(round.beginDial(2, 11019))
        assertFalse(round.claimOutbound(2))
        assertTrue(round.beginDial(3, 11020))
        assertTrue(round.isRetry(3))
        assertFalse(round.beginDial(4, 11021))
        assertTrue(round.claimOutbound(3))
        assertTrue(round.silent(3, 19040))
        assertFalse(round.canDial(30000))
        assertFalse(round.claimOutbound(5))
        assertTrue(round.reserveInbound(6, null))
        assertTrue(round.complete(6))
    }

    @Test fun failedRetryOrRejectedSocketCreationNeverGetsAnotherDial() {
        for (created in listOf(false, true)) {
            val round = timedOut()
            if (created) assertTrue(round.beginDial(2, 11020))
            round.connectFailed()
            assertFalse(round.canDial(30000))
            assertFalse(round.claimOutbound(3))
            assertTrue(round.reserveInbound(4, null))
        }
    }

    @Test fun inboundHasPriorityBeforeAndDuringRetry() {
        val round = timedOut()
        assertTrue(round.reserveInbound(2, null))
        assertFalse(round.beginDial(3, 11020))
        assertTrue(round.inboundEnded(2))
        assertTrue(round.beginDial(4, 11021))
        assertTrue(round.reserveInbound(5, null))
        assertFalse(round.claimOutbound(4))
        assertFalse(round.inboundEnded(5))
        assertFalse(round.beginDial(6, 30000))
    }

    @Test fun inboundRevokesRegisteredRetryEvenBeforeItsWorkerStarts() {
        for (incoming in listOf(2L, 4L)) {
            val round = timedOut()
            var cancelled = 0
            assertTrue(round.beginDial(3, 11020) { cancelled++ })
            assertTrue(round.dialCurrent(3))
            assertTrue(round.reserveInbound(incoming, null))
            assertEquals(1, cancelled)
            assertFalse(round.dialCurrent(3))
            assertFalse(round.claimOutbound(3))
            round.connectFailed(3)
            round.releaseDial(3)
            assertTrue(round.owns(incoming))
            assertFalse(round.inboundEnded(incoming))
            assertFalse(round.canDial(30000))
            round.retire()
            assertEquals(1, cancelled)
        }
    }

    @Test fun registeredRetryIsCancelledOnStopOrAclLossAndCannotTouchNextDial() {
        for (stop in listOf(true, false)) {
            val gate = T113Reconnect()
            gate.stopped(t113, "app_stop", peer)
            gate.begin(t113, true, 1, 0)
            val old = gate.outbound(peer)!!
            assertTrue(old.claimOutbound(1))
            assertTrue(old.silent(1, 8020))
            val cancelled = mutableListOf<Long>()
            assertTrue(old.beginDial(2, 11020) { cancelled.add(2L) })
            if (stop) {
                gate.stopped(t113, "app_stop", peer)
                assertNull(gate.outbound(peer))
                gate.begin(t113, true, 2, 11030)
            } else {
                gate.acl(peer, false, 11021) { 2 }
                gate.acl(peer, true, 11030) { 2 }
            }
            val next = gate.outbound(peer)!!
            assertTrue(next.beginDial(3, 11031) { cancelled.add(3L) })
            assertFalse(old.dialCurrent(2))
            assertFalse(old.claimOutbound(2))
            old.connectFailed(2)
            old.releaseDial(2)
            old.retire()
            assertTrue(next.dialCurrent(3))
            assertTrue(next.claimOutbound(3))
            assertFalse(next.dialCurrent(3))
            next.retire()
            assertEquals(listOf(2L), cancelled)
        }
    }

    @Test fun manualStopAndAclLossInvalidatePendingRetry() {
        for (stop in listOf(true, false)) {
            val gate = T113Reconnect()
            gate.stopped(t113, "app_stop", peer)
            gate.begin(t113, true, 1, 0)
            val old = gate.outbound(peer)!!
            assertTrue(old.claimOutbound(1))
            assertTrue(old.silent(1, 8020))
            if (stop) gate.stopped(t113, "app_stop", peer) else gate.acl(peer, false, 8100) { 1 }
            assertFalse(old.beginDial(2, 11020))
            if (stop) assertNull(gate.outbound(peer)) else assertNotSame(old, gate.outbound(peer))
        }
    }

    @Test fun firstReadOrWritePreventsSilentExitEvenAtDeadline() {
        val round = T113Reconnect.Round(1, peer, 0)
        val silent = T113Reconnect.FirstByte(round)
        assertFalse(silent.expire(7999, 0))
        assertFalse(silent.expire(8000, 0))
        assertFalse(silent.expire(8019, 0))
        assertTrue(silent.expire(8020, 0))
        assertFalse(silent.expire(8021, 0))
        val reading = T113Reconnect.FirstByte(round)
        assertFalse(reading.expire(8000, 0))
        reading.received()
        assertFalse(reading.expire(8020, 0))
        assertFalse(reading.expire(90000, 0))
        val writing = T113Reconnect.FirstByte(round)
        assertFalse(writing.expire(8000, 0))
        assertFalse(writing.expire(8020, 1))
    }

    @Test fun silentOrFailedDialsYieldUntilNewAclOrNewAttempt() {
        val gate = T113Reconnect()
        gate.stopped(t113, "app_stop", peer)
        gate.begin(t113, true, 1, 100)
        val old = gate.outbound(peer)!!
        assertTrue(old.claimOutbound(1))
        assertTrue(old.silent(1))
        gate.acl(peer, false, 99) { 1 }
        gate.acl("other", false, 101) { 1 }
        assertTrue(gate.outbound(peer)!!.waitingInbound)
        gate.acl(peer, false, 110) { 1 }
        val next = gate.outbound(peer)!!
        assertFalse(old.silent(1))
        next.connectFailed()
        assertFalse(next.waitingInbound)
        next.connectFailed()
        assertTrue(next.waitingInbound)
        gate.stopped(t113, "app_retry", peer)
        gate.begin(t113, true, 2, 200)
        assertFalse(next.silent(2))
        assertTrue(gate.outbound(peer)!!.claimOutbound(3))
        gate.credentials(1, peer, 3)
        gate.credentials(2, "other", 3)
        assertFalse(gate.outbound(peer)!!.waitingInbound)
        gate.credentials(2, peer, 3)
        assertNull(gate.outbound(peer))
    }

    @Test fun oldAclCannotClaimOrFinishSameManualAttempt() {
        val gate = T113Reconnect()
        gate.stopped(t113, "app_retry", peer)
        gate.begin(t113, true, 5, 100)
        val old = gate.outbound(peer)!!
        assertTrue(old.claimOutbound(10))
        gate.acl(peer, false, 110) { 11 }
        gate.acl(peer, true, 120) { 11 }
        val next = gate.outbound(peer)!!
        assertFalse(old.owns(10))
        assertFalse(old.claimOutbound(12))
        assertFalse(next.reserveInbound(11, 10))
        assertTrue(next.reserveInbound(12, 10))
        gate.acl(peer, false, 115) { fail("late disconnect"); 12 }
        gate.credentials(5, peer, 10)
        assertSame(next, gate.outbound(peer))
        assertTrue(next.owns(12))
        gate.credentials(5, peer, 12)
        assertNull(gate.outbound(peer))
        assertFalse(next.reserveInbound(13, 12))
        assertTrue(next.owns(12))
    }

    @Test fun inboundWinsRegardlessOfTimeoutOrderOrLateOutgoingConnect() {
        for (timeoutFirst in listOf(true, false)) {
            val round = T113Reconnect.Round(1, peer, 0)
            assertTrue(round.claimOutbound(1))
            val guard = T113Reconnect.FirstByte(round)
            assertFalse(guard.expire(8000, 0))
            if (timeoutFirst) assertTrue(round.silent(1))
            assertTrue(round.reserveInbound(2, 1))
            if (!timeoutFirst) assertFalse(round.silent(1))
            assertFalse(round.owns(1))
            assertFalse(round.claimOutbound(3))
            assertTrue(round.owns(2))
        }
    }

    @Test fun failedInboundOnlyReleasesItsOwnReservationAndKeepsEarlierDialFailures() {
        val round = T113Reconnect.Round(1, peer, 0)
        round.connectFailed()
        assertTrue(round.reserveInbound(10, null))
        assertTrue(round.reserveInbound(11, 10))
        assertFalse(round.inboundEnded(10))
        assertTrue(round.waitingInbound)
        assertTrue(round.inboundEnded(11))
        assertFalse(round.owns(11))
        assertFalse(round.reserveInbound(11, null))
        assertTrue(round.claimOutbound(12))
        assertFalse(round.inboundEnded(11))
        round.connectFailed()
        assertTrue(round.waitingInbound)
        assertTrue(round.reserveInbound(13, null))
        assertFalse(round.inboundEnded(13))
        assertFalse(round.claimOutbound(14))
    }

    @Test fun inboundExitCannotUndoSilenceStopOrSuccessfulCredentials() {
        val round = T113Reconnect.Round(1, peer, 0)
        assertTrue(round.claimOutbound(1))
        assertTrue(round.silent(1))
        assertTrue(round.reserveInbound(2, null))
        assertFalse(round.inboundEnded(2))
        assertTrue(round.waitingInbound)
        assertTrue(round.reserveInbound(3, null))
        assertTrue(round.complete(3))
        assertFalse(round.inboundEnded(3))
        assertTrue(round.owns(3))
    }

    @Test fun t113ReacquiresCredentialsAfterManualDisconnectAndRetry() {
        val id = HeadUnitProfiles.LANTONDA_T113_ID
        assertTrue(CarHotspotPhasePolicy.releaseLease(id, "app_stop"))
        assertTrue(CarHotspotPhasePolicy.releaseLease(id, "app_retry"))
        assertFalse(CarHotspotPhasePolicy.releaseLease(id, "transport_or_policy"))
        assertEquals("t113_waiting_for_live_credentials", CarHotspotPhasePolicy.cacheResumeBlockReason(id))
    }

    @Test fun audiMib3ReleasesHotspotLeaseOnlyOnManualDisconnect() {
        val id = HeadUnitProfiles.AUDI_MIB3.id
        assertTrue(CarHotspotPhasePolicy.releaseLease(id, "app_stop"))
        assertFalse(CarHotspotPhasePolicy.releaseLease(id, "app_retry"))
        assertFalse(CarHotspotPhasePolicy.releaseLease(id, "failure"))
        assertEquals(null, CarHotspotPhasePolicy.cacheResumeBlockReason(id))
    }

    @Test fun switchingProfilesDoesNotCarryOverThePhaseOneRequirement() {
        for (profile in HeadUnitProfiles.builtin) {
            if (profile.id == HeadUnitProfiles.LANTONDA_T113_ID) continue
            val lincoln = profile.id == HeadUnitProfiles.LINCOLN_ID
            val audiMib3 = profile.id == HeadUnitProfiles.AUDI_MIB3.id
            assertEquals(profile.id, lincoln || audiMib3, CarHotspotPhasePolicy.releaseLease(profile.id, "app_stop"))
            assertEquals(profile.id, lincoln, CarHotspotPhasePolicy.releaseLease(profile.id, "failure"))
            assertEquals(profile.id, lincoln, CarHotspotPhasePolicy.cacheResumeBlockReason(profile.id) != null)
        }
    }
}
