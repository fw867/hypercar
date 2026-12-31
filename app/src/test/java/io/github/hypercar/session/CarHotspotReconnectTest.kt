package io.github.hypercar.session

import io.github.hypercar.iap2.AirplayRouteBinding
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.iap2.Iap2Messages
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.net.WifiApRetry
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.CarWifiJoinPolicy
import io.github.hypercar.net.CarWifiFailure
import io.github.hypercar.net.RawKeyBinding
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import io.github.hypercar.net.CtrlNetworkProof
import io.github.hypercar.net.WifiRequestAssociation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CarHotspotReconnectTest {
    @Test fun saeRetryRequiresCurrentCompleteBluetoothCredentialsAndAnOrdinaryLiveJoin() {
        val source = Iap2EndpointGeneration()
        val hotspot = BluetoothHotspot.fromPeer(receiver, "CAR-WIFI")
        val report = CarPlayEndpoint("CAR-WIFI", "passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 3, sourceGeneration = source, declaresTransition = true)
        fun permitted(endpoint: CarPlayEndpoint = report, sdk: Int = 34, recovery: Boolean = false,
                      replacement: Boolean = false) = CarHotspotReconnect.allowsSaeRetry(
            HeadUnitProfiles.VOLKSWAGEN, sdk, endpoint, hotspot, recovery, replacement)
        assertTrue(permitted())
        assertFalse(permitted(sdk = 33))
        assertFalse(permitted(recovery = true))
        assertFalse(permitted(replacement = true))
        for (other in listOf(report.copy(wifiSecurityType = 2), report.copy(wifiSecurityType = 4),
            report.copy(passphrase = "a".repeat(64)), report.copy(bluetoothHotspot = null),
            report.copy(fromInvite = true), report.copy(proactive = true), report.copy(legacyWifiConfiguration = true),
            report.copy(addressOnlyAirplayReport = true), report.copy(partialWirelessApReport = true),
            report.copy(declaresTransition = false))) {
            assertFalse(permitted(other))
        }
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9,
            HeadUnitProfiles.WIRELESS_BOX, HeadUnitProfiles.ZHIDUOJING_AIBOX, HeadUnitProfiles.LINCOLN)) {
            assertFalse(CarHotspotReconnect.allowsSaeRetry(profile, 37, report, hotspot, false, false))
        }
        source.retire()
        assertFalse(permitted())
    }

    @Test fun transitionAdmissionSharesBothLocksAndRouteReportsCannotMaskChangedCredentials() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val report = CarPlayEndpoint("CAR-WIFI", "password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 3, wifiChannel = 149,
            sourceGeneration = Iap2EndpointGeneration(), declaresTransition = true)
        val ctrl = Any()
        val lock = Any()
        fun pending() = CarHotspotReconnect.EndpointInbox(lock = lock, hasFreshCredentials = { it.passphrase != null })
        for (next in listOf(report.copy(wifiSecurityType = 2, declaresTransition = false),
            report.copy(passphrase = "new-password"), report.copy(wifiChannel = 153),
            report.copy(sourceGeneration = Iap2EndpointGeneration()))) {
            val inbox = pending()
            assertTrue(inbox.offer(next))
            assertTrue(inbox.offer(report.copy(addressOnlyAirplayReport = true, declaresTransition = false)))
            assertTrue(inbox.transitionChanged(report))
            assertFalse(inbox.submitTransition(ctrl, report) { error("submitted superseded request") })
            assertSame(next, inbox.poll())
        }
        val inbox = pending()
        assertTrue(inbox.offer(report.copy()))
        assertTrue(inbox.submitTransition(ctrl, report) { Thread.holdsLock(ctrl) && Thread.holdsLock(lock) })
        inbox.close()
        assertFalse(inbox.submitTransition(ctrl, report) { error("closed session") })
    }

    @Test fun pureSaeConfirmsOnlyTheSameSubmittedTransitionRequest() {
        val report = CarPlayEndpoint("CAR-WIFI", "password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"), wifiSecurityType = 3,
            sourceGeneration = Iap2EndpointGeneration(), declaresTransition = true)
        val confirmation = report.copy(wifiSecurityType = 4, declaresTransition = false)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        assertTrue(inbox.offer(confirmation))
        assertTrue(inbox.transitionChanged(report))
        assertFalse(inbox.transitionChanged(report, saeSubmitted = true))
        assertTrue(inbox.shouldRetryJoin(report))
        assertFalse(inbox.shouldRetryJoin(report, saeSubmitted = true))
        assertTrue(inbox.submitTransition(Any(), report, saeSubmitted = true) { true })
        assertSame(confirmation, inbox.poll())
        for (next in listOf(confirmation.copy(passphrase = "changed-password"), confirmation.copy(wifiSecurityType = 2),
            confirmation.copy(bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "CAR-WIFI", "02:11:22:33:44:55")),
            confirmation.copy(sourceGeneration = Iap2EndpointGeneration()))) {
            assertTrue(inbox.offer(next))
            assertTrue(inbox.transitionChanged(report, saeSubmitted = true))
            assertTrue(inbox.shouldRetryJoin(report, saeSubmitted = true))
            assertFalse(inbox.submitTransition(Any(), report, saeSubmitted = true) { error("stale bind") })
            assertSame(next, inbox.poll())
        }
    }

    @Test fun inviteOrCredentialsDuringSaeBindingCannotPublishOrRollBackANewerDelivery() {
        val report = CarPlayEndpoint("CAR-WIFI", "password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"), wifiSecurityType = 3,
            sourceGeneration = Iap2EndpointGeneration(), declaresTransition = true)
        for (event in listOf("same_ctrl", "other_ctrl", "password", "channel", "redelivery", "reconnect",
                "lost", "different", "different_lost", "redelivery_then_different", "different_then_same")) {
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
            val registration = WifiRequestAssociation<Any, String>(5L)
            val owner = Any()
            registration.register(owner)
            registration.available(owner, "car")
            val target = checkNotNull(registration.settleForBinding(5L, null, null) { error("detached") })
            var process: String? = "old"
            var invite: String? = null
            var published = false
            val binding = RawKeyBinding<String>({ process }, { process = it; true }, {})
            val failure = binding.bind("car", {
                process = "car"
                when (event) {
                    "same_ctrl" -> invite = "car"
                    "other_ctrl" -> invite = "other"
                    "password" -> assertTrue(inbox.offer(report.copy(passphrase = "replacement")))
                    "channel" -> assertTrue(inbox.offer(report.copy(wifiChannel = 153)))
                    "redelivery" -> assertTrue(registration.available(owner, "car"))
                    "lost" -> assertEquals(5L, registration.lost(owner, "car"))
                    "different", "different_lost", "redelivery_then_different", "different_then_same" -> {
                        if (event == "redelivery_then_different") assertTrue(registration.available(owner, "car"))
                        assertTrue(registration.available(owner, "other"))
                        if (event == "different_lost") assertEquals(5L, registration.lost(owner, "other"))
                        if (event == "different_then_same") assertTrue(registration.available(owner, "car"))
                    }
                    "reconnect" -> assertTrue(registration.adopt("car", 6L) { true })
                }
                null
            }, owns = { registration.ownsRoute(target, 5L) }) {
                inbox.submitTransition(Any(), report, saeSubmitted = true) {
                    (invite == null || invite == target.network) &&
                        registration.commitTarget(target, 5L) { published = true }
                }
            }
            assertEquals(event, event == "same_ctrl", published)
            assertEquals(event, published, failure == null)
            val undo = event in listOf("other_ctrl", "password", "channel", "lost", "different", "different_lost")
            assertEquals(event, if (undo) "old" else "car", process)
            assertEquals(event, when (event) {
                "lost", "different_lost" -> null
                "different", "redelivery_then_different" -> "other"
                else -> "car"
            }, registration.network())
        }
    }

    @Test fun lostProvisionalRouteDetachesOnlyIfStillBoundToTheRejectedHandle() {
        for (route in listOf("candidate", "replacement")) {
            val registration = WifiRequestAssociation<Any, String>(5L)
            val owner = Any()
            registration.register(owner)
            registration.available(owner, "candidate")
            val target = checkNotNull(registration.settleForBinding(5L, null, null) { error("detached") })
            var process: String? = null
            var restores = 0
            val binding = RawKeyBinding<String>({ process }, { restores++; process = it; true }, {})
            val failure = binding.bind(target.network, {
                process = route
                registration.lost(owner, target.network)
                null
            }, owns = { registration.ownsRoute(target, 5L) }) {
                registration.commitTarget(target, 5L) { error("lost") }
            }
            assertNotNull(failure)
            assertEquals(if (route == "candidate") 1 else 0, restores)
            assertEquals(route.takeUnless { it == "candidate" }, process)
        }
    }

    @Test fun lateStationInviteOrNewCredentialsBlockSaeAtTheFinalLiveGate() {
        for (event in listOf("station", "invite", "credentials")) {
            val gate = CarHotspotReconnect.LiveJoinGate(replacingCredentials = false, allowStation = true)
            var sent = 0
            assertTrue(gate.submit({ false }, { false }, { true }) { sent++ })
            val failure = WifiApRetry.FallbackDecision().apply {
                detachedUnavailable()
                record("association")
            }
            var current = true
            assertFalse(failure.submitSaeAfterAdmission({ request ->
                gate.submit({ event == "station" }, {
                    if (event == "credentials") current = false
                    event == "invite"
                }, { current }, request)
            }) { sent++ })
            assertEquals(1, sent)
            assertTrue(failure.observingFailure())
        }
    }

    @Test fun rawCredentialChangeDuringBindRestoresPreviousNetworkWhileCaseOnlyKeepsTheJoin() {
        val key = "0123456789abcdef".repeat(4)
        val cached = CarHotspotReconnect.Credentials("CAR-WIFI", key.uppercase(), 2)
        val join = CarHotspotReconnect.CachedJoin(receiver, cached)
        join.markSubmitted(null, CarWifiJoinPolicy.frequency(149))
        val report = CarPlayEndpoint(cached.ssid, key, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, cached.ssid), wifiSecurityType = 2, wifiChannel = 149)
        for (changed in listOf(false, true)) {
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
            val next = report.copy(passphrase = if (changed) key.dropLast(1) + "0" else key.uppercase())
            var process: String? = "old"
            val binding = RawKeyBinding<String>({ process }, { process = it; true }, {})
            val failure = binding.bind("candidate", {
                process = "candidate"
                assertTrue(inbox.offer(next))
                null
            }, owns = { true }) { !inbox.credentialsChanged { report.matchesHotspotRequest(it) } }
            assertEquals(if (changed) CarWifiFailure.UNVERIFIED_NETWORK else null, failure)
            assertEquals(if (changed) "old" else "candidate", process)
            assertEquals(!changed, join.canReuse(next, requireLive = true))
            assertEquals(changed, inbox.shouldRetryJoin(report, checkJoinChannel = true))
            assertSame(next, inbox.poll())
        }
    }

    @Test fun failedRawReplacementConsumesOnlyQueuedCredentialRepeats() {
        val generation = Iap2EndpointGeneration()
        val key = "0123456789abcdef".repeat(4)
        val report = CarPlayEndpoint("car", key, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "car"), wifiSecurityType = 2, wifiChannel = 149,
            legacyWifiConfiguration = true, sourceGeneration = generation)
        for (next in listOf(report.copy(passphrase = "1".repeat(64)), report.copy(wifiChannel = 157),
                report.copy(airPlayPort = 7000, ipAddresses = listOf("192.168.5.2")),
                report.copy(sourceGeneration = Iap2EndpointGeneration()))) {
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
            assertTrue(inbox.offer(report.copy(passphrase = key.uppercase())))
            assertTrue(inbox.offer(next))
            inbox.consumeFailedRawRepeats(report)
            assertSame(next, inbox.poll())
            assertTrue(inbox.offer(report))
            assertSame(report, inbox.poll())
        }
    }

    @Test fun rawRepeatDuringRollbackOrAfterCleanupRetainsRouteWithoutAnotherJoin() {
        val key = "0123456789abcdef".repeat(4)
        val report = CarPlayEndpoint("car", key, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "car"), wifiSecurityType = 2, wifiChannel = 149,
            legacyWifiConfiguration = true, sourceGeneration = Iap2EndpointGeneration())
        val route = report.copy(passphrase = key.uppercase(), legacyWifiConfiguration = false,
            wifiChannel = null, airPlayPort = 7000, ipAddresses = listOf("192.168.5.2"))
        val owner = Any()
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        var process: Long? = 71L
        val binding = RawKeyBinding<Long>({ process }, {
            assertTrue(inbox.offer(route))
            process = it
            true
        }, { assertEquals("restored", it) })
        assertEquals(CarWifiFailure.UNVERIFIED_NETWORK,
            binding.bind(72L, { process = 72L; null }, { true }) { false })
        assertEquals(71L, process)
        inbox.rememberFailedRawJoin(report, owner, process)
        inbox.consumeFailedRawRepeats(report)
        assertSame(route, inbox.poll())
        assertTrue(inbox.repeatsFailedRawJoin(route, owner, process))
        assertTrue(inbox.offer(report))
        assertSame(report, inbox.poll())
        assertTrue(inbox.repeatsFailedRawJoin(report, owner, process))
        assertFalse(inbox.repeatsFailedRawJoin(report, Any(), process))
    }

    @Test fun failedRawJoinCannotSuppressANewDeliveryWithTheSameOwnerAndNetwork() {
        val report = CarPlayEndpoint("car", "a".repeat(64), 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "car"), wifiSecurityType = 2,
            sourceGeneration = Iap2EndpointGeneration())
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        val owner = Any()
        val request = WifiRequestAssociation<Any, Long>(1)
        assertTrue(request.register(owner))
        assertTrue(request.available(owner, 71L))
        val delivery = requireNotNull(request.deliveryOf(71L))
        inbox.rememberFailedRawJoin(report, owner, 71L, delivery)
        assertTrue(inbox.repeatsFailedRawJoin(report, owner, 71L, request.deliveryOf(71L)))
        assertEquals(1L, request.lost(owner, 71L))
        assertTrue(request.available(owner, 71L))
        assertFalse(inbox.repeatsFailedRawJoin(report, owner, 71L, request.deliveryOf(71L)))
    }

    @Test fun changedCredentialsDuringRollbackAndNewSessionsAreNotSuppressed() {
        val report = CarPlayEndpoint("car", "a".repeat(64), 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "car"), wifiSecurityType = 2, wifiChannel = 149,
            sourceGeneration = Iap2EndpointGeneration())
        val owner = Any()
        for (next in listOf(report.copy(passphrase = "b".repeat(64)), report.copy(wifiChannel = 157),
                report.copy(sourceGeneration = Iap2EndpointGeneration()),
                report.copy(bluetoothHotspot = BluetoothHotspot.fromPeer("02:11:22:33:44:BB", "car")),
                report.copy(passphrase = "CaseSensitive", wifiSecurityType = 4))) {
            val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
            assertTrue(inbox.offer(next))
            inbox.rememberFailedRawJoin(report, owner, 71L)
            assertSame(next, inbox.poll())
            assertFalse(inbox.repeatsFailedRawJoin(report, owner, 71L))
            inbox.rememberFailedRawJoin(report, owner, 71L)
            assertTrue(inbox.offer(next))
            assertFalse(inbox.repeatsFailedRawJoin(next, owner, 71L))
        }
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        inbox.rememberFailedRawJoin(report, owner, 71L)
        assertFalse(inbox.repeatsFailedRawJoin(report, owner, 72L))
        inbox.rememberFailedRawJoin(report, owner, 71L)
        inbox.close()
        assertFalse(inbox.repeatsFailedRawJoin(report, owner, 71L))
    }

    @Test fun cacheCanonicalizesOnlyStrictRawKeys() {
        val key = "ABCD0123".repeat(8)
        assertEquals(key.lowercase(), CarHotspotReconnect.Credentials("fixture", key, 2).passphrase)
        assertEquals(key.take(63), CarHotspotReconnect.Credentials("fixture", key.take(63), 2).passphrase)
        assertEquals("Password", CarHotspotReconnect.Credentials("fixture", "Password", 4).passphrase)
    }

    @Test fun freshReportRechecksSystemAndCtrlAtSubmissionAndBeforeFallback() {
        for (station in listOf(false, true)) {
            val gate = CarHotspotReconnect.LiveJoinGate(replacingCredentials = false, allowStation = true)
            var calls = 0
            var ready = false
            fun submit() = gate.submit({ ready && station }, { ready && !station }, { true }) { calls++ }
            assertTrue(submit())
            ready = true
            assertFalse(submit())
            assertEquals(1, calls)
            assertEquals(station, gate.stationPending)
            assertEquals(!station, gate.invitationPending)
            val first = CarHotspotReconnect.LiveJoinGate(false, true)
            assertFalse(first.submit({ ready && station }, { ready && !station }, { true }) { calls++ })
            assertEquals(1, calls)
        }
    }

    @Test fun staleJoinCannotSubmitAndSameNameAloneCannotBlockNewCredentialsOrLincoln() {
        var calls = 0
        var current = true
        val stale = CarHotspotReconnect.LiveJoinGate(false, true)
        assertFalse(stale.submit({ current = false; false }, { false }, { current }) { calls++ })
        val replacement = CarHotspotReconnect.LiveJoinGate(true, true)
        assertTrue(replacement.submit({ true }, { true }, { true }) { calls++ })
        val strict = CarHotspotReconnect.LiveJoinGate(false, false)
        assertTrue(strict.submit({ true }, { false }, { true }) { calls++ })
        assertFalse(strict.submit({ true }, { true }, { true }) { calls++ })
        assertEquals(2, calls)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun shortWaitLeavesRecoveryOpenAndFreshCredentialsTakePriorityOverRejoin() =
        kotlinx.coroutines.test.runTest {
            val hotspot = checkNotNull(BluetoothHotspot.fromPeer("AA:BB:CC:DD:EE:01", "CAR-WIFI"))
            val old = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
            val inbox = CarHotspotReconnect.EndpointInbox(
                nowMillis = { testScheduler.currentTime }, hasFreshCredentials = { it.canRequestHotspot(hotspot) })
            val replay = CarPlayEndpoint(hotspot.ssid, old.passphrase, 0, null, null, null, emptyList(), null,
                bluetoothHotspot = hotspot)
            assertNull(inbox.awaitReplacementCredentials(old, 12_000, waitUntilMillis = 2_500))
            assertFalse(inbox.offer(replay))
            assertTrue(inbox.canRetryLostHotspot())
            val replacement = replay.copy(passphrase = "new-passphrase")
            assertTrue(inbox.offer(replacement))
            assertFalse(inbox.canRetryLostHotspot())
            assertSame(replacement, inbox.awaitReplacementCredentials(old, 12_000))
        }

    @Test fun cachedHotspotRejectsAnSsidAlsoRememberedForADifferentCar() {
        val peer = "AA:BB:CC:DD:EE:01"
        val other = "AA:BB:CC:DD:EE:02"
        assertTrue(CarHotspotReconnect.cacheSsidMatchesReceiver("Car", peer, emptySet()))
        assertTrue(CarHotspotReconnect.cacheSsidMatchesReceiver("Car", peer, setOf("Car|${peer.lowercase()}", "Other|$other")))
        assertFalse(CarHotspotReconnect.cacheSsidMatchesReceiver("Car", peer, setOf("Car|$peer", "Car|$other")))
    }
    @Test fun knownAclCanSelectItsOwnCachedHotspotWithoutAnExplicitTarget() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        val known = "AA:BB:CC:DD:EE:01"
        val other = "AA:BB:CC:DD:EE:02"
        acl.connected(known, 100)
        assertNull(attempt.candidate(other, 101))
        val trigger = requireNotNull(attempt.candidate(null, 101))
        assertEquals(known, trigger.receiver)
        assertTrue(attempt.submit(trigger, 102))
        assertNull(attempt.candidate(null, 103))
        acl.disconnected(known)
        assertNull(attempt.candidate(null, 104))
        acl.connected(known, 200)
        assertNull(attempt.candidate(null, 30_201))
        assertNull(CarHotspotReconnect.RestoreAttempt(null).candidate(null, 101))
    }
    @Test fun firstReportKeepsAnAcknowledgedInviteOnlyForTheVerifiedHotspot() {
        val peer = "10:11:22:33:44:55"
        val network = "network-359"
        val invitations = CtrlInvitationInbox<String, String, CtrlInvitation<String>> { _, _ -> }
        val epoch = checkNotNull(invitations.select(network))
        invitations.advertise(epoch)
        invitations.addresses(epoch, setOf("local"))
        val receipt = checkNotNull(invitations.accept(epoch))
        assertTrue(invitations.beginAcknowledgement(receipt))
        var credentialsCurrent = true
        val invite = CtrlInvitation("172.16.0.1", 100, epoch, "receiver", peer) { credentialsCurrent }
        invitations.acknowledge(receipt, "local", invite)
        assertSame(invite, invitations.latest.get())
        val live = CarWifiRequestIdentity("CAR-WIFI", "old-password", 2)
        val report = CarPlayEndpoint(live.ssid, live.passphrase, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(peer, live.ssid), wifiSecurityType = 2)
        fun keeps(next: CarPlayEndpoint = report, bound: String = network, owner: String = peer,
                  ssid: String = live.ssid, identity: CarWifiRequestIdentity? = live) =
            CarHotspotReconnect.keepsAcknowledgedInvite(invite, bound, owner, ssid, next, identity)

        assertTrue(keeps())
        assertTrue(keeps(report.copy(wifiChannel = 157)))
        assertTrue(keeps(identity = null)) // Android-managed hotspot with no app-owned request.
        assertFalse(keeps(bound = "new-network"))
        assertFalse(keeps(owner = "10:11:22:33:44:56"))
        assertFalse(keeps(ssid = "other-ssid"))
        assertFalse(keeps(report.copy(passphrase = "new-password")))
        assertFalse(keeps(report.copy(wifiSecurityType = 4)))
        credentialsCurrent = false
        assertFalse(keeps())
        credentialsCurrent = true
        invitations.select("replacement-network")
        assertFalse(keeps())
    }

    @Test fun aDeliveredCachedRequestMatchesOnlyTheSameCarsCompatibleCredentials() {
        val peer = "10:11:22:33:44:55"
        val cached = CarHotspotReconnect.Credentials("CAR-WIFI", "my-passphrase", 2)
        val current = CarPlayEndpoint(cached.ssid, cached.passphrase, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(peer, cached.ssid), wifiSecurityType = 2, wifiChannel = 157)
        assertTrue(cached.matchesLiveReport(peer, current))
        assertTrue(cached.matchesLiveReport(peer, current.copy(wifiChannel = 149)))
        assertFalse(cached.matchesLiveReport(peer, current.copy(passphrase = "new-passphrase")))
        assertFalse(cached.matchesLiveReport(peer, current.copy(wifiSecurityType = 4)))
        assertFalse(cached.matchesLiveReport(peer,
            current.copy(bluetoothHotspot = BluetoothHotspot.fromPeer("10:11:22:33:44:56", cached.ssid))))
    }

    @Test fun cachedRawKeySharesOnlyALiveMatchingSubmissionOutsideBmw() {
        val key = "aBcD0123".repeat(8)
        val hotspot = BluetoothHotspot.fromPeer(receiver, "car")
        val report = CarPlayEndpoint("car", key.uppercase(), 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 2, wifiChannel = 149)
        val join = CarHotspotReconnect.CachedJoin(receiver, CarHotspotReconnect.Credentials("car", key, 2))
        var unavailable = false
        assertFalse(join.sharesSubmission(report, false))
        join.markSubmitted(null, CarWifiJoinPolicy.frequency(149)) { unavailable }
        assertTrue(join.sharesSubmission(report, false))
        assertFalse(join.sharesSubmission(report.copy(wifiChannel = 157), false))
        assertFalse(join.sharesSubmission(report.copy(wifiSecurityType = 4), false))
        assertFalse(join.sharesSubmission(report.copy(passphrase = "b".repeat(64)), false))
        unavailable = true
        assertFalse(join.sharesSubmission(report, false))
        assertTrue(join.sharesSubmission(report, true))
        for (security in listOf(2, 4)) {
            val password = "OrdinaryPassphrase"
            val ordinary = CarHotspotReconnect.CachedJoin(receiver, CarHotspotReconnect.Credentials("car", password, security))
            ordinary.markSubmitted(null, null)
            val normal = report.copy(passphrase = password, wifiSecurityType = security)
            assertFalse(ordinary.sharesSubmission(normal, false))
            assertTrue(ordinary.sharesSubmission(normal, true))
        }
    }

    @Test fun matchingLiveCredentialsPreserveOnlyAnAlreadySubmittedCompatibleRequest() {
        val cached = CarHotspotReconnect.Credentials("CAR-WIFI", "my-passphrase", 2)
        val join = CarHotspotReconnect.CachedJoin(receiver, cached)
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, cached.ssid))
        val report = CarPlayEndpoint(cached.ssid, cached.passphrase, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 2, wifiChannel = 149)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        assertFalse(join.canReuse(report))
        join.markSubmitted(null, CarWifiJoinPolicy.frequency(149))
        assertTrue(inbox.offer(report))
        assertEquals(report, inbox.poll())
        assertTrue(join.canReuse(checkNotNull(inbox.latestFreshCredentials())))
        assertFalse(join.canReuse(report.copy(wifiChannel = 157)))
        assertFalse(join.canReuse(report.copy(passphrase = "new-passphrase")))
        assertFalse(join.canReuse(report.copy(wifiSecurityType = 4)))
    }

    @Test fun lateExactApCanCompleteAnAlreadySubmittedSsidOnlyRequest() {
        val cached = CarHotspotReconnect.Credentials("CAR-WIFI", "my-passphrase", 2)
        val join = CarHotspotReconnect.CachedJoin(receiver, cached)
        val bssid = "02:11:22:33:44:EE"
        val otherAp = "02:11:22:33:44:FF"
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, cached.ssid, bssid))
        val report = CarPlayEndpoint(cached.ssid, cached.passphrase, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 2, wifiChannel = 149)

        join.markSubmitted(null, null)
        assertTrue(join.canReuse(report))
        assertFalse(join.matchesAssociatedAp(report, null))
        assertFalse(join.matchesAssociatedAp(report, otherAp))
        assertTrue(join.matchesAssociatedAp(report, bssid))

        join.markSubmitted(bssid, CarWifiJoinPolicy.frequency(149))
        assertTrue(join.matchesAssociatedAp(report, null))
        assertFalse(join.matchesAssociatedAp(report, otherAp))
        join.markSubmitted(otherAp, null)
        assertFalse(join.canReuse(report))
    }

    @Test fun cachedChannelRetryRechecksCtrlAndStationWithoutReclaimingTheAcl() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        acl.connected(receiver, 1_000)
        val trigger = checkNotNull(attempt.candidate(receiver, 1_000))
        val join = CarHotspotReconnect.CachedJoin(receiver, CarHotspotReconnect.Credentials("CAR-WIFI", "password", 2))
        val ctrlLock = Any()
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        var systemJoined = false
        var ctrlPending = false
        var claims = 0
        var requests = 0
        val admission = io.github.hypercar.net.WifiApRetry.Admission({ true }, recheck = true) { request ->
            inbox.submitCachedWifi(ctrlLock, { !systemJoined && !ctrlPending }) {
                join.submitAfterAdmission({ claims++; attempt.submit(trigger, 1_500, it) }, request)
            }
        }
        fun submit() = admission.submit {
            requests++
            join.markSubmitted(null, if (requests == 1) 5180 else null)
        }
        assertTrue(submit())
        systemJoined = true
        assertFalse(submit())
        systemJoined = false
        ctrlPending = true
        assertFalse(submit())
        assertEquals(1, requests)
        ctrlPending = false
        assertTrue(submit())
        assertEquals(1, claims)
        assertEquals(2, requests)
    }

    @Test fun finalCachedRequestAdmissionLetsTheSystemCtrlAndCurrentCredentialsWin() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        val ctrlLock = Any()
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        acl.connected(receiver, 1_000)
        val trigger = checkNotNull(attempt.candidate(receiver, 1_000))
        acl.onDisconnect(receiver, profileDrop = false, observedAt = 3_781, retainForBmwWifiHandoff = true)
        var requests = 0
        fun submit(systemJoined: Boolean = false, ctrlPending: Boolean = false): Boolean =
            inbox.submitCachedWifi(ctrlLock, { !systemJoined && !ctrlPending && inbox.latestFreshCredentials() == null }) {
                attempt.submit(trigger, 9_000) { requests++ }
            }
        assertFalse(submit(systemJoined = true))
        assertFalse(submit(ctrlPending = true))
        val source = Iap2EndpointGeneration()
        val report = CarPlayEndpoint("car", "password", 0, null, null, null, emptyList(), null, sourceGeneration = source)
        assertTrue(inbox.offer(report))
        assertFalse(submit())
        assertEquals(0, requests)
        assertSame(report, inbox.poll())
        assertFalse(submit())
        source.retire()
        assertTrue(submit())
        assertFalse(submit())
        assertEquals(1, requests)
    }

    @Test fun channelOnlyUpdateRetriesAnUnfinishedJoinForTheSameHotspot() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer("10:11:22:33:44:55", "CAR-WIFI"))
        val old = CarPlayEndpoint(hotspot.ssid, "passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiChannel = 149)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        assertTrue(inbox.offer(old.copy(wifiChannel = 0)))
        assertFalse(inbox.joinChannelChanged(old))
        assertTrue(inbox.offer(old.copy(wifiChannel = 157)))
        assertTrue(inbox.shouldRetryJoin(old, checkJoinChannel = true))
        assertFalse(inbox.shouldRetryJoin(old))
        assertFalse(inbox.joinChannelChanged(old.copy(wifiChannel = 157)))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun wifiEventWakesEndpointWaitWithoutWaitingForThePollTick() = kotlinx.coroutines.test.runTest {
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        val changes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        changes.trySend(Unit).getOrThrow()
        val start = testScheduler.currentTime
        assertNull(inbox.receive(1_000, changes))
        assertEquals(start, testScheduler.currentTime)
        changes.close()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun acknowledgedCtrlInviteWakesEndpointWaitWithoutCreatingAnEndpoint() = kotlinx.coroutines.test.runTest {
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        val invitations = CtrlInvitationInbox<String, String, CtrlInvitation<String>> { _, _ ->
            inbox.signalStateChanged()
        }
        val epoch = checkNotNull(invitations.select("network"))
        invitations.advertise(epoch)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { inbox.receive(1_000) }
        val start = testScheduler.currentTime
        val invite = CtrlInvitation("192.168.1.1", start, epoch, null)
        val receipt = checkNotNull(invitations.accept(epoch))
        assertTrue(invitations.beginAcknowledgement(receipt))
        invitations.acknowledge(receipt, "local", invite)
        testScheduler.runCurrent()
        assertFalse(waiter.isCompleted)
        invitations.addresses(epoch, setOf("local"))
        assertSame(invite, invitations.latest.get())
        assertNull(waiter.await())
        assertEquals(start, testScheduler.currentTime)
    }

    @Test fun cachedHotspotPrioritizesLocalRequestWhenThereIsWorkingInternetToKeep() {
        assertTrue(CarHotspotReconnect.preferLocalRequest(true, true, true, false))
        assertFalse(CarHotspotReconnect.preferLocalRequest(true, true, true, false, possibleCarWifi = true))
        assertFalse(CarHotspotReconnect.preferLocalRequest(false, true, true, false))
        assertFalse(CarHotspotReconnect.preferLocalRequest(true, false, true, false))
        assertFalse(CarHotspotReconnect.preferLocalRequest(true, true, false, false))
        assertFalse(CarHotspotReconnect.preferLocalRequest(true, true, true, true))
    }

    @Test fun onlyAutomaticCacheRestoreGivesSavedSystemWifiAnAssociationWindow() {
        val edge = CarHotspotReconnect.AclTrigger.Edge("AA:BB:CC:DD:EE:01", 10_000)
        assertEquals(6_000L, CarHotspotReconnect.systemAutojoinWaitMillis(edge, 12_000, true))
        assertEquals(1L, CarHotspotReconnect.systemAutojoinWaitMillis(edge, 17_999, true))
        assertEquals(0L, CarHotspotReconnect.systemAutojoinWaitMillis(edge, 18_000, true))
        assertEquals(0L, CarHotspotReconnect.systemAutojoinWaitMillis(edge, 12_000, false))
        assertEquals(0L, CarHotspotReconnect.systemAutojoinWaitMillis(null, 12_000, true))
    }

    @Test fun recoveryAcceptsNewSecurityWithTheSameSsidAndPassword() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer("10:11:22:33:44:55", "CAR-WIFI"))
        val old = CarPlayEndpoint(hotspot.ssid, "fixture-pass", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 2)
        val lost = CarWifiRequestIdentity(hotspot.ssid, "fixture-pass", 2)
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { 100L },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.beginWifiRecovery(lost, 1_000L)
        assertFalse(inbox.offer(old))
        assertFalse(inbox.offer(old.copy(wifiSecurityType = 3)))
        assertFalse(inbox.offer(old.copy(wifiSecurityType = null)))
        assertFalse(inbox.offer(old.copy(wifiSecurityType = 1)))
        val replacement = old.copy(wifiSecurityType = 4)
        assertFalse(inbox.offer(replacement.copy(
            replayedWifiConfiguration = Iap2Messages.WifiConfiguration(hotspot.ssid, "fixture-pass", 6, 2))))
        assertTrue(inbox.offer(replacement))
        assertSame(replacement, inbox.awaitReplacementCredentials(lost, 1_000L))
        assertFalse(inbox.offer(old))
    }

    @Test fun recoveryAfterSaeDeliveryRetiresMixedAndWpa3ButAllowsPureWpa2() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val mixed = CarPlayEndpoint(hotspot.ssid, "fixture-pass", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 3, declaresTransition = true)
        val lost = CarWifiRequestIdentity(hotspot.ssid, "fixture-pass", 3).forRecovery(saeSubmitted = true)
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { 100L },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.beginWifiRecovery(lost, 1_000L)
        assertFalse(inbox.offer(mixed))
        assertFalse(inbox.offer(mixed.copy(wifiSecurityType = 4, declaresTransition = false)))
        val wpa2 = mixed.copy(wifiSecurityType = 2, declaresTransition = false)
        assertTrue(inbox.offer(wpa2))
        assertSame(wpa2, inbox.awaitReplacementCredentials(lost, 1_000L))
        val history = io.github.hypercar.iap2.Iap2WifiCredentialHistory().forReceiver(receiver)
        history.retireRecoveryCredential(lost)
        assertTrue(history.isRetiredRecoveryCredential(hotspot.ssid, "fixture-pass", 3))
        assertTrue(history.isRetiredRecoveryCredential(hotspot.ssid, "fixture-pass", 4))
        assertFalse(history.isRetiredRecoveryCredential(hotspot.ssid, "fixture-pass", 2))
    }

    @Test fun replacementMayChangeOnlyTheKnownBssid() = kotlinx.coroutines.test.runTest {
        val oldAp = "12:00:00:00:00:AA"
        val newAp = "12:00:00:00:00:BB"
        val peer = "10:11:22:33:44:55"
        val ssid = "CAR-WIFI"
        val lost = CarWifiRequestIdentity(ssid, "fixture-pass", 2, oldAp)
        val old = CarPlayEndpoint(ssid, lost.passphrase, 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(peer, ssid, oldAp), wifiSecurityType = 2)
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { 100L },
            hasFreshCredentials = { it.bluetoothHotspot?.peer == peer })
        inbox.beginWifiRecovery(lost, 1_000L)
        assertFalse(inbox.offer(old))
        assertFalse(inbox.offer(old.copy(bluetoothHotspot = BluetoothHotspot.fromPeer(peer, ssid))))
        val replacement = old.copy(bluetoothHotspot = BluetoothHotspot.fromPeer(peer, ssid, newAp))
        assertTrue(inbox.offer(replacement))
        assertSame(replacement, inbox.awaitReplacementCredentials(lost, 1_000L))
    }

    private val receiver = "02:11:22:33:44:AA"
    private val other = "02:11:22:33:44:BB"

    @Test fun pendingJoinRetriesWhenOnlyTheAuthenticationModeChanges() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val old = CarPlayEndpoint(hotspot.ssid, "password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, wifiSecurityType = 2)
        inbox.offer(old.copy(wifiSecurityType = 4))
        assertTrue(inbox.shouldRetryJoin(old))
        assertFalse(inbox.shouldRetryJoin(old.copy(wifiSecurityType = 4)))
    }

    @Test
    fun manualReconnectToASelectedPairedCarMayRestoreWifi() {
        assertNull(CarHotspotReconnect.credentialBlockReason(receiver, receiver.lowercase(), paired = true, desktop = false))
    }

    @Test
    fun manualTargetResolvesUniquePairedCarOrActiveAclWithoutGuessingAmbiguousCars() {
        val pairedOne = setOf(receiver)
        val pairedTwo = setOf(receiver, other)
        val unpaired = "02:11:22:33:44:CC"
        // Explicit selection always takes precedence.
        assertEquals(other, CarHotspotReconnect.resolveManualTarget(other, receiver, receiver, pairedTwo))
        // Unique paired bonded car resolves even when no target is selected and ACL is absent.
        assertEquals(receiver, CarHotspotReconnect.resolveManualTarget(null, null, null, pairedOne))
        // Multiple paired cars require an active iAP2 or current ACL match instead of guessing.
        assertNull(CarHotspotReconnect.resolveManualTarget(null, null, null, pairedTwo))
        assertEquals(receiver, CarHotspotReconnect.resolveManualTarget(null, receiver.lowercase(), null, pairedTwo))
        assertEquals(other, CarHotspotReconnect.resolveManualTarget(null, null, other.lowercase(), pairedTwo))
        // An active unpaired session or unknown ACL must never fall back to another paired car.
        assertNull(CarHotspotReconnect.resolveManualTarget(null, unpaired, null, pairedOne))
        assertNull(CarHotspotReconnect.resolveManualTarget(null, null, unpaired, pairedOne))
        // No paired cars or invalid MAC entries stay unselected.
        assertNull(CarHotspotReconnect.resolveManualTarget(null, null, null, emptySet()))
        assertNull(CarHotspotReconnect.resolveManualTarget(null, null, null, setOf("not-a-mac")))
        // Case-insensitive duplicates collapse to the single car.
        assertEquals(receiver, CarHotspotReconnect.resolveManualTarget(null, null, null, setOf(receiver, receiver.lowercase())))
    }

    @Test
    fun desktopReceiversKeepTheExistingPath() {
        assertEquals("desktop_receiver", CarHotspotReconnect.credentialBlockReason(receiver, receiver, paired = true, desktop = true))
    }

    @Test
    fun automaticRestoreNeedsARecentAclForTheSelectedReceiver() {
        val acl = CarHotspotReconnect.AclTrigger()
        assertNull(acl.candidate(receiver, 1_000))
        acl.connected(receiver, 1_000)
        assertNull(acl.candidate(null, 1_001))
        assertNull(acl.candidate(other, 1_002))
        assertNull(acl.candidate(receiver, 999))
        assertNotNull(acl.candidate(receiver.lowercase(), 1_003))
    }

    @Test
    fun duplicateAclCannotSpendAnotherCacheAttemptUntilTheNextConnection() {
        val acl = CarHotspotReconnect.AclTrigger()
        acl.connected(receiver, 1_000)
        val edge = checkNotNull(acl.candidate(receiver, 1_000))
        assertTrue(acl.submit(edge, 1_000))
        acl.connected(receiver.lowercase(), 1_050)
        assertNull(acl.candidate(receiver, 1_050))
        acl.disconnected(other)
        assertTrue(acl.isCurrent(edge, 1_050))
        acl.disconnected(receiver)
        assertFalse(acl.isCurrent(edge, 1_050))
        acl.connected(receiver, 1_100)
        assertNotNull(acl.candidate(receiver, 1_100))
    }

    @Test fun shortAclDropStillAllowsOneRequestWithoutRefreshingItsAge() {
        val acl = CarHotspotReconnect.AclTrigger()
        acl.connected(receiver, 1_000)
        val edge = checkNotNull(acl.candidate(receiver, 1_000))
        assertTrue(acl.onDisconnect(receiver, profileDrop = false, observedAt = 1_004))
        assertSame(edge, acl.candidate(receiver, 1_005))
        assertNull(acl.candidate(other, 1_005))
        assertTrue(acl.submit(edge, 1_006))
        acl.connected(receiver.lowercase(), 1_010)
        acl.onDisconnect(receiver, profileDrop = true, observedAt = 1_013)
        assertTrue(acl.isCurrent(edge, 12_000))
        assertNull(acl.candidate(receiver, 12_000))
        assertFalse(acl.isCurrent(edge, 31_001))
        acl.connected(receiver, 31_002)
        assertNotNull(acl.candidate(receiver, 31_002))
    }

    @Test fun retainedAclCannotWakeTheServiceAfterAReplacementOrExpiry() {
        val acl = CarHotspotReconnect.AclTrigger()
        val epoch = ProjectionTargetEpoch()
        val source = epoch.observeAcl(receiver, 1_000)
        acl.connected(receiver, 1_000, source)
        val start = checkNotNull(epoch.captureServiceStart(
            io.github.hypercar.settings.ProjectionTarget.CarPlay, 1, source = source))
        acl.onDisconnect(receiver, profileDrop = false, observedAt = 1_005)
        epoch.retireAcl(receiver)
        fun allows(now: Long) = epoch.allowsServiceStart(start, io.github.hypercar.settings.ProjectionTarget.CarPlay,
            automaticRequest = 1, currentPeer = receiver, retainedAcl = { acl.matchesWake(it, now) })
        assertTrue(allows(1_006))
        assertFalse(allows(31_001))
        acl.connected(other, 1_007, epoch.observeAcl(other, 1_007))
        assertFalse(allows(1_008))
    }

    @Test fun pairedBmwAclDropKeepsOneCachedJoinThroughSystemAutojoinGrace() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        val epoch = ProjectionTargetEpoch()
        val projection = io.github.hypercar.settings.ProjectionTarget.CarPlay
        val source = epoch.observeAcl(receiver, 1_000)
        acl.connected(receiver, 1_000, source)
        val start = checkNotNull(epoch.captureServiceStart(projection, 1, source = source))
        val trigger = checkNotNull(attempt.candidate(receiver, 1_010))
        val edge = checkNotNull(trigger.acl)

        // Observed on a paired car, the ACL was gone in 2,781 ms.
        assertTrue(acl.onDisconnect(receiver, profileDrop = false, observedAt = 3_781,
            retainForBmwWifiHandoff = true))
        epoch.retireAcl(receiver)
        assertTrue(epoch.allowsServiceStart(start, projection, automaticRequest = 1, currentPeer = receiver,
            retainedAcl = { acl.matchesWake(it, 3_782) }))
        assertEquals(5_219L, CarHotspotReconnect.systemAutojoinWaitMillis(edge, 3_781, savedAutojoin = true))
        assertTrue(attempt.submit(trigger, 9_000))
        assertTrue(acl.isCurrent(edge, 21_000))
        assertNull(attempt.candidate(receiver, 21_000))
        assertFalse(acl.isCurrent(edge, 31_001))
    }

    @Test fun pairedBmwAclDisconnectAfterTheRestoreWindowClearsTheOldWake() {
        val acl = CarHotspotReconnect.AclTrigger()
        acl.connected(receiver, 1_000)
        val edge = checkNotNull(acl.candidate(receiver, 1_000))
        assertTrue(acl.onDisconnect(receiver, profileDrop = false, observedAt = 31_001,
            retainForBmwWifiHandoff = true))
        assertFalse(acl.isCurrent(edge, 31_001))
        acl.connected(receiver, 31_002)
        assertEquals(31_002L, acl.candidate(receiver, 31_002)?.observedAt)
    }

    @Test
    fun expiredOrClearedAclCannotWakeCachedWifi() {
        val acl = CarHotspotReconnect.AclTrigger()
        acl.connected(receiver, 1_000)
        assertNull(acl.candidate(receiver, 61_000))
        acl.disconnected(receiver)
        acl.connected(receiver, 62_000)
        acl.disconnected()
        assertNull(acl.candidate(receiver, 62_000))
    }

    @Test
    fun newAclCanRetryCacheWhileTheSameAutomaticAttemptIsWaiting() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        acl.connected(receiver, 1_000)
        val first = checkNotNull(attempt.candidate(receiver, 1_000)?.acl)
        acl.disconnected(receiver) // The first edge drops before the grace period finishes.
        assertFalse(acl.isCurrent(first, 1_500))
        assertNull(attempt.candidate(receiver, 1_500))
        acl.connected(receiver, 1_600)
        val second = checkNotNull(attempt.candidate(receiver, 1_600))
        assertTrue(attempt.submit(second, 1_600))
        acl.connected(receiver.lowercase(), 1_610)
        assertNull(attempt.candidate(receiver, 1_610))

        val manual = CarHotspotReconnect.RestoreAttempt(null)
        assertNotNull(manual.candidate(receiver, 1_000))
        assertNull(manual.candidate(receiver, 1_600))
    }

    @Test fun longAclDisconnectReleasesCacheTriggerWithoutForwardingProfileDrop() {
        val acl = CarHotspotReconnect.AclTrigger()
        acl.connected(receiver, 100)
        val old = checkNotNull(acl.candidate(receiver, 100))
        assertTrue(acl.submit(old, 100))
        assertFalse(acl.onDisconnect(receiver, profileDrop = true, observedAt = 2_000))
        assertFalse(acl.isCurrent(old, 2_000))
        acl.connected(receiver, 2_100)
        assertNotNull(acl.candidate(receiver, 2_100))
        assertTrue(acl.onDisconnect(receiver, profileDrop = false, observedAt = 2_101))
    }

    @Test fun blockedRestoreDoesNotSpendTheNewAclUntilAndroidSubmission() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        acl.connected(receiver, 100)
        val old = checkNotNull(attempt.candidate(receiver, 100))
        assertTrue(attempt.submit(old, 100))
        acl.onDisconnect(receiver, profileDrop = true, observedAt = 1_500)
        acl.connected(receiver, 1_600)
        val new = checkNotNull(attempt.candidate(receiver, 1_600))
        // The previous hotspot remains bound, so the request is skipped before submission.
        assertFalse(CarHotspotReconnect.canReplaceBinding(1, null, "car", "car"))
        assertSame(new.acl, attempt.candidate(receiver, 1_601)?.acl)
        assertFalse(attempt.submit(old, 1_601))
        assertTrue(CarHotspotReconnect.canReplaceBinding<Int>(null, null, null, "car"))
        assertTrue(attempt.submit(new, 1_602))
        assertFalse(attempt.submit(new, 1_602))
        assertNull(attempt.candidate(receiver, 1_602))
    }

    @Test fun synchronousAndroidRejectionReturnsOnlyTheSubmittingAclOpportunity() {
        val acl = CarHotspotReconnect.AclTrigger()
        val attempt = CarHotspotReconnect.RestoreAttempt(acl)
        acl.connected(receiver, 100)
        val first = checkNotNull(attempt.candidate(receiver, 100))
        assertTrue(runCatching {
            attempt.submit(first, 1_000) { throw IllegalStateException("Android rejected") }
        }.isFailure)
        assertSame(first.acl, attempt.candidate(receiver, 1_001)?.acl)
        assertTrue(runCatching {
            attempt.submit(first, 1_002) {
                acl.disconnected(receiver)
                acl.connected(receiver, 1_003)
                val next = checkNotNull(attempt.candidate(receiver, 1_003))
                check(attempt.submit(next, 1_003))
                throw IllegalStateException("old submission rejected")
            }
        }.isFailure)
        assertNull(attempt.candidate(receiver, 1_004))
    }

    @Test fun delayedLossFromTheOldRequestCannotStopTheSameAttemptAfterPasswordChange() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val oldPassword = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        var oldRequestIsCurrent = true
        val mayStop = { inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = true) { oldRequestIsCurrent } }
        assertTrue(mayStop())
        inbox.offer(CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot))
        assertEquals("new-passphrase", inbox.poll()?.passphrase)
        assertFalse(mayStop())
        oldRequestIsCurrent = false
        assertFalse(inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = false) { oldRequestIsCurrent })
        assertTrue(inbox.canStopAfterWifiLoss(CarWifiRequestIdentity(hotspot.ssid, "new-passphrase"),
            replacementAllowed = true) { true })
    }

    @Test fun firstPairingCanPublishAfterTheOnlyBluetoothReportHasBeenConsumed() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "NEW-BMW", "AA:BB:CC:DD:EE:03"))
        val proof = CtrlNetworkProof<String>()
        val inbox = CarHotspotReconnect.EndpointInbox(
            hasFreshCredentials = { it.canRequestHotspot(hotspot) },
            onFreshCredentialsEnqueued = { proof.revoke() },
        )
        val endpoint = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        assertTrue(inbox.offer(endpoint))
        assertSame(endpoint, inbox.poll())
        val credentialRevision = checkNotNull(inbox.ctrlRevisionFor(endpoint, proof::revision))
        proof.select("network")
        val publication = CarHotspotReconnect.BoundCtrlPublication(endpoint, "network", credentialRevision)
        fun publish(observedSsid: String?, observedBssid: String?, queriedSsid: String? = observedSsid,
                    queriedBssid: String? = observedBssid): Boolean {
            if (!publication.isCurrent("network", hotspot)) return false
            val revision = inbox.ctrlRevisionFor(endpoint) {
                proof.revisionForBoundCredentials("network", publication.credentialRevision)
            } ?: return false
            return KnownCarNetworkPolicy.bmwPublishedApMatches(
                hotspot.ssid, hotspot.bssid, queriedSsid, queriedBssid, null, observedSsid, observedBssid,
            ) &&
                proof.confirm("network", revision, hotspot.peer)
        }

        val oldRevision = proof.revision()
        proof.revokeObservation("network")
        assertFalse(publish("OLD-BMW", "AA:BB:CC:DD:EE:04", hotspot.ssid, hotspot.bssid))
        assertFalse(proof.confirm("network", oldRevision, hotspot.peer))
        assertNull(proof.ticket("network"))
        assertNull(inbox.poll())
        assertTrue(publish(hotspot.ssid, hotspot.bssid))
        val ticket = proof.ticket("network")
        assertEquals(hotspot.peer, ticket?.receiver)

        // The AP can also change while the original registration is still completing.
        proof.revokeObservation("network")
        assertFalse(proof.isCurrent(ticket))
        assertFalse(publish(hotspot.ssid, "AA:BB:CC:DD:EE:04"))
        assertTrue(publish(hotspot.ssid, hotspot.bssid))
        assertEquals(hotspot.peer, proof.ticket("network")?.receiver)
    }

    @Test fun pendingBoundCtrlPublicationExpiresOnNetworkPeerOrCredentialChange() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "BMW"))
        val otherPeer = checkNotNull(BluetoothHotspot.fromPeer("AA:BB:CC:DD:EE:02", hotspot.ssid))
        val generation = Iap2EndpointGeneration()
        val endpoint = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, sourceGeneration = generation)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        assertTrue(inbox.offer(endpoint))
        assertSame(endpoint, inbox.poll())
        val publication = CarHotspotReconnect.BoundCtrlPublication(endpoint, "network", 1L)
        assertTrue(publication.isCurrent("network", hotspot))
        assertFalse(publication.isCurrent("replacement-network", hotspot))
        assertFalse(publication.isCurrent("network", otherPeer))
        assertTrue(inbox.offer(endpoint.copy(passphrase = "new-passphrase")))
        assertNull(inbox.ctrlRevisionFor(endpoint) { 2L })
        generation.retire()
        assertFalse(publication.isCurrent("network", hotspot))
    }

    @Test fun provisionalCachedWifiCanReverifyTheSameRouteAfterShortLivedApConflict() {
        val proof = CtrlNetworkProof<Int>()
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        val network = 4
        val ssid = "BMW"
        val bssid = "12:34:56:78:90:AB"
        val binding = CarHotspotReconnect.Handoff.CtrlBinding(request, network, receiver, ssid, bssid, proof.revision())
        assertTrue(handoff.begin(request, receiver))
        handoff.bind(request, network, binding)
        proof.select(network)
        fun publish(queriedSsid: String, monitorSsid: String): Boolean {
            val current = handoff.provisionalCtrlBinding ?: return false
            val revision = proof.revisionForBoundCredentials(current.network, current.credentialRevision) ?: return false
            return KnownCarNetworkPolicy.bmwPublishedApMatches(
                current.ssid, current.bssid, queriedSsid, bssid, null, monitorSsid, bssid,
            ) && proof.confirm(current.network, revision, current.receiver)
        }

        assertTrue(publish(ssid, ssid))
        val firstTicket = proof.ticket(network)
        proof.revokeObservation(network)
        assertFalse(proof.isCurrent(firstTicket))
        assertNull(handoff.discoveryToken()) // Other networks cannot take over during a provisional bind.
        assertFalse(publish(ssid, "Home"))
        assertNull(proof.ticket(network))
        assertTrue(publish(ssid, ssid))
        assertSame(binding, handoff.provisionalCtrlBinding)
        proof.revoke(network)
        assertFalse(publish(ssid, ssid))
        handoff.confirm(network)
        assertNull(handoff.provisionalCtrlBinding)
        assertTrue(handoff.canCommitDiscovery(handoff.discoveryToken()))
    }

    @Test fun failedRawReplacementCanReproveOnlyTheLiveCachedBmwLease() {
        val owner = Any()
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val proof = CtrlNetworkProof<Int>()
        proof.select(4)
        val old = CarHotspotReconnect.Handoff.CtrlBinding(owner, 4, receiver, "BMW", "12:34:56:78:90:ab", proof.revision())
        assertTrue(handoff.begin(owner, receiver))
        handoff.bind(owner, 4, old)
        assertTrue(proof.confirm(4, old.credentialRevision, receiver))
        val invitation = proof.ticket(4)
        val report = CarPlayEndpoint("BMW", "ab".repeat(32), 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiver, "BMW"), wifiSecurityType = 2)
        val inbox = CarHotspotReconnect.EndpointInbox(onFreshCredentialsEnqueued = { proof.revoke() },
            hasFreshCredentials = { it.passphrase != null })
        assertTrue(inbox.offer(report))
        assertSame(report, inbox.poll())
        val revision = checkNotNull(inbox.ctrlRevisionFor(report, proof::revision))
        assertNull(proof.revisionForBoundCredentials(4, old.credentialRevision))
        assertFalse(handoff.revalidateCtrl(old, report, revision) { false })
        assertFalse(handoff.revalidateCtrl(old, report.copy(wifiSecurityType = 4), revision) { true })
        assertFalse(handoff.revalidateCtrl(old, report.copy(passphrase = "normal-password"), revision) { true })
        assertFalse(handoff.revalidateCtrl(old, report.copy(
            bluetoothHotspot = BluetoothHotspot.fromPeer("02:11:22:33:44:BB", "BMW")), revision) { true })
        assertSame(old, handoff.provisionalCtrlBinding)
        assertTrue(handoff.revalidateCtrl(old, report, revision) {
            inbox.ctrlRevisionFor(report) { proof.revisionForBoundCredentials(4, revision) } != null
        })
        val current = checkNotNull(handoff.provisionalCtrlBinding)
        assertEquals(old.bssid, current.bssid)
        assertSame(owner, current.request)
        assertTrue(proof.confirm(4, current.credentialRevision, receiver))
        assertFalse(proof.isCurrent(invitation))
        assertFalse(handoff.revalidateCtrl(old, report, revision) { true })
        assertFalse(handoff.revalidateCtrl(current, report, revision) { true })
        assertTrue(inbox.offer(report.copy(passphrase = "cd".repeat(32))))
        assertNull(inbox.ctrlRevisionFor(report, proof::revision))
        assertNull(proof.revisionForBoundCredentials(4, current.credentialRevision))
        assertFalse(handoff.revalidateCtrl(current, report, proof.revision()) {
            handoff.clear(owner)
            true
        })
        assertNull(handoff.provisionalCtrlBinding)
    }

    @Test fun newCredentialsRevokeCtrlBeforeTheyCanBeTakenFromTheInbox() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val proof = io.github.hypercar.net.CtrlNetworkProof<String>()
        proof.select("network")
        val revision = proof.revision()
        assertTrue(proof.confirm("network", revision))
        val oldTicket = proof.ticket("network")
        val invitation = io.github.hypercar.net.CtrlInvitation("192.168.1.1", 0,
            io.github.hypercar.net.CtrlInvitationInbox.Epoch("network"), null,
            proofIsCurrent = { proof.isCurrent(oldTicket) })
        assertTrue(invitation.isOn("network"))
        val inbox = CarHotspotReconnect.EndpointInbox(
            onFreshCredentialsEnqueued = { proof.revoke() },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) },
        )
        val old = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val next = old.copy(passphrase = "new-passphrase")
        assertTrue(inbox.offer(next))
        assertFalse(proof.isCurrent(oldTicket))
        assertEquals(next, inbox.poll())
        assertNull(inbox.ctrlRevisionFor(old, proof::revision))
        assertEquals(proof.revision(), inbox.ctrlRevisionFor(next, proof::revision))
        assertTrue(proof.confirm("network", proof.revision()))
        assertFalse(invitation.isOn("network"))
    }

    @Test fun nativeAdoptionAndCredentialPublicationShareOneCommitLock() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val boundary = Any()
        val inbox = CarHotspotReconnect.EndpointInbox(boundary, hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val readyToPublish = java.util.concurrent.CountDownLatch(1)
        val published = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            readyToPublish.countDown()
            inbox.offer(CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
                bluetoothHotspot = hotspot))
            published.countDown()
        }
        handOffControlSocket(Mutex(), boundary, closeUnclaimed = { error("adopted socket closed") },
            checkCurrent = { check(!inbox.hasPendingCredentials()) }, prepare = {},
            start = { _, transfer ->
                transfer {
                    assertTrue(Thread.holdsLock(boundary))
                    writer.start()
                    assertTrue(readyToPublish.await(1, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(1L, published.count)
                }
            })
        assertTrue(published.await(1, java.util.concurrent.TimeUnit.SECONDS))
        writer.join(1_000)
        assertEquals("new-passphrase", inbox.poll()?.passphrase)
    }

    @Test fun lossAfterNativeHandoffRejectsPendingVideoActivationAndKeepsNewCredentials() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val oldPassword = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        val newEndpoint = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val starting = ProactiveActivation()
        assertTrue(inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = false, activation = starting) { true })
        inbox.offer(newEndpoint)
        assertFalse(inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = false, activation = starting) { false })
        assertFalse(starting.result.isCompleted)

        assertFalse(inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = false, activation = starting) { true })
        assertTrue(starting.result.isCompleted)
        starting.videoReady()
        assertNotNull(starting.result.await())
        assertTrue(starting.requiresFreshInvitation)
        assertSame(newEndpoint, inbox.poll())

        val ready = ProactiveActivation().apply { videoReady() }
        assertTrue(inbox.canStopAfterWifiLoss(oldPassword, replacementAllowed = false, activation = ready) { true })
        assertNull(ready.result.await())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun lossBeforeCredentialsWaitsWithinTheSameActivationRecoveryWindow() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val old = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        val oldEndpoint = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val newEndpoint = oldEndpoint.copy(passphrase = "new-passphrase")
        val inbox = CarHotspotReconnect.EndpointInbox(
            nowMillis = { testScheduler.currentTime }, hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val activation = ProactiveActivation()
        assertTrue(activation.interceptWifiLoss(old, 100))
        val loss = checkNotNull(activation.wifiLoss)
        assertTrue(activation.interceptWifiLoss(old, 200))
        assertSame(loss, activation.wifiLoss)
        assertNotNull(activation.result.await())

        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            inbox.awaitReplacementCredentials(loss.credentials, 1_000)
        }
        inbox.offer(oldEndpoint)
        kotlinx.coroutines.delay(200)
        assertFalse(waiting.isCompleted)
        inbox.offer(newEndpoint)
        assertSame(newEndpoint, waiting.await())
        assertSame(newEndpoint, inbox.newestCredentials(oldEndpoint))

        val empty = CarHotspotReconnect.EndpointInbox(
            nowMillis = { testScheduler.currentTime }, hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        empty.offer(oldEndpoint)
        assertNull(empty.awaitReplacementCredentials(loss.credentials, 1_200))
        assertEquals(1_200L, testScheduler.currentTime)
        assertFalse(ProactiveActivation().apply { videoReady() }.interceptWifiLoss(old, 100))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun beforeDeadlinePublicationSurvivesDelayedWakeAndTimeoutClosesOnlyTheExpiredInbox() =
        kotlinx.coroutines.test.runTest {
            val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
            val old = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
            val fresh = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
                bluetoothHotspot = hotspot)
            var elapsed = 0L
            fun inbox() = CarHotspotReconnect.EndpointInbox(
                nowMillis = { elapsed }, hasFreshCredentials = { it.canRequestHotspot(hotspot) })
            val timely = inbox()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                timely.awaitReplacementCredentials(old, 1_000)
            }
            // Enqueue before the deadline clock ticks, with the waiter already delayed until the
            // scheduler has both the timeout and the channel continuation ready to run.
            testScheduler.advanceTimeBy(1_000)
            elapsed = 999
            timely.offer(fresh)
            elapsed = 1_001
            testScheduler.runCurrent()
            assertSame(fresh, waiting.await())
            assertSame(fresh, timely.poll())

            val expired = inbox()
            val deadline = elapsed + 1_000
            val timingOut = async(start = CoroutineStart.UNDISPATCHED) {
                expired.awaitReplacementCredentials(old, deadline)
            }
            testScheduler.advanceTimeBy(1_000)
            elapsed = deadline + 1
            expired.offer(fresh)
            testScheduler.runCurrent()
            assertNull(timingOut.await())
            expired.offer(fresh)
            assertNull(expired.poll())
        }

    @Test fun recoveryUsesEnqueueValidityEvenAfterAnotherSsidIsAnnounced() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val otherHotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI-NEXT"))
        val fresh = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val late = fresh.copy(ssid = otherHotspot.ssid, bluetoothHotspot = otherHotspot)
        var current = hotspot
        var elapsed = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasFreshCredentials = { it.canRequestHotspot(current) })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        // A credential rejected at enqueue cannot become timely when the announced SSID changes.
        inbox.offer(fresh.copy(bluetoothHotspot = BluetoothHotspot.fromPeer(other, hotspot.ssid)))
        inbox.offer(fresh)
        inbox.offer(late)
        elapsed = 12_001L
        var lateCommitted = false
        inbox.offer(late) {
            current = otherHotspot
            lateCommitted = true
        }

        assertSame(fresh, inbox.awaitReplacementCredentials(lost, 12_000))
        assertTrue(inbox.isAccepting())
        assertFalse(lateCommitted)
        assertSame(fresh, inbox.newestCredentials(fresh))
        inbox.finishRecoveryJoin()
        assertTrue(lateCommitted)
        assertSame(late, inbox.newestCredentials(fresh))
    }

    @Test fun recoveryKeepsTheTimelyPasswordWhenOldCredentialsArriveOnEitherSideOfSelection() =
        kotlinx.coroutines.test.runTest {
            val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
            val old = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null, emptyList(), null,
                bluetoothHotspot = hotspot)
            val fresh = old.copy(passphrase = "new-passphrase")
            var elapsed = 11_998L
            val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
                hasFreshCredentials = { it.canRequestHotspot(hotspot) })
            inbox.offer(fresh)
            elapsed++
            inbox.offer(old)
            elapsed = 12_001L
            inbox.offer(old)

            val selected = inbox.awaitReplacementCredentials(CarWifiRequestIdentity(hotspot.ssid, "old-passphrase"), 12_000)
            assertSame(fresh, selected)
            var published = false
            inbox.offer(old) { published = true }
            assertFalse(published)
            assertSame(fresh, inbox.newestCredentials(old))
            assertSame(fresh, inbox.poll())
            assertNull(inbox.poll())
        }

    @Test fun recoveryWithoutALostPasswordKeepsTheSelectedNetworkThroughInvitation() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val old = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 7000, null, null, null, listOf("192.168.5.1"), null,
            bluetoothHotspot = hotspot)
        val fresh = old.copy(passphrase = "new-passphrase")
        var elapsed = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.beginWifiRecovery(lost = null, deadlineMillis = 12_000)
        assertTrue(inbox.offer(fresh))
        elapsed = 12_001
        assertFalse(inbox.offer(old) { throw AssertionError("late report committed before selection") })

        assertSame(fresh, inbox.awaitReplacementCredentials(null, 12_000))
        assertSame(fresh, inbox.poll())
        assertFalse(inbox.offer(old) { throw AssertionError("late report committed after selection") })
        assertFalse(inbox.credentialsChanged { it.passphrase == fresh.passphrase })
        assertEquals("invited", inbox.whenCredentialsDrained { "invited" })
        inbox.finishRecovery()
        assertTrue(inbox.offer(old))
    }

    @Test fun addressOnly4301WaitsWithTheDeferredCredentialsAndForTheirBinding() = kotlinx.coroutines.test.runTest {
        val first = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val second = checkNotNull(BluetoothHotspot.fromPeer(receiver, "NEXT-WIFI"))
        val selected = CarPlayEndpoint(first.ssid, "selected-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = first)
        val deferred = selected.copy(ssid = second.ssid, passphrase = "deferred-passphrase", bluetoothHotspot = second)
        val report = selected.copy(ipAddresses = listOf("192.168.6.2"), airPlayPort = 7300,
            requiresBoundAirplayRoute = true, addressOnlyAirplayReport = true, airplayRouteBinding = AirplayRouteBinding())
        var time = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time }, hasFreshCredentials = { it.passphrase != null })
        val lost = CarWifiRequestIdentity(first.ssid, "lost-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        assertTrue(inbox.offer(selected))
        time = 12_001
        var committed = false
        assertFalse(inbox.offer(deferred) { committed = true })
        var releasedRoute: CarPlayEndpoint? = null
        var retainedRoute: CarPlayEndpoint? = null
        assertFalse(inbox.offer(report.copy(partialWirelessApReport = true),
            onDeferredAddress = { throw AssertionError("a partial report moved to another hotspot") },
            onRetainedAddress = { throw AssertionError("a partial report was retained with another hotspot") }))
        repeat(20) { index ->
            assertFalse(inbox.offer(report.copy(airPlayPort = 7000 + index), onDeferredAddress = { releasedRoute = it }))
        }
        assertFalse(inbox.offer(report, onDeferredAddress = { releasedRoute = it }, onRetainedAddress = { retainedRoute = it }) {
            throw AssertionError("address-only report committed with the old credential")
        })
        assertSame(selected, inbox.awaitReplacementCredentials(lost, 12_000))
        assertSame(selected, inbox.newestCredentials(selected))
        assertFalse(committed)
        assertNull(releasedRoute)
        assertEquals(deferred.ssid, retainedRoute?.ssid)
        assertTrue(retainedRoute?.requiresMatchingAirplayCredentials == true)
        inbox.finishRecoveryJoin()
        assertTrue(committed)

        val route = checkNotNull(releasedRoute)
        assertSame(route, inbox.newestCredentials(selected))
        assertEquals(deferred.ssid, route.ssid)
        assertEquals(deferred.passphrase, route.passphrase)
        assertEquals(7300, route.airPlayPort)
        assertNull(route.verifiedAirplayEndpoint(second.ssid, 11L, hasMatchingCredentials = false) { true })
        val verified = checkNotNull(route.verifiedAirplayEndpoint(second.ssid, 12L, hasMatchingCredentials = true) { true })
        assertEquals(listOf("192.168.6.2"), verified.ipAddresses)
        assertEquals(12L, verified.verifiedAirplayNetworkHandle)
    }

    @Test fun newSocketsFirstAddressSurvivesRejectionOfTheOldSocketsDeferredCredentials() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val old = io.github.hypercar.iap2.RfcommTransport(java.io.Closeable {})
        val new = io.github.hypercar.iap2.RfcommTransport(java.io.Closeable {})
        val selected = CarPlayEndpoint(hotspot.ssid, "selected-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, sourceGeneration = old.endpointGeneration())
        val deferred = selected.copy(passphrase = "deferred-passphrase")
        val route = selected.copy(passphrase = null, ipAddresses = listOf("192.168.6.2"), airPlayPort = 7300,
            addressOnlyAirplayReport = true, sourceGeneration = new.endpointGeneration())
        var now = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { now }, hasFreshCredentials = { it.passphrase != null })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "lost-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        assertTrue(inbox.offer(selected))
        now = 12_001
        assertFalse(inbox.offer(deferred) { throw AssertionError("retired deferred credentials were committed") })
        assertTrue(inbox.offer(route))
        assertSame(selected, inbox.awaitReplacementCredentials(lost, 12_000))
        old.revokeEndpointPublication()
        inbox.finishRecoveryJoin()
        assertSame(selected, inbox.poll())
        assertSame(route, inbox.poll())
        assertNull(inbox.poll())
    }

    @Test fun verifiedAddressOnly4301KeepsItsOwnerWhileAnotherCredentialIsDeferred() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val selected = CarPlayEndpoint(hotspot.ssid, "selected-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val deferred = selected.copy(passphrase = "deferred-passphrase")
        val route = selected.copy(ipAddresses = listOf("192.168.5.2"), airPlayPort = 7200, addressOnlyAirplayReport = true,
            requiresBoundAirplayRoute = true, airplayRouteBinding = AirplayRouteBinding())
        val verified = checkNotNull(route.verifiedAirplayEndpoint(hotspot.ssid, 11L) { true })
        var time = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time }, hasFreshCredentials = { it.passphrase != null })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "lost-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        assertTrue(inbox.offer(selected))
        time = 12_001
        assertFalse(inbox.offer(deferred))
        assertTrue(inbox.offer(verified, onDeferredAddress = { throw AssertionError("a verified route was moved to deferred credentials") }))
        assertSame(selected, inbox.awaitReplacementCredentials(lost, 12_000))
        assertSame(verified, inbox.newestCredentials(selected))
        inbox.finishRecoveryJoin()
        assertSame(deferred, inbox.newestCredentials(selected))
        assertNull(verified.verifiedAirplayEndpoint(hotspot.ssid, 12L) { true })
    }

    @Test fun unknownOldPasswordPinsTheFirstValidCredentialsBeforeTheDeadline() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val fresh = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val old = fresh.copy(passphrase = "old-passphrase", airPlayPort = 7200, ipAddresses = listOf("192.168.5.2"))
        var elapsed = 200L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.beginWifiRecovery(lost = null, deadlineMillis = 12_000)
        assertTrue(inbox.offer(fresh.copy(bluetoothHotspot = null)))
        assertTrue(inbox.offer(fresh))
        elapsed++
        assertFalse(inbox.offer(old) { throw AssertionError("conflicting credentials committed before the waiter ran") })
        assertSame(fresh, inbox.awaitReplacementCredentials(null, 12_000))
        assertSame(fresh, inbox.newestCredentials(old))
    }

    @Test fun deferredCredentialsDoNotCarryPreviouslyVerifiedAddressesAtCommit() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val selected = CarPlayEndpoint(hotspot.ssid, "selected-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val deferred = selected.copy(passphrase = "deferred-passphrase", airPlayPort = 7200, ipAddresses = listOf("192.168.5.2"),
            requiresBoundAirplayRoute = true, airplayRouteBinding = AirplayRouteBinding())
        val verified = checkNotNull(deferred.verifiedAirplayEndpoint(hotspot.ssid, 11L) { true })
        var time = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time }, hasFreshCredentials = { it.passphrase != null })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "lost-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        inbox.offer(selected)
        time++
        time++
        var committed: CarPlayEndpoint? = null
        assertFalse(inbox.offer(verified, onDeferredAccept = { committed = it }))
        assertSame(selected, inbox.awaitReplacementCredentials(lost, 12_000))
        inbox.finishRecoveryJoin()

        val actual = checkNotNull(committed)
        assertEquals(verified.passphrase, actual.passphrase)
        assertTrue(actual.ipAddresses.isEmpty())
        assertEquals(0, actual.airPlayPort)
        assertSame(actual, inbox.newestCredentials(selected))
    }

    @Test fun recoveryRejectsAQueued4301ThatWasResolvedFromTheLostPassword() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val lost = CarWifiRequestIdentity(hotspot.ssid, "lost-passphrase")
        val selected = CarPlayEndpoint(hotspot.ssid, "selected-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val old4301 = selected.copy(airPlayPort = 7200, ipAddresses = listOf("192.168.5.2"),
            replayedWifiConfiguration = Iap2Messages.WifiConfiguration(hotspot.ssid, "lost-passphrase", 6, 2))
        var time = 100L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time }, hasFreshCredentials = { it.passphrase != null })
        inbox.offer(selected)
        time++
        inbox.offer(old4301)
        inbox.beginWifiRecovery(lost, 12_000)
        assertFalse(inbox.offer(old4301) { throw AssertionError("old 0x4301 was published after loss") })
        assertSame(selected, inbox.awaitReplacementCredentials(lost, 12_000))
        assertSame(selected, inbox.poll())
        assertNull(inbox.poll())
    }

    @Test fun aSecondLossCannotSelectARetiredCredentialStillQueuedFromTheFirstRecovery() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val first = CarPlayEndpoint(hotspot.ssid, "first-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val second = first.copy(passphrase = "second-passphrase")
        val latest = first.copy(passphrase = "latest-passphrase")
        var time = 11_999L
        var retired: String? = null
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time }, isRetired = { it.passphrase == retired },
            hasFreshCredentials = { it.passphrase != null })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "original-passphrase")
        inbox.beginWifiRecovery(lost, 12_000)
        inbox.offer(first)
        time = 12_001
        inbox.offer(second)
        assertSame(first, inbox.awaitReplacementCredentials(lost, 12_000))
        inbox.finishRecoveryJoin { retired = first.passphrase; true }
        val nextLoss = CarWifiRequestIdentity(hotspot.ssid, "second-passphrase")
        inbox.beginWifiRecovery(nextLoss, 24_000)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { inbox.awaitReplacementCredentials(nextLoss, 24_000) }
        assertFalse(waiting.isCompleted)
        assertFalse(inbox.offer(first))
        assertTrue(inbox.offer(latest))
        assertSame(latest, waiting.await())
    }

    @Test fun credentialsArrivingWhileHandoffWaitsForSessionLockCloseTheConnectedSocket() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val lock = Mutex(locked = true)
        var closed = 0
        var started = false
        val handoff = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                handOffControlSocket(lock, Any(), closeUnclaimed = { closed++ }, checkCurrent = {
                    if (inbox.credentialsChanged { it.passphrase == "old-passphrase" }) {
                        throw CancellationException("stale credentials")
                    }
                }, prepare = { 41 }, start = { _, transfer -> transfer { started = true } })
            }
        }
        inbox.offer(CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot))
        lock.unlock()
        assertTrue(handoff.await().exceptionOrNull() is CancellationException)
        assertFalse(started)
        assertEquals(1, closed)
    }

    @Test fun credentialsUpdatedWhilePreparingNativeConfigAreCheckedAtTransfer() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        var closed = 0
        var started = false
        val result = runCatching {
            handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed++ }, checkCurrent = {
                if (inbox.credentialsChanged { it.passphrase == "old-passphrase" }) {
                    throw CancellationException("stale credentials")
                }
            }, prepare = {
                inbox.offer(CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
                    bluetoothHotspot = hotspot))
            }, start = { _, transfer -> transfer { started = true } })
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertFalse(started)
        assertEquals(1, closed)
    }

    @Test
    fun aCacheNeedsAnExplicitTargetAndMatchingBluetoothAndCarPlayPairing() {
        assertEquals("target_not_selected", CarHotspotReconnect.credentialBlockReason(null, receiver, paired = true, desktop = false))
        assertEquals("bluetooth_not_bonded", CarHotspotReconnect.credentialBlockReason(receiver, null, paired = true, desktop = false))
        assertEquals("bluetooth_not_bonded", CarHotspotReconnect.credentialBlockReason(receiver, other, paired = true, desktop = false))
        assertEquals("carplay_not_paired", CarHotspotReconnect.credentialBlockReason(receiver, receiver, paired = false, desktop = false))
    }

    @Test
    fun automaticCachedWifiWaitsForAnInvitationWhenIap2OnlyReportsAnAddress() {
        assertFalse(CarHotspotReconnect.canUseIap2Activation(automaticProvisionalWifi = true, freshCredentials = false))
        assertTrue(CarHotspotReconnect.canUseIap2Activation(automaticProvisionalWifi = true, freshCredentials = true))
        assertTrue(CarHotspotReconnect.canUseIap2Activation(automaticProvisionalWifi = false, freshCredentials = false))
    }

    @Test
    fun cachingRequiresAnOwnedProtectedLocalNetworkFromTheCurrentBluetoothPeer() {
        assertTrue(CarHotspotReconnect.canRemember("test-password", true, true, true, desktop = false))
        assertFalse(CarHotspotReconnect.canRemember("", true, true, true, desktop = false))
        assertFalse(CarHotspotReconnect.canRemember("test-password", false, true, true, desktop = false))
        assertFalse(CarHotspotReconnect.canRemember("test-password", true, false, true, desktop = false))
        assertFalse(CarHotspotReconnect.canRemember("test-password", true, true, false, desktop = false))
        assertFalse(CarHotspotReconnect.canRemember("test-password", true, true, true, desktop = true))
    }

    @Test
    fun discoveryStartedBeforeCachedJoinCannotAdoptItsNetworkDuringOrAfterCancellation() {
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        val discovery = handoff.discoveryToken()
        assertTrue(handoff.begin(request, receiver))
        assertTrue(handoff.isJoining(request))
        assertNull(handoff.discoveryToken())
        assertFalse(handoff.canCommitDiscovery(discovery))

        handoff.finishJoining(request)
        assertFalse(handoff.canCommitDiscovery(discovery))
        assertTrue(handoff.canCommitDiscovery(handoff.discoveryToken()))
    }

    @Test
    fun losingProvisionalNetworkOnlyAffectsItsOwnRequestAndAllowsDiscoveryAfterCleanup() {
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        assertTrue(handoff.begin(request, receiver))
        handoff.bind(request, 4)
        handoff.finishJoining(request)
        assertSame(request, handoff.provisionalRequest(4))
        assertNull(handoff.provisionalRequest(5))
        assertNull(handoff.discoveryToken())
        handoff.clear(Any())
        assertSame(request, handoff.provisionalRequest(4))
        handoff.clear(request)
        assertNull(handoff.provisionalRequest(4))
        assertTrue(handoff.canCommitDiscovery(handoff.discoveryToken()))
    }

    @Test
    fun acceptedActivationPromotesCachedNetworkToNormalLossHandling() {
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        assertTrue(handoff.begin(request, receiver))
        handoff.bind(request, 4)
        handoff.confirm(5)
        assertSame(request, handoff.provisionalRequest(4))
        handoff.confirm(4)
        assertNull(handoff.provisionalRequest(4))
        assertSame(request, handoff.cachedRequest)
        assertTrue(handoff.canCommitDiscovery(handoff.discoveryToken()))
    }

    @Test
    fun switchingTargetsInvalidatesCachedWifiUntilCarPlayHasConnected() {
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        assertTrue(handoff.begin(request, receiver))
        assertFalse(handoff.matchesTarget(other, established = false))
        handoff.bind(request, 4)
        assertTrue(handoff.matchesTarget(receiver.lowercase(), established = false))
        assertFalse(handoff.matchesTarget(null, established = false))
        handoff.confirm(4)
        assertFalse(handoff.matchesTarget(other, established = false))
        assertTrue(handoff.matchesTarget(other, established = true))
        handoff.clear(request)
        assertTrue(handoff.matchesTarget(other, established = false))
    }

    @Test
    fun addressOnlyEndpointWaitsForCachedWifiOrLiveCredentials() {
        assertFalse(CarHotspotReconnect.canUseEndpoint(hasCache = true, carNetworkReady = false, freshCredentials = false))
        assertTrue(CarHotspotReconnect.canUseEndpoint(hasCache = true, carNetworkReady = true, freshCredentials = false))
        assertTrue(CarHotspotReconnect.canUseEndpoint(hasCache = true, carNetworkReady = false, freshCredentials = true))
        assertTrue(CarHotspotReconnect.canUseEndpoint(hasCache = false, carNetworkReady = false, freshCredentials = false))
    }

    @Test
    fun addressOnly4301WaitsForQueued5703EvenWhenCacheWasSkipped() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val addressOnly = CarPlayEndpoint(null, null, 7000, null, null, null, listOf("192.168.5.1"), null)
        val liveWifi = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        inbox.offer(addressOnly)
        inbox.offer(liveWifi)

        assertSame(addressOnly, inbox.poll())
        assertFalse(inbox.canUseEndpoint(hasCache = false, carNetworkReady = false, freshCredentials = false))
        assertFalse(inbox.canUseEndpoint(hasCache = false, carNetworkReady = true, freshCredentials = false))
        assertSame(liveWifi, inbox.poll())
        assertTrue(inbox.canUseEndpoint(hasCache = false, carNetworkReady = false, freshCredentials = true))
    }

    @Test
    fun credentialsArrivingAfterAnEmptyPollPrecedeCachedInvitationConfirmation() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val handoff = CarHotspotReconnect.Handoff<Any, Int>()
        val request = Any()
        assertTrue(handoff.begin(request, receiver))
        handoff.bind(request, 4)
        assertNull(inbox.receive(1))

        val liveWifi = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        inbox.offer(liveWifi)
        assertNull(inbox.whenCredentialsDrained { handoff.confirm(4); "confirm" })
        assertSame(request, handoff.provisionalRequest(4))

        assertSame(liveWifi, inbox.poll())
        assertEquals("confirm", inbox.whenCredentialsDrained { handoff.confirm(4); "confirm" })
        assertNull(handoff.provisionalRequest(4))
    }

    @Test fun credentialsArrivingAfterInvitationSelectionStillBlockTheOldWifiDial() = runBlocking {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val oldRequest = CarWifiRequestIdentity(hotspot.ssid, "cached-password")
        val newer = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        assertEquals("selected", inbox.whenCredentialsDrained { "selected" })
        assertFalse(inbox.credentialsChanged { oldRequest.matches(it.ssid, it.passphrase) })
        var opened = false
        val connector = AirplayEndpointConnector(
            current = { !inbox.credentialsChanged { oldRequest.matches(it.ssid, it.passphrase) } },
            now = { 0L },
            open = { opened = true; 41 },
            close = { _: Int -> },
            invalidate = {},
            updates = { inbox.offer(newer); emptyList() },
            discover = { emptyList() },
            pause = {},
        )
        val result = runCatching { connector.connect(listOf(AirplayTarget("192.168.5.1", 7000)), 1_000) }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertFalse(opened)
        assertSame(newer, inbox.poll())
        assertFalse(inbox.credentialsChanged { oldRequest.matches(it.ssid, it.passphrase) })
    }

    @Test fun newestPasswordForSameSsidReplacesTheAlreadyAppliedRequest() {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val old = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot)
        val new = old.copy(passphrase = "new-passphrase")
        val newest = old.copy(passphrase = "most-recent-passphrase")
        val applied = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        inbox.offer(old)
        val current = checkNotNull(inbox.poll())
        inbox.offer(new)
        inbox.offer(newest)
        val latest = inbox.newestCredentials(current)
        assertSame(newest, latest)
        assertTrue(applied.requiresCredentialUpdate(latest.ssid, latest.passphrase))
        assertFalse(applied.requiresCredentialUpdate(current.ssid, current.passphrase))
        assertFalse(applied.requiresCredentialUpdate(current.ssid, null))
    }

    @Test fun retiredJoinRetriesBeforeAndAfterSameCredentialsAreReannounced() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val source = Iap2EndpointGeneration()
        val obsolete = CarPlayEndpoint(hotspot.ssid, "new-passphrase", 7000, null, null, null,
            listOf("192.168.5.1"), null, bluetoothHotspot = hotspot, sourceGeneration = source)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.offer(obsolete)
        assertSame(obsolete, inbox.poll())
        assertFalse(inbox.shouldRetryJoin(obsolete))

        source.retire()
        assertTrue(inbox.shouldRetryJoin(obsolete))
        assertNull(inbox.poll())
        val refreshed = obsolete.copy(sourceGeneration = Iap2EndpointGeneration())
        assertTrue(inbox.offer(refreshed))
        assertTrue(inbox.shouldRetryJoin(obsolete))
        assertSame(refreshed, inbox.poll())
        assertFalse(inbox.shouldRetryJoin(refreshed))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun retiredRecoveryJoinRetainsLossProtectionWhileWaitingForTheNewSource() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val source = Iap2EndpointGeneration()
        val old = CarPlayEndpoint(hotspot.ssid, "old-passphrase", 0, null, null, null,
            emptyList(), null, bluetoothHotspot = hotspot)
        val replacement = old.copy(passphrase = "new-passphrase", sourceGeneration = source)
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { testScheduler.currentTime },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        val lost = CarWifiRequestIdentity(hotspot.ssid, "old-passphrase")
        inbox.beginWifiRecovery(lost, 1_000)
        assertTrue(inbox.offer(replacement))
        assertSame(replacement, inbox.awaitReplacementCredentials(lost, 1_000))
        source.retire()
        inbox.finishRecoveryJoin()

        assertTrue(inbox.shouldRetryJoin(replacement))
        assertFalse(inbox.offer(old))
        assertNull(inbox.poll())
        kotlinx.coroutines.delay(1_100)
        val refreshed = replacement.copy(sourceGeneration = Iap2EndpointGeneration())
        assertTrue(inbox.offer(refreshed))
        assertSame(refreshed, inbox.poll())
    }

    @Test fun unknownPasswordRecoveryReleasesARetiredPinToTheNewSource() = kotlinx.coroutines.test.runTest {
        val source = Iap2EndpointGeneration()
        val firstHotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-OLD"))
        val nextHotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-NEW"))
        val first = CarPlayEndpoint(firstHotspot.ssid, "first-password", 0, null, null, null,
            emptyList(), null, bluetoothHotspot = firstHotspot, sourceGeneration = source)
        var elapsed = 100L
        var announced = firstHotspot
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasProposedCredentials = { it.canRequestHotspot(it.bluetoothHotspot) && it.passphrase != null },
            hasFreshCredentials = { it.canRequestHotspot(announced) })
        inbox.beginWifiRecovery(null, 1_000)
        assertTrue(inbox.offer(first))
        assertSame(first, inbox.awaitReplacementCredentials(null, 1_000))

        source.retire()
        inbox.finishRecoveryJoin()
        val replacement = first.copy(ssid = nextHotspot.ssid, passphrase = "next-password",
            bluetoothHotspot = nextHotspot, sourceGeneration = Iap2EndpointGeneration())
        elapsed = 200
        assertFalse(replacement.canRequestHotspot(announced))
        assertFalse(inbox.offer(replacement.copy(bluetoothHotspot = firstHotspot)))
        assertTrue(inbox.offer(replacement, onAccept = { announced = nextHotspot }))
        assertFalse(inbox.offer(replacement.copy(passphrase = "unselected-password")))
        assertSame(replacement, inbox.poll())
        assertFalse(inbox.offer(replacement.copy(passphrase = "unselected-password")))
    }

    @Test fun unknownPasswordRecoveryDefersLateNewSourceUntilTheRetiredJoinEnds() = kotlinx.coroutines.test.runTest {
        val hotspot = checkNotNull(BluetoothHotspot.fromPeer(receiver, "CAR-WIFI"))
        val source = Iap2EndpointGeneration()
        val first = CarPlayEndpoint(hotspot.ssid, "first-password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = hotspot, sourceGeneration = source)
        var elapsed = 100L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasFreshCredentials = { it.canRequestHotspot(hotspot) })
        inbox.beginWifiRecovery(null, 1_000)
        assertTrue(inbox.offer(first))
        assertSame(first, inbox.awaitReplacementCredentials(null, 1_000))
        source.retire()
        elapsed = 1_100
        val replacement = first.copy(passphrase = "next-password", sourceGeneration = Iap2EndpointGeneration())
        var committed: CarPlayEndpoint? = null
        assertFalse(inbox.offer(replacement, onDeferredAccept = { committed = it }))
        assertFalse(inbox.offer(replacement.copy(passphrase = "unselected-password")))
        assertNull(committed)
        assertNull(inbox.poll())

        inbox.finishRecoveryJoin()
        assertSame(replacement, committed)
        assertSame(replacement, inbox.poll())
        assertFalse(inbox.offer(replacement.copy(passphrase = "unselected-password")))
    }

    @Test fun switchSsidRetiresAnOldHintEvenWhenItsSourceIsNoLongerUsable() {
        val source = Iap2EndpointGeneration()
        val previous = CarPlayEndpoint("old-ap", "old-password", 7200, null, null, null,
            listOf("192.168.5.2", "fe80::2%wlan0"), "192.168.5.1", sourceGeneration = source)
        val next = CarPlayEndpoint("new-ap", "new-password", 0, null, null, null, emptyList(), null)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        source.retire()

        val transition = inbox.classifyHintTransition(previous, next)
        assertNull(transition.mergeFrom)
        assertTrue(transition.invalidateLateAddress)
        assertEquals(setOf("192.168.5.2", "fe80::2", "192.168.5.1"), transition.retiredSsidAddresses)
        val replay = next.copy(airPlayPort = 7200, ipAddresses = listOf("192.168.5.2"),
            addressOnlyAirplayReport = true, requiresBoundAirplayRoute = true, airplayRouteBinding = AirplayRouteBinding())
        assertNull(replay.verifiedAirplayEndpoint("new-ap", 11L, transition.retiredSsidAddresses) { true })
    }

    @Test
    fun ordinaryVwAdvertisementNetworkAllowsCacheButVerifiedCarNetworkTakesPriority() {
        val home = 3
        assertTrue(CarHotspotReconnect.canReplaceBinding(home, home, "Home", "Car"))
        assertFalse(CarHotspotReconnect.canReplaceBinding(home, home, "Car", "Car"))
        assertFalse(CarHotspotReconnect.canReplaceBinding(home, null, "AnotherCarNetwork", "Car"))
        assertTrue(CarHotspotReconnect.canReplaceBinding<Int>(null, null, null, "Car"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun wakeUpUnblocksReceiveImmediately() = kotlinx.coroutines.test.runTest {
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.passphrase != null })
        val waiter = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { inbox.receive(5_000L) }
        assertFalse(waiter.isCompleted)
        inbox.signalStateChanged()
        assertNull(waiter.await())

        // An invitation published before receive must also wake the verifier, without a second tick.
        inbox.signalStateChanged()
        inbox.signalStateChanged()
        assertNull(inbox.receive(5_000L))
        assertEquals(0L, testScheduler.currentTime)
        assertNull(inbox.receive(100L))
        assertEquals(100L, testScheduler.currentTime)
    }
}
