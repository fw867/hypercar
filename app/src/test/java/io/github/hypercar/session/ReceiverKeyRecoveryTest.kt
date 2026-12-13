package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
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

    @Test fun ctrlFirstWaitsForCredentialsOnlyOnTheOriginalBluetoothRegistration() {
        val pending = PairingRecoveryAttempt(peer, null, 42)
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
        val attempt = PairingRecoveryAttempt(peer, inbox.latestFreshCredentials(), 42)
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
