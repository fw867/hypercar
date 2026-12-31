package io.github.hypercar.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiApRetryTest {
    @Test fun synchronousRejectionCountsAsAnAttemptButPreflightAndTimeoutDoNot() {
        for (error in listOf(IllegalArgumentException(), UnsupportedOperationException(), SecurityException())) {
            assertTrue(WifiJoiner.platformRejected(true, error))
            assertFalse(WifiJoiner.platformRejected(false, error))
        }
        assertFalse(WifiJoiner.platformRejected(true, CancellationException()))
        assertFalse(WifiJoiner.platformRejected(true, java.util.concurrent.TimeoutException()))
        assertNotSame(WifiJoiner.JoinResult.RawRejected, WifiJoiner.JoinResult.Unsupported)
    }

    @Test fun unsupportedRequestStopsHintFallbackAndFullScan() = runTest {
        for (bmw in listOf(false, true)) for (outcome in listOf(
            WifiJoiner.JoinResult.Unsupported, WifiJoiner.JoinResult.RawRejected)) {
            var attempts = 0
            val result = WifiApRetry.join<WifiJoiner.JoinResult>(null, 60_000, { true }, { false },
                protocolFrequency = 5785, preferSuccessfulAp = bmw, now = { testScheduler.currentTime }) { _, _ ->
                attempts++
                WifiJoiner.retryOutcome(outcome)
            }
            assertSame(outcome, result)
            assertEquals(1, attempts)
        }
        assertNull(WifiJoiner.retryOutcome(WifiJoiner.JoinResult.Failed))
    }

    @Test fun expiredLeaseGetsOneUninterruptedRequestWithinRemainingTime() = runTest {
        val ap = "02:11:22:33:44:55"
        for (source in listOf("iap2_ap", "scan", "full_scan")) {
            val deadline = testScheduler.currentTime + 55_000
            var calls = 0
            WifiApRetry.join<String>(WifiApHint(ap, 5785, if (source == "full_scan") 31.0 else 1.0),
                60_000, { true }, { false }, protocolFrequency = 5785,
                now = { testScheduler.currentTime }, singleSubmission = true, deadlineMillis = deadline,
                advertisedBssid = ap.takeIf { source == "iap2_ap" }) { target, budget ->
                calls++
                assertEquals(source, target.source)
                assertNull(budget.hintCheckMillis)
                assertFalse(budget.watchHintFailure)
                assertEquals(55_000L, budget.associationWaitMs)
                assertEquals(deadline, budget.deadlineMillis)
                null
            }
            assertEquals(1, calls)
        }
    }

    @Test fun singleRecoveryPreservesFreshSameNameApEvidence() = runTest {
        val ap = "02:11:22:33:44:55"
        val hint = requireNotNull(WifiApHint.fromScan(
            "02:11:22:33:44:66 5785 -42 1.0 Car  [WPA2]\n$ap 5785 -55 1.0 Car  [WPA2]",
            "Car", null, ap))
        assertTrue(hint.fromMemory)
        val result = WifiApRetry.join(hint, 60_000, { true }, { false }, protocolFrequency = 5785,
            now = { testScheduler.currentTime }, deadlineMillis = 60_000, singleSubmission = true,
            mayStartRequest = { delay(500); true }) { target, budget ->
            assertEquals(59_500L, budget.associationWaitMs)
            target.bssid
        }
        assertEquals(ap, result)
    }

    @Test fun nonBmwRecoveryCannotSubmitAfterSlowAdmission() = runTest {
        val result = WifiApRetry.join<String>(null, 60_000, { true }, { false },
            now = { testScheduler.currentTime }, deadlineMillis = 100L, singleSubmission = true,
            mayStartRequest = { delay(101); true }) { _, _ -> error("late request") }
        assertNull(result)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test fun hiddenPrimaryWifiOnlyProtectsPendingBmwRequestsAfterTheTargetRecheck() = runTest {
        val hidden = WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN
        assertTrue(hidden.protectBmwRequest)
        assertTrue(WifiJoinDiagnostics.StationProgress.ACTIVE.blocksBmwFallback(false, true, false))
        for (scenario in listOf("ap_not_found", "pending", "joining", "delivered", "authentication", "user_reject")) {
            val start = testScheduler.currentTime
            val unavailable = scenario != "pending"
            val attempts = mutableListOf<String>()
            val reason = if (scenario == "authentication" || scenario == "user_reject") scenario else "ap_not_found"
            WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5785,
                preferSuccessfulAp = true, now = { testScheduler.currentTime },
                retryAllowed = { CarWifiJoinPolicy.canRetryHint(reason, false, unavailable) },
                associationInProgress = {
                    hidden.blocksBmwFallback(scenario == "joining", unavailable, scenario == "delivered")
                }) { target, budget ->
                attempts += target.source
                assertEquals(start + 60_000, budget.deadlineMillis)
                if (target.frequency != null) delay(5_000) else assertEquals(55_000, budget.associationWaitMs)
                null
            }
            assertEquals(scenario, if (scenario == "ap_not_found") listOf("iap2", "full_scan") else listOf("iap2"), attempts)
        }
    }

    @Test fun bmwScansAndSlowFallbackAdmissionConsumeTheSameDeadline() = runTest {
        var admissions = 0
        var attempts = 0
        val now = { testScheduler.currentTime }
        delay(3_000)
        assertNull(WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5785,
            now = now, preferSuccessfulAp = true, deadlineMillis = 60_000,
            mayStartRequest = { if (++admissions == 2) delay(250); true }) { _, budget ->
            attempts++
            assertEquals(60_000L, budget.deadlineMillis)
            assertEquals(57_000L, budget.associationWaitMs)
            delay(56_900)
            null
        })
        assertEquals(1, attempts)
        assertEquals(2, admissions)
        assertEquals(60_000L, now())
    }

    @Test fun bmwFullScanRechecksAfterAdmissionWithoutReplacingALateAssociation() = runTest {
        for (scenario in listOf("joining", "timeout", "new_credentials", "delivered", "idle")) {
            val start = testScheduler.currentTime
            var current = true
            var delivered = false
            var admissions = 0
            var probes = 0
            val requests = mutableListOf<String>()
            val result = WifiApRetry.join<String>(null, 60_000L, { current }, { delivered },
                protocolFrequency = 5785, preferSuccessfulAp = true, now = { testScheduler.currentTime },
                mayStartRequest = { admissions++; true },
                associationInProgress = {
                    assertEquals(2, admissions)
                    probes++
                    delay(if (scenario == "timeout") 501 else 100)
                    if (scenario == "new_credentials") current = false
                    if (scenario == "delivered") delivered = true
                    scenario == "joining"
                }) { target, budget ->
                requests += target.source
                assertEquals(start + 60_000, budget.deadlineMillis)
                if (target.frequency != null) {
                    delay(12_650)
                    null
                } else {
                    assertEquals(47_250L, budget.associationWaitMs)
                    "joined"
                }
            }
            assertEquals(1, probes)
            if (scenario == "idle") {
                assertEquals(listOf("iap2", "full_scan"), requests)
                assertEquals("joined", result)
            } else {
                assertEquals(listOf("iap2"), requests)
                assertNull(result)
            }
        }
    }

    @Test fun bmwFallbackProbeCannotExtendTheRemainingBudget() = runTest {
        var count = 0
        WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5785,
            now = { testScheduler.currentTime }, preferSuccessfulAp = true,
            associationInProgress = { delay(500); false }) { _, _ ->
            count++
            delay(59_900)
            null
        }
        assertEquals(1, count)
        assertEquals(60_000L, testScheduler.currentTime)
    }

    @Test fun learnedScanSkipsOnlyChannelHintAndKeepsExplicitOrSuccessfulAp() = runTest {
        val ap = CarWifiApMemory.AccessPoint("14:61:02:00:00:01", 5785)
        suspend fun first(bmw: Boolean = true, learned: Boolean = true,
                          saved: CarWifiApMemory.AccessPoint? = null, advertised: String? = null) =
            WifiApRetry.join(null, 60_000, { true }, { false }, protocolFrequency = 5785,
                preferSuccessfulAp = bmw, successfulAp = saved, advertisedBssid = advertised,
                preferFullScan = learned) { target, _ -> target }!!
        assertNull(first().frequency)
        assertEquals(5785, first(learned = false).frequency)
        assertEquals(5785, first(bmw = false).frequency)
        assertEquals(ap.bssid, first(saved = ap).bssid)
        assertEquals(ap.bssid, first(advertised = ap.bssid).bssid)
    }

    @Test fun volkswagenMatchingChannelLeavesTimeForAnUnrestrictedRetry() = runTest {
        val hint = WifiApHint(history.bssid, 5765, 26.738)
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApRetry.Target>()
        val result = WifiApRetry.join(hint, 60_000, { true }, { false }, protocolFrequency = 5765, now = now) { target, budget ->
            requests += target
            assertEquals(60_000L, budget.deadlineMillis)
            assertTrue(budget.guardedFullScan)
            if (requests.size == 1) {
                assertEquals(hint.bssid, target.bssid)
                assertEquals(5765, target.frequency)
                assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED,
                    VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                        poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false }))
                null
            } else {
                assertNull(target.bssid)
                assertNull(target.frequency)
                assertEquals(48_000L, budget.associationWaitMs)
                "joined"
            }
        }
        assertEquals("joined", result)
        assertEquals(2, requests.size)
    }

    @Test fun guardedFullScanStopsIfTheTargetStartsAssociatingOrTheProbeTimesOut() = runTest {
        for (timeout in listOf(false, true)) {
            var calls = 0
            val result = WifiApRetry.join<String>(history, 60_000, { true }, { false },
                protocolFrequency = history.frequency, now = { testScheduler.currentTime },
                associationInProgress = {
                    if (timeout) delay(1_000)
                    true
                }) { _, _ ->
                calls++
                null
            }
            assertNull(result)
            assertEquals(1, calls)
        }
    }
    @Test fun missingApRepeatsTheFullScanOnceWithinTheOriginalJoinDeadline() = runTest {
        for (channel in listOf(null, 5785)) {
            val failure = WifiApRetry.FallbackDecision()
            val requests = mutableListOf<WifiApRetry.Target>()
            val waits = mutableListOf<Long>()
            val start = testScheduler.currentTime
            WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = channel,
                preferSuccessfulAp = true, fullScanFailure = failure, now = { testScheduler.currentTime }) { target, budget ->
                requests += target
                waits += budget.associationWaitMs
                assertEquals(start + 60_000, budget.deadlineMillis)
                if (target.frequency != null) delay(4_000)
                else if (!budget.repeatedFullScan) {
                    delay(35_000)
                    failure.detachedUnavailable()
                    launch { delay(300); failure.record("ap_not_found") }
                }
                null
            }
            assertEquals(if (channel == null) listOf(null, null) else listOf(channel, null, null), requests.map { it.frequency })
            assertTrue(requests.all { it.bssid == null })
            assertEquals(if (channel == null) 23_000L else 19_000L, waits.last())
        }
    }

    @Test fun fullScanRetryRequiresDetachedRequestExactReasonCurrentOwnerAndIdleSystem() = runTest {
        for (stop in listOf("unknown", "authentication", "user_reject", "association", "no_reason", "live", "superseded", "system", "deadline")) {
            var current = true
            var calls = 0
            val failure = WifiApRetry.FallbackDecision()
            val timeout = if (stop == "deadline") 2_000L else 60_000L
            WifiApRetry.join<String>(null, timeout, { current }, { false }, fullScanFailure = failure,
                associationInProgress = { stop == "system" }, now = { testScheduler.currentTime }) { _, _ ->
                calls++
                if (stop != "live") failure.detachedUnavailable()
                if (stop !in listOf("no_reason", "unknown", "association")) failure.record("ap_not_found")
                if (stop in listOf("unknown", "authentication", "user_reject", "association")) failure.record(stop)
                if (stop == "superseded") launch { delay(500); current = false }
                null
            }
            assertEquals(stop, 1, calls)
        }
    }

    @Test fun definitiveLateFailureBlocksTheFallbackAndCannotBeOverwrittenByAnUnknownReason() {
        val denied = WifiApRetry.FallbackDecision()
        denied.record("authentication")
        denied.record("unknown")
        assertFalse(denied.submit { fail("fallback after authentication failure"); true })
        assertEquals(CarWifiFailure.AUTHENTICATION_FAILED.message, SpecifierJoinFailure.reported(denied.blockedByStage()))
        val accepted = WifiApRetry.FallbackDecision()
        accepted.record("ap_not_found")
        assertTrue(accepted.submit { true })
        accepted.record("authentication")
        assertNull(accepted.blockedByStage())
        assertFalse(accepted.submit { fail("fallback submitted twice"); true })
    }

    @Test fun lateUserRejectionAfterBackoffWinsBeforeFullScanSubmission() {
        val decision = WifiApRetry.FallbackDecision()
        decision.record("ap_not_found")
        decision.detachedUnavailable()
        assertTrue(decision.canRepeatFullScan())
        decision.record("user_reject")
        decision.record("ap_not_found")
        assertFalse(decision.submit(requireMissingAp = true) { fail("submitted after user rejection"); true })
        assertEquals(CarWifiFailure.USER_REJECTED.message, SpecifierJoinFailure.reported(decision.blockedByStage()))
    }

    @Test fun channelChangeWhileFallbackAdmissionSuspendsPreventsTheSecondRequest() = runTest {
        var current = true
        var admissions = 0
        var submits = 0
        WifiApRetry.join<String>(history, 60_000, { current }, { false }, mayStartRequest = {
            admissions++
            if (admissions == 2) {
                delay(100)
                current = false
            }
            true
        }) { _, _ ->
            submits++
            null
        }
        assertEquals(2, admissions)
        assertEquals(1, submits)
    }

    private val history = WifiApHint("3a:f9:f5:c6:8c:3c", 5745, 1.0, fromMemory = true)

    @Test fun currentBluetoothBssidWinsOverAllHintsAndDoesNotRetryAnotherAp() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val announced = "02:03:04:05:06:07"
        val result = WifiApRetry.join<String>(history, 12_000, { true }, { false }, protocolFrequency = 5785,
            preferSuccessfulAp = true, successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            advertisedBssid = announced, now = { testScheduler.currentTime }) { target, budget ->
            requests += target
            assertEquals(12_000L, budget.associationWaitMs)
            null
        }
        assertNull(result)
        assertEquals(listOf(announced), requests.map { it.bssid })
        assertNull(requests.single().frequency)
        assertTrue(CarWifiApMemory.matchesAdvertised(announced, announced))
        assertFalse(CarWifiApMemory.matchesAdvertised(announced, history.bssid, announced))
        assertFalse(CarWifiApMemory.matchesAdvertised(announced, null))
        assertTrue(CarWifiApMemory.matchesAdvertised(announced, "02:00:00:00:00:00", announced))
    }

    @Test fun verifiedApUsesOneShortDirectedAttemptAndOneUnrestrictedFallback() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val now = { testScheduler.currentTime }
        val result = WifiApRetry.join(null, 12_000, { true }, { false }, protocolFrequency = 5785,
            now = now, preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785)) { target, budget ->
            requests += target
            assertEquals(12_000L, budget.deadlineMillis)
            if (requests.size == 1) {
                assertEquals(4_000L, budget.hintCheckMillis)
                delay(4_000)
                null
            } else {
                assertEquals(8_000L, budget.associationWaitMs)
                "fallback"
            }
        }
        assertEquals("fallback", result)
        assertEquals(listOf(history.bssid, null), requests.map { it.bssid })
        assertEquals(listOf(5785, null), requests.map { it.frequency })
    }

    @Test fun conflictingOrMissingSuccessfulApDoesNotPinAndStillLeavesAFullScanWindow() = runTest {
        for (record in listOf(CarWifiApMemory.AccessPoint(history.bssid, 5745), null)) {
            val requests = mutableListOf<WifiApRetry.Target>()
            WifiApRetry.join<String>(history, 60_000, { true }, { false }, protocolFrequency = 5785,
                preferSuccessfulAp = true, successfulAp = record) { target, budget ->
                requests += target
                if (requests.size == 1) assertNotNull(budget.hintCheckMillis)
                null
            }
            assertEquals(listOf(null, null), requests.map { it.ap })
            assertEquals(listOf(5785, null), requests.map { it.frequency })
        }
    }

    @Test fun directedAttemptNeverReplacesDeliveredNetworkWhileItWaitsForAddresses() = runTest {
        var associated = false
        var calls = 0
        assertNull(WifiApRetry.join<String>(null, 12_000, { true }, { associated },
            preferSuccessfulAp = true, successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5745)) { target, _ ->
            calls++
            assertEquals(history.bssid, target.bssid)
            associated = true
            null
        })
        assertEquals(1, calls)
    }

    @Test fun scannedApFallbackKeepsObservingThePreviousRequestUntilSubmission() = runTest {
        val failure = WifiApRetry.FallbackDecision()
        var requests = 0
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320,
            now = { testScheduler.currentTime }) { target, budget ->
            if (target.source == "iap2") {
                assertTrue(budget.watchHintFailure)
                requests++
                null
            } else {
                assertEquals("scan", target.source)
                assertFalse(budget.watchHintFailure)
                assertTrue(failure.observingFailure())
                failure.record("authentication")
                if (failure.submit { requests++; true }) "scanned AP" else null
            }
        }
        assertNull(result)
        assertEquals(1, requests)
    }

    @Test fun failedCarChannelRequestRetriesTheScannedAp() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val waits = mutableListOf<Long>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320,
            now = { testScheduler.currentTime }) { target, budget ->
            requests += target
            waits += budget.associationWaitMs
            if (requests.size == 1) { delay(5_000); null } else "scanned AP"
        }
        assertEquals("scanned AP", result)
        assertEquals(listOf("iap2", "scan"), requests.map { it.source })
        assertEquals(listOf(5320, 5745), requests.map { it.frequency })
        assertEquals(listOf(null, history), requests.map { it.ap })
        assertEquals(listOf(60_000L, 55_000L), waits)
    }

    @Test fun agreeingScanCanPinTheApWithoutRepeatingTheSameChannelRequest() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        WifiApRetry.join<String>(history, 60_000, { true }, { false }, protocolFrequency = history.frequency) { target, _ ->
            requests += target
            null
        }
        assertEquals(listOf("iap2", "full_scan"), requests.map { it.source })
        assertEquals(listOf(history, null), requests.map { it.ap })
    }

    @Test fun unchangedRequestCanReachTheScanFallbackWhenTheCarChannelHasNoProgress() = runTest {
        val now = { testScheduler.currentTime }
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320, now = now) { target, budget ->
            if (target.source == "scan") return@join target.frequency
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false })
            assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED, callback)
            null
        }
        assertEquals(history.frequency, result)
        assertEquals(12_000L, now())
    }

    @Test fun channelFallbackSharesOneDeadlineAndExhaustedRequestsNeverRestart() = runTest {
        for (firstDuration in listOf(12_000L, 60_000L)) {
            val waits = mutableListOf<Long>()
            val result = WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5320,
                now = { testScheduler.currentTime }) { _, budget ->
                waits += budget.associationWaitMs
                if (waits.size == 1) { delay(firstDuration); null } else "full scan"
            }
            assertEquals(if (firstDuration == 60_000L) null else "full scan", result)
            assertEquals(if (firstDuration == 60_000L) listOf(60_000L) else listOf(60_000L, 48_000L), waits)
        }
    }

    @Test fun rejectedHintNeverSubmitsAnotherRequest() = runTest {
        var calls = 0
        assertNull(WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5320,
            retryAllowed = { false }) { _, _ -> calls++; null })
        assertEquals(1, calls)
    }

    @Test fun protocolChannelFailureFallsBackWithoutWithdrawingDeliveredAssociation() = runTest {
        for (delivered in listOf(false, true)) {
            val waits = mutableListOf<Long>()
            var associated = false
            val result = WifiApRetry.join<String>(null, 60_000, { true }, { associated }, protocolFrequency = 5320,
                now = { testScheduler.currentTime }) { _, budget ->
                waits += budget.associationWaitMs
                if (waits.size == 1) { associated = delivered; null } else "full scan"
            }
            assertEquals(if (delivered) null else "full scan", result)
            assertEquals(if (delivered) listOf(60_000L) else listOf(60_000L, 60_000L), waits)
        }
    }

    @Test fun disappearedHistoricalApGetsOneUnpinnedFallbackWithinCacheRestoreBudget() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<Pair<WifiApHint?, Long>>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, now = now) { target, budget ->
            requests += target.ap to budget.associationWaitMs
            assertEquals(60_000L, budget.deadlineMillis)
            if (target.ap == null) {
                assertNull(budget.hintCheckMillis)
                return@join "new AP"
            }
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false })
            assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED, callback)
            null
        }
        assertEquals("new AP", result)
        assertEquals(listOf(history to 60_000L, null to 56_000L), requests)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test fun historicalApAssociatedNearFastDeadlineCanStillWaitForAddresses() = runTest {
        val now = { testScheduler.currentTime }
        var associated = false
        val network = WifiApRetry.join(history, 60_000, { true }, { associated }, now = now) { selected, budget ->
            assertEquals(history, selected.ap)
            assertEquals(4_000L, budget.hintCheckMillis)
            delay(3_500)
            associated = true
            val remaining = VerifiedWifiWait.addressBudget(budget.deadlineMillis - now(), associated)
            VerifiedWifiWait.await(remaining, now, { true }) {
                "same AP".takeIf { now() >= 7_500 }
            }
        }
        assertEquals("same AP", network)
        assertEquals(7_500L, now())
    }

    @Test fun historicalApCanDeliverItsFirstNetworkCallbackAfterFourSeconds() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApHint?>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, now = now) { target, budget ->
            requests += target.ap
            if (target.ap == null) return@join "replacement AP"
            assertEquals("scan", target.source)
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true }, poll = {
                delay(it)
                now() >= 7_000
            }, hintCheckMillis = budget.hintCheckMillis, keepHint = { true })
            "original AP".takeIf { callback == VerifiedWifiWait.CallbackWait.SIGNAL }
        }
        assertEquals("original AP", result)
        assertEquals(listOf(history), requests)
        assertEquals(7_000L, now())
    }

    @Test fun successfulExactJoinAndOrdinaryRequestsNeverCreateExtraRequests() = runTest {
        for (hint in listOf(history, history.copy(fromMemory = false), null)) {
            var calls = 0
            assertEquals("existing", WifiApRetry.join(hint, 60_000, { true }, { false }) { _, budget ->
                calls++
                assertEquals(60_000L, budget.associationWaitMs)
                "existing"
            })
            assertEquals(1, calls)
        }
        var calls = 0
        assertNull(WifiApRetry.join<String>(history.copy(fromMemory = false), 60_000, { true }, { false }) { _, _ ->
            calls++; null
        })
        assertEquals(1, calls)
    }

    @Test fun systemJoiningTheTargetPreventsEitherRequestBeforeItIsSubmitted() = runTest {
        for (systemAlreadyJoining in listOf(true, false)) {
            var systemJoining = systemAlreadyJoining
            val requests = mutableListOf<WifiApHint?>()
            val network = WifiApRetry.join<String>(history, 60_000, { true }, { false },
                mayStartRequest = { !systemJoining }) { target, _ ->
                requests += target.ap
                systemJoining = true // Android starts autojoin after the first request is released.
                null
            }
            assertNull(network)
            assertEquals(if (systemAlreadyJoining) emptyList() else listOf(history), requests)
        }
    }

    @Test fun targetSwitchAndDeliveredAssociationBothPreventRetry() = runTest {
        for (delivered in listOf(false, true)) {
            var current = true
            var associated = false
            var calls = 0
            assertNull(WifiApRetry.join<String>(history, 60_000, { current }, { associated }) { _, _ ->
                calls++
                if (delivered) associated = true else current = false
                null
            })
            assertEquals(1, calls)
        }
    }

    @Test fun cancellationPropagatesWithoutRetryOrUnregisteringLiveRequest() = runTest {
        var calls = 0
        try {
            WifiApRetry.join<String>(history, 60_000, { true }, { false }) { _, _ ->
                calls++
                throw CancellationException("car changed")
            }
            fail("cancellation swallowed")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun exhaustedFallbackDoesNotLoop() = runTest {
        var calls = 0
        assertNull(WifiApRetry.join<String>(history, 60_000, { true }, { false }) { _, _ -> calls++; null })
        assertEquals(2, calls)
    }

    @Test fun automaticJoinClaimsItsAclOnceButRechecksTargetBeforeFallbackSubmission() {
        var current = true
        var claims = 0
        var submissions = 0
        val admission = WifiApRetry.Admission({ current }) { request ->
            claims++
            if (claims != 1) false else { request(); true }
        }
        assertFalse(admission.isCurrent())
        assertTrue(admission.submit { submissions++ })
        assertTrue(admission.submit { submissions++ })
        assertEquals(1, claims)
        assertEquals(2, submissions)
        current = false
        assertFalse(admission.isCurrent())
        assertFalse(admission.submit { fail("submitted to old car") })
    }

    @Test fun deniedInitialAdmissionDoesNotAuthorizeFallback() {
        val admission = WifiApRetry.Admission({ true }) { false }
        assertFalse(admission.submit { fail("unadmitted request") })
        assertFalse(admission.isCurrent())
    }

    @Test fun retryRejectsLateOldCallbackAndKeepsNewRequestReusable() = runTest {
        val state = WifiRequestAssociation<Any, String>()
        val old = Any()
        val fresh = Any()
        val joined = WifiApRetry.join(history, 60_000, { true }, { state.network() != null }) { target, _ ->
            if (target.ap != null) {
                assertTrue(state.register(old))
                assertSame(old, state.cancelPending(old))
                null
            } else {
                assertTrue(state.register(fresh))
                assertFalse(state.available(old, "old AP"))
                assertTrue(state.available(fresh, "new AP"))
                state.network()
            }
        }
        assertEquals("new AP", joined)
        assertEquals("new AP", state.finish(keepConnected = true) { fail("existing hotspot withdrawn") })
        assertTrue(state.owns("new AP"))
    }
}
