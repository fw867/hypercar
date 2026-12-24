package io.github.hypercar.net

import io.github.hypercar.net.WifiBindRecovery.Result
import io.github.hypercar.net.WifiBindRecovery.State
import io.github.hypercar.session.CarHotspotReconnect
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WifiBindRecoveryTest {
    @Test fun onlyRepeatedRefusalOnReadyWifiWithStableDefaultVpnSuggestsVpn() = runTest {
        var binds = 0
        val result = WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
            { testScheduler.currentTime }, { true }, { State.READY }) { binds++; CarWifiFailure.BIND_REFUSED }
        assertEquals(2, binds)
        assertEquals(300L, testScheduler.currentTime)
        assertEquals(Result.REPEATED_REFUSAL, result)
        for (state in State.entries) for (outcome in Result.entries) {
            assertEquals(outcome == result && state == State.READY,
                WifiBindRecovery.VpnEvidence(10L).suspected(outcome, state, 10L))
        }
        assertFalse(WifiBindRecovery.VpnEvidence(null).suspected(result, State.READY, null))
        assertFalse(WifiBindRecovery.VpnEvidence(null).suspected(result, State.READY, 10L))
        assertFalse(WifiBindRecovery.VpnEvidence(10L).suspected(result, State.READY, null))
        assertFalse(WifiBindRecovery.VpnEvidence(10L).suspected(result, State.READY, 11L))
    }

    @Test fun transientVpnLossOrSwitchCannotBeHiddenByMatchingFinalHandle() {
        for (middle in listOf(null, 11L, 10L)) {
            val evidence = WifiBindRecovery.VpnEvidence(10L)
            evidence.observe(middle)
            evidence.observe(10L)
            assertEquals(middle == 10L, evidence.suspected(Result.REPEATED_REFUSAL, State.READY, 10L))
        }
    }

    @Test fun successfulRetryMixedFailureOrLateInvitationNeverBacksOff() = runTest {
        suspend fun scenario(last: CarWifiFailure?, cancel: Boolean = false): Result {
            var calls = 0
            return WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
                { testScheduler.currentTime }, { !cancel || calls < 2 }, { State.READY }) {
                if (++calls == 1) CarWifiFailure.BIND_REFUSED else last
            }
        }
        assertEquals(Result.BOUND, scenario(null))
        assertEquals(Result.KEEP, scenario(CarWifiFailure.BIND_EXCEPTION))
        assertEquals(Result.KEEP, scenario(CarWifiFailure.BIND_REFUSED, cancel = true))
    }

    @Test fun anyEvidenceOfNetworkLivenessBlocksReplacement() {
        for (bits in 0..31) {
            fun set(mask: Int) = bits and mask != 0
            assertEquals(bits == 0, WifiBindRecovery.absent(set(1), set(2), set(4), set(8), set(16)))
        }
    }

    @Test fun inviteArrivingDuringSecondCheckVetoesReplacement() = runTest {
        var probes = 0
        val result = WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
            { testScheduler.currentTime }, { probes < 2 }, { probes++; State.GONE }) { error("late bind") }
        assertEquals(2, probes)
        assertEquals(Result.KEEP, result)
    }

    @Test fun firstRetryWaitsForUsableAddressAndRoute() = runTest {
        val states = listOf(State.PENDING, State.PENDING, State.READY).iterator()
        var binds = 0
        assertEquals(Result.BOUND, WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
            { testScheduler.currentTime }, { true }, states::next) { binds++; null })
        assertEquals(1, binds)
        assertEquals(300L, testScheduler.currentTime)
    }

    @Test fun repeatedRefusalNeverExpiresALiveNetwork() = runTest {
        var binds = 0
        assertEquals(Result.KEEP, WifiBindRecovery.recover(CarWifiFailure.BIND_EXCEPTION, 60000,
            { testScheduler.currentTime }, { true }, { State.READY }) { binds++; CarWifiFailure.BIND_REFUSED })
        assertEquals(2, binds)
    }

    @Test fun onlyConsecutiveAbsenceCanExpire() = runTest {
        suspend fun check(vararg observations: State): Result {
            val states = observations.iterator()
            return WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
                { testScheduler.currentTime }, { true }, states::next) { error("unexpected bind") }
        }
        assertEquals(Result.KEEP, check(State.GONE, State.PENDING, State.GONE))
        assertEquals(Result.KEEP, check(State.GONE, State.REJECTED))
        assertEquals(Result.EXPIRED, check(State.GONE, State.GONE))
    }

    @Test fun invitationOrNewCredentialsDuringWaitStopOldWork() = runTest {
        assertEquals(Result.KEEP, WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
            { testScheduler.currentTime }, { testScheduler.currentTime < 50 }, { State.READY }) { error("stale bind") })
    }

    @Test fun noNewBudgetAtDeadlineOrRetryForOtherErrors() = runTest {
        assertEquals(Result.KEEP, WifiBindRecovery.recover(CarWifiFailure.BIND_REFUSED, 60000,
            { 59900 + testScheduler.currentTime }, { true }, { State.READY }) { error("late bind") })
        assertEquals(Result.KEEP, WifiBindRecovery.recover(CarWifiFailure.AP_MISMATCH, 60000,
            { 0 }, { true }, { error("unexpected probe") }) { error("wrong AP") })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun lateCleanupCannotRetireRedeliveryOrAdoption() {
        val request = WifiRequestAssociation<Any, Int>(14)
        val owner = Any()
        assertTrue(request.register(owner))
        assertTrue(request.available(owner, 117))
        val first = requireNotNull(request.deliveryOf(117))
        assertTrue(request.unchangedSince(first))
        assertTrue(request.available(owner, 117))
        assertFalse(request.unchangedSince(first))
        val second = requireNotNull(request.deliveryOf(117))
        assertTrue(request.adopt(117, 15) { true })
        assertFalse(request.unchangedSince(second))
        assertTrue(request.owns(117))
    }

    @Test fun recoveryUsesOnlyOneSubmissionAndYieldsToStationOrInvite() {
        var submitted = 0
        fun gate() = CarHotspotReconnect.LiveJoinGate(false, true, singleSubmission = true)
        val recovery = gate()
        assertFalse(gate().submit({ true }, { false }, { true }) { submitted++ })
        assertFalse(gate().submit({ false }, { true }, { true }) { submitted++ })
        repeat(3) { recovery.submit({ false }, { false }, { true }) { submitted++ } }
        assertEquals(1, submitted)
        val normal = CarHotspotReconnect.LiveJoinGate(false, true)
        repeat(2) { normal.submit({ false }, { false }, { true }) { submitted++ } }
        assertEquals(3, submitted)
    }
}
