package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.CarWifiFailure
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import io.github.hypercar.net.SpecifierJoinFailure
import io.github.hypercar.net.VerifiedWifiWait
import io.github.hypercar.net.WifiApRetry
import io.github.hypercar.net.WifiRequestAssociation
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BmwManualReconnectTest {
    @Test fun callbackCanFillRedactedWifiDetailsButCannotOverrideConflictingEvidence() {
        val ap = "10:20:30:40:50:60"
        val other = "10:20:30:40:50:61"
        val announced = checkNotNull(BluetoothHotspot.fromPeer(peer, "NEW", ap))
        fun matches(ssid: String?, bssid: String?, callback: String?, observed: String?) =
            BmwManualReconnect.observationsAgree(announced, ssid, bssid, callback, observed)
        assertTrue(matches(null, null, "NEW", ap))
        assertTrue(matches("NEW", ap, null, null))
        assertFalse(matches("OLD", ap, "NEW", ap))
        assertFalse(matches("NEW", ap, "OLD", ap))
        assertFalse(matches("NEW", ap, "NEW", other))
        assertFalse(matches(null, null, "NEW", other))
    }

    @Test fun unseenHotspotCanRecoverOnSystemAssociationWithoutResubmitting() {
        val retry = start()!!
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        assertNull(KnownCarNetworkPolicy.receiver(hotspot.ssid, emptySet(), peer))
        assertTrue(retry.waitAfter(report, true, "unavailable"))
        repeat(3) {
            val held = checkNotNull(retry.verification(inbox, null))
            assertSame(report, held.report)
            assertTrue(held.reuseOnly)
            assertNull(inbox.poll())
        }
        val address = report.copy(ssid = null, passphrase = null, bluetoothHotspot = null,
            addressOnlyAirplayReport = true, airPlayPort = 7000)
        assertTrue(checkNotNull(retry.verification(inbox, address)).reuseOnly)
        retry.bound()
        assertNull(retry.verification(inbox, null))
        assertTrue(retry.verificationOnly(report.copy(airPlayPort = 7000)))
        assertFalse(retry.verificationOnly(report.copy(sourceGeneration = Iap2EndpointGeneration())))
        assertFalse(retry.verificationOnly(report.copy(passphrase = "changed-password")))
        assertNull(retry.verification(inbox, report.copy()))
        assertFalse(retry.verificationOnly(report))
    }

    @Test fun verificationYieldsToNewCredentialsRetirementAndPendingCtrl() {
        val retry = start()!!
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        var live = true
        val old = report.copy(sourceGeneration = Iap2EndpointGeneration(current = { live }))
        assertTrue(retry.waitAfter(old, true, "bind_pending"))
        live = false
        assertNull(retry.verification(inbox, null))
        assertTrue(retry.waitAfter(report, true, "address_pending"))
        assertTrue(inbox.offer(report.copy()))
        assertNull(retry.verification(inbox, null))
        assertNotNull(inbox.poll())
        assertNull(retry.verification(inbox, null))
        assertTrue(retry.waitAfter(report, true, "timeout"))
        assertNull(retry.verification(inbox, report.copy()))
        assertNull(retry.verification(inbox, null))
        assertTrue(retry.waitAfter(report, true, "cache_not_ready"))
        retry.deferForCtrl(report, true)
        assertNull(retry.verification(inbox, null))
        assertTrue(checkNotNull(retry.takeAfterCtrl(inbox, null) { false }).reuseOnly)
    }

    @Test fun temporaryBindingFailureWaitsOnlyForCurrentPairedReport() {
        val transient = setOf(CarWifiFailure.BIND_REFUSED, CarWifiFailure.BIND_EXCEPTION,
            CarWifiFailure.CHECK_EXCEPTION, CarWifiFailure.NO_USABLE_ADDRESS, CarWifiFailure.CAPABILITIES_UNAVAILABLE)
        for (failure in CarWifiFailure.entries) {
            val stage = BmwManualReconnect.bindingWaitStage(failure)
            val attempt = start()!!
            assertFalse(attempt.waitAfter(report, false, stage))
            assertEquals(failure.name, failure in transient, attempt.waitAfter(report, true, stage))
            assertEquals(failure in transient, attempt.waiting)
            attempt.bound()
            assertFalse(attempt.waiting)
        }
    }

    private val peer = "AA:BB:CC:DD:EE:01"
    private val hotspot = checkNotNull(BluetoothHotspot.fromPeer(peer, "CAR-WIFI"))
    private val report = CarPlayEndpoint(hotspot.ssid, "passphrase", 0, null, null, null, emptyList(), null,
        bluetoothHotspot = hotspot, legacyWifiConfiguration = true)
    private fun start(manual: Boolean = true, retry: Boolean = false, paired: Set<String> = setOf(peer)) =
        BmwManualReconnect.start(HeadUnitProfiles.BMW_ID85, manual, retry) { paired }

    @Test fun onlyPairedManualBmwAtEntryCanWait() {
        val cars = mutableSetOf<String>()
        val firstPair = start(paired = cars)
        cars.add(peer)
        assertNull(firstPair)
        assertNull(start(manual = false))
        assertNull(start(retry = true))
        assertNull(BmwManualReconnect.start(HeadUnitProfiles.CITROEN, true, false) { cars })
        assertNull(BmwManualReconnect.start(HeadUnitProfiles.MOTORCYCLE, true, false) { cars })
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9)) {
            val retry = checkNotNull(BmwManualReconnect.start(profile, true, false) { cars })
            assertTrue(retry.accepts(peer.lowercase()))
            assertFalse(retry.accepts("AA:BB:CC:DD:EE:02"))
        }
    }

    @Test fun unavailableAndTimeoutKeepListeningButNeverConvertUnrelatedFailures() {
        val retry = checkNotNull(start())
        assertFalse(retry.waitAfter(report, true, null))
        assertFalse(retry.waitAfter(report, false, "unavailable"))
        assertFalse(retry.waitAfter(report.copy(sourceGeneration = Iap2EndpointGeneration(current = { false })), true, "timeout"))
        assertNull(SpecifierJoinFailure.waitStage("user_reject", true, true))
        assertNull(SpecifierJoinFailure.waitStage(null, false, true))
        assertEquals("ap_not_found", SpecifierJoinFailure.waitStage("ap_not_found", true, true))
        assertEquals("timeout", SpecifierJoinFailure.waitStage(null, true, false))
        val stage = SpecifierJoinFailure.waitStage(null, true, true)
        assertEquals("unavailable", stage)
        assertTrue(retry.waitAfter(report, true, stage))
        assertTrue(retry.waiting)
        retry.bound()
        assertFalse(retry.waiting)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun sameSubmittedCacheLeavesInboxResponsiveAndResumesOnlyOnce() = runTest {
        val pending = BmwManualReconnect.PendingCache()
        val job = Job()
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        assertFalse(pending.defer(job, cache, report))
        cache.markSubmitted(null, null)
        assertTrue(pending.defer(job, cache, report))
        assertNull(pending.takeReady(inbox))
        inbox.signalStateChanged()
        assertNull(inbox.receive(1000))
        assertEquals(0L, testScheduler.currentTime)
        val newer = report.copy(deviceIdentifier = "updated")
        assertTrue(pending.defer(job, cache, newer))
        job.complete()
        assertSame(newer, pending.takeReady(inbox))
        assertNull(pending.takeReady(inbox))
    }

    @Test fun changedCredentialsAndRetiredSourcesCannotReplayTheDeferredReport() {
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val pending = BmwManualReconnect.PendingCache()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        cache.markSubmitted(null, null)
        val job = Job()
        assertTrue(pending.defer(job, cache, report))
        assertFalse(pending.defer(job, cache, report.copy(passphrase = "replaced")))
        job.complete()
        assertNull(pending.takeReady(inbox))
        var current = true
        val second = Job()
        assertTrue(pending.defer(second, cache, report.copy(sourceGeneration = Iap2EndpointGeneration(current = { current }))))
        current = false
        second.complete()
        assertNull(pending.takeReady(inbox))
    }

    @Test fun reportQueuedBeforeCacheFailureSharesItEvenIfDequeuedAfterCompletion() {
        val retry = checkNotNull(start())
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        val job = Job()
        retry.track(job, cache)
        val inbox = CarHotspotReconnect.EndpointInbox(onFreshCredentialsEnqueued = retry::onCredentials,
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        cache.markSubmitted(null, null)
        assertTrue(inbox.offer(report))
        job.complete()
        val first = checkNotNull(inbox.poll())
        assertTrue(retry.reuseOnly(first, null, first))
        // A genuine subsequent 0x5703 can retry even with identical credentials.
        assertTrue(inbox.offer(report.copy()))
        val next = checkNotNull(inbox.poll())
        assertFalse(retry.reuseOnly(next, null, next))
    }

    @Test fun fallbackCannotBypassSystemOrCtrlAtFinalAdmission() {
        for (winner in listOf("system", "ctrl", "credentials")) {
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
            val lock = Any()
            var system = false
            var ctrl = false
            var submissions = 0
            val admission = WifiApRetry.Admission({ true }, recheck = true) { request ->
                inbox.submitCachedWifi(lock, { !system && !ctrl }) { request(); true }
            }
            assertTrue(admission.submit { submissions++ })
            when (winner) {
                "system" -> system = true
                "ctrl" -> ctrl = true
                else -> assertTrue(inbox.offer(report))
            }
            admission.submit { submissions++ }
            assertEquals(winner, 1, submissions)
        }
    }

    @Test fun credentialsAfterUnavailableAreNotAbsorbedByCacheCleanup() {
        val retry = checkNotNull(start())
        val pending = BmwManualReconnect.PendingCache()
        val job = Job()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        retry.track(job, cache)
        val requests = WifiRequestAssociation<Any, String>()
        val owner = Any()
        assertTrue(requests.register(owner))
        cache.markSubmitted(null, null, requests.watchUnavailable())
        val inbox = CarHotspotReconnect.EndpointInbox(onFreshCredentialsEnqueued = retry::onCredentials,
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        assertTrue(inbox.offer(report))
        val previous = checkNotNull(inbox.poll())
        assertTrue(pending.defer(job, cache, previous))
        assertTrue(requests.unavailable(owner))
        assertTrue(retry.reuseOnly(previous, null, previous))
        assertTrue(inbox.offer(report.copy()))
        val next = checkNotNull(inbox.poll())
        assertFalse(retry.reuseOnly(next, previous, next))
        assertFalse(pending.defer(job, cache, next))
        job.complete()
        assertNull(pending.takeReady(inbox))
    }

    @Test fun lateCallbacksForFailedCacheCannotRetireTheNextSameApRequest() {
        val requests = WifiRequestAssociation<Any, String>()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        val old = Any()
        val next = Any()
        assertTrue(requests.register(old))
        val failed = requests.watchUnavailable()
        cache.markSubmitted(null, null, failed)
        assertTrue(requests.unavailable(old))
        assertFalse(requests.available(old, "wifi"))
        assertSame(old, requests.cancelPending(old))
        assertTrue(requests.register(next))
        cache.markSubmitted(null, null, requests.watchUnavailable())
        assertFalse(requests.unavailable(old))
        assertNull(requests.cancelPending(old))
        assertTrue(failed())
        assertTrue(cache.canReuse(report, requireLive = true))
        assertTrue(requests.available(next, "wifi"))
        assertNull(requests.lost(old, "wifi", boundFallback = true))
        assertFalse(requests.unavailable(next))
        assertTrue(requests.owns("wifi"))
        assertTrue(cache.canReuse(report, requireLive = true))
    }

    @Test fun verifiedCtrlAckCanFinishWhenMatchingCredentialsArriveBeforePublication() {
        val retry = checkNotNull(start())
        val requests = WifiRequestAssociation<Any, String>()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        val job = Job()
        retry.track(job, cache)
        val owner = Any()
        assertTrue(requests.register(owner))
        cache.markSubmitted(null, null, requests.watchUnavailable())
        val ctrl = CtrlInvitationInbox<String, String, CtrlInvitation<String>> { _, _ -> }
        val epoch = checkNotNull(ctrl.select("wifi"))
        ctrl.advertise(epoch)
        ctrl.addresses(epoch, setOf("local"))
        val receipt = checkNotNull(ctrl.accept(epoch))
        assertTrue(requests.unavailable(owner))
        assertTrue(ctrl.beginAcknowledgement(receipt))
        val inbox = CarHotspotReconnect.EndpointInbox(onFreshCredentialsEnqueued = retry::onCredentials,
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        assertTrue(inbox.offer(report))
        val arrived = checkNotNull(inbox.poll())
        assertFalse(retry.reuseOnly(arrived, null, arrived))
        val credentials = CarWifiRequestIdentity(hotspot.ssid, "passphrase")
        fun keep(candidate: CarPlayEndpoint = report) = retry.keepPendingCtrl(candidate, peer, hotspot.ssid,
            credentials, null, ctrl.awaitingAcknowledgement || ctrl.awaitingConfirmation)
        assertTrue(keep())
        assertFalse(keep(report.copy(passphrase = "updated-password")))
        assertFalse(keep(report.copy(bluetoothHotspot = BluetoothHotspot.fromPeer(peer, hotspot.ssid, "12:34:56:78:90:AB"))))
        assertNull(ctrl.latest.get())
        job.complete()
        val admission = WifiApRetry.Admission({ true }, recheck = true) { request ->
            inbox.submitCachedWifi(ctrl, { !keep() && ctrl.latest.get() == null }) { request(); true }
        }
        assertFalse(admission.submit { fail("resubmitted while ACK was in progress") })
        val invite = CtrlInvitation("192.168.0.1", 1234, epoch, "receiver", peer)
        ctrl.acknowledge(receipt, "local", invite)
        assertSame(invite, ctrl.latest.get())
        assertFalse(admission.submit { fail("resubmitted after verified invitation") })
        assertFalse(keep())
    }

    @Test fun unconfirmed200CannotPublishAfterTheSameHotspotsConfirmationDeadline() {
        var now = 100L
        val ctrl = CtrlInvitationInbox<String, String, String>({ now }, expireUnconfirmed = true) { _, _ ->
            fail("late address published")
        }
        val epoch = checkNotNull(ctrl.select("wifi"))
        ctrl.advertise(epoch)
        val receipt = checkNotNull(ctrl.accept(epoch))
        assertTrue(ctrl.beginAcknowledgement(receipt))
        ctrl.acknowledge(receipt, "local", "car")
        assertTrue(ctrl.awaitingConfirmation)
        assertTrue(checkNotNull(start()).keepPendingCtrl(report, peer, hotspot.ssid,
            CarWifiRequestIdentity(hotspot.ssid, "passphrase"), null, ctrl.awaitingConfirmation))
        now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
        ctrl.addresses(epoch, setOf("local"))
        assertNull(ctrl.latest.get())
        assertFalse(ctrl.awaitingConfirmation)
    }

    @Test fun sameApWaitsForPublicationAndOnlyRecoversOnceOnFailure() {
        for (outcome in listOf("published", "write_failed", "expired", "revoked", "binding_rejected")) {
            var now = 1L
            var valid = true
            val ctrl = CtrlInvitationInbox<String, String, String>({ now }, { valid }, expireUnconfirmed = true) { _, _ -> }
            val epoch = checkNotNull(ctrl.select("wifi"))
            ctrl.advertise(epoch)
            val receipt = checkNotNull(ctrl.accept(epoch))
            assertTrue(ctrl.beginAcknowledgement(receipt))
            if (outcome != "write_failed") ctrl.acknowledge(receipt, "local", "car")
            val retry = checkNotNull(start())
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
            assertTrue(inbox.offer(report))
            retry.deferForCtrl(checkNotNull(inbox.poll()), reuseOnly = false)
            fun resume() = if (ctrl.latest.get() != null) null
                else retry.takeAfterCtrl(inbox, null) { ctrl.awaitingPublication("wifi") }
            assertNull(resume())
            assertFalse(ctrl.awaitingPublication("other"))
            when (outcome) {
                "write_failed" -> ctrl.finishAcknowledgement(receipt)
                "expired" -> now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
                "revoked" -> valid = false
                else -> {
                    now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS - 1
                    ctrl.addresses(epoch, setOf("local"))
                    assertEquals("car", ctrl.latest.get())
                    assertNull(resume())
                    if (outcome == "published") retry.bound()
                    ctrl.latest.set(null)
                }
            }
            val resumed = resume()
            if (outcome == "published") assertNull(resumed) else {
                assertSame(outcome, report, resumed?.report)
                assertFalse(checkNotNull(resumed).reuseOnly)
            }
            assertNull(resume())
        }
    }

    @Test fun ctrlDeferralPreservesCacheOwnershipAndRejectsRetiredOrReplacedCredentials() {
        val retry = checkNotNull(start())
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        retry.deferForCtrl(report, reuseOnly = true)
        assertTrue(checkNotNull(retry.takeAfterCtrl(inbox, null) { false }).reuseOnly)
        var live = true
        retry.deferForCtrl(report.copy(sourceGeneration = Iap2EndpointGeneration(current = { live })), false)
        live = false
        assertNull(retry.takeAfterCtrl(inbox, null) { false })
        retry.deferForCtrl(report, false)
        assertTrue(inbox.offer(report.copy()))
        assertNull(retry.takeAfterCtrl(inbox, null) { false })
        assertNull(retry.takeAfterCtrl(inbox, inbox.poll()) { false })
        assertNull(retry.takeAfterCtrl(inbox, null) { false })
        retry.deferForCtrl(report, false)
        val changed = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { false })
        assertNull(retry.takeAfterCtrl(changed, null) { false })
        assertFalse(retry.awaitingCtrl)
    }

    @Test fun oldAckCannotReleaseNewWaitAndDefaultPublicationIsUnchanged() {
        var now = 0L
        val ctrl = CtrlInvitationInbox<String, String, String>({ now }, expireUnconfirmed = true) { _, _ -> }
        val first = checkNotNull(ctrl.accept(checkNotNull(ctrl.select("wifi"))))
        assertTrue(ctrl.beginAcknowledgement(first))
        val epoch = checkNotNull(ctrl.select("wifi", replace = true))
        val second = checkNotNull(ctrl.accept(epoch))
        assertTrue(ctrl.beginAcknowledgement(second))
        ctrl.finishAcknowledgement(first)
        assertTrue(ctrl.awaitingPublication("wifi"))
        ctrl.finishAcknowledgement(second)
        assertFalse(ctrl.awaitingPublication("wifi"))

        val ordinary = CtrlInvitationInbox<String, String, String>({ now }) { _, _ -> }
        val listener = checkNotNull(ordinary.select("wifi"))
        ordinary.advertise(listener)
        ordinary.offer(checkNotNull(ordinary.accept(listener)), "local", "other")
        now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
        ordinary.addresses(listener, setOf("local"))
        assertEquals("other", ordinary.latest.get())
    }

    @Test fun identicalReportAfterFailureCanRetryBeforeDiscoveryDrainsTheOldReport() {
        val retry = checkNotNull(start())
        val pending = BmwManualReconnect.PendingCache()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        val job = Job()
        retry.track(job, cache)
        val inbox = CarHotspotReconnect.EndpointInbox(onFreshCredentialsEnqueued = retry::onCredentials,
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        cache.markSubmitted(null, null)
        assertTrue(inbox.offer(report))
        assertTrue(pending.defer(job, cache, checkNotNull(inbox.poll())))
        job.complete()
        assertTrue(inbox.offer(report.copy()))
        val arrived = checkNotNull(inbox.poll())
        val previous = checkNotNull(pending.takeReady(inbox))
        assertFalse(retry.reuseOnly(arrived, previous, arrived))
        val address = arrived.copy(addressOnlyAirplayReport = true, ipAddresses = listOf("192.168.0.1"))
        assertTrue(retry.reuseOnly(address, previous, address))
    }

    @Test fun queuedReportsAtCacheCompletionDoNotSubmitTheSharedRequestAgain() {
        val retry = checkNotNull(start())
        val pending = BmwManualReconnect.PendingCache()
        val cache = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials(hotspot.ssid, "passphrase"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val job = Job()
        cache.markSubmitted(null, null)
        job.complete() // completion races recording the report
        assertTrue(pending.defer(job, cache, report))
        assertTrue(inbox.offer(report.copy(deviceIdentifier = "first")))
        assertTrue(inbox.offer(report.copy(deviceIdentifier = "second")))
        val first = checkNotNull(inbox.poll())
        assertNull(pending.takeReady(inbox))
        assertTrue(retry.queuedReplacement(first, inbox.newestCredentials(first)))
        val second = checkNotNull(inbox.poll())
        assertFalse(retry.queuedReplacement(second, inbox.newestCredentials(second)))
        val shared = pending.takeReady(inbox)
        assertTrue(retry.reuseOnly(null, shared, second))
        assertFalse(retry.reuseOnly(null, shared, second.copy(passphrase = "new-password")))
        assertFalse(retry.reuseOnly(null, shared, second.copy(wifiChannel = 36)))
        assertFalse(retry.reuseOnly(null, shared, second.copy(sourceGeneration = Iap2EndpointGeneration())))
        assertFalse(retry.reuseOnly(null, pending.takeReady(inbox), second))
    }

    @Test fun manualWaitKeepsTheOriginalInboxAndNeverRearmsTheCache() = runTest {
        val retry = checkNotNull(start())
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val attempt = CarHotspotReconnect.RestoreAttempt(null)
        val trigger = checkNotNull(attempt.candidate(peer, 0))
        var requests = 0
        val lock = Any()
        for ((system, ctrl) in listOf(true to false, false to true, true to true, false to false)) {
            inbox.submitCachedWifi(lock, { !system && !ctrl }) { attempt.submit(trigger, 0) { requests++ } }
        }
        assertEquals(1, requests)
        assertTrue(retry.waitAfter(report, true, "unavailable"))
        for (elapsed in listOf(23_629L, 24_969L, 300_000L)) {
            inbox.signalStateChanged()
            assertNull(inbox.receive(1000))
            assertNull(attempt.candidate(peer, elapsed))
            assertTrue(inbox.isAccepting())
        }
        assertTrue(inbox.offer(report))
        assertSame(report, inbox.receive(1000))
        assertTrue(retry.waitAfter(report, true, "timeout"))
        assertTrue(inbox.whenCredentialsDrained { true } == true)
        retry.bound()
        assertFalse(retry.waiting)
    }

    @Test fun pendingAddressCanBecomeReadyAfterTheOriginalCacheDeadline() = runTest {
        val retry = checkNotNull(start())
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        var ready = false
        suspend fun probe() = VerifiedWifiWait.awaitRetained(12_000L, { 12_001L }, { true }) {
            "existing-network".takeIf { ready }
        }
        assertNull(probe())
        assertTrue(retry.waitAfter(report, true, "address_pending"))
        ready = true
        inbox.signalStateChanged()
        assertNull(inbox.receive(1000))
        assertEquals("existing-network", probe())
        retry.bound()
        assertFalse(retry.waiting)
    }
}
