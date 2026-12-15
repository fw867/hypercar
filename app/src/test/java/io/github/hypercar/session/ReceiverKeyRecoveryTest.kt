package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.iap2.Iap2Messages
import io.github.hypercar.iap2.RfcommTransport
import io.github.hypercar.net.BluetoothHotspot
import java.security.KeyPairGenerator
import java.security.PublicKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverKeyRecoveryTest {
    private val peer = "AA:BB:CC:DD:EE:01"
    private val source = Iap2EndpointGeneration(42L)
    private val keys = KeyPairGenerator.getInstance("EC")
    private val key = keys.generateKeyPair().public
    private val endpoint = CarPlayEndpoint("Car", "12345678", 0, null, null, null, emptyList(), null,
        bluetoothHotspot = BluetoothHotspot.fromPeer(peer, "Car"), sourceGeneration = source,
        wifiSecurityType = 2, legacyWifiConfiguration = true)
    private val recovery = ReceiverKeyRecovery(peer, endpoint)

    @Test fun liveWifiAloneCannotSpendThePairingRetryOnACachedSocket() {
        source.confirmMfi(key)
        val attempt = PairingRecoveryAttempt(peer, null, source)
        val gate = checkNotNull(attempt.gate(true, 42, peer, endpoint))
        val socket = AirplayTarget("192.168.1.20", 7000)
        val cached = AirplayHandoff(fromCache = true, discoveryNetwork = null)
        assertTrue(cached.requiresLiveWifi)
        assertFalse(allow(gate, route = cached.confirmsDiscovery(socket, 12L)))

        // The redirected cache dial reuses the WLAN, but the new port came from iAP2.
        val redial = AirplayHandoff(fromCache = true, discoveryNetwork = 12L)
        val bound = socket.copy(port = 7100, verifiedNetworkHandle = 12L)
        assertTrue(redial.requiresLiveWifi)
        assertFalse(allow(gate, route = redial.confirmsDiscovery(bound, 12L)))

        val discovered = AirplayHandoff(fromCache = false, discoveryNetwork = 12L)
        assertTrue(discovered.requiresLiveWifi)
        assertFalse(allow(gate, route = discovered.confirmsDiscovery(socket, 13L)))
        assertFalse(allow(gate, route = discovered.confirmsDiscovery(bound.copy(verifiedNetworkHandle = 13L), 12L)))
        assertTrue(allow(gate, route = discovered.confirmsDiscovery(bound, 12L)))
        assertFalse(allow(gate))
    }

    @Test fun bluetoothRecoveryRequiresExactLiveRouteAndFreshAuthenticationForCommit() {
        val route = endpoint.copy(legacyWifiConfiguration = false, matchesLive5703 = true,
            deviceIdentifier = "aa:bb:cc:dd:ee:1",
            ipAddresses = listOf("fe80::1"), airPlayPort = 7000)
        val target = AirplayTarget("fe80:0:0:0:0:0:0:1%wlan0", 7000)
        val gate = ReceiverKeyRecovery(peer, route)
        fun matches(current: CarPlayEndpoint = route, socket: AirplayTarget = target, owns: Boolean = true) =
            gate.matchesBluetoothRoute(current, socket, 12L, owns)
        assertTrue(matches())
        assertTrue(matches(route.copy(deviceIdentifier = peer, ipAddresses = listOf("192.168.1.1")),
            target.copy(host = "192.168.1.1", verifiedNetworkHandle = 12L, sourceGeneration = source)))
        assertFalse(matches(owns = false))
        assertFalse(matches(socket = target.copy(verifiedNetworkHandle = 13L)))
        assertFalse(matches(socket = target.copy(port = 7001)))
        assertFalse(matches(socket = target.copy(sourceGeneration = Iap2EndpointGeneration(42L))))
        assertFalse(matches(socket = target.copy(host = "fe80::2")))
        for (wrong in listOf(route.copy(deviceIdentifier = "AA:BB:CC:DD:EE:02"),
            route.copy(deviceIdentifier = null), route.copy(deviceIdentifier = "AA:BB:CC:DD:EE:001"),
            route.copy(matchesLive5703 = false), route.copy(ipAddresses = emptyList()),
            route.copy(replayedWifiConfiguration = Iap2Messages.WifiConfiguration("Car", "old-password", 0, 2)),
            route.copy(sourceGeneration = Iap2EndpointGeneration(42L)))) {
            assertFalse(matches(wrong))
        }
        assertFalse(allow(gate, current = route))
        source.confirmMfi(key)
        assertTrue(allow(gate, current = route))
        assertFalse(allow(ReceiverKeyRecovery(peer, route), current = route))
        assertTrue(allow(gate, begin = false, current = route))
        assertFalse(allow(gate, begin = false, current = route, registration = null))
        assertFalse(allow(gate, begin = false, current = route.copy(passphrase = "changed-pass")))
        source.retire()
        assertFalse(matches())
        assertFalse(allow(gate, begin = false, current = route))
    }

    @Test fun lateMatching5703CanConfirmTheRouteAlreadyHeldAtSocketHandoff() {
        source.confirmMfi(key)
        val early = endpoint.copy(legacyWifiConfiguration = false, deviceIdentifier = peer,
            ipAddresses = listOf("fe80::1"), airPlayPort = 7000)
        val current = early.copy(legacyWifiConfiguration = true, matchesLive5703 = true)
        val attempt = PairingRecoveryAttempt(peer, early, source)
        assertTrue(attempt.pending(42, peer, early))
        assertFalse(attempt.pending(43, peer, early))
        assertFalse(attempt.pending(42, peer, current))
        val gate = checkNotNull(attempt.gate(true, 42, peer, current))
        assertFalse(allow(gate, current = early))
        assertFalse(allow(gate, current = current.copy(passphrase = "replacement")))
        assertFalse(allow(gate, current = current.copy(sourceGeneration = Iap2EndpointGeneration(42))))
        assertFalse(allow(gate, current = current.copy(replayedWifiConfiguration =
            Iap2Messages.WifiConfiguration("Car", "old-password", 0, 2))))
        assertTrue(allow(gate, current = current))
        assertTrue(allow(gate, begin = false, current = current))
        assertFalse(allow(gate, current = current))
    }

    @Test fun ctrlFirstWaitsForCredentialsOnlyOnTheOriginalBluetoothRegistration() {
        val pending = PairingRecoveryAttempt(peer, null, source)
        assertTrue(pending.pending(42, peer, null))
        assertFalse(pending.pending(43, peer, null))
        assertFalse(pending.pending(42, "AA:BB:CC:DD:EE:02", null))
        assertFalse(pending.pending(null, null, null))
        assertFalse(pending.pending(42, peer, endpoint))
        assertNull(pending.gate(false, 42, peer, endpoint))
        assertNull(pending.gate(true, 43, peer, endpoint))
        assertNull(pending.gate(true, 42, peer, endpoint.copy(sourceGeneration = Iap2EndpointGeneration(43))))
        assertNull(PairingRecoveryAttempt(peer, null, null).gate(true, 42, peer, endpoint))
        source.confirmMfi(key)
        val gate = checkNotNull(pending.gate(true, 42, peer, endpoint))
        assertTrue(allow(gate))
        assertSame(gate, pending.gate(false, 42, peer, endpoint))
        assertFalse(allow(gate))
        assertFalse(allow(gate, begin = false, current = endpoint.copy(passphrase = "changed!")))
        assertFalse(allow(gate, begin = false, wifiId = 2, wifiKey = keys.generateKeyPair().public))
    }

    @Test fun videoInstallationKeepsLiveCredentialsUntilFinalWifiProofAndPinCommit() {
        source.confirmMfi(key)
        val inbox = CarHotspotReconnect.EndpointInbox(hasFreshCredentials = { it.canRequestHotspot(endpoint.bluetoothHotspot) })
        val activation = ProactiveActivation()
        assertTrue(inbox.offer(endpoint))
        val attempt = PairingRecoveryAttempt(peer, inbox.latestFreshCredentials(), source)
        val gate = checkNotNull(attempt.gate(true, 42, peer, endpoint))
        assertTrue(allow(gate))
        assertTrue(activation.awaitPairingCommit())
        activation.result.invokeOnCompletion { inbox.close() }
        fun verify() = allow(gate, begin = false, current = inbox.latestFreshCredentials(), wifiId = 2, wifiKey = key)
        assertTrue(verify())
        activation.videoReady()
        activation.videoReady()
        assertFalse(activation.result.isCompleted)
        assertTrue(verify())
        activation.connected()
        assertTrue(activation.result.isCompleted)
        assertFalse(verify())
    }

    private fun allow(
        gate: ReceiverKeyRecovery = recovery, begin: Boolean = true, current: CarPlayEndpoint? = endpoint,
        registration: Long? = 42L, active: String? = peer, known: String? = peer,
        bonded: Boolean = true, route: Boolean = true, wifiId: Long = 0L, wifiKey: PublicKey? = null,
    ) = gate.allow(begin, current, registration, active, known, bonded, route, wifiId, wifiKey)

    @Test fun authenticatedBluetoothAllowsOneAttemptIncludingCopiesAndDeferredRoutes() {
        assertFalse(allow())
        source.confirmMfi(key)
        assertFalse(allow(begin = false))
        assertTrue(allow(active = peer.lowercase()))
        assertTrue(allow(begin = false))
        assertFalse(allow())
        assertFalse(allow(ReceiverKeyRecovery(peer, endpoint.copy())))
        val deferred = endpoint.copy(sourceGeneration = source.unpublishedRoute())
        assertFalse(allow(ReceiverKeyRecovery(peer, deferred), current = deferred))
    }

    @Test fun ctrlBeforeCredentialsCannotAdoptLate5703AfterDetectOnTheSameSocket() {
        val link = RfcommTransport(java.io.Closeable {})
        val id = link.registration
        val old = PairingRecoveryAttempt(peer, null, link.endpointSource)
        val stale = endpoint.copy(sourceGeneration = link.endpointSource.apply { confirmMfi(key) })
        assertTrue(old.pending(id, peer, null))
        link.restartEndpointSource()
        val current = endpoint.copy(sourceGeneration = link.endpointSource.apply { confirmMfi(key) })
        val next = PairingRecoveryAttempt(peer, null, link.endpointSource)
        assertFalse(old.pending(id, peer, null))
        assertNull(old.gate(true, id, peer, current))
        assertNull(next.gate(true, id, peer, stale))
        val gate = checkNotNull(next.gate(true, id, peer, current))
        assertTrue(allow(gate, current = current, registration = id))
        assertNull(next.gate(false, id, peer, stale))
        assertTrue(allow(gate, begin = false, current = current, registration = id, wifiId = 2, wifiKey = key))
    }

    @Test fun detectionRestartOnSameRfcommCannotStartASecondSetup() {
        val link = RfcommTransport(java.io.Closeable {})
        fun credentials() = endpoint.copy(sourceGeneration = link.endpointGeneration().apply { confirmMfi(key) })
        val first = credentials()
        val gate = ReceiverKeyRecovery(peer, first)
        assertTrue(allow(gate, current = first, registration = link.registration))
        first.sourceGeneration!!.retire()
        val afterDetect = credentials()
        assertFalse(allow(gate, begin = false, current = afterDetect, registration = link.registration))
        assertFalse(allow(ReceiverKeyRecovery(peer, afterDetect), current = afterDetect, registration = link.registration))
    }

    @Test fun changedBluetoothKeyCannotAuthorizeAReplacementEvenIfWifiMatchesIt() {
        source.confirmMfi(key)
        assertTrue(allow())
        val other = keys.generateKeyPair().public
        source.confirmMfi(other)
        assertFalse(allow(begin = false))
        assertFalse(allow(begin = false, wifiId = 8, wifiKey = other))
    }

    @Test fun commitRequiresTheSameMfiKeyAndLiveBluetoothGeneration() {
        source.confirmMfi(key)
        assertFalse(allow(wifiId = 8, wifiKey = key))
        assertTrue(allow())
        assertFalse(allow(begin = false, wifiId = 8))
        assertFalse(allow(begin = false, wifiId = 8, wifiKey = keys.generateKeyPair().public))
        assertTrue(allow(begin = false, wifiId = 8, wifiKey = key))
        val replacement = Iap2EndpointGeneration(43L).apply { confirmMfi(key) }
        assertFalse(allow(begin = false, current = endpoint.copy(sourceGeneration = replacement)))
        source.retire()
        assertFalse(allow(begin = false, wifiId = 8, wifiKey = key))
        val next = endpoint.copy(sourceGeneration = replacement)
        assertTrue(allow(ReceiverKeyRecovery(peer, next), current = next, registration = 43L))
    }

    @Test fun remoteEofAfterRecordOnlyAllowsCompletionWithTheSameWifiProof() {
        fun afterEof(wifiId: Long, proof: PublicKey?, ended: Long = 42L, begin: Boolean = false) =
            recovery.allow(begin, endpoint, null, null, peer, true, true, wifiId, proof, ended)
        source.confirmMfi(key)
        assertFalse(afterEof(0, null, begin = true))
        assertTrue(allow())
        assertFalse(afterEof(0, null))
        assertFalse(afterEof(8, null))
        assertFalse(afterEof(8, keys.generateKeyPair().public))
        assertFalse(afterEof(8, key, ended = 43L))
        assertTrue(afterEof(8, key))
        source.retire()
        assertFalse(afterEof(8, key))
    }

    @Test fun noRecoveryFromCachedOpenOrUnverifiedRoutes() {
        source.confirmMfi(key)
        for (candidate in listOf(
            endpoint.copy(legacyWifiConfiguration = false),
            endpoint.copy(passphrase = "", wifiSecurityType = 0),
            endpoint.copy(bluetoothHotspot = null),
            endpoint.copy(proactive = true),
            endpoint.copy(fromInvite = true),
            endpoint.copy(sourceGeneration = null),
        )) assertFalse(allow(ReceiverKeyRecovery(peer, candidate), current = candidate))
        assertFalse(allow(current = null))
        assertFalse(allow(current = endpoint.copy(passphrase = "changed!")))
        assertFalse(allow(registration = null))
        assertFalse(allow(registration = 43))
        assertFalse(allow(known = null))
        assertFalse(allow(active = "AA:BB:CC:DD:EE:02"))
        assertFalse(allow(bonded = false))
        assertFalse(allow(route = false))
        assertTrue(allow())
        assertFalse(allow(begin = false, route = false))
    }
}
