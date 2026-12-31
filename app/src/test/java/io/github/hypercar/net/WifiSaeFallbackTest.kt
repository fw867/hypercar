package io.github.hypercar.net

import android.net.wifi.SupplicantState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiSaeFallbackTest {
    private val target = WifiApRetry.Target(null, protocolFrequency = 5745)
    private fun detached(stage: String = "association") = WifiApRetry.FallbackDecision().apply {
        record(stage)
        detachedUnavailable()
    }

    @Test fun onlyDeclaredTransitionPassphrasesStartOnWpa2AndPermitSae() {
        for (password in listOf("a".repeat(8), "Z".repeat(63))) {
            assertTrue(CarWifiJoinPolicy.transitionPassphrase(3, password))
            assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(3, password))
            for (type in listOf(null, 0, 1, 2, 4, 5))
                assertFalse(CarWifiJoinPolicy.transitionPassphrase(type, password))
        }
        val raw = "0123456789ABCDEF".repeat(4)
        assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(3, raw))
        for (password in listOf(raw, "", "a".repeat(7), "a".repeat(64), "abcde123车"))
            assertFalse(CarWifiJoinPolicy.transitionPassphrase(3, password))
        for (evidence in WifiApSecurityEvidence.values()) {
            val allowed = evidence == WifiApSecurityEvidence.MIXED || evidence == WifiApSecurityEvidence.UNKNOWN
            assertEquals(allowed, CarWifiJoinPolicy.permitsSaeRetry(evidence))
        }
    }

    @Test fun onlyTheDeliveredFallbackChangesTheLostRequestSecurity() {
        val ap = "02:10:20:30:40:ab"
        val original = CarWifiRequestIdentity("Car", "fixture-pass", 3, ap)
        assertSame(original, original.forRecovery(false))
        val lost = original.forRecovery(true)
        assertEquals(3, original.securityType)
        assertEquals(4, lost.securityType)
        assertFalse(lost.matchesRecoveryRequest("Car", "fixture-pass", 2, ap))
        assertTrue(lost.matchesRecoveryRequest("Car", "fixture-pass", 4, null))
        assertTrue(lost.matchesRecoveryRequest("Car", "fixture-pass", 3, ap.uppercase()))
        assertFalse(lost.matchesRecoveryRequest("Car", "fixture-pass", 4, "02:10:20:30:40:cd"))
        assertFalse(lost.matchesRecoveryRequest("Car", "new-password", 3, ap))
        val raw = CarWifiRequestIdentity("Car", "a".repeat(64), 3)
        assertSame(raw, raw.forRecovery(true))
        val pure = CarWifiRequestIdentity("Car", "fixture-pass", 4)
        assertSame(pure, pure.forRecovery(true))
        assertFalse(pure.matchesRecoveryRequest("Car", "fixture-pass", 3, ap))
    }

    @Test fun transitionFullScanKeepsItsFailureForReportingAndOnlyTheFirstScanCanAuthorizeRepeat() {
        val budget = WifiApRetry.Budget(5000, 5000, transition = true)
        val full = WifiApRetry.Target(null)
        val hint = WifiApRetry.FallbackDecision()
        val decision = WifiApRetry.FallbackDecision()
        assertSame(hint, budget.failureDecision(target, true, hint, decision))
        val observed = checkNotNull(budget.failureDecision(full, false, hint, decision))
        assertSame(decision, observed)
        observed.detachedUnavailable()
        observed.record("ap_not_found")
        assertTrue(decision.canRepeatFullScan())
        assertFalse(decision.canTrySae())
        assertNotSame(decision, budget.copy(repeatedFullScan = true).failureDecision(full, false, hint, decision))
        observed.record("authentication")
        assertEquals("authentication", decision.blockedByStage())
        assertFalse(decision.canRepeatFullScan())
        assertNull(hint.blockedByStage())
    }

    @Test fun bothAssociationFailureAndUndeliveredDetachmentAreRequiredInEitherOrder() {
        val early = WifiApRetry.FallbackDecision()
        early.record("association")
        assertFalse(early.canTrySae())
        early.detachedUnavailable()
        assertTrue(early.canTrySae())
        val late = WifiApRetry.FallbackDecision()
        late.detachedUnavailable()
        assertFalse(late.canTrySae())
        late.record("association")
        assertTrue(late.canTrySae())
        for (stage in listOf("ap_not_found", "ap_no_response", "unknown", "authentication", "user_reject", "ip_provisioning"))
            assertFalse(stage, detached(stage).canTrySae())
    }

    @Test fun lateFailureBeforeActualSubmissionStillVetoesSaeAndOnlyOneWriteCanWin() {
        for (reason in listOf("authentication", "user_reject", "ip_provisioning")) {
            val failure = detached()
            assertFalse(failure.submitSaeAfterAdmission({ send ->
                assertTrue(failure.observingFailure())
                failure.record(reason)
                send()
                true
            }) { error("late veto ignored") })
            assertEquals(reason, failure.blockedByStage())
        }
        val allowed = detached()
        var sent = 0
        assertTrue(allowed.submitSaeAfterAdmission({ send -> send(); send(); true }) { sent++ })
        assertEquals(1, sent)
    }

    @Test fun foregroundPromptAndAddressWaitCannotStartAnotherMinute() = runTest {
        delay(59_750L)
        val result = VerifiedWifiWait.withinDeadline(60_000L, { testScheduler.currentTime }) {
            delay(150L)
            delay(101L)
            "late"
        }
        assertNull(result)
        assertEquals(60_000L, testScheduler.currentTime)
        assertNull(VerifiedWifiWait.withinDeadline<String>(60_000L, { testScheduler.currentTime }) {
            error("no second wait after expiry")
        })
    }

    @Test fun deadlineUsesOneStationSnapshotWithoutRenewingTheWaitOrAcceptingStaleResults() = runTest {
        delay(59_900L)
        var snapshots = 0
        val network = VerifiedWifiWait.recheckStation(60_000L, { testScheduler.currentTime }, { true },
            wait = { delay(100L); "timed-out" }, snapshot = { snapshots++; "system" })
        assertEquals("system", network)
        assertEquals(60_000L, testScheduler.currentTime)
        assertEquals(1, snapshots)
        var current = true
        assertNull(VerifiedWifiWait.recheckStation(60_000L, { testScheduler.currentTime }, { current },
            wait = { error("no second address wait") }, snapshot = { current = false; "old" }))
        assertNull(VerifiedWifiWait.recheckStation<String>(60_000L, { testScheduler.currentTime }, { false },
            wait = { error("expired") }, snapshot = { error("superseded") }))
        assertEquals(60_000L, testScheduler.currentTime)
    }

    @Test fun systemHandoffInvalidatesPendingLossAndLateCallbacksEvenWithARecycledNetworkId() {
        for (system in listOf(7, 8)) {
            val requests = WifiRequestAssociation<Any, Int>(42L)
            val owner = Any()
            assertTrue(requests.register(owner))
            assertTrue(requests.available(owner, 7))
            val loss = checkNotNull(requests.lostDelivery(owner, 7))
            val target = checkNotNull(requests.settleForBinding(42L, system, system) {
                assertSame(owner, it)
                assertFalse(requests.ownsLoss(owner, loss))
                assertFalse(requests.available(owner, 7))
            })
            assertNull(target.delivery)
            assertFalse(requests.unavailable(owner))
            assertNull(requests.lostDelivery(owner, system, boundFallback = true))
            var published = -1
            assertTrue(requests.commitTarget(target, 42L) { published = it })
            assertEquals(system, published)
            assertFalse(requests.ownsRoute(target, 42L))
            assertFalse(requests.commitTarget(target, 42L) { error("already committed") })
            assertTrue(requests.register(Any()))
            requests.release()
            assertFalse(requests.commitTarget(target, 42L) { error("obsolete system target") })
        }
    }

    @Test fun aLostCallbackHandleAloneCannotBecomeTheSystemStation() {
        val requests = WifiRequestAssociation<Any, Int>(42L)
        val owner = Any()
        requests.register(owner)
        requests.available(owner, 7)
        requests.lostDelivery(owner, 7)
        assertNull(requests.settleForBinding(42L, 7, null) { assertSame(owner, it) })
        assertNull(requests.owner())
    }

    @Test fun redeliveryDuringVerificationPreventsPublishingOrReleasingTheNewNetwork() {
        for (next in listOf(7, 8)) {
            val requests = WifiRequestAssociation<Any, Int>(42L)
            val owner = Any()
            requests.register(owner)
            requests.available(owner, 7)
            val old = checkNotNull(requests.settleForBinding(42L, 9, 9) { error("already delivered") })
            assertEquals(7, old.network)
            assertTrue(requests.available(owner, next))
            assertFalse(requests.commitTarget(old, 42L) { error("stale commit") })
            assertFalse(requests.unchangedSince(checkNotNull(old.delivery)))
            assertEquals(next, requests.finish(true, 42L) { error("released successor") })
            val fresh = checkNotNull(requests.settleForBinding(42L, null, null) { error("already delivered") })
            assertTrue(requests.commitTarget(fresh, 42L) { assertEquals(next, it) })
            assertTrue(requests.adopt(next, 43L) { true })
            assertFalse(requests.commitTarget(fresh, 42L) { error("previous attempt") })
            assertNull(requests.settleForBinding(42L, 7, 7) { error("retired new attempt") })
        }
    }

    @Test fun claimingTheSystemHotspotSettlesOnlyThePendingOwnerAndRespectsRacingDelivery() {
        for (racing in listOf(true, false)) {
            val requests = WifiRequestAssociation<Any, String>(42L)
            val owner = Any()
            assertTrue(requests.register(owner))
            val chosen = VerifiedWifiWait.claimCandidate("system", { requests.networkFor(owner, 42L) }) {
                if (racing) assertTrue(requests.available(owner, "delivered"))
                requests.cancelPending(owner, 42L) === owner
            }
            if (racing) {
                assertEquals("delivered", chosen)
                assertEquals(chosen, requests.network())
            } else {
                assertEquals("system", chosen)
                val next = Any()
                assertTrue(requests.register(next))
                assertFalse(requests.available(owner, "stale"))
                assertNull(requests.settlePending(owner, 42L) { error("cancelled the newer owner") })
                assertTrue(requests.available(next, "new"))
            }
        }
    }

    @Test fun deliveredNetworkWinsEvenWhenItHasNoAddressYet() {
        val requests = WifiRequestAssociation<Any, String>(42L)
        val owner = Any()
        assertTrue(requests.register(owner))
        assertTrue(requests.unavailable(owner))
        assertTrue(requests.available(owner, "waiting-for-dhcp"))
        assertNull(requests.cancelPending(owner, 42L))
        assertEquals("waiting-for-dhcp", requests.network())
        assertFalse(requests.register(Any()))
    }

    @Test fun lateRefusalsWhileCheckingTheStationOrPreparingTheDialogVetoTheRetry() = runTest {
        for (stage in listOf("authentication", "user_reject", "ip_provisioning")) {
            val failure = detached()
            val outcome = WifiApRetry.afterAssociationFailure(failure, target, WifiApRetry.Budget(5000, 5000),
                { testScheduler.currentTime }, { true }, { failure.record(stage); false }, "stop") { _, _ ->
                error("unexpected SAE attempt")
            }
            assertEquals("stop", outcome)
            failure.record("association")
            assertFalse(failure.submitSae { error("definitive failure cannot be overwritten") })
            val prompted = detached()
            prompted.record(stage)
            assertFalse(prompted.submitSae { error("late refusal") })
        }
    }

    @Test fun oneSaeFailureIsTerminalAndSharesTheOriginalDeadlineAndAccessPoint() = runTest {
        val hint = WifiApHint("02:10:20:30:40:50", 5745, 0.5)
        val calls = mutableListOf<String>()
        delay(2_000) // scanning and setup already spent part of the 60s
        val result = WifiApRetry.join<String>(hint, 60_000, { true }, { false }, protocolFrequency = 5745,
            now = { testScheduler.currentTime }, deadlineMillis = 60_000) { ap, budget ->
            calls += "WPA2"
            delay(7_000)
            val failed = detached()
            WifiApRetry.afterAssociationFailure(failed, ap, budget, { testScheduler.currentTime }, { true },
                { delay(100); false }, "stop") { next, left ->
                assertSame(ap, next)
                assertEquals(hint.bssid, next.bssid)
                assertEquals(5745, next.frequency)
                assertEquals(60_000L, left.deadlineMillis)
                assertEquals(50_900L, left.associationWaitMs)
                assertNull(left.hintCheckMillis)
                assertTrue(left.transition)
                assertTrue(failed.submitSae { calls += "WPA3"; true })
                failed.record("association")
                assertFalse(failed.submitSae { error("repeated SAE") })
                assertFalse(failed.submit { error("second WPA2") })
                "failed"
            }
        }
        assertEquals("failed", result)
        assertEquals(listOf("WPA2", "WPA3"), calls)
    }

    @Test fun aChannelMissCanStillUseFullScanButOnlyItsOwnAssociationFailurePermitsSae() = runTest {
        val calls = mutableListOf<String>()
        val first = detached("ap_not_found")
        val result = WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5745,
            now = { testScheduler.currentTime }) { ap, budget ->
            calls += ap.source
            if (ap.frequency != null) return@join null
            assertTrue(first.submit { true })
            first.record("association")
            assertFalse(first.canTrySae())
            val full = detached()
            WifiApRetry.afterAssociationFailure(full, ap, budget, { testScheduler.currentTime }, { true },
                { false }, "stop") { same, _ ->
                assertNull(same.frequency)
                assertTrue(full.submitSae { calls += "WPA3"; true })
                "joined"
            }
        }
        assertEquals("joined", result)
        assertEquals(listOf("iap2", "full_scan", "WPA3"), calls)
    }

    @Test fun liveStationSupersessionAndDeadlineDuringRecheckPreventSubmission() = runTest {
        suspend fun verify(left: Long, recheck: suspend () -> Boolean, current: () -> Boolean = { true }) {
            val budget = WifiApRetry.Budget(left, testScheduler.currentTime + left)
            val outcome = WifiApRetry.afterAssociationFailure(detached(), target, budget, { testScheduler.currentTime },
                current, recheck, "stop") { _, _ -> error("unexpected SAE attempt") }
            assertEquals("stop", outcome)
        }
        verify(0, { error("no time left") })
        verify(100, { delay(100); false })
        verify(10_000, { delay(1_000); false })
        verify(10_000, { true })
        var current = true
        verify(10_000, { current = false; false }, { current })
    }

    @Test fun hiddenConnectedAndJoiningStationsAreProtectedWithoutAssumingOwnership() {
        for (state in listOf(SupplicantState.COMPLETED, SupplicantState.ASSOCIATING, SupplicantState.FOUR_WAY_HANDSHAKE)) {
            for (name in listOf(null, "<unknown ssid>", "\"Car\"")) {
                assertTrue(CarWifiJoinPolicy.protectTransitionStation("Car", name, state, false))
                assertTrue(CarWifiJoinPolicy.protectTransitionStation("Car", name, state, true))
            }
            assertFalse(CarWifiJoinPolicy.protectTransitionStation("Car", "other", state, false))
            assertFalse(CarWifiJoinPolicy.protectTransitionStation("Car", "other", state, true))
        }
        assertFalse(CarWifiJoinPolicy.protectTransitionStation("Car", null, SupplicantState.DISCONNECTED, true))
        assertTrue(CarWifiJoinPolicy.protectTransitionStation("Car", null, null, true))
    }

    @Test fun unrelatedInternetStaDoesNotBlockEitherRequestButSecondaryCarWins() {
        val home = CarWifiJoinPolicy.StationNetwork("\"Home\"", true)
        val internet = CarWifiJoinPolicy.StationNetwork("<unknown ssid>", true)
        val local = CarWifiJoinPolicy.StationNetwork(null, false)
        val car = CarWifiJoinPolicy.StationNetwork("\"Car\"", true)
        for (retry in listOf(false, true)) {
            fun hold(primary: String?, vararg networks: CarWifiJoinPolicy.StationNetwork) =
                CarWifiJoinPolicy.protectTransitionStation("Car", primary, SupplicantState.COMPLETED, retry, networks.toList())
            assertFalse(hold("Home", home))
            assertFalse(hold(null, internet))
            assertFalse(hold("<unknown ssid>", home, internet))
            assertFalse(hold("Home", local))
            assertTrue(hold("Car", internet))
            assertTrue(hold(null, local))
            assertTrue(hold("Home", home, local))
            assertTrue(hold("Home", home, car))
            assertTrue(hold(null, car, internet))
            assertTrue(CarWifiJoinPolicy.protectTransitionStation("Car", null, SupplicantState.ASSOCIATING,
                retry, listOf(internet)))
        }
    }
}
