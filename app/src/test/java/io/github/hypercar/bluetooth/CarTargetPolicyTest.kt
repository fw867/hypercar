package io.github.hypercar.bluetooth

import android.bluetooth.BluetoothClass.Device
import android.bluetooth.BluetoothDevice
import io.github.hypercar.bluetooth.CarTargetPolicy.Peer
import io.github.hypercar.headunit.HeadUnitProfiles
import org.junit.Assert.*
import org.junit.Test

class CarTargetPolicyTest {
    private val bmw = "AA:BB:CC:DD:EE:01"
    private val diplay = "AA:BB:CC:DD:EE:02"
    private val headset = "AA:BB:CC:DD:EE:03"

    private fun scan(acl: String?, peers: List<Peer>, start: Long, current: () -> Boolean = { true },
                     probe: (String) -> Boolean = { false }): Sequence<String> {
        val byAddress = peers.associateBy { it.address }
        return CarTargetPolicy.automaticOutgoingCandidates(acl, byAddress.keys, start, current, byAddress::getValue, probe)
    }

    private fun ready(acl: String?, bonded: List<String>, cached: (String) -> Boolean) =
        scan(acl, bonded.map { Peer(it, cached(it)) }, 0).toList()

    @Test fun clearingBmwTargetAllowsDiPlayEvenWhenOldAclArrivesAgain() {
        val bonded = listOf(diplay, bmw, headset)
        val services = setOf(diplay)
        assertTrue(CarTargetPolicy.matchesSelectedBond(bmw, bmw, bonded = true))
        assertEquals(listOf(bmw, diplay), ready(bmw, bonded) { it in services })
        assertTrue(CarTargetPolicy.acceptsIncoming(null, diplay))
        assertFalse(CarTargetPolicy.acceptsIncoming(bmw, diplay))
    }

