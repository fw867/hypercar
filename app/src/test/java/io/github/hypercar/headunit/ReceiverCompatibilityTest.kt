package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class ReceiverCompatibilityTest {
    @Test fun nbtEvoSuggestionOnlyAppliesToMismatchedBmwProfiles() {
        for (id in listOf("bmw_id85", "bmw_id9")) {
            assertTrue(ReceiverCompatibility.suggestBmwId6(id, "F34-NBTEvo-0716"))
            assertTrue(ReceiverCompatibility.suggestBmwId6(id, "BMW NBT-EVO"))
            for (model in listOf(null, "NBT", "MGU-55", "IDC23", "BMW"))
                assertFalse(ReceiverCompatibility.suggestBmwId6(id, model))
        }
        for (id in listOf(null, "bmw_id6", "winplay", "generic", HeadUnitProfiles.MOTORCYCLE_ID))
            assertFalse(ReceiverCompatibility.suggestBmwId6(id, "F34-NBTEvo-0716"))
    }

    @Test fun motorcycleKeepsTheMguProtocolAndSkipsBluetoothHandoff() {
        val bmw = HeadUnitProfiles.BMW_ID85
        val motorcycle = HeadUnitProfiles.builtin.single { it.label == "通用摩托车" }
        assertTrue(motorcycle.verified)
        assertNotEquals(bmw.id, motorcycle.id)
        assertEquals(bmw.id, motorcycle.protocolProfileId)
        assertTrue(motorcycle.skipBluetoothHandoff)
        assertTrue(ReceiverCompatibility.useBmwBootstrap(motorcycle.id, "Angle"))
        assertFalse(ReceiverCompatibility.useBmwBootstrap(motorcycle.id, "DiPlay"))
        assertEquals(bmw, motorcycle.copy(
            id = bmw.id, label = bmw.label, model = bmw.model, notes = bmw.notes,
            verified = bmw.verified, pairingHint = bmw.pairingHint, listing = bmw.listing,
        ))
        assertEquals(setOf(motorcycle.id, HeadUnitProfiles.CHERY_H3_ID),
            HeadUnitProfiles.builtin.filter { it.skipBluetoothHandoff }.map { it.id }.toSet())
    }

    @Test fun id9ProfileIsIsolatedFromMguAndMbuxBootstrap() {
        val id9 = HeadUnitProfiles.BMW_ID9
        assertEquals("bmw_id9", id9.id)
        assertTrue(id9.verified)
        assertTrue(id9.screenResourceLifecycleEnabled(false))
        assertFalse(id9.mbuxScreenBootstrap)
        assertTrue(id9.id9ScreenBootstrap)
        assertEquals(setOf(id9, HeadUnitProfiles.WIRELESS_BOX, HeadUnitProfiles.ZHIDUOJING_AIBOX),
            HeadUnitProfiles.builtin.filter { it.id9ScreenBootstrap }.toSet())
        assertFalse(ReceiverCompatibility.useBmwBootstrap(id9.id, "BMW IDC23"))
        assertTrue(ReceiverCompatibility.useBmwBootstrap(HeadUnitProfiles.BMW_ID85.id, "BMW MGU"))
        assertFalse(id9.dropProfilesBeforeIap2)
        assertTrue(id9.allowOutboundIap2)
        assertTrue(id9.requireAirplayActivation)
        assertFalse(id9.requireFreshCtrlInvite)
        assertEquals(listOf(7000), id9.fallbackAirplayPorts)
        assertTrue(HeadUnitProfiles.builtin.any { it.id == id9.id })
    }

    @Test fun softwareDiscoveryRejectsSpeakersWithoutChangingVehicleDiscovery() {
        assertFalse(ReceiverCompatibility.matchesAirplayService("winplay", null, "xiaomi sound-6270._airplay._tcp.local", "L16A"))
        assertTrue(ReceiverCompatibility.matchesAirplayService("winplay", null, "WinPlay._airplay._tcp.local", "WinPlay"))
        assertTrue(ReceiverCompatibility.matchesAirplayService("bmw_id85", "DiPlay", "Xcertplay._airplay._tcp.local", null))
        assertFalse(ReceiverCompatibility.matchesAirplayService("bmw_id85", "DiPlay", "speaker._airplay._tcp.local", null))
        assertTrue(ReceiverCompatibility.matchesAirplayService("bmw_id85", null, "BMW._airplay._tcp.local", "MGU"))
        assertEquals(listOf(17000,7000), HeadUnitProfiles.WINPLAY.fallbackAirplayPorts)
    }

    @Test fun desktopAudioCompatibilityRequiresDesktopProfileOrCurrentIdentity() {
        assertTrue(ReceiverCompatibility.isDesktopReceiver("winplay", null))
        assertTrue(ReceiverCompatibility.isDesktopReceiver("bmw_id85", "WinPlay receiver"))
        assertTrue(ReceiverCompatibility.isDesktopReceiver("bmw_id85", "DiPlay"))
        assertFalse(ReceiverCompatibility.isDesktopReceiver("bmw_id85", "BMW MGU"))
        assertFalse(ReceiverCompatibility.isDesktopReceiver("generic", null))
    }
    @Test fun desktopIdentityOverridesRetainedBmwProfile() {
        assertFalse(ReceiverCompatibility.useBmwBootstrap("bmw_id85", "DiPlay DiPlay DiPlay"))
        assertFalse(ReceiverCompatibility.useBmwBootstrap("bmw_id85", "WinPlay PC receiver"))
        assertFalse(ReceiverCompatibility.useBmwBootstrap("bmw_id85", "WINPLAY"))
    }
    @Test fun bmwAndUnknownReceiversKeepSelectedBmwBehavior() {
        assertTrue(ReceiverCompatibility.useBmwBootstrap("bmw_id85", "BMW MGU"))
        assertTrue(ReceiverCompatibility.useBmwBootstrap("bmw_id85", null))
        assertFalse(ReceiverCompatibility.useBmwBootstrap("winplay", null))
        assertFalse(ReceiverCompatibility.useBmwBootstrap("generic", "BMW"))
        assertFalse(ReceiverCompatibility.useBmwBootstrap("removed_remote_profile", "Angle"))
    }
}
