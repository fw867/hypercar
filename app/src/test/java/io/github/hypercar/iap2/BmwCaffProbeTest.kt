package io.github.hypercar.iap2

import io.github.hypercar.bluetooth.BtProfiles
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class BmwCaffProbeTest {
    @Test fun id6RetargetResetsTheSingleShotEvenWhenReturningToTheSameCar() {
        val rounds = Id6CaffProbeRounds(281)
        val first = checkNotNull(rounds.select(12))
        first.poll("A", 0, false)
        assertTrue(first.due("A", 3_000))
        assertSame(first, rounds.select(12))

        val next = checkNotNull(rounds.select(13))
        assertTrue(first.cancelled)
        assertFalse(next.due("B", 3_100))
        assertFalse(next.due("B", 6_099))
        assertTrue(next.due("B", 6_100))

        val returned = checkNotNull(rounds.select(14))
        assertTrue(next.cancelled)
        assertNull(rounds.select(13))
        assertFalse(returned.due("A", 6_200))
        assertTrue(returned.due("A", 9_200))
        assertTrue(rounds.close())
        assertTrue(returned.cancelled)
        assertNull(rounds.select(15))
    }

    private fun BmwCaffProbe.due(peer: String?, now: Long) = poll(peer, now, false) == BmwCaffProbe.Decision.DIAL
    private val wait = BmwCaffProbe.Decision.WAIT
    private val extended = BmwCaffProbe.Decision.ENTER_CTRL_GRACE
    private val dial = BmwCaffProbe.Decision.DIAL
    private val checkOnline = BmwCaffProbe.Decision.CHECK_ONLINE
    private val hfpOnly = true to false
    private val online = Id85UuidQuery.Mode.ONLINE

    private val carCtrl = BmwCaffProbe.OfflineCtrl("BMW", "car", 12L, 1L, 2L, 3L)
    private val disconnected = false to false

    private fun Id85UuidQuery.confirmCaff() {
        assertTrue(arm())
        report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertEquals("present", await(2500, { true }) { true })
    }

    private fun offlineProbe() = BmwCaffProbe(31, id85Reconnect = true).apply {
        assertFalse(offlineDue(carCtrl, 0))
        assertEquals(wait, poll(null, 0, true))
        assertTrue(offlineDue(carCtrl, 15_000))
    }

    private fun waitingOnline() = BmwCaffProbe(33, id85Reconnect = true).apply {
        assertEquals(extended, poll("BMW", 0, true, freshOnline = true))
        assertEquals(wait, poll("BMW", 14_999, true, freshOnline = true))
        assertEquals(checkOnline, poll("BMW", 15_000, true, freshOnline = true))
        assertFalse(attempted)
    }

    @Test fun localSdpIsSharedAcrossAudioStatesAndCannotAuthorizeTheRemoteDial() {
        val p = offlineProbe()
        val old = checkNotNull(p.startOfflineQuery(disconnected))
        assertTrue(p.claimLocalSdp(old))
        assertFalse(p.claimLocalSdp(old))
        assertFalse(old.armed)
        assertFalse(p.attempted)
        assertFalse(p.claimReconnectDial(old, "present", disconnected))

        // HFP comes back while registering the local services, before fetchUuidsWithSdp.
        assertTrue(p.classicResumed())
        p.finishReconnectQuery(old)
        assertEquals(extended, p.poll("BMW", 15_100, true, freshOnline = true))
        assertEquals(checkOnline, p.poll("BMW", 18_100, true, freshOnline = true))
        val fresh = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertFalse(p.claimLocalSdp(fresh))
        fresh.confirmCaff()
        p.finishReconnectQuery(fresh)
        assertTrue(p.claimReconnectDial(fresh, "present", hfpOnly))
        assertFalse(p.claimReconnectDial(fresh, "present", hfpOnly))
    }

    @Test fun onlyTheCurrentUnarmedReconnectQueryCanRepublishLocalServices() {
        val first = BmwCaffProbe(1, id85FirstPair = true)
        first.poll("BMW", 0, false)
        assertEquals(dial, first.poll("BMW", 3_000, false))
        assertFalse(first.claimLocalSdp(checkNotNull(first.newUuidQuery())))

        for (state in listOf("foreign", "armed", "invalidated", "cancelled", "retired")) {
            val p = waitingOnline()
            val q = checkNotNull(p.startOnlineQuery(hfpOnly))
            when (state) {
                "armed" -> assertTrue(q.arm())
                "invalidated" -> q.invalidate()
                "cancelled" -> p.cancel()
                "retired" -> p.finishReconnectQuery(q)
            }
            assertFalse(p.claimLocalSdp(if (state == "foreign") Id85UuidQuery(1, online) else q))
            if (state == "foreign") assertTrue(p.claimLocalSdp(q))
            assertFalse(p.attempted)
        }
    }

    @Test fun preemptedLocalRegistrationDoesNotSpendAnUnsentQueryOrRepeatOnRetry() {
        val p = waitingOnline()
        val q = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertTrue(p.claimLocalSdp(q))
        p.finishReconnectQuery(q)
        assertEquals(checkOnline, p.poll("BMW", 18_000, true, freshOnline = true))
        val retry = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertFalse(p.claimLocalSdp(retry))
        assertTrue(retry.arm())
        p.finishReconnectQuery(retry)
        assertFalse(p.claimReconnectDial(retry, "present", hfpOnly))
        assertFalse(p.attempted)
    }

    @Test fun stagedInboundKeepsItsOriginalAttemptAndSelectionEvenWhenTheSameCarReturns() {
        val p = waitingOnline()
        val selection = RfcommCarSelection(5, "BMW")
        val arrived = RfcommStamp(p.attempt, 15_005)
        val query = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertNull(p.stagedArrival(arrived, selection, "BMW", "BMW"))
        assertTrue(p.claimLocalSdp(query))
        assertNull(p.stagedArrival(arrived.copy(attempt = 0), selection, "BMW", "BMW"))
        assertNull(p.stagedArrival(arrived.copy(attempt = p.attempt + 1), selection, "BMW", "BMW"))
        assertNull(p.stagedArrival(arrived, selection, "BMW", "other"))
        assertTrue(p.classicChanged(hfp = true, connected = false))
        val stamp = checkNotNull(p.stagedArrival(arrived, selection, "BMW", "BMW"))
        assertTrue(selection.admits(stamp, "BMW"))
        assertFalse(selection.copy(generation = 7).admits(stamp, "BMW"))
        p.cancel()
        assertNull(p.stagedArrival(arrived, selection, "BMW", "BMW"))
        assertFalse(query.arm())
        assertFalse(p.attempted)
    }

    @Test fun rejectedOrRetiredInboundDoesNotDiscardTheCarQueuedOnARollbackServer() {
        val p = waitingOnline()
        val selection = RfcommCarSelection(5, "BMW")
        val queued = RfcommStamp(p.attempt, 15_014)
        val regular = RfcommStamp(p.attempt, 15_010, selection.generation)
        val query = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertTrue(p.claimLocalSdp(query))

        // A non-target peer interrupts registration but never wins admission.
        val rejected = regular.takeIf { selection.admits(it, "other") }
        for (prior in listOf(rejected, regular.copy(attempt = p.attempt - 1), regular.copy(carSelection = 4))) {
            assertEquals(queued.copy(carSelection = 5), p.stagedArrival(queued, selection, "BMW", "bmw", prior))
        }
        assertNull(p.stagedArrival(queued, selection, "BMW", "BMW", regular))
        assertFalse(p.attempted)
    }

    @Test fun losingCtrlDuringLocalPublicationNeverFallsThroughToTheCachedUuidDial() {
        for (started in listOf(false, true)) checkInterruptedPublication(started)
    }

    private fun checkInterruptedPublication(started: Boolean) {
        val p = waitingOnline()
        val q = checkNotNull(p.startOnlineQuery(hfpOnly))
        if (started) assertTrue(p.claimLocalSdp(q))
        p.finishReconnectQuery(q)
        assertEquals(wait, p.poll("BMW", 15_300, false))
        assertEquals(wait, p.poll("BMW", 18_000, false))
        assertFalse(p.attempted)
        assertEquals(checkOnline, p.poll("BMW", 18_300, true, freshOnline = true))
        val retry = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertEquals(!started, p.claimLocalSdp(retry))
        assertFalse(p.claimLocalSdp(retry))
        retry.confirmCaff()
        p.finishReconnectQuery(retry)
        assertTrue(p.claimReconnectDial(retry, "present", hfpOnly))
        assertFalse(p.claimReconnectDial(retry, "present", hfpOnly))
    }

    @Test fun arrivalWhileCheckingReadinessPreventsTheFinalDial() {
        for (event in listOf("ctrl", "inbound")) checkArrivalDuringReadiness(event)
    }

    private fun checkArrivalDuringReadiness(event: String) {
        val p = waitingOnline()
        val q = checkNotNull(p.startOnlineQuery(hfpOnly))
        q.confirmCaff()
        p.finishReconnectQuery(q)
        assertTrue(p.claimReconnectDial(q, "present", hfpOnly))
        var pending: String? = null
        var closes = 0
        assertTrue(p.attach { closes++ })
        val gate = BmwCaffProbe.ReconnectCheck({ true }, { true }, false) { pending == "ctrl" }
        val connected = p.connectId85({ true }, {
            gate.mayStart({ pending == "inbound" }) {
                pending = event
                true
            }
        }) { fail("outbound while $event is being processed") }
        assertFalse(connected)
        assertEquals(1, closes)
    }

    @Test fun onlyPairedMguWaitingForCtrlUsesOnlineConfirmation() {
        for (profile in listOf("bmw_id85", "bmw_id6", "bmw_id9", "motorcycle", "generic"))
            for (compatibility in listOf(false, true)) for (paired in listOf(false, true))
                assertEquals(profile == "bmw_id85" && !compatibility && paired,
                    BmwCaffProbe.isPairedMgu(profile, compatibility, paired))
        for (p in listOf(BmwCaffProbe(33), BmwCaffProbe(33, id85FirstPair = true))) {
            p.poll("BMW", 0, true, freshOnline = true)
            assertEquals(dial, p.poll("BMW", 15_000, true, freshOnline = true))
            assertNull(p.startOnlineQuery(hfpOnly))
        }
        val normal = BmwCaffProbe(33, id85Reconnect = true)
        normal.poll("BMW", 0, false)
        assertEquals(dial, normal.poll("BMW", 3000, false, freshOnline = true))
        assertNull(normal.startOnlineQuery(hfpOnly))
        val invited = BmwCaffProbe(33, id85Reconnect = true)
        invited.poll("BMW", 0, true, freshOnline = true)
        invited.cancel()
        assertEquals(wait, invited.poll("BMW", 15_000, true, freshOnline = true))
        assertNull(invited.startOnlineQuery(hfpOnly))
    }

    @Test fun oneConfirmedAudioProfileIsSufficientOnlyForOnlineProbing() {
        assertEquals(hfpOnly, BtProfiles.classicSample(true, null, allowPartialOnline = true))
        assertEquals(false to true, BtProfiles.classicSample(null, true, allowPartialOnline = true))
        assertNull(BtProfiles.classicSample(null, true, allowPartialOnline = false))
        assertNull(BtProfiles.classicSample(true, null, allowPartialOnline = false))
        for (partial in listOf(true, false)) {
            assertNull(BtProfiles.classicSample(null, false, partial))
            assertNull(BtProfiles.classicSample(false, null, partial))
            assertNull(BtProfiles.classicSample(null, null, partial))
            assertEquals(disconnected, BtProfiles.classicSample(false, false, partial))
        }
    }

    @Test fun pendingInboundOrCtrlWinsAfterOnlineSdpAndBeforeSocketConnect() {
        for (pending in listOf("ctrl", "inbound")) for (beforeClaim in listOf(true, false)) {
            val p = waitingOnline()
            val q = checkNotNull(p.startOnlineQuery(hfpOnly))
            q.confirmCaff()
            p.finishReconnectQuery(q)
            var accepting = beforeClaim
            val gate = BmwCaffProbe.ReconnectCheck({ true }, { true }, false) { accepting && pending == "ctrl" }
            fun available() = gate.mayStart({ accepting && pending == "inbound" }) { true }
            assertEquals(!beforeClaim, p.claimReconnectDial(q, "present", hfpOnly, ::available))
            if (!beforeClaim) {
                assertTrue(p.attach {})
                accepting = true
                assertFalse(p.connectId85({ true }, ::available) { fail("outbound during accept") })
            }
            assertFalse(p.offlineDue(carCtrl, 17_000))
            assertEquals(wait, p.poll("BMW", 60_000, true, freshOnline = true))
        }
    }

    @Test fun profileReturnDuringOfflineFetchRequiresIndependentOnlineProofAfterInboundGrace() {
        val p = offlineProbe()
        val old = checkNotNull(p.startOfflineQuery(disconnected))
        assertTrue(old.arm())
        assertTrue(p.classicResumed())
        p.finishReconnectQuery(old)
        assertEquals(extended, p.poll("BMW", 15_100, true, freshOnline = true))
        assertEquals(wait, p.poll("BMW", 18_099, true, freshOnline = true))
        assertEquals(checkOnline, p.poll("BMW", 18_100, true, freshOnline = true))
        val fresh = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertTrue(fresh.arm())
        old.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        p.finishReconnectQuery(old)
        assertFalse(p.claimReconnectDial(old, "present", disconnected))
        assertFalse(p.classicResumed())
        fresh.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        val result = fresh.await(2500, { true }) { true }
        p.finishReconnectQuery(fresh)
        assertTrue(p.claimReconnectDial(fresh, result, hfpOnly))
        assertFalse(p.claimReconnectDial(fresh, result, hfpOnly))
        assertFalse(p.offlineDue(carCtrl, 60_000))
        assertFalse(p.claimReconnectDial(old, "present", disconnected))
    }

    @Test fun onlineDisconnectDoesNotSpendTheDialOrLetLateCaffOverrideTheOfflineQuery() {
        val p = waitingOnline()
        assertNull(p.startOnlineQuery(null))
        assertNull(p.startOnlineQuery(disconnected))
        val q = checkNotNull(p.startOnlineQuery(true to true))
        assertTrue(q.arm())
        assertFalse(p.classicChanged(hfp = true, connected = false))
        assertTrue(p.classicChanged(hfp = false, connected = false))
        assertFalse(p.classicResumed())
        assertTrue(q.invalidated)
        p.finishReconnectQuery(q)
        assertFalse(p.reconnectQueriesExhausted())
        assertFalse(p.claimReconnectDial(q, "present", hfpOnly))
        assertFalse(p.attempted)
        assertFalse(p.offlineDue(carCtrl, 16_000))
        assertTrue(p.offlineDue(carCtrl, 31_000))
        val offline = checkNotNull(p.startOfflineQuery(disconnected))
        offline.confirmCaff()
        q.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        p.finishReconnectQuery(q)
        assertFalse(p.reconnectQueriesExhausted())
        p.finishReconnectQuery(offline)
        assertTrue(p.reconnectQueriesExhausted())
        assertFalse(p.claimReconnectDial(q, "present", hfpOnly))
        assertTrue(p.claimReconnectDial(offline, "present", disconnected))
        assertEquals(wait, p.poll("BMW", 90_000, true, freshOnline = true))
    }

    @Test fun classicReconnectWakesOnlyTheOfflineQueryAndPreservesNormalGrace() {
        for (whenOnline in listOf("waiting", "reading-cache", "socket")) {
            val p = offlineProbe()
            val query = checkNotNull(p.startOfflineQuery(disconnected))
            assertTrue(query.arm())
            if (whenOnline == "waiting") p.classicResumed()
            else query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
            val result = query.await(2500, { true }) {
                if (whenOnline == "reading-cache") p.classicResumed()
                true
            }
            if (whenOnline == "socket") {
                assertEquals("present", result)
                query.close()
                p.classicResumed()
            } else assertEquals("cancelled", result)
            // A second disconnect cannot revive the earlier CAFF result.
            assertFalse(p.claimReconnectDial(query, "present", disconnected))
            p.finishReconnectQuery(query)
            assertFalse(p.offlineDue(carCtrl, 18_000))
            assertFalse(p.attempted)
            assertFalse(p.finished)
            assertEquals(extended, p.poll("BMW", 18_100, true))
            assertEquals(wait, p.poll("BMW", 21_099, true))
            assertEquals(checkOnline, p.poll("BMW", 21_100, true, freshOnline = true))
            val resumed = checkNotNull(p.startOnlineQuery(hfpOnly))
            query.classicResumed()
            resumed.confirmCaff()
            p.finishReconnectQuery(resumed)
            assertTrue(p.claimReconnectDial(resumed, "present", hfpOnly))
        }
    }

    @Test fun interruptedRegistrationDoesNotConsumeTheOnlySdpOrAffectTheNextQuery() {
        val p = offlineProbe()
        val old = checkNotNull(p.startOfflineQuery(disconnected))
        old.classicResumed()
        assertFalse(old.arm())
        p.finishReconnectQuery(old)
        assertFalse(p.offlineDue(carCtrl, 17_999))
        assertTrue(p.offlineDue(carCtrl, 18_000))
        val next = checkNotNull(p.startOfflineQuery(disconnected))
        old.classicResumed()
        p.finishReconnectQuery(old)
        next.confirmCaff()
        assertTrue(p.claimReconnectDial(next, "present", disconnected))
        assertFalse(p.classicResumed()) // An admitted dial can itself bring audio online.
        assertFalse(next.invalidated)
        assertTrue(p.attach {})
        assertTrue(p.connectId85({ true }) {})
        assertTrue(p.promote())
    }

    @Test fun pendingCtrlOrBluetoothAcceptAtDispatchDoesNotReserveAnOfflineDial() {
        for (pending in listOf("ctrl", "inbound", "neither")) {
            val p = offlineProbe()
            val query = checkNotNull(p.startOfflineQuery(disconnected))
            query.confirmCaff()
            val gate = BmwCaffProbe.ReconnectCheck({ true }, { true }, true) { pending == "ctrl" }
            val claimed = p.claimReconnectDial(query, "present", disconnected) {
                gate.mayStart({ pending == "inbound" }) { true }
            }
            assertEquals(pending == "neither", claimed)
            assertEquals(claimed, p.attempted)
            assertFalse(p.offlineDue(carCtrl, 31_000))
        }
        // An accept can become a published invite between the two reads.
        var invited = false
        val gate = BmwCaffProbe.ReconnectCheck({ true }, { true }, false) { invited = true; false }
        assertFalse(gate.mayStart({ false }) { !invited })
    }

    @Test fun acceptedSocketBetweenClaimAndConnectPreventsDialButDoesNotRetireConnectedSocket() {
        for (acceptedBeforeConnect in listOf(true, false)) {
            val p = offlineProbe()
            val query = checkNotNull(p.startOfflineQuery(disconnected))
            query.confirmCaff()
            assertTrue(p.claimReconnectDial(query, "present", disconnected))
            var closes = 0
            assertTrue(p.attach { closes++ })
            var accepting = acceptedBeforeConnect
            var dials = 0
            assertEquals(!acceptedBeforeConnect, p.connectId85({ true }, { !accepting }) {
                dials++
                accepting = true // A new TCP client alone is not yet a confirmed invitation.
            })
            assertEquals(if (acceptedBeforeConnect) 0 else 1, dials)
            assertEquals(if (acceptedBeforeConnect) 1 else 0, closes)
            if (!acceptedBeforeConnect) assertTrue(p.promote())
        }
    }

    @Test fun ctrlStartsReadingDuringLastTargetCheck() {
        val p = offlineProbe()
        val q = checkNotNull(p.startOfflineQuery(disconnected))
        q.confirmCaff()
        assertTrue(p.claimReconnectDial(q, "present", disconnected))
        var accepting = false
        var closed = 0
        assertTrue(p.attach { closed++ })
        assertFalse(p.connectId85({ accepting = true; true }, { !accepting }) { fail("late outbound") })
        assertEquals(1, closed)
        p.cancel()
        assertEquals(1, closed)
    }

    @Test fun offlineSdpRequiresOneUninterruptedVerifiedId85ReconnectWindow() {
        for (p in listOf(BmwCaffProbe(1), BmwCaffProbe(2, id85FirstPair = true))) {
            assertFalse(p.offlineDue(carCtrl, 0))
            assertFalse(p.offlineDue(carCtrl, 30_000))
            assertNull(p.startOfflineQuery(disconnected))
        }
        for (replacement in listOf(null, carCtrl.copy(peer = "other"), carCtrl.copy(ssid = "other"),
            carCtrl.copy(network = 13L), carCtrl.copy(listener = 2L), carCtrl.copy(proof = 3L),
            carCtrl.copy(acceptGeneration = 4L))) {
            val p = BmwCaffProbe(3, id85Reconnect = true)
            assertFalse(p.offlineDue(carCtrl, 0))
            assertFalse(p.offlineDue(carCtrl, 14_999))
            assertNull(p.startOfflineQuery(disconnected))
            assertFalse(p.offlineDue(replacement, 15_000))
            val current = replacement ?: carCtrl
            assertFalse(p.offlineDue(current, 15_001))
            assertFalse(p.offlineDue(current, 29_999))
            assertTrue(p.offlineDue(current, 30_001))
            for (audio in listOf(null, true to false, false to true, true to true))
                assertNull(p.startOfflineQuery(audio))
            val query = checkNotNull(p.startOfflineQuery(disconnected))
            assertTrue(query.requireReport)
            assertNull(p.startOfflineQuery(disconnected))
            assertFalse(p.offlineDue(current, 99_000))
            assertTrue(query.arm())
            p.finishReconnectQuery(query)
            assertFalse(p.claimReconnectDial(query, "timeout", disconnected))
            // Losing the extra SDP opportunity cannot suppress an ordinary inbound or online round.
            assertFalse(p.finished)
            assertFalse(p.attempted)
            assertEquals(extended, p.poll("BMW", 100_000, true))
            assertEquals(checkOnline, p.poll("BMW", 115_000, true, freshOnline = true))
        }
    }

    @Test fun offlineSdpDoesNotTrustOldCacheOrAnUnconfirmedBroadcast() {
        val caff = listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID)
        fun response(report: Boolean, uuids: List<java.util.UUID>?, cached: Boolean): String {
            var now = 0L
            val q = Id85UuidQuery(1, Id85UuidQuery.Mode.OFFLINE) { now }
            q.report(caff) // before this query was armed
            assertTrue(q.arm())
            if (report) q.report(uuids) else now = 2500
            return q.await(2500, { true }) { now = 2500; cached }
        }
        assertEquals("timeout", response(false, null, true))
        assertEquals("absent", response(true, emptyList(), true))
        assertEquals("unconfirmed", response(true, caff, false))
        assertEquals("present", response(true, caff, true))
    }

    @Test fun offlineSdpHonorsTheDeadlineAndDoesNotLetAnOldPositiveMaskANegative() {
        for (arrival in listOf(2_500L, 2_501L)) {
            var now = 0L
            val q = Id85UuidQuery(1, Id85UuidQuery.Mode.OFFLINE) { now }
            assertTrue(q.arm())
            now = arrival
            q.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
            assertEquals(if (arrival == 2_500L) "present" else "timeout", q.await(2500, { true }) { true })
        }
        val q = Id85UuidQuery(1, Id85UuidQuery.Mode.OFFLINE) { 0L }
        assertTrue(q.arm())
        q.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        q.report(emptyList())
        assertEquals("absent", q.await(2500, { true }) { true })

        val changed = Id85UuidQuery(1, Id85UuidQuery.Mode.OFFLINE) { 0L }
        assertTrue(changed.arm())
        changed.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertEquals("absent", changed.await(2500, { true }) {
            changed.report(emptyList()) // the cache read is still in flight
            true
        })
    }

    @Test fun profileOnlineAfterOfflineSdpKeepsTheOrdinaryInboundGrace() {
        val p = BmwCaffProbe(5, id85Reconnect = true)
        assertFalse(p.offlineDue(carCtrl, 0L))
        assertEquals(wait, p.poll(null, 0L, true))
        assertTrue(p.offlineDue(carCtrl, 15_000L))
        val q = checkNotNull(p.startOfflineQuery(disconnected))
        q.confirmCaff()
        p.finishReconnectQuery(q)
        assertFalse(p.claimReconnectDial(q, "present", true to false))
        assertFalse(p.attempted)
        assertEquals(extended, p.poll("BMW", 15_100L, true))
        assertTrue(q.invalidated)
        assertEquals(wait, p.poll("BMW", 18_099L, true))
        assertEquals(checkOnline, p.poll("BMW", 18_100L, true, freshOnline = true))
        assertFalse(p.claimReconnectDial(q, "present", disconnected))
    }

    @Test fun retiredOfflineResultCannotSpendAnotherAttemptsDial() {
        fun waiting(attempt: Long) = BmwCaffProbe(attempt, id85Reconnect = true).apply {
            assertFalse(offlineDue(carCtrl, 0))
            assertTrue(offlineDue(carCtrl, 15_000))
        }
        val old = waiting(6)
        val first = checkNotNull(old.startOfflineQuery(disconnected))
        assertTrue(first.arm())
        old.cancel()
        val next = waiting(7)
        val second = checkNotNull(next.startOfflineQuery(disconnected))
        first.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertEquals("cancelled", first.await(2500, { true }) { true })
        assertFalse(next.claimReconnectDial(first, "present", disconnected))
        assertFalse(next.attempted)
        second.confirmCaff()
        assertTrue(next.claimReconnectDial(second, "present", disconnected))
    }

    @Test fun offlineCaffUsesTheSameSingleDialAndInboundPriorityAsAnOnlineProbe() {
        for (retire in listOf("before-sdp", "during-sdp", "ctrl", "inbound", "promotion", "none")) {
            val p = BmwCaffProbe(4, id85Reconnect = true)
            assertFalse(p.offlineDue(carCtrl, 0))
            assertTrue(p.offlineDue(carCtrl, 15_000))
            if (retire == "before-sdp") {
                p.cancel()
                assertNull(p.startOfflineQuery(disconnected))
                continue
            }
            val q = checkNotNull(p.startOfflineQuery(disconnected))
            if (retire == "during-sdp") {
                p.cancel()
                assertFalse(q.arm())
                assertFalse(p.claimReconnectDial(q, "present", disconnected))
                continue
            }
            q.confirmCaff()
            assertTrue(p.claimReconnectDial(q, "present", disconnected))
            assertFalse(p.claimReconnectDial(q, "present", disconnected))
            assertEquals(wait, p.poll("BMW", 30_000, true))
            var closes = 0
            var connects = 0
            assertTrue(p.attach { closes++ })
            val connected = p.connectId85({ retire != "ctrl" }) {
                connects++
                if (retire == "inbound") p.cancel()
            }
            assertEquals(retire == "none" || retire == "promotion", connected)
            assertFalse(p.connectId85({ true }) { fail("duplicate dial") })
            assertEquals(retire == "none", p.promote { retire != "promotion" })
            assertEquals(if (retire == "ctrl") 0 else 1, connects)
            assertEquals(if (retire == "none") 0 else 1, closes)
        }
    }

    private fun readyProbe(firstPair: Boolean = false, reconnect: Boolean = false) =
        BmwCaffProbe(314, id85FirstPair = firstPair, id85Reconnect = reconnect).apply {
            assertEquals(wait, poll("BMW", 0, false))
            assertEquals(wait, poll("BMW", 2_999, false))
            assertEquals(dial, poll("BMW", 3_000, false))
        }

    @Test fun onlyUnpairedId85WithoutReceiverCredentialsCanConfirmQuickAbsence() {
        for (profile in listOf("bmw_id85", "bmw_id9", "bmw_id6", "generic"))
            for (compatibility in listOf(false, true))
                for (paired in listOf(false, true))
                    for (credential in listOf(false, true))
                        assertEquals(profile == "bmw_id85" && !compatibility && !paired && !credential,
                            BmwCaffProbe.isId85FirstPair(profile, compatibility, paired, credential))
    }

    @Test fun firstPairRechecksCacheAfterQuickAbsenceWithAnIndependentWait() {
        val probe = readyProbe(true)
        val original = probe.sdpDone
        var now = 0L
        var reads = 0
        val service = probe.resolveService(false, false, { true }, { ++reads == 2 },
            nowMs = { now }, onQuickAbsent = { assertEquals(21L, it) },
            waitForConfirmation = { latch, delay ->
                assertEquals(1_000L, delay)
                assertNotSame(original, latch)
                original.countDown()
                assertEquals(1L, latch.count)
                true
            }) {
            assertEquals(1, reads)
            now += 21
            "absent"
        }
        assertEquals(BmwCaffProbe.Service("present", "confirmation-cache"), service)
        assertEquals(2, reads)
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach {})
        assertFalse(probe.attach {})
    }

    @Test fun confirmAtMostOnceAndOnlyDialOnCaff() {
        for (elapsed in listOf(22L, 100L, 101L)) for (second in listOf("present", "absent", "unknown", "timeout")) {
            val probe = readyProbe(true)
            var now = 0L
            var fetches = 0
            val service = probe.resolveService(false, false, { true }, { false },
                nowMs = { now }, waitForConfirmation = { _, _ -> true }) { budget ->
                assertEquals(2_500L, budget)
                now += elapsed
                if (++fetches == 1) "absent" else second
            }
            assertEquals(if (elapsed <= 100) 2 else 1, fetches)
            val canDial = elapsed <= 100 && second == "present"
            assertEquals(canDial, probe.recordSdp(service.result == "present"))
            assertEquals(canDial, probe.attach {})
            assertFalse(probe.attach {})
            assertEquals(wait, probe.poll("BMW", 60_000, false))
        }
    }

    @Test fun pairedId85AndOtherFirstResultsNeverDelayOrRepeat() {
        for (firstPair in listOf(true, false)) for (result in listOf("absent", "timeout", "present", "unknown", "not-started")) {
            if (firstPair && result == "absent") continue
            val service = readyProbe(firstPair).resolveService(false, false, { true }, { false },
                nowMs = { 0L }, onQuickAbsent = { error("unexpected confirmation") }) { result }
            assertEquals(BmwCaffProbe.Service(result, "uuid-fetch"), service)
        }
    }

    @Test fun inboundOrInvitationCancelsDelayAndSupersedesBothLateCacheAndLateSdp() {
        for (event in listOf("inbound", "invite", "offline", "cache", "fetch")) {
            val probe = readyProbe(true)
            var current = true
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(false, false, { current }, {
                if (++reads == 2 && event == "cache") probe.cancel()
                !current || probe.cancelled
            }, nowMs = { 0L }, confirmOnline = { event != "offline" },
                waitForConfirmation = { latch, _ ->
                    if (event == "invite") current = false
                    if (event == "inbound") probe.cancel()
                    !latch.await(0, TimeUnit.MILLISECONDS)
                }) {
                if (++fetches == 1) "absent" else {
                    probe.cancel()
                    "present"
                }
            }
            assertEquals("cancelled", service.result)
            assertEquals(if (event in listOf("cache", "fetch")) 2 else 1, reads)
            assertEquals(if (event == "fetch") 2 else 1, fetches)
            assertFalse(probe.recordSdp(service.result == "present"))
            assertFalse(probe.attach {})
        }
    }

    @Test fun matchingDeviceBroadcastCannotAloneAuthorizeDialOrEndSecondQuery() {
        val caff = listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID)
        val probe = readyProbe(true)
        val first = checkNotNull(probe.newUuidQuery())
        assertTrue(first.arm())
        first.report(emptyList())
        val second = checkNotNull(probe.newUuidQuery())
        second.report(caff) // before fetch
        assertTrue(second.arm())
        first.report(caff) // delivered to retired receiver
        assertEquals("cancelled", first.await(1_000, { true }) { error("retired cache read") })
        second.report(caff) // old broadcast delivered to new receiver, cache still negative
        var reads = 0
        val result = second.await(2_500, { true }) {
            when (++reads) {
                1 -> { second.report(emptyList()); false }
                2 -> { second.report(caff); false }
                else -> true
            }
        }
        assertEquals("present", result)
        assertEquals(3, second.notifications)
        assertNull(probe.newUuidQuery())
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach {})
        assertFalse(probe.promote())
        var dials = 0
        assertTrue(probe.connectId85({ true }) { dials++ })
        assertFalse(probe.connectId85({ true }) { dials++ })
        assertEquals(1, dials)
        assertTrue(probe.promote())
    }

    @Test fun singlePresentBeforeCacheWriteWakesAgainWithoutAnotherBroadcastOrFetch() {
        val probe = readyProbe(true)
        var fetches = 0
        var reads = 0
        val lookup = FutureTask {
            probe.resolveService(false, false, { true }, { false },
                nowMs = { 0L }, waitForConfirmation = { _, _ -> true }) {
                val query = checkNotNull(probe.newUuidQuery())
                if (++fetches == 1) "absent" else {
                    assertTrue(query.arm())
                    query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
                    val result = query.await(10_000, { true }) { ++reads == 3 }
                    assertEquals(1, query.notifications)
                    assertEquals(2, query.cacheRechecks)
                    result
                }
            }
        }
        Thread(lookup).apply { isDaemon = true; start() }
        val service = try { lookup.get(2, TimeUnit.SECONDS) } finally { lookup.cancel(true) }
        assertEquals(BmwCaffProbe.Service("present", "confirmation-fetch"), service)
        assertEquals(2, fetches)
        assertTrue(probe.recordSdp(service.result == "present"))
        assertTrue(probe.attach {})
        var dials = 0
        assertTrue(probe.connectId85({ true }) { dials++ })
        assertTrue(probe.promote())
        assertFalse(probe.connectId85({ true }) { dials++ })
        assertEquals(1, dials)
    }

    @Test fun coalescedNegativeDoesNotHidePresentAndCancellationWinsOnCacheRecheck() {
        for (inbound in listOf(true, false)) {
            val probe = readyProbe(true)
            checkNotNull(probe.newUuidQuery())
            val query = checkNotNull(probe.newUuidQuery())
            assertTrue(query.arm())
            query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
            query.report(emptyList())
            var current = true
            var reads = 0
            val result = query.await(2_500, { current }) {
                if (++reads == 1) false else {
                    if (inbound) probe.cancel() else current = false
                    true
                }
            }
            assertEquals(1, query.cacheRechecks)
            assertEquals("cancelled", result)
            assertFalse(probe.recordSdp(result == "present"))
            assertFalse(probe.attach {})
        }
    }

    @Test fun unverifiedCaffAndLateNegativeCannotExtendDeadlineOrStartDial() {
        for (report in listOf(emptyList(), listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))) {
            var now = 0L
            val query = Id85UuidQuery(2) { now }
            query.report(report)
            assertTrue(query.arm())
            query.report(report)
            var reads = 0
            val result = query.await(2_500, { true }) {
                if (++reads == 1) {
                    now = 2_500L
                    query.report(report)
                }
                false
            }
            assertEquals(2, reads)
            assertEquals(1, query.notifications)
            assertEquals(if (report.isEmpty()) "absent" else "unconfirmed", result)
        }
    }

    @Test fun callbackTimeDrivesQuickConfirmationEvenWhenWorkerRunsLate() {
        var now = 0L
        val query = Id85UuidQuery(1) { now }
        query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertTrue(query.arm())
        now = 22
        query.report(emptyList())
        now = 130
        assertEquals("absent", query.await(2_500, { true }) { false })
        assertEquals(22L, query.responseMs)
    }

    @Test fun cancelledQueryCannotWakeNextAttemptForSameCar() {
        val old = readyProbe(true)
        val first = checkNotNull(old.newUuidQuery())
        assertTrue(first.arm())
        val waiting = CountDownLatch(1)
        val result = FutureTask { first.await(10_000, { waiting.countDown(); true }) { error("cancelled") } }
        Thread(result).apply { isDaemon = true; start() }
        assertTrue(waiting.await(2, TimeUnit.SECONDS))
        old.cancel()
        assertEquals("cancelled", result.get(2, TimeUnit.SECONDS))
        val next = readyProbe(true)
        val current = checkNotNull(next.newUuidQuery())
        current.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertTrue(current.arm())
        first.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertEquals("timeout", current.await(20, { true }) { false })
        assertEquals(0, current.notifications)
        assertFalse(old.recordSdp(true))
    }

    @Test fun inboundOrInviteDuringSecondCacheVerificationDiscardsPresentAndNeverAttaches() {
        for (inbound in listOf(true, false)) {
            val probe = readyProbe(true)
            var current = true
            val result = probe.resolveService(false, false, { current }, { false },
                nowMs = { 0L }, waitForConfirmation = { _, _ -> true }) { timeout ->
                val query = checkNotNull(probe.newUuidQuery())
                if (query.round == 1) "absent" else {
                    assertTrue(query.arm())
                    query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
                    query.await(timeout, { current }) {
                        if (inbound) probe.cancel() else current = false
                        true
                    }
                }
            }
            assertEquals(BmwCaffProbe.Service("cancelled", "confirmation-fetch"), result)
            assertFalse(probe.recordSdp(result.result == "present"))
            assertFalse(probe.attach {})
            assertEquals(wait, probe.poll("BMW", 30_000, false))
        }
    }

    @Test fun inboundDuringFinalCheckOrPendingCtrlAckPreventsDialAndPromotion() {
        for (reconnect in listOf(true, false)) for (inbound in listOf(true, false)) {
            val probe = if (reconnect) waitingOnline() else readyProbe(firstPair = true)
            if (reconnect) {
                val query = checkNotNull(probe.startOnlineQuery(hfpOnly))
                query.confirmCaff()
                assertTrue(probe.claimReconnectDial(query, "present", hfpOnly))
            } else assertTrue(probe.recordSdp(true))
            var closed = 0
            assertTrue(probe.attach { closed++ })
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = FutureTask {
                probe.connectId85({
                    checking.countDown()
                    check(release.await(2, TimeUnit.SECONDS))
                    inbound // ctrl ACK pending makes the final eligibility check fail
                }) { fail("outbound connect after inbound or ctrl") }
            }
            Thread(result).apply { isDaemon = true; start() }
            assertTrue(checking.await(2, TimeUnit.SECONDS))
            assertFalse(probe.promote())
            assertFalse(probe.connectId85({ true }) { fail("duplicate dial") })
            if (inbound) probe.cancel()
            release.countDown()
            assertFalse(result.get(2, TimeUnit.SECONDS))
            assertFalse(probe.promote())
            probe.cancel()
            assertEquals(1, closed)
        }
    }

    @Test fun inboundDuringConnectRejectsLateSocketSuccessWithoutBlockingCancel() {
        val probe = readyProbe(true)
        assertTrue(probe.recordSdp(true))
        val closed = CountDownLatch(1)
        assertTrue(probe.attach { closed.countDown() })
        val dialing = CountDownLatch(1)
        val result = FutureTask {
            probe.connectId85({ true }) {
                dialing.countDown()
                check(closed.await(2, TimeUnit.SECONDS))
            }
        }
        Thread(result).apply { isDaemon = true; start() }
        assertTrue(dialing.await(2, TimeUnit.SECONDS))
        assertFalse(probe.promote())
        probe.cancel()
        assertFalse(result.get(2, TimeUnit.SECONDS))
        assertFalse(probe.promote())
    }

    @Test fun serviceDiagnosticsCountUnknownUuidsWithoutLoggingThem() {
        val services = listOf(java.util.UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb"),
            java.util.UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"),
            Iap2Bluetooth.ACCESSORY_IAP2_UUID, java.util.UUID.randomUUID())
        assertEquals("uuid_count=4 services=[hfp, a2dp, caff]", bmwUuidSummary(services))
        assertEquals("uuid_count=unknown services=unknown", bmwUuidSummary(null))
    }

    @Test fun id6CachedCaffSkipsFetchButKeepsInboundGraceAndOneSocket() {
        val probe = readyProbe()
        val service = probe.resolveService(true, false, { true }, { true }) { error("unexpected fetch") }
        assertEquals(BmwCaffProbe.Service("present", "uuid-cache"), service)
        assertTrue(probe.recordSdp(service.result == "present"))
        assertTrue(probe.attach { })
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll(null, 4_000, false))
        assertEquals(wait, probe.poll("BMW", 15_000, false))
    }

    @Test fun id6AllowsDelayedBroadcastAndOnlyRechecksCacheOnTimeout() {
        for (result in listOf("present", "absent", "unknown", "not-started", "cancelled", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(true, false, { true }, { ++reads == 2 }) { budget ->
                assertEquals(7_000L, budget)
                fetches++
                result
            }
            assertEquals(1, fetches)
            assertEquals(if (result == "timeout") 2 else 1, reads)
            assertEquals(if (result == "timeout") "uuid-cache-after-timeout" else "uuid-fetch", service.source)
            assertEquals(if (result == "timeout") "present" else result, service.result)
        }
    }

    @Test fun id6TimeoutWithoutCaffDoesNotDialOrRetry() {
        val probe = readyProbe()
        var reads = 0
        val service = probe.resolveService(true, false, { true }, { reads++; false }) { "timeout" }
        assertEquals(2, reads)
        assertEquals("timeout", service.result)
        assertFalse(probe.recordSdp(service.result == "present"))
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll("BMW", 30_000, false))
    }

    @Test fun inboundOrInviteWakesSdpAndWinsOverLateResults() {
        for (late in listOf("present", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            val service = probe.resolveService(true, false, { true }, { reads++; false }) {
                probe.cancel()
                assertTrue(probe.sdpDone.await(0, TimeUnit.MILLISECONDS))
                late
            }
            assertEquals(1, reads)
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(true))
            assertFalse(probe.attach { })
        }
    }

    @Test fun id6RechecksEligibilityAfterEitherCacheHit() {
        for (hit in 1..2) {
            var current = true
            var reads = 0
            val probe = readyProbe()
            val service = probe.resolveService(true, false, { current }, {
                current = ++reads != hit
                !current
            }) { "timeout" }
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(service.result == "present"))
        }
    }

    @Test fun id85AndCompatibilityRetainTheirOwnCacheAndTimeoutRules() {
        val cached = readyProbe(reconnect = true).resolveService(false, false, { true }, { true }) { error("cache hit") }
        assertEquals("uuid-cache", cached.source)
        for (compatibility in listOf(false, true)) {
            var reads = 0
            val probe = readyProbe(reconnect = !compatibility)
            val service = probe.resolveService(false, compatibility, { true }, { reads++; false }) {
                assertEquals(2_500L, it)
                "timeout"
            }
            assertEquals(if (compatibility) 0 else 1, reads)
            assertEquals("timeout", service.result)
        }
    }

    @Test fun onlineClaimRequiresThisQueryToHaveConfirmedTheTarget() {
        val p = waitingOnline()
        val q = checkNotNull(p.startOnlineQuery(hfpOnly))
        assertTrue(q.arm())
        assertFalse(p.claimReconnectDial(q, "present", hfpOnly))
        q.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertFalse(p.claimReconnectDial(q, "present", hfpOnly))
        assertEquals("present", q.await(2500, { true }) { true })
        p.finishReconnectQuery(q)
        assertFalse(p.claimReconnectDial(q, "present", disconnected))
        assertTrue(p.claimReconnectDial(q, "present", hfpOnly))
    }

    @Test fun onlineQueryRequiresMatchingReportAndCacheEvenIfCaffWasAlreadyCached() {
        for (reply in listOf("timeout", "absent", "cache-lag", "present", "late", "cancelled")) {
            val p = waitingOnline()
            var now = 0L
            val q = checkNotNull(p.startOnlineQuery(false to true) { now })
            assertEquals(online, q.mode)
            assertTrue(q.requireReport)
            val caff = listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID)
            q.report(caff) // old broadcast before dispatch
            assertTrue(q.arm())
            assertFalse(q.arm())
            assertNull(p.startOnlineQuery(hfpOnly))
            when (reply) {
                "timeout" -> now = 2500
                "absent" -> q.report(emptyList())
                "late" -> { now = 2501; q.report(caff) }
                "cancelled" -> p.cancel()
                else -> q.report(caff)
            }
            var reads = 0
            val result = q.await(2500, { true }) {
                reads++
                now = 2500
                reply != "cache-lag"
            }
            p.finishReconnectQuery(q)
            assertEquals(if (reply == "cache-lag") "unconfirmed" else if (reply == "late") "timeout" else reply, result)
            if (reply != "present" && reply != "cache-lag") assertEquals(0, reads)
            assertEquals(reply == "present", p.claimReconnectDial(q, result, false to true))
            assertNull(p.startOnlineQuery(hfpOnly))
            assertEquals(wait, p.poll("BMW", 60_000, true, freshOnline = true))
            assertEquals(wait, p.poll("BMW", 90_000, false))
            var dials = 0
            val allowed = reply == "present"
            assertEquals(allowed, p.attach {})
            assertEquals(allowed, p.connectId85({ true }) { dials++ })
            assertFalse(p.connectId85({ true }) { dials++ })
            assertEquals(if (allowed) 1 else 0, dials)
            assertEquals(allowed, p.promote())
        }
    }

    @Test fun onlineSdpWithdrawsOnInboundCtrlOrSupersededTargetEvenAfterPositiveReport() {
        for (event in listOf("inbound", "ctrl", "network", "target", "audio", "before-claim")) {
            val p = waitingOnline()
            val q = checkNotNull(p.startOnlineQuery(hfpOnly))
            assertTrue(q.arm())
            q.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
            var current = true
            val result = q.await(2500, { current }) {
                when (event) {
                    "inbound" -> p.cancel()
                    "ctrl", "network", "target" -> current = false
                    "audio" -> p.classicChanged(hfp = true, connected = false)
                }
                true
            }
            p.finishReconnectQuery(q)
            assertEquals(if (event == "before-claim") "present" else "cancelled", result)
            assertFalse(p.claimReconnectDial(q, result, hfpOnly) { event != "before-claim" })
            assertFalse(p.attempted)
            assertFalse(p.attach {})
        }
    }

    @Test fun pairedId85RetiresOnlyTheDialSocketIfCtrlOrInboundWinsDuringConnect() {
        for (event in listOf("inbound", "ack", "revalidated")) {
            val probe = readyProbe(reconnect = true)
            val proof = io.github.hypercar.net.CtrlNetworkProof<String>()
            proof.select("car")
            assertTrue(proof.confirm("car", proof.revision(), "peer"))
            val revision = proof.revision()
            val inbox = io.github.hypercar.net.CtrlInvitationInbox<String, String, String> { _, _ -> }
            val epoch = checkNotNull(inbox.select("car"))
            var closed = 0
            var dials = 0
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach { closed++ })
            assertFalse(probe.connectId85({
                proof.ticket("car") != null && proof.revision() == revision && !inbox.awaitingAcknowledgement
            }) {
                dials++
                assertFalse(probe.promote())
                when (event) {
                    "inbound" -> probe.cancel()
                    "ack" -> assertTrue(inbox.beginAcknowledgement(checkNotNull(inbox.accept(epoch))))
                    "revalidated" -> {
                        proof.revoke("car")
                        assertTrue(proof.confirm("car", proof.revision(), "peer"))
                    }
                }
            })
            assertFalse(probe.promote())
            assertFalse(probe.connectId85({ true }) { dials++ })
            probe.cancel()
            assertEquals(1, dials)
            assertEquals(1, closed)
        }
    }

    @Test fun id85ConnectedDialYieldsOnlyItsOwnSocketAtAdmission() {
        for (paired in listOf(false, true)) for (inbound in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            val owners = RfcommConnections<java.io.Closeable>()
            var oldCloses = 0
            val outgoing = owners.register(java.io.Closeable { oldCloses++ })
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach(outgoing::cancelSocket))
            assertTrue(probe.connectId85({ true }) {})
            val incoming = owners.register(java.io.Closeable { fail("closed the replacement") })
            val inbox = io.github.hypercar.net.CtrlInvitationInbox<String, String, String> { _, _ -> }
            val epoch = checkNotNull(inbox.select("car"))
            val arrival = if (inbound) RfcommStamp(probe.attempt, 10) else null
            if (!inbound) assertTrue(inbox.beginAcknowledgement(checkNotNull(inbox.accept(epoch))))
            assertFalse(probe.promote { arrival == null && !inbox.awaitingAcknowledgement })
            owners.admit(incoming)
            probe.cancel()
            assertFalse(probe.expireDial())
            owners.forget(outgoing)
            assertEquals(1, oldCloses)
            assertSame(incoming, owners.session.get())
            assertFalse(incoming.localStopRequested)
            assertFalse(probe.promote())
        }
    }

    @Test fun queuedId85ConnectTimeoutCannotRetireTheConnectedSocket() {
        val probe = readyProbe(reconnect = true)
        val inbound = Id85InboundGuard().apply { dialing(probe) }
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach { fail("closed the connected dial") })
        var returned = false
        assertTrue(probe.connectId85({
            if (returned) assertFalse(probe.expireDial())
            true
        }) { returned = true })
        assertFalse(probe.expireDial())
        val older = RfcommStamp(probe.attempt - 1, 10)
        assertTrue(inbound.stale(older))
        assertFalse(inbound.stale(RfcommStamp(0, 10)))
        assertFalse(inbound.stale(RfcommStamp(probe.attempt, 10)))
        assertTrue(probe.promote { true })
        assertTrue(inbound.stale(older))
        assertFalse(probe.expireDial())
        probe.cancel()
    }

    @Test fun id85DialTimeoutAndInboundAtTheSameInstantOnlyCloseTheOutgoingSocket() {
        for (paired in listOf(false, true)) for (timeoutFirst in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            val inbound = Id85InboundGuard().apply { dialing(probe) }
            val owners = RfcommConnections<java.io.Closeable>()
            var outgoingCloses = 0
            var incomingCloses = 0
            val outgoing = owners.register(java.io.Closeable { outgoingCloses++ })
            val incoming = owners.register(java.io.Closeable { incomingCloses++ })
            val cleanup = mutableListOf<() -> Unit>()
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach {
                assertEquals(timeoutFirst, probe.dialTimedOut)
                outgoing.markLocalStop()
                cleanup.add(outgoing::cancelSocket)
            })
            val late = RfcommStamp(probe.attempt - 1, 8_000)
            assertFalse(probe.connectId85({ true }) {
                // Both accepts were stamped before the handler could take the
                // admission lock. The older one must lose even after expiry.
                if (timeoutFirst) assertTrue(probe.expireDial())
                assertTrue(inbound.stale(late))
                assertFalse(inbound.stale(RfcommStamp(probe.attempt, 8_000)))
                probe.cancel()
                owners.admit(incoming)
                if (!timeoutFirst) assertFalse(probe.expireDial())
            })
            assertFalse(probe.promote())
            assertEquals(timeoutFirst, probe.dialTimedOut)
            assertTrue(outgoing.localStopRequested)
            assertEquals(0, outgoingCloses)
            assertTrue(inbound.stale(late))
            assertFalse(inbound.stale(RfcommStamp(0, 8_000)))
            assertFalse(inbound.stale(RfcommStamp(probe.attempt + 1, 8_000)))
            cleanup.single().invoke()
            owners.forget(outgoing)
            assertEquals(1, outgoingCloses)
            assertEquals(0, incomingCloses)
            assertFalse(incoming.localStopRequested)
            assertSame(incoming, owners.current.get())
            assertSame(incoming, owners.session.get())
        }
    }

    @Test fun id85TimedOutAcceptCannotReplaceAnInboundOnlyReconnect() {
        for (paired in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            var published = probe.attempt
            val guard = Id85InboundGuard { published }
            guard.dialing(probe)
            val old = RfcommStamp(published, 8_000)
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach {})
            assertFalse(probe.connectId85({ true }) { assertTrue(probe.expireDial()) })
            // Expiry alone does not retire the car's valid simultaneous accept.
            assertFalse(guard.stale(old))
            published++
            val fresh = RfcommStamp(published, old.uptime)
            // Same clock tick, no second DIAL, and no owner yet.
            assertTrue(guard.stale(old))
            assertFalse(guard.stale(fresh))
            guard.admitted(fresh, fresh.copy(uptime = 8_010), primary = true)
            published = 0L
            assertTrue(guard.stale(old))
            assertFalse(guard.stale(fresh))
            assertTrue(guard.stale(RfcommStamp(0, 7_999)))
            assertFalse(guard.stale(RfcommStamp(0, 8_001)))
        }
    }

    @Test fun id85StandbyMayWakeANewAttemptOrReplaceAnExtraMarker() {
        val probe = readyProbe(reconnect = true)
        val guard = Id85InboundGuard().apply { dialing(probe) }
        val standby = RfcommStamp(0, 8_000)
        val successor = RfcommStamp(probe.attempt + 1, 8_010)
        guard.admitted(standby.copy(uptime = 8_005), successor, primary = false)
        assertFalse(guard.stale(standby))
        guard.admitted(standby, successor, primary = true)
        assertTrue(guard.stale(RfcommStamp(probe.attempt, 8_000)))
        assertFalse(guard.stale(RfcommStamp(0, 8_011)))
    }

    @Test fun id85OlderNumberedAcceptCannotDisplaceANewerStandbyBeforePublication() {
        val probe = readyProbe(reconnect = true)
        val guard = Id85InboundGuard().apply { dialing(probe) }
        val old = RfcommStamp(probe.attempt, 7_999)
        val standby = RfcommStamp(0, 8_000)
        guard.admitted(standby, standby.copy(uptime = 8_001), primary = true)
        assertTrue(guard.stale(old))
        assertFalse(guard.stale(standby))
        assertFalse(guard.stale(RfcommStamp(probe.attempt + 1, 8_001)))
    }

    @Test fun compatibilityAndId6DoNotRetireEarlierInboundAttempts() {
        val compatibility = BmwCaffProbe(314, inboundGraceMs = 8_000L)
        assertFalse(compatibility.due("BMW", 0))
        assertTrue(compatibility.due("BMW", 8_000))
        val id6 = checkNotNull(Id6CaffProbeRounds(314).select(1))
        assertFalse(id6.due("BMW", 0))
        assertTrue(id6.due("BMW", 3_000))
        for (probe in listOf(compatibility, id6)) {
            val inbound = Id85InboundGuard { error("unexpected ID8.5 admission check") }
            inbound.dialing(probe)
            inbound.admitted(RfcommStamp(314, 100), RfcommStamp(314, 101), primary = true)
            assertFalse(inbound.stale(RfcommStamp(1, 10)))
        }
    }

    @Test fun id85DeadlineStillClosesABlockedDialOnce() {
        val probe = readyProbe(reconnect = true)
        var closes = 0
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach { closes++ })
        assertFalse(probe.connectId85({ true }) { assertTrue(probe.expireDial()) })
        assertFalse(probe.expireDial())
        assertFalse(probe.promote())
        assertEquals(1, closes)
    }

    @Test fun firstPairAndCompatibilityStillDoNotReadCacheAfterTimeout() {
        for (compatibility in listOf(false, true)) {
            var reads = 0
            val service = readyProbe(firstPair = !compatibility).resolveService(false, compatibility,
                { true }, { ++reads == 2 }) { "timeout" }
            assertEquals(if (compatibility) 0 else 1, reads)
            assertEquals("timeout", service.result)
        }
    }

    @Test fun lateExplicitId6TargetGetsItsOwnInboundWindowAndOnlyOneDial() {
        val probe = BmwCaffProbe(281)
        val bonded = setOf("FIRST", "TARGET")
        assertNull(BmwCaffProbe.target("bmw_id6", null, "FIRST", bonded, bonded))
        val peer = BmwCaffProbe.target("bmw_id6", "TARGET", "FIRST", bonded, bonded)
        assertEquals("TARGET", peer)
        assertEquals(wait, probe.poll(peer, 30_000, false))
        assertEquals(wait, probe.poll(peer, 32_999, false))
        assertEquals(dial, probe.poll(peer, 33_000, false))
        assertEquals(wait, probe.poll(peer, 60_000, false))
    }

    @Test fun compatibilityWaitsEightSecondsAndStopsAfterMissingSdp() {
        val probe = BmwCaffProbe(17, inboundGraceMs = 8_000L)
        assertEquals(wait, probe.poll("CAR", 0, false))
        assertEquals(wait, probe.poll("CAR", 7_999, false))
        assertEquals(dial, probe.poll("CAR", 8_000, false))
        assertFalse(probe.recordSdp(false))
        assertTrue(probe.finished)
        assertEquals(wait, probe.poll("CAR", 20_000, false))
    }

    @Test fun capturedCloseStaysWithDialAfterPromotion() {
        val probe = BmwCaffProbe(1)
        assertEquals(wait, probe.poll("BMW", 0, false))
        assertEquals(dial, probe.poll("BMW", BmwCaffProbe.NORMAL_GRACE_MS, false))
        assertTrue(probe.recordSdp(true))
        var closed = false
        val owners = RfcommConnections<java.io.Closeable>()
        val dialSocket = owners.register(java.io.Closeable { closed = true })
        assertTrue(probe.attach(dialSocket::cancelSocket))
        val stopOld = owners.captureClose()
        assertTrue(probe.promote())
        owners.admit(dialSocket)
        probe.cancel()
        stopOld.noteLocalStop()
        assertTrue(dialSocket.localStopRequested)
        assertFalse(closed)
        stopOld.close()
        assertTrue(closed)
    }

    @Test fun promotedCaffFirstPairReleasesTheOldOwnerWithoutRetiringAnEstablishedPeer() {
        for (established in listOf(false, true)) {
            val probe = BmwCaffProbe(1)
            val owners = RfcommConnections<java.io.Closeable>()
            val old = owners.register(java.io.Closeable {})
            val selection = RfcommCarSelection(1, "A")
            var current = selection
            assertEquals(wait, probe.poll("A", 0, false))
            assertEquals(dial, probe.poll("A", BmwCaffProbe.NORMAL_GRACE_MS, false))
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach(old::cancelSocket))
            old.bindFirstPairTarget { selection.isCurrent(current) }
            assertTrue(probe.promote())
            owners.admit(old)
            if (established) assertTrue(owners.completeFirstPair(old.registration))

            current = RfcommCarSelection(2, "B")
            probe.cancel()
            assertFalse(old.localStopRequested)
            if (established) {
                assertNull(owners.retireSupersededFirstPair())
                assertSame(old, owners.session.get())
            } else {
                assertSame(old, owners.retireSupersededFirstPair())
                assertNull(owners.session.get())
                val replacement = owners.register(java.io.Closeable {})
                owners.admit(replacement)
                owners.forget(old)
                assertSame(replacement, owners.session.get())
            }
        }
    }

    @Test fun repeatedShortWindowsCannotRestartPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        assertEquals(wait, p.poll("BMW", 10_000, true))
        assertEquals(wait, p.poll(null, 11_000, true))
        assertEquals(extended, p.poll("BMW", 18_000, true))
        assertEquals(wait, p.poll("BMW", 20_999, true))
        assertFalse(p.attempted)
        assertEquals(dial, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 60_000, false))
    }

    @Test fun reconnectStillGetsInboundGraceWhenCtrlBudgetIsNearlySpent() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll(null, 14_000, true))
        assertEquals(wait, p.poll(null, 100_000, true))
        assertEquals(extended, p.poll("BMW", 200_000, true))
        assertEquals(wait, p.poll("BMW", 202_999, true))
        assertEquals(dial, p.poll("BMW", 203_000, true))
    }

    @Test fun preparedCtrlWhileOfflineLetsFirstClassicWindowDialAfterInboundGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(wait, p.poll(null, 0, true))
        assertEquals(wait, p.poll(null, 20_000, true))
        assertFalse(p.attempted)
        assertEquals(extended, p.poll("BMW", 30_000, true))
        assertEquals(wait, p.poll("BMW", 32_999, true))
        assertEquals(dial, p.poll("BMW", 33_000, true))
    }

    @Test fun lostCtrlWhileOfflineRestartsItsPreparedGrace() {
        val p = BmwCaffProbe(1)
        p.poll(null, 0, true)
        p.poll(null, 20_000, false)
        assertEquals(extended, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 24_000, true))
        assertEquals(wait, p.poll("BMW", 35_999, true))
        assertEquals(dial, p.poll("BMW", 36_000, true))
    }

    @Test fun differentCarCannotInheritPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        p.poll("BMW1", 0, true)
        p.poll(null, 1_000, true)
        assertEquals(extended, p.poll("BMW2", 18_000, true))
        assertEquals(wait, p.poll("BMW2", 21_000, true))
        assertEquals(wait, p.poll("BMW2", 32_999, true))
        assertEquals(dial, p.poll("BMW2", 33_000, true))
    }

    @Test fun lostCtrlRestoresOrdinaryGraceAndNetworkChurnCannotStarvePersistentPeer() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll("BMW", 5_000, false))
        assertEquals(wait, p.poll("BMW", 7_999, false))
        assertEquals(dial, p.poll("BMW", 8_000, false))
        val q = BmwCaffProbe(2)
        q.poll("BMW", 0, false)
        assertEquals(extended, q.poll("BMW", 2_999, true))
        assertEquals(wait, q.poll("BMW", 14_999, false))
        assertEquals(dial, q.poll("BMW", 15_000, true))
    }

    @Test fun realInviteOrInboundCancelsEvenBeforeExtendedGraceExpires() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        p.cancel()
        assertEquals(wait, p.poll("BMW", 20_000, false))
        assertFalse(p.attempted)
    }
    @Test fun onlyAnAlreadyBondedId85TargetCanBeSelected() {
        val bonded = setOf("CAR", "BMW2", "HEADSET")
        val cars = setOf("CAR", "BMW2", "OLD")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id85", "CAR", null, bonded, cars))
        assertEquals("BMW2", BmwCaffProbe.target("bmw_id85", null, "BMW2", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", null, "HEADSET", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", "OLD", null, bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id9", "CAR", null, bonded, cars))
    }

    @Test fun id6OnlyUsesAnExplicitlySelectedBondedDevice() {
        val bonded = setOf("CAR", "OTHER")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id6", "car", "OTHER", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", null, "CAR", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", "MISSING", "CAR", bonded, setOf("CAR")))
    }
    @Test fun requiresContinuousClassicProfileAndOnlyQueriesOncePerAttempt() {
        val probe = BmwCaffProbe(4)
        assertFalse(probe.due(null, 0))
        assertFalse(probe.due("BMW", 1))
        assertFalse(probe.due(null, 2_000))
        assertFalse(probe.due("BMW", 3_000))
        assertFalse(probe.due("BMW", 5_999))
        assertTrue(probe.due("BMW", 6_000))
        assertFalse(probe.due("BMW", 20_000))
    }

    @Test fun id6ConnectTimeoutCannotRevokeTheInitialDetectAfterPromotion() {
        for (timeoutFirst in listOf(false, true)) {
            val probe = BmwCaffProbe(1)
            assertFalse(probe.due("BMW", 0))
            assertTrue(probe.due("BMW", 3_000))
            assertTrue(probe.recordSdp(true))
            var closes = 0
            assertTrue(probe.attach { closes++ })
            if (timeoutFirst) assertTrue(probe.expireDial())
            assertEquals(!timeoutFirst, probe.promote())
            assertFalse(probe.expireDial())
            assertEquals(timeoutFirst, probe.dialTimedOut)
            assertEquals(timeoutFirst, probe.cancelled)
            assertEquals(if (timeoutFirst) 1 else 0, closes)
        }
    }

    @Test fun inboundWinsDuringSdpAndDuringConnectOrHandover() {
        fun started() = BmwCaffProbe(1).also { it.due("BMW", 0); assertTrue(it.due("BMW", 3_000)) }
        val duringSdp = started()
        assertFalse(duringSdp.attach { fail() })
        duringSdp.cancel()
        assertFalse(duringSdp.recordSdp(true))
        assertFalse(duringSdp.attach { fail() })
        val absent = started()
        assertFalse(absent.recordSdp(false))
        assertFalse(absent.recordSdp(true))
        assertFalse(absent.attach { fail() })
        val connecting = started()
        var closes = 0
        assertTrue(connecting.recordSdp(true))
        assertTrue(connecting.attach { closes++ })
        assertFalse(connecting.attach { fail() })
        connecting.cancel()
        connecting.cancel()
        assertEquals(1, closes)
        assertFalse(connecting.promote())
        val connected = started()
        assertTrue(connected.recordSdp(true))
        assertTrue(connected.attach { fail("established session belongs to the existing handshake") })
        assertTrue(connected.promote())
        connected.cancel()
        assertFalse(connected.promote())
    }
}
