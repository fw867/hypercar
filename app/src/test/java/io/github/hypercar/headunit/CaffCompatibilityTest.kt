package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class CaffCompatibilityTest {
    private val mac = "08:23:45:67:89:AB"

    @Test fun genericOptInUsesOneTargetAndKeepsBluetoothAudioProfiles() {
        val generic = HeadUnitProfiles.GENERIC
        val selected = generic.withCompatibilityCaff(mac)
        assertEquals(mac, selected.compatibilityCaffTarget)
        assertFalse(selected.allowOutboundIap2)
        assertFalse(selected.dropProfilesBeforeIap2)
        assertEquals(generic.protocolProfileId, selected.protocolProfileId)
        assertEquals(generic, generic.withCompatibilityCaff(null))
    }

    @Test fun dedicatedProfilesKeepTheirExistingBluetoothPolicy() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9,
                HeadUnitProfiles.AUDI_MIB3, HeadUnitProfiles.LINCOLN, HeadUnitProfiles.WINPLAY)) {
            assertFalse(profile.offersCompatibilityCaff)
            assertEquals(profile, profile.withCompatibilityCaff(mac))
        }
    }

    @Test fun lantondaCatalogKeepsOutboundEvenWithCompatibilityOptIn() {
        val t113 = HeadUnitProfiles.LANTONDA_T113
        assertFalse(t113.offersCompatibilityCaff)
        assertEquals(t113, t113.withCompatibilityCaff(mac))
        assertTrue(t113.withCompatibilityCaff(mac).allowOutboundIap2)
    }

    @Test fun unknownProfilesAndMotorcycleCanOptIn() {
        val custom = HeadUnitProfiles.GENERIC.copy(id = "unknown-receiver")
        assertEquals(mac, custom.withCompatibilityCaff(mac).compatibilityCaffTarget)
        assertEquals(mac, HeadUnitProfiles.MOTORCYCLE.withCompatibilityCaff(mac).compatibilityCaffTarget)
    }
}
