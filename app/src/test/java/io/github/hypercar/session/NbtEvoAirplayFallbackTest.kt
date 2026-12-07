package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.BluetoothHotspot
import org.junit.Assert.*
import org.junit.Test

class NbtEvoAirplayFallbackTest {
    private val credentials = CarPlayEndpoint(
        "BMW99093 CarPlay", "test-password", 0, null, null, null, emptyList(), null,
        bluetoothHotspot = BluetoothHotspot.fromPeer("14:61:02:00:00:01", "BMW99093 CarPlay"),
        sourceGeneration = Iap2EndpointGeneration(),
    )

    @Test fun givesCtrlAnInvitationWindowAndSpendsOnlyOneBrowsePerAttempt() {
        val fallback = NbtEvoAirplayFallback<Int>()
        fallback.bind(21, credentials, 1_000L)
        val binding = checkNotNull(fallback.binding)
        assertFalse(fallback.beginBrowse(binding, 5_999L))
        assertTrue(fallback.beginBrowse(binding, 6_000L))
        assertFalse(fallback.beginBrowse(binding, 6_001L))
        fallback.bind(22, credentials, 7_000L)
        assertFalse(fallback.isCurrent(binding))
        assertNull(fallback.binding)
    }

    @Test fun rebindOrRetiredBluetoothGenerationInvalidatesTheCandidate() {
        val fallback = NbtEvoAirplayFallback<Int>()
        fallback.bind(21, credentials, 1_000L)
        val first = checkNotNull(fallback.binding)
        fallback.bind(21, credentials, 2_000L)
        assertSame(first, fallback.binding)
        fallback.bind(22, credentials, 3_000L)
        assertFalse(fallback.beginBrowse(first, 9_000L))
        val second = checkNotNull(fallback.binding)
        credentials.sourceGeneration!!.retire()
        assertFalse(fallback.isCurrent(second))
        assertFalse(fallback.beginBrowse(second, 9_000L))
    }

    @Test fun identicalCredentialsFromNewLinkNeedFreshBindingBeforeTheFirstBrowse() {
        val fallback = NbtEvoAirplayFallback<Int>()
        fallback.bind(21, credentials, 1_000L)
        val previous = checkNotNull(fallback.binding)
        assertFalse(fallback.needsBinding(21, credentials))
        credentials.sourceGeneration!!.retire()
        val refreshed = credentials.copy(sourceGeneration = Iap2EndpointGeneration())
        assertTrue(fallback.needsBinding(21, refreshed))
        assertFalse(fallback.beginBrowse(previous, 6_000L))

        fallback.bind(21, refreshed, 3_000L)
        val current = checkNotNull(fallback.binding)
        assertSame(refreshed.sourceGeneration, current.credentials.sourceGeneration)
        assertFalse(fallback.beginBrowse(current, 7_999L))
        assertTrue(fallback.beginBrowse(current, 8_000L))
        assertFalse(fallback.needsBinding(21, refreshed.copy(sourceGeneration = Iap2EndpointGeneration())))
    }

    @Test fun onlyFreshlyBoundBluetoothCredentialsWithoutAnEndpointArmDiscovery() {
        for (ineligible in listOf(credentials.copy(sourceGeneration = null), credentials.copy(bluetoothHotspot = null),
            credentials.copy(passphrase = null), credentials.copy(airPlayPort = 7000),
            credentials.copy(ipAddresses = listOf("172.16.224.1")))) {
            val fallback = NbtEvoAirplayFallback<Int>()
            fallback.bind(21, ineligible, 0L)
            assertNull(fallback.binding)
        }
    }

    @Test fun usesAdvertisedPortAndOnlyTheHotspotInfrastructureAddress() {
        val service = AirplayServiceProbe.Endpoint("172.16.224.50", 7010, "carplay._airplay._tcp.local",
            null, "hu-omap.local", listOf("172.16.224.50", "172.16.224.1"))
        val discovered = checkNotNull(NbtEvoAirplayFallback.endpoint(credentials, service, setOf("172.16.224.1")))
        assertEquals(listOf("172.16.224.1"), discovered.ipAddresses)
        assertEquals(7010, discovered.airPlayPort)
        assertSame(credentials.sourceGeneration, discovered.sourceGeneration)
        assertTrue(discovered.requiresBoundAirplayRoute)
        assertNull(NbtEvoAirplayFallback.endpoint(credentials, service, setOf("172.16.224.2")))
        assertNull(NbtEvoAirplayFallback.endpoint(credentials, service.copy(instance = "Other._airplay._tcp.local"),
            setOf("172.16.224.1")))
        assertNull(NbtEvoAirplayFallback.endpoint(credentials, service.copy(port = 0), setOf("172.16.224.1")))
    }

    @Test fun selectsOneVerifiedAddressFromTheSameDualStackService() {
        val ipv6 = "fe80::1%wlan0"
        val ipv4 = "172.16.224.1"
        val service = AirplayServiceProbe.Endpoint(ipv6, 7010, "carplay._airplay._tcp.local",
            null, "hu-omap.local", listOf(ipv6, ipv4, "172.16.224.30"))
        val candidate = checkNotNull(NbtEvoAirplayFallback.endpoint(credentials, service, setOf("fe80::1", ipv4)))
        assertEquals(listOf(ipv6, ipv4), candidate.ipAddresses)
        assertEquals(listOf(ipv4), candidate.singlePreferredHost()?.ipAddresses)
        val verifiedIpv6 = candidate.verifiedAirplayEndpoint(credentials.ssid, 21L, isOnLink = { it == ipv6 })
        assertEquals(listOf(ipv6), verifiedIpv6?.singlePreferredHost()?.ipAddresses)
        assertEquals(7010, verifiedIpv6?.airPlayPort)
    }
}
