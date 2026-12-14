package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import org.junit.Assert.*
import org.junit.Test

class CarHotspotPhasePolicyTest {
    @Test fun t113ReacquiresCredentialsAfterManualDisconnectAndRetry() {
        val id = HeadUnitProfiles.LANTONDA_T113_ID
        assertTrue(CarHotspotPhasePolicy.releaseLease(id, "app_stop"))
        assertTrue(CarHotspotPhasePolicy.releaseLease(id, "app_retry"))
        assertFalse(CarHotspotPhasePolicy.releaseLease(id, "transport_or_policy"))
        assertEquals("t113_waiting_for_live_credentials", CarHotspotPhasePolicy.cacheResumeBlockReason(id))
    }

    @Test fun switchingProfilesDoesNotCarryOverThePhaseOneRequirement() {
        for (profile in HeadUnitProfiles.builtin) {
            if (profile.id == HeadUnitProfiles.LANTONDA_T113_ID) continue
            val lincoln = profile.id == HeadUnitProfiles.LINCOLN_ID
            assertEquals(profile.id, lincoln, CarHotspotPhasePolicy.releaseLease(profile.id, "app_stop"))
            assertEquals(profile.id, lincoln, CarHotspotPhasePolicy.releaseLease(profile.id, "failure"))
            assertEquals(profile.id, lincoln, CarHotspotPhasePolicy.cacheResumeBlockReason(profile.id) != null)
        }
    }
}
