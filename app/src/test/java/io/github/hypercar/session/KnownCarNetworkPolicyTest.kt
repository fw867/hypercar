package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class KnownCarNetworkPolicyTest {
    private val first = "11:22:33:44:55:66"
    private val second = "22:33:44:55:66:77"

    @Test fun id85CtrlRequiresSameCarAndCurrentNetworkEvidence() {
        fun proof(peer: String? = first, visible: String? = "BMW", bssid: String? = null,
                  remembered: String? = null, owned: Boolean = false) =
            KnownCarNetworkPolicy.id85CtrlProof(peer, first, "BMW", visible, remembered, bssid, owned)
        assertEquals("visible_ssid", proof())
        assertEquals("visible_ssid", proof(remembered = second))
        assertEquals("saved_bssid", proof(visible = null, bssid = second, remembered = second))
        assertEquals("retained_request", proof(visible = null, owned = true))
        assertNull(proof(peer = second))
        assertNull(proof(peer = null))
        assertNull(proof(visible = null))
        assertNull(proof(visible = "Home", bssid = second, remembered = second, owned = true))
        assertNull(proof(bssid = first, remembered = second))
    }

    @Test fun aDifferentApAfterFallbackStillRequiresLiveProofForTheSameCar() {
        fun proof(peer: String = first, visible: String? = "BMW", retained: Boolean = false) =
            KnownCarNetworkPolicy.id85CtrlProof(peer, first, "BMW", visible, second, first, retained,
                verifiedPeerMayChangeAp = true)
        assertEquals("visible_ssid", proof())
        assertEquals("retained_request", proof(visible = null, retained = true))
        assertNull(proof(visible = null))
        assertNull(proof(visible = "Other", retained = true))
        assertNull(proof(peer = second, retained = true))
    }

    @Test fun reservedNetworkSsidCanConfirmRedactedCapabilitiesForTheSameCar() {
        fun proof(peer: String, visible: String?, reservedSsid: String?) =
            KnownCarNetworkPolicy.id85CtrlProof(peer, first, "BMW", visible, null, null, false,
                verifiedReservedSsid = reservedSsid)
        assertEquals("reserved_ssid", proof(first, null, "BMW"))
        assertNull(proof(second, null, "BMW"))
        assertNull(proof(first, null, "Other"))
        assertNull(proof(first, "Other", "BMW"))
    }

    @Test fun dualWifiFindsOnlyTheUnambiguousLiveHandleForThisCar() {
        val saved = setOf("BMW-A|$first", "BMW-B|$second")
        val live = listOf(1 to "Home", 2 to "BMW-A", 3 to "BMW-B")
        assertEquals(2 to "BMW-A", KnownCarNetworkPolicy.associatedHotspot(live, saved, first.lowercase()))
        assertNull(KnownCarNetworkPolicy.associatedHotspot(live, saved, null))
        assertNull(KnownCarNetworkPolicy.associatedHotspot(live + (4 to "BMW-A"), saved, first))
        assertNull(KnownCarNetworkPolicy.associatedHotspot(live, saved + "BMW-A|$second", first))
        assertNull(KnownCarNetworkPolicy.associatedHotspot(listOf(1 to "Home"), saved, first))
    }

    @Test fun sessionSsidComesFromTheNetworkThatCarriesCarplay() {
        assertEquals("BMW", KnownCarNetworkPolicy.sessionSsid(2, "BMW", 1, "Home"))
        assertEquals("BMW", KnownCarNetworkPolicy.sessionSsid(2, null, 2, "BMW"))
        assertNull(KnownCarNetworkPolicy.sessionSsid(2, null, 1, "Home"))
    }

    @Test fun stationSsidNeedsTheSameSingleNetworkBeforeAndAfterReadingIt() {
        assertEquals(2, KnownCarNetworkPolicy.singleStationNetwork(listOf(2)) { listOf(2) })
        assertNull(KnownCarNetworkPolicy.singleStationNetwork(listOf(1)) { listOf(2) })
        assertNull(KnownCarNetworkPolicy.singleStationNetwork(listOf(2)) { listOf(2, 3) })
        assertNull(KnownCarNetworkPolicy.singleStationNetwork(listOf(1, 2)) { error("ambiguous station evidence") })
    }

    @Test fun onlyKnownSsidAndSelectedReceiverMayResume() {
        val networks = setOf("car|$first")
        assertEquals(first, KnownCarNetworkPolicy.receiver("car", networks, null))
        assertEquals(first, KnownCarNetworkPolicy.receiver("car", networks, first.lowercase()))
        assertNull(KnownCarNetworkPolicy.receiver("home", networks, first))
        assertNull(KnownCarNetworkPolicy.receiver("car", networks, second))
        assertNull(KnownCarNetworkPolicy.receiver(null, networks, first))
    }

    @Test fun ambiguousNetworksNeedTargetAndMalformedRecordsAreIgnored() {
        val networks = setOf("car|$first", "car|$second", "car|bad")
        assertNull(KnownCarNetworkPolicy.receiver("car", networks, null))
        assertEquals(second, KnownCarNetworkPolicy.receiver("car", networks, second))
        assertEquals(first, KnownCarNetworkPolicy.receiver("car|wifi", setOf("car|wifi|$first"), null))
    }
}
