package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class MercedesMbuxProfileTest {
    private val profile = HeadUnitProfiles.MERCEDES_MBUX

    @Test fun mediaProposalCompatibilityIsPinnedToMercedesOnly() {
        assertTrue(profile.mbuxMediaCompat)
        for (other in HeadUnitProfiles.builtin.filter { it.id != profile.id }) {
            assertFalse(other.id, other.mbuxMediaCompat)
        }
    }
    @Test fun replacementKeepsSavedIdAndRejectsOldBootstrapCaches() {
        assertEquals("mercedes_mbux", profile.id)
        assertTrue(HeadUnitProfiles.builtin.none { it.mbuxScreenBootstrap })
        assertFalse(profile.id9ScreenBootstrap)
        assertEquals(1, HeadUnitProfiles.builtin.count { it.id.startsWith("mercedes") })
        val stale = profile.copy(mbuxScreenBootstrap = true)
        for (schema in listOf(8, 9)) {
            assertEquals(profile, RemoteProfiles.merge(HeadUnitProfiles.builtin, listOf(stale), schema).single { it.id == profile.id })
            assertFalse(RemoteProfiles.canOverrideBuiltin(profile.id, schema))
        }
        val override = profile.copy(preferMdnsAirplay = false)
        assertEquals(override, RemoteProfiles.merge(HeadUnitProfiles.builtin, listOf(override), 10).single { it.id == profile.id })
    }

    @Test fun realIap2EndpointIsEnoughWithoutAnUnobservedCtrlInvitation() {
        assertTrue(profile.requireAirplayActivation)
        assertFalse(profile.requireFreshCtrlInvite)
        assertTrue(profile.allowOutboundIap2)
        assertEquals(listOf(7000), profile.fallbackAirplayPorts)
    }

    @Test fun declaredMessagesStayEnabledWithoutBmwEaOrDesktopPolicies() {
        assertTrue(profile.sendCarPlayAvailability)
        assertTrue(profile.sendTransportIdentifier)
        assertTrue(profile.replyPowerUpdates)
        assertFalse(profile.openEaSessions)
        assertFalse(profile.dropProfilesBeforeIap2)
        assertNull(profile.touchDisplay)
        assertFalse(profile.validatesDeviceId)
        assertFalse(ReceiverCompatibility.isDesktopReceiver(profile.id, "MB_E-P-4 Mercedes-Benz"))
        assertFalse(ReceiverCompatibility.useBmwBootstrap(profile.id, "MB_E-P-4 Mercedes-Benz"))
        assertTrue(profile.verified)
    }

    @Test fun mbuxKeepsControlOnScreenRejectionWithoutChangingOtherProfilesOrUserSetting() {
        assertTrue(profile.screenResourceLifecycleEnabled(false))
        val lifecycleProfiles = setOf(profile.id, HeadUnitProfiles.BMW_ID9.id, HeadUnitProfiles.BMW_ID6.id,
            HeadUnitProfiles.BMW_ID85.id, HeadUnitProfiles.MOTORCYCLE.id, HeadUnitProfiles.CITROEN_VISTEON.id,
            HeadUnitProfiles.WIRELESS_BOX.id, HeadUnitProfiles.ZHIDUOJING_AIBOX.id, HeadUnitProfiles.HYUNDAI_CCNC.id)
        for (other in HeadUnitProfiles.builtin) {
            assertEquals(other.id, other.id in lifecycleProfiles, other.screenResourceLifecycleEnabled(false))
            assertTrue(other.id, other.screenResourceLifecycleEnabled(true))
        }
    }

    @Test fun remoteProfileCannotReenableRetiredMercedesPath() {
        assertEquals(profile, RemoteProfiles.parse("""[{"id":"mercedes_mbux"}]""").single())
        assertEquals(listOf(profile), RemoteProfiles.parse(RemoteProfiles.encode(listOf(profile))))
        val custom = RemoteProfiles.parse("""[{"id":"mercedes_mbux","useScreenResourceLifecycle":false}]""").single()
        assertTrue(custom.screenResourceLifecycleEnabled(false))
        assertTrue(custom.screenResourceLifecycleEnabled(true))
        val stale = profile.copy(mbuxScreenBootstrap = true, id9ScreenBootstrap = true,
            useScreenResourceLifecycle = false)
        assertEquals(profile, stale.connectionPolicy())
        assertEquals(profile, RemoteProfiles.merge(listOf(profile), listOf(stale), 10).single())
        val oldJson = """[{"id":"mercedes_mbux","mbuxScreenBootstrap":true,
            "id9ScreenBootstrap":true,"useScreenResourceLifecycle":false}]"""
        assertEquals(profile, RemoteProfiles.parse(oldJson).single())

        val alternativeModel = "MB_E-P-4"
        assertEquals(profile.copy(model = alternativeModel), stale.copy(model = alternativeModel).connectionPolicy())
    }
}