    @Test fun onlyTheSelectedCarsCompletedSystemBondCanWakeItsOutboundDial() {
        assertTrue(CarTargetPolicy.matchesSelectedBond(bmw.lowercase(), bmw, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, bmw, bonded = false))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, diplay, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, null, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(null, bmw, bonded = true))
        assertTrue(CarTargetPolicy.acceptsIncoming(bmw, bmw.lowercase()))
        assertFalse(CarTargetPolicy.acceptsIncoming(bmw, diplay))
    }

    @Test fun automaticWithoutAclIncludesOnlyIap2Devices() {
        assertEquals(listOf(diplay), ready(null,
            listOf(headset, diplay)) { it == diplay })
    }

    @Test fun staleAclCannotInventAnUnpairedCandidate() {
        assertEquals(listOf(diplay), ready(bmw,
            listOf(headset, diplay)) { it == diplay })
    }

    @Test fun headsetCannotUseAccessoryUuidOrAclToWakeOrDial() {
        val accessories = listOf(
            Peer(headset, true, name = "Razer BlackShark V2 HS BT"),
            Peer("unnamed", true, deviceClass = Device.AUDIO_VIDEO_HEADPHONES),
            Peer("wearable", false, deviceClass = Device.AUDIO_VIDEO_WEARABLE_HEADSET),
            Peer("other", false, name = "无线耳机"),
            Peer("buds", true, name = "Galaxy Buds3", deviceClass = Device.AUDIO_VIDEO_HANDSFREE),
            Peer("misclassified", true, name = "AirPods Pro", deviceClass = Device.AUDIO_VIDEO_CAR_AUDIO),
            Peer("tws", true, name = "TWS-01"),
        )
        for (peer in accessories) {
            assertFalse(CarTargetPolicy.acceptsAcl(null, peer.address, peer.name, false, true, peer.deviceClass))
            assertTrue(scan(peer.address, accessories, 0) { error("headset SDP") }.none())
        }
        assertTrue(scan(null, listOf(Peer("LE", false, type = BluetoothDevice.DEVICE_TYPE_LE)), 0) {
            error("LE SDP")
        }.none())
    }

    @Test fun knownAndExplicitCarsSurviveMisreportedClassAndHandsFreeIsNotAHeadset() {
        val misreported = Device.AUDIO_VIDEO_WEARABLE_HEADSET
        assertTrue(CarTargetPolicy.acceptsAcl(null, bmw, "BMW", true, false, misreported))
        assertTrue(CarTargetPolicy.acceptsAcl(diplay, diplay, "Receiver", false, false, misreported))
        val plan = scan(bmw, listOf(
            Peer(diplay, true, deviceClass = Device.AUDIO_VIDEO_HANDSFREE),
            Peer(bmw, false, knownCar = true, deviceClass = misreported),
        ), 0)
        assertEquals(listOf(bmw, diplay), plan.toList())
    }

    @Test fun cachedCarDialsBeforeAnySlowSdpAndOneProbeIsLazy() {
        val unknown = (1..20).map { Peer("unknown$it", false) }
        val probes = mutableListOf<String>()
        val sequence = scan(null, unknown +
            Peer("Tucson", false, deviceClass = Device.AUDIO_VIDEO_CAR_AUDIO) + Peer(diplay, true), 0) {
            probes.add(it)
        }.iterator()
        assertEquals(diplay, sequence.next())
        assertTrue(probes.isEmpty())
        assertEquals("Tucson", sequence.next())
        assertFalse(sequence.hasNext())
        assertEquals(listOf("Tucson"), probes)
        assertTrue(scan(null, listOf(Peer(bmw, true)) + unknown, 0) { probes.add(it); false }.toList() == listOf(bmw))
        assertEquals(2, probes.size)
    }

    @Test fun staleMissCannotStarveLaterPeersAndNewCacheWinsImmediately() {
        val old = Peer(bmw, false, knownCar = true, lastMiss = 1)
        assertTrue(scan(null, listOf(old), 10_000) { error("cached miss") }.none())
        assertEquals(bmw, scan(null, listOf(old), 10_001) { true }.single())
        assertEquals(diplay, scan(null, listOf(old, Peer(diplay, false)), 10_001) { true }.single())
        assertEquals(bmw, scan(null, listOf(old.copy(cachedIap2 = true)), 2).single())
    }

    @Test fun inboundOrSelectionChangeCancelsPendingAndLateSdp() {
        val peers = listOf(Peer(diplay, false), Peer(bmw, false))
        assertTrue(scan(null, peers, 0, { false }) { error("stale probe") }.none())
        var current = true
        assertTrue(scan(null, peers, 0, { current }) { current = false; true }.none())
    }

    @Test fun slowScanOfTwentyBondsEndsEvenWhenTheFirstTimeoutIsAlreadyExpired() {
        val bonds = List(20) { "device$it" }
        val reads = mutableListOf<String>()
        val probes = mutableListOf<String>()
        val scan = CarTargetPolicy.automaticOutgoingCandidates(null, bonds, 100L, { true },
            { reads.add(it); Peer(it, false) }, { probes.add(it); false })
        assertTrue(scan.none())
        assertEquals(bonds, reads)
        assertEquals(bonds, probes)
    }

    @Test fun newAclPreemptsLongScanAndDialsBeforeReadingUnrelatedMetadata() {
        val bonds = List(200) { "device$it" } + bmw
        var acl: String? = null
        val probes = mutableListOf<String>()
        val original = CarTargetPolicy.automaticOutgoingCandidates(null, bonds, 0, { acl == null },
            { Peer(it, false) }, { probes.add(it); acl = bmw; false })
        assertTrue(original.none())
        assertEquals(1, probes.size)
        val next = CarTargetPolicy.automaticOutgoingCandidates(acl, bonds, 1, { true },
            { assertEquals(bmw, it); Peer(it, false) }, { error("ACL should dial immediately") })
        assertEquals(bmw, next.first())
    }

    @Test fun ccncKeepsActiveDialAndAudioProfilesEvenWhenServiceIsUnknown() {
        assertTrue(HeadUnitProfiles.HYUNDAI_CCNC.allowOutboundIap2)
        assertFalse(HeadUnitProfiles.HYUNDAI_CCNC.dropProfilesBeforeIap2)
        assertTrue(CarTargetPolicy.matchesSelectedBond(diplay, diplay, bonded = true))
        assertFalse(HeadUnitProfiles.BMW_ID85.allowOutboundIap2)
    }

    @Test fun automaticWakeRecognisesDiPlayByServiceOrPriorCarPlayConnection() {
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, "Xiaomi phone", false, true))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, "Xiaomi phone", true, false))
        assertFalse(CarTargetPolicy.acceptsAcl(null, headset, "Headset", false, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, bmw, "BMW 1234", false, false))
    }

    @Test fun explicitBmwStillRejectsOtherKnownOrAdvertisedReceivers() {
        assertFalse(CarTargetPolicy.acceptsAcl(bmw, diplay, "DiPlay", true, true))
        assertTrue(CarTargetPolicy.acceptsAcl(bmw, bmw.lowercase(), "BMW", false, false))
    }

    @Test fun onlyABondedIap2PeerOrTheSelectedTargetIsWorthKnocking() {
        assertTrue(CarTargetPolicy.linkedDialCandidate(null, diplay, bonded = true, hasIap2 = true))
        assertFalse(CarTargetPolicy.linkedDialCandidate(null, headset, bonded = true, hasIap2 = false))
        assertFalse(CarTargetPolicy.linkedDialCandidate(null, diplay, bonded = false, hasIap2 = true))
        assertFalse(CarTargetPolicy.linkedDialCandidate(null, null, bonded = true, hasIap2 = true))
        assertTrue(CarTargetPolicy.linkedDialCandidate(bmw, bmw.lowercase(), bonded = true, hasIap2 = false))
        assertFalse(CarTargetPolicy.linkedDialCandidate(bmw, diplay, bonded = true, hasIap2 = true))
    }

    @Test fun missingNameDoesNotHideASelectedKnownOrServiceIdentifiedCar() {
        assertTrue(CarTargetPolicy.acceptsAcl(bmw, bmw.lowercase(), null, false, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, null, true, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, null, false, true))
        assertFalse(CarTargetPolicy.acceptsAcl(bmw, diplay, null, true, true))
        assertFalse(CarTargetPolicy.acceptsAcl(null, headset, null, false, false))
    }
}
