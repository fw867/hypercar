package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class KnownCarNetworkPolicyTest {
    private val first = "11:22:33:44:55:66"
    private val second = "22:33:44:55:66:77"

    @Test fun pairedCaffRequiresOneSavedHotspotOwnerAndBothPairingFiles() {
        val saved = setOf("car|$first", "other|$second")
        fun trusted(records: Set<String> = saved, paired: Boolean = true, identity: Boolean = true,
                    credential: Boolean = true) =
            KnownCarNetworkPolicy.id85ReconnectTarget("car", first, records, paired, PairingEvidence(identity, credential))
        assertTrue(trusted())
        assertFalse(trusted(emptySet()))
        assertFalse(trusted(setOf("car|$second")))
        assertFalse(trusted(saved + "car|$second"))
        assertFalse(trusted(paired = false))
        assertFalse(trusted(identity = false))
        assertFalse(trusted(credential = false))
    }

    @Test fun primaryStationAddressMustIdentifyOneWifiLink() {
        val networks = listOf("home", "car")
        val carIp = "192.168.42.2"
        assertEquals("car", KnownCarNetworkPolicy.uniqueStationLink(networks, carIp) {
            if (it == "car") listOf(carIp) else listOf("192.168.1.2")
        })
        assertNull(KnownCarNetworkPolicy.uniqueStationLink(networks, carIp) { listOf(carIp) })
        assertNull(KnownCarNetworkPolicy.uniqueStationLink(networks, carIp) { emptyList() })
    }

    @Test fun sameHandleBssidChangeInvalidatesProofButRedactionDoesNot() {
        assertTrue(KnownCarNetworkPolicy.conflictingBssid(first, second))
        assertFalse(KnownCarNetworkPolicy.conflictingBssid(first, first.lowercase()))
        assertFalse(KnownCarNetworkPolicy.conflictingBssid(first, null))
        assertFalse(KnownCarNetworkPolicy.conflictingBssid(null, first))
    }

    @Test fun bmwCtrlRequiresSameCarAndCurrentNetworkEvidence() {
        fun proof(peer: String? = first, visible: String? = "BMW", bssid: String? = null,
                  remembered: String? = null, owned: Boolean = false) =
            KnownCarNetworkPolicy.bmwCtrlProof(peer, first, "BMW", visible, remembered, bssid, owned)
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
        fun proof(peer: String = first, visible: String? = "BMW", retained: Boolean = false,
                  livePeer: String? = first) =
            KnownCarNetworkPolicy.bmwCtrlProof(peer, first, "BMW", visible, second, first, retained,
                liveBluetoothPeer = livePeer)
        assertEquals("visible_ssid", proof())
        assertEquals("retained_request", proof(visible = null, retained = true, livePeer = null))
        assertNull(proof(livePeer = null))
        assertNull(proof(livePeer = second))
        assertNull(proof(visible = null))
        assertNull(proof(visible = "Other", retained = true))
        assertNull(proof(peer = second, retained = true))
    }

    @Test fun currentBluetoothEvidenceCanUseAnExactAclAlreadyOnlineBeforeTheAttempt() {
        fun peer(active: String? = null, round: String? = null, alreadyOnline: Boolean = true) =
            KnownCarNetworkPolicy.bmwLivePeer(active, round, first) { it == first && alreadyOnline }

        assertEquals(first, peer())
        assertNull(peer(alreadyOnline = false))
        assertEquals(second, peer(active = second))
        assertEquals(second, peer(round = second))
        assertEquals(first, peer(active = first, round = second))
    }

    @Test fun sameHandleApBaselineChangesOnlyAfterVerifiedCredentialBinding() {
        val unverified = KnownCarNetworkPolicy.bmwSessionBssid(first, null, second)
        assertEquals(first, unverified)
        assertTrue(KnownCarNetworkPolicy.conflictingBssid(unverified, second))
        val verified = KnownCarNetworkPolicy.bmwSessionBssid(first, second, null)
        assertEquals(second, verified)
        assertFalse(KnownCarNetworkPolicy.conflictingBssid(verified, second))
        assertTrue(KnownCarNetworkPolicy.conflictingBssid(verified, first))
    }

    @Test fun observationOfAnnouncedApOnlySpareAnAlreadyRevokedProof() {
        assertFalse(KnownCarNetworkPolicy.bmwSessionApConflicts(first, second, false, second))
        assertTrue(KnownCarNetworkPolicy.bmwSessionApConflicts(first, second, true, second))
        assertTrue(KnownCarNetworkPolicy.bmwSessionApConflicts(first, second, false, null))
        assertTrue(KnownCarNetworkPolicy.bmwSessionApConflicts(first, second, false, first))
        assertFalse(KnownCarNetworkPolicy.bmwSessionApConflicts(first, null, true, null))
    }

    @Test fun liveCredentialPublicationRejectsAnApThatChangedOnTheSameHandle() {
        fun publish(visibleSsid: String? = "BMW", liveBssid: String? = second, requestBssid: String? = null) =
            KnownCarNetworkPolicy.bmwPublishedApMatches("BMW", second, visibleSsid, liveBssid, requestBssid)

        assertTrue(publish())
        assertFalse(publish(liveBssid = first, requestBssid = second))
        assertFalse(publish(visibleSsid = "Other"))
        assertFalse(publish(visibleSsid = null, liveBssid = null))
        assertTrue(publish(visibleSsid = null, liveBssid = null, requestBssid = second))
        assertTrue(KnownCarNetworkPolicy.bmwPublishedApMatches("BMW", null, "BMW", first, null))
    }

    @Test fun matchingCapabilitiesCannotMaskAnApConflictReportedByTheMonitor() {
        fun publish(
            monitorSsid: String?, monitorBssid: String?, expectedBssid: String? = second,
            queriedSsid: String? = "BMW", queriedBssid: String? = second,
        ) = KnownCarNetworkPolicy.bmwPublishedApMatches(
            "BMW", expectedBssid, queriedSsid, queriedBssid, second, monitorSsid, monitorBssid,
        )

        assertFalse(publish("Home", first))
        assertFalse(publish("BMW", first))
        assertFalse(publish("BMW", first, expectedBssid = null))
        assertFalse(publish("BMW", second, queriedSsid = "Home", queriedBssid = first))
        assertTrue(publish("BMW", second))
        assertTrue(publish(null, null)) // A redacted snapshot does not contradict the visible AP.
        assertTrue(publish("BMW", second, queriedSsid = null, queriedBssid = null))
        assertTrue(publish(null, null, queriedSsid = null, queriedBssid = null))
    }

    @Test fun knownHotspotRequiresAgreementEvenWhenTheMonitorStillReportsThePreviousCarAp() {
        fun agrees(queriedSsid: String?, queriedBssid: String?, observedSsid: String?, observedBssid: String?) =
            KnownCarNetworkPolicy.bmwApObservationsAgree("BMW", queriedSsid, queriedBssid, observedSsid, observedBssid)

        assertFalse(agrees("Home", null, "BMW", first))
        assertFalse(agrees("BMW", second, "BMW", first))
        assertFalse(agrees("BMW", first, "Home", null))
        assertTrue(agrees("BMW", first, null, null))
        assertTrue(agrees(null, null, "BMW", first))
        assertTrue(agrees("BMW", second, "BMW", second))
    }

    @Test fun reservedNetworkSsidCanConfirmRedactedCapabilitiesForTheSameCar() {
        fun proof(peer: String, visible: String?, reservedSsid: String?) =
            KnownCarNetworkPolicy.bmwCtrlProof(peer, first, "BMW", visible, null, null, false,
                verifiedReservedSsid = reservedSsid)
        assertEquals("reserved_ssid", proof(first, null, "BMW"))
        assertNull(proof(second, null, "BMW"))
        assertNull(proof(first, null, "Other"))
        assertNull(proof(first, "Other", "BMW"))
    }

    @Test fun bmwCanRecoverOnSecondaryWifiWithoutABluetoothPeer() {
        val saved = setOf("BMW-A|$first", "BMW-B|$second")
        val live = listOf(1 to "Home", 2 to "BMW-A")
        fun select(stations: List<Pair<Int, String>>, target: String? = null, paired: Set<String> = setOf(first, second)) =
            KnownCarNetworkPolicy.bmwRecoveryHotspot(stations, saved, target) { ssid ->
                KnownCarNetworkPolicy.receiver(ssid, saved, target)?.takeIf { it in paired }
            }
        assertEquals(2 to "BMW-A", select(live))
        assertEquals(2 to "BMW-A", select(live + (3 to "BMW-B"), first.lowercase()))
        assertNull(select(listOf(1 to "Home"), first))
        assertNull(select(live, second))
        assertNull(select(live, paired = setOf(second)))
        assertNull(select(live + (3 to "BMW-A")))
        assertNull(select(live + (3 to "BMW-B")))
        assertEquals(3 to "BMW-B", select(live + (3 to "BMW-B"), second))
        assertNull(KnownCarNetworkPolicy.bmwRecoveryHotspot(live, saved + "BMW-A|$second", first) { first })
    }

    @Test fun pairedSelectedReceiverCanResumeFromLegacyRecordWithTwoWifiLinks() {
        val live = listOf(1 to "Home", 2 to "BMW")
        fun select(saved: Set<String> = emptySet(), target: String? = first, paired: Boolean = true,
                   stations: List<Pair<Int, String>> = live): Pair<Int, String>? {
            val records = KnownCarNetworkPolicy.withLegacyEndpoint(saved, "7000|BMW", target)
            return KnownCarNetworkPolicy.bmwRecoveryHotspot(stations, records, target) { ssid ->
                KnownCarNetworkPolicy.receiver(ssid, records, target)?.takeIf { paired }
            }
        }
        assertEquals(2 to "BMW", select())
        assertNull(select(target = null))
        assertNull(select(paired = false))
        assertNull(select(saved = setOf("BMW|$second")))
        assertNull(select(stations = live + (3 to "BMW")))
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
