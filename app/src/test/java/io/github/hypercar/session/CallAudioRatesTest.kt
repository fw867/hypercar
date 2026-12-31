package io.github.hypercar.session

import io.github.hypercar.shizuku.ShizukuAuthorization
import io.github.hypercar.spike.CallAudioBinding
import io.github.hypercar.spike.CallAudioOfferEnd
import io.github.hypercar.spike.CallAudioOfferSlot
import io.github.hypercar.spike.ISpikeShell
import io.github.hypercar.spike.SamsungUplink
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioRatesTest {
    private fun service(name: String, events: MutableList<String>, status: () -> String = { name }): ISpikeShell =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ISpikeShell::class.java)) { _, method, args ->
            checkNotNull(args)
            events += "$name ${method.name} ${args[0]}/${args[1]}"
            when (method.name) {
                "callAudioOfferStatus" -> status()
                "closeCallAudio", "revokeCallAudio" -> null
                else -> error(method.name)
            }
        } as ISpikeShell

    @Test fun retiredServiceKeepsItsOwnCleanupWhenTheReplacementHasAlreadyOpened() {
        val events = mutableListOf<String>()
        val delayed = mutableListOf<() -> Unit>()
        val slot = CallAudioOfferSlot { delayed += it }
        var registration = 1
        val old = CallAudioBinding(service("old", events)) { registration == 1 }
        val next = CallAudioBinding(service("new", events)) { registration == 2 }
        assertTrue(slot.attach(10, 1, old))
        registration = 0
        slot.revoke(10, 1)
        registration = 2
        slot.close(10, 1)
        assertFalse(slot.attach(10, 3, old))
        assertTrue(slot.attach(10, 2, next))
        assertNull(slot.owner(10, 1))
        slot.revoke(10, 1)
        slot.close(10, 1)
        assertTrue(events.isEmpty())
        delayed.reversed().forEach { it() }
        assertEquals(listOf("old closeCallAudio 10/1", "old revokeCallAudio 10/1"), events)
        assertEquals("new", slot.owner(10, 2)?.readStatus(10, 2))
        slot.close(10, 2)
        assertEquals("new closeCallAudio 10/2", events.last())
    }

    @Test fun evenTheSameBinderCannotReturnAnOfferResultFromAnOldRegistration() {
        val events = mutableListOf<String>()
        var registration = 1
        val shared = service("same", events) { registration = 2; "retry" }
        val old = CallAudioBinding(shared) { registration == 1 }
        assertNull(old.readStatus(10, 1))
        assertNull(old.readStatus(10, 1))
        val next = CallAudioBinding(shared) { registration == 2 }
        assertEquals("retry", next.readStatus(10, 2))
        assertEquals(listOf("same callAudioOfferStatus 10/1", "same callAudioOfferStatus 10/2"), events)
    }

    @Test fun reattachedBinderDefersOpeningUntilItsOldSlotIsClosed() {
        val events = mutableListOf<String>()
        val delayed = mutableListOf<() -> Unit>()
        val slot = CallAudioOfferSlot { delayed += it }
        val remote = Any()
        var oldLive = true
        val old = CallAudioBinding(service("old", events), remote) { oldLive }
        val next = CallAudioBinding(service("new", events), remote) { !oldLive }
        assertTrue(slot.attach(10, 1, old))
        oldLive = false
        slot.close(10, 1)
        assertFalse(slot.attach(11, 2, next))
        assertNull(slot.owner(11, 2))
        delayed.single()()
        assertTrue(slot.attach(11, 3, next))
        slot.close(10, 1)
        slot.close(11, 3)
        assertEquals(listOf("old closeCallAudio 10/1", "new closeCallAudio 11/3"), events)
    }

    @Test fun retiredOfferCannotAuthorizeALateBluetoothReplyOrWithdrawItsSuccessor() {
        for (change in listOf("hfp", "redial", "rebind")) {
            var bound = true
            val first = CarWithCallAudio.Offer(1, "lease-a", 4) { bound }
            val next = CarWithCallAudio.Offer(2, "lease-b", 5) { true }
            val current = AtomicReference<CarWithCallAudio.Offer?>(first)
            assertTrue(first.mayStart(current) { true })
            assertFalse(first.mayStart(current) {
                when (change) {
                    "hfp" -> assertTrue(first.retire())
                    "redial" -> current.set(next)
                    "rebind" -> bound = false
                }
                true
            })
            assertFalse(first.mayStart(current) { error("stale offer read SCO") })
            current.set(next)
            first.retire()
            assertFalse(first.retire())
            assertFalse(next.withdrawn)
            assertTrue(next.mayStart(current) { true })
        }
    }

    @Test fun leavingPstnModeDoesNotReportAnIdentityChangeOrMissingGrant() {
        val inCall = android.media.AudioManager.MODE_IN_CALL
        assertEquals("mode_not_in_call", CarWithCallAudio.withdrawalReason(5, shellReady = false, hasLease = false))
        assertEquals("shizuku_unavailable", CarWithCallAudio.withdrawalReason(inCall, shellReady = false, hasLease = false))
        assertEquals("identity_unconfirmed", CarWithCallAudio.withdrawalReason(inCall, shellReady = true, hasLease = false))
        assertEquals("lease_changed", CarWithCallAudio.withdrawalReason(inCall, shellReady = true, hasLease = true))
    }

    @Test fun aRetiredUserServiceCannotBeDiagnosedUsingTheReplacementLease() {
        val inCall = android.media.AudioManager.MODE_IN_CALL
        for (hasLease in listOf(true, false)) {
            assertEquals("user_service_disconnected", CarWithCallAudio.withdrawalReason(inCall,
                shellReady = true, hasLease = hasLease, bound = false, connected = false))
            assertEquals("user_service_rebound", CarWithCallAudio.withdrawalReason(inCall,
                shellReady = true, hasLease = hasLease, bound = false, connected = true))
            assertEquals("shizuku_unavailable", CarWithCallAudio.withdrawalReason(inCall,
                shellReady = false, hasLease = hasLease, bound = false))
            assertEquals("mode_not_in_call", CarWithCallAudio.withdrawalReason(5,
                shellReady = false, hasLease = hasLease, bound = false))
        }
    }

    @Test fun carPlusWechatResumesOnlyAfterRetiringThePreviousGrant() = runTest {
        val broker = Any()
        fun grant(revision: Long) = ShizukuAuthorization.Grant(broker, revision)
        val grants = MutableStateFlow<ShizukuAuthorization.Grant?>(grant(1))
        var armed = true
        val actions = mutableListOf<String>()
        val monitor = launch {
            CarWithCallAudio.watchWechatGrants(grants, { armed }) { expected, live ->
                assertTrue(expected === grants.value)
                val id = expected.revision
                assertTrue(live())
                actions += "start$id"
                try { awaitCancellation() } finally {
                    assertFalse(live())
                    actions += "stop$id"
                }
            }
        }
        testScheduler.runCurrent()
        grants.value = null
        testScheduler.runCurrent()
        grants.value = grant(2)
        testScheduler.runCurrent()
        grants.value = grant(3)
        testScheduler.runCurrent()
        armed = false
        grants.value = grant(4)
        testScheduler.runCurrent()
        monitor.cancelAndJoin()
        assertEquals(listOf("start1", "stop1", "start2", "stop2", "start3", "stop3"), actions)
    }

    @Test fun hfpReturnRequiresTheSameConfirmedPhoneCall() {
        val history = HfpCallHistory()
        assertEquals(false, history.knownReturn("call-a", false))
        assertNull(history.knownReturn("call-a", null))
        history.observe(null)
        assertNull(history.knownReturn("call-a", false))
        history.observe("call-a")
        assertEquals(true, history.knownReturn("call-a", false))
        assertNull(history.knownReturn("call-b", false))
        history.clear()
        assertEquals(false, history.knownReturn("call-b", false))
    }

    @Test fun phoneCallYieldsOnlyToActiveScoOnTheSessionCar() {
        val car = "12:34:56:78:9A:BC"
        val headphones = "12:34:56:78:9A:BD"
        var scoPeer: String? = headphones
        val hasSco: (String) -> Boolean = { it == scoPeer }
        assertFalse(CarWithCallAudio.usesCarHfp(true, car, hasSco))
        scoPeer = car
        assertTrue(CarWithCallAudio.usesCarHfp(true, car, hasSco))
        assertFalse(CarWithCallAudio.usesCarHfp(false, car, hasSco))
        assertFalse(CarWithCallAudio.usesCarHfp(true, null, hasSco))
        scoPeer = null
        assertFalse(CarWithCallAudio.usesCarHfp(true, car, hasSco))
    }

    @Test fun reconnectWaitsForOldPhoneAudioEndpointToClose() = runTest {
        val allowOldEndpointClose = CompletableDeferred<Unit>()
        var oldEndpointOpen = false
        var replacementStarted = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            CarWithCallAudio.withArmedMonitor({ true }) {
                oldEndpointOpen = true
                allowOldEndpointClose.await()
                oldEndpointOpen = false
            }
        }
        val replacement = launch(start = CoroutineStart.UNDISPATCHED) {
            CarWithCallAudio.withArmedMonitor({ true }) {
                assertFalse(oldEndpointOpen)
                replacementStarted = true
            }
        }
        assertFalse(replacementStarted)
        allowOldEndpointClose.complete(Unit)
        replacement.join()
        assertTrue(replacementStarted)
    }

    @Test fun replacementRetiredWhileWaitingDoesNotOpenPhoneAudio() = runTest {
        val allowOldEndpointClose = CompletableDeferred<Unit>()
        var replacementCurrent = true
        var replacementStarted = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            CarWithCallAudio.withArmedMonitor({ true }) { allowOldEndpointClose.await() }
        }
        val replacement = launch(start = CoroutineStart.UNDISPATCHED) {
            CarWithCallAudio.withArmedMonitor({ replacementCurrent }) { replacementStarted = true }
        }
        replacementCurrent = false
        allowOldEndpointClose.complete(Unit)
        replacement.join()
        assertFalse(replacementStarted)
    }

    @Test fun advertisedPhoneRateTakesPriorityOverTheCarRtpRate() {
        val rates = CallAudioRates(24_000, setOf(8_000, 16_000))
        assertEquals(16_000, rates.currentRate)
        assertTrue(rates.retry(2))
        assertEquals(24_000, rates.currentRate)
    }

    @Test fun supportedCarRateRemainsPreferredForThePhone() {
        val rates = CallAudioRates(24_000, setOf(16_000, 24_000, 48_000))
        assertEquals(24_000, rates.currentRate)
        assertTrue(rates.retry(2))
        assertEquals(16_000, rates.currentRate)
    }

    @Test fun readyFailureAdvancesFromTheRateThatActuallyOpened() {
        val rates = CallAudioRates(24_000)
        assertEquals(24_000, rates.currentRate)
        rates.advance() // Opening the preferred rate failed before an offer.
        assertEquals(16_000, rates.currentRate)
        assertTrue(rates.retry(2))
        assertEquals(48_000, rates.currentRate)
        assertTrue(rates.retry(2))
        assertEquals(44_100, rates.currentRate)
        assertFalse(rates.retry(2))
        assertNull(rates.currentRate)
    }

    @Test fun streamRetryKeepsRateAndIsIndependentOfRateFallback() {
        val rates = CallAudioRates(16_000)
        assertTrue(rates.retry(1))
        assertEquals(16_000, rates.currentRate)
        assertTrue(rates.retry(2))
        assertEquals(24_000, rates.currentRate)
        assertFalse(rates.retry(1))
        assertEquals(24_000, rates.currentRate)
    }

    @Test fun scoDisconnectionReopensExhaustedAirPlayRatesOnlyOnceForTheSameCall() {
        val rates = CallAudioRates(24_000)
        repeat(4) { rates.advance() }
        assertNull(rates.currentRate)
        assertTrue(rates.retryAfterHfp())
        assertEquals(24_000, rates.currentRate)
        repeat(4) { rates.advance() }
        assertFalse(rates.retryAfterHfp())
        assertNull(rates.currentRate)
    }

    @Test fun terminalRejectionRacingScoStillUsesTheOnlyHfpReturnRetry() {
        val rates = CallAudioRates(24_000)
        rates.completeOffer(3, withdrawn = true)
        assertFalse(rates.canOffer)
        rates.resumeAfterHfp()
        assertTrue(rates.canOffer)

        rates.completeOffer(3, withdrawn = false)
        rates.resumeAfterHfp()
        assertFalse(rates.canOffer)
    }

    @Test fun offerWithdrawnByScoDoesNotConsumeTheCurrentPhoneRate() {
        val rates = CallAudioRates(24_000)
        rates.completeOffer(4, withdrawn = true)
        rates.resumeAfterHfp()
        assertTrue(rates.canOffer)
        assertEquals(24_000, rates.currentRate)
    }

    @Test fun unexpectedEndBeforeSetupCanRetrySameRateOnlyOnce() {
        val rates = CallAudioRates(24_000)
        rates.completeOffer(4, withdrawn = false)
        assertTrue(rates.canOffer)
        assertEquals(24_000, rates.currentRate)
        rates.completeOffer(4, withdrawn = false)
        assertFalse(rates.canOffer)
    }

    @Test fun samsungBeforeReadyRouteLossSharesTheExistingStreamRetryWithoutAdvancingRate() {
        for (reason in listOf("samsung_route_lost_before_ready", "samsung_fallback_timeout")) {
            val end = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=$reason")
            assertEquals(CallAudioOfferEnd.RETRY_MONO, end)
            val rates = CallAudioRates(16_000)
            rates.completeOffer(2, withdrawn = true, end)
            rates.completeOffer(2, withdrawn = false, end)
            assertTrue(rates.canOffer)
            assertEquals(16_000, rates.currentRate)
            rates.completeOffer(1, withdrawn = false)
            assertFalse(rates.canOffer)

            val rejected = CallAudioRates(16_000)
            rejected.completeOffer(3, withdrawn = false, end)
            assertFalse(rejected.canOffer)
        }
    }

    @Test fun firstSamsungMonoBudgetAndFinalRouteFailureHaveDifferentRetryCosts() {
        val plan = SamsungUplink(0)
        assertFalse(plan.monoRetried)
        fun end(reason: String) = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=${plan.endReason(reason)}")
        val timeout = end("samsung_start_budget")
        assertEquals(CallAudioOfferEnd.RETRY_MONO, timeout)
        val truncated = CallAudioRates(16_000)
        truncated.completeOffer(2, withdrawn = false, timeout)
        assertTrue(truncated.canOffer)
        assertEquals(16_000, truncated.currentRate)
        truncated.completeOffer(2, withdrawn = false, timeout)
        assertFalse(truncated.canOffer)

        val unconfirmed = end("samsung_route_unconfirmed")
        assertEquals(CallAudioOfferEnd.OTHER, unconfirmed)
        val failed = CallAudioRates(16_000)
        failed.completeOffer(2, withdrawn = false, unconfirmed)
        assertEquals(24_000, failed.currentRate)
        assertTrue(failed.retry(1))
    }

    @Test fun samsungWriteTimeoutAfterReadyUsesOnlyTheNormalStreamRetry() {
        val end = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=samsung_mono_write_timeout")
        assertEquals(CallAudioOfferEnd.OTHER, end)
        val rates = CallAudioRates(24_000)
        rates.completeOffer(1, withdrawn = false, end)
        assertTrue(rates.canOffer)
        assertEquals(24_000, rates.currentRate)
        rates.completeOffer(1, withdrawn = false, end)
        assertFalse(rates.canOffer)
    }

    @Test fun samsungSpentMonoFallbackKeepsTheNormalRateAdvanceAndHfpWithdrawal() {
        for (reason in listOf("samsung_mono_retry_route_lost", "samsung_mono_retry_not_ready", "samsung_mono_retry_ineligible",
            "samsung_mono_retry_timeout", "samsung_mono_retry_unconfirmed")) {
            val end = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=$reason")
            assertEquals(CallAudioOfferEnd.MONO_SPENT, end)
            for (result in listOf(1, 2, 4)) {
                val rates = CallAudioRates(16_000)
                rates.completeOffer(result, withdrawn = true, end)
                assertEquals(16_000, rates.currentRate)
                rates.completeOffer(result, withdrawn = false, end)
                assertEquals(24_000, rates.currentRate)
                assertTrue(rates.retry(1))
            }
            val rejected = CallAudioRates(16_000)
            rejected.completeOffer(3, withdrawn = false, end)
            assertFalse(rejected.canOffer)
        }
    }

    @Test fun scopedIdentityRevocationDoesNotSpendStreamRetryBeforeMonitorObservesNewLease() {
        val rates = CallAudioRates(24_000)
        for (endpoint in listOf("identity_revoked_precise_state_changed", "identity_lost_telecom_query_unavailable",
            "call_no_longer_eligible")) {
            val end = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=$endpoint")
            rates.completeOffer(1, withdrawn = false, end)
            assertTrue(rates.canOffer)
        }
        val failure = CallAudioOfferEnd.fromStatus("identity=telecom_confirmed endpoint=downlink_read_-3")
        rates.completeOffer(1, withdrawn = false, failure)
        assertTrue(rates.canOffer)
        rates.completeOffer(1, withdrawn = false, failure)
        assertFalse(rates.canOffer)
    }
}
