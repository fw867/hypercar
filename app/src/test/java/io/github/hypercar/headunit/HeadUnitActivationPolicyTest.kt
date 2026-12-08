package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class HeadUnitActivationPolicyTest {
    @Test fun pairedWifiCtrlRecoveryUsesTheBuiltInBmwProfilesAndKeepsEachActivationPath() {
        val bmwProfiles = listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9)
        val enabled = HeadUnitProfiles.builtin.filter { it.usesBmwCtrlRecovery }
        assertEquals(bmwProfiles.map { it.id }.toSet(), enabled.map { it.id }.toSet())
        for (profile in bmwProfiles.map { it.connectionPolicy() }) {
            assertTrue(profile.id, profile.requireAirplayActivation)
            assertFalse(profile.id, profile.requireFreshCtrlInvite)
            assertFalse(profile.id, profile.advertiseOnCurrentWifi)
        }
        assertFalse(HeadUnitProfiles.MOTORCYCLE.usesBmwCtrlRecovery)
        assertTrue(HeadUnitProfiles.BMW_ID6.connectionPolicy().nbtAudioFirst)
        assertTrue(HeadUnitProfiles.BMW_ID9.connectionPolicy().id9ScreenBootstrap)
    }

    @Test fun motorcycleAudioExperimentUsesTheSelectedProfileNotItsBmwProtocolAlias() {
        val motorcycle = HeadUnitProfiles.MOTORCYCLE.connectionPolicy()
        assertEquals("bmw_id85", motorcycle.protocolProfileId)
        assertFalse(motorcycle.airplayAudioEnabled)
        assertTrue(motorcycle.skipBluetoothHandoff)
        assertTrue(motorcycle.useScreenResourceLifecycle)
        for (profile in HeadUnitProfiles.builtin.filter { it.id != motorcycle.id }) {
            assertTrue(profile.id, profile.connectionPolicy().airplayAudioEnabled)
        }
        assertFalse(motorcycle.copy(label = "Remote motorcycle", notes = "cached profile").airplayAudioEnabled)
    }

    @Test fun m2ProHandoffRequiresTheMotorcycleProfileAndMatchingPeerName() {
        val motorcycle = HeadUnitProfiles.MOTORCYCLE
        for (name in listOf("M2PRO", " M2PRO-56BA ", "m2pro-01cd")) {
            assertTrue(name, ReceiverCompatibility.useM2ProHandoff(motorcycle.id, name))
        }
        for (name in listOf(null, "", "M2", "M2PRO2", "OTHER-M2PRO", "M2PRO-TEST", "WinPlay M2PRO")) {
            assertFalse(name, ReceiverCompatibility.useM2ProHandoff(motorcycle.id, name))
        }
        for (profile in HeadUnitProfiles.builtin.filter { it.id != motorcycle.id }) {
            assertFalse(profile.id, ReceiverCompatibility.useM2ProHandoff(profile.id, "M2PRO-56BA"))
        }
    }

    @Test fun volkswagenRequiresActivationAndKeepsItsInvitationGate() {
        val vw = HeadUnitProfiles.VOLKSWAGEN
        assertTrue(vw.verified)
        assertTrue(vw.requireAirplayActivation)
        assertTrue(vw.allowOutboundIap2)
        assertFalse(vw.dropProfilesBeforeIap2)
    }

    @Test fun citroenUsesPort7000AndRetainsBothActivationPaths() {
        val citroen = HeadUnitProfiles.builtin.single { it.id == "citroen_generic" }.connectionPolicy()
        assertFalse(citroen.verified)
        assertTrue(citroen.requireAirplayActivation)
        assertTrue(citroen.sendCarPlayAvailability)
        assertTrue(citroen.sendTransportIdentifier)
        assertTrue(citroen.preferMdnsAirplay)
        assertFalse(citroen.requireFreshCtrlInvite)
        assertFalse(citroen.advertiseOnCurrentWifi)
        assertFalse(citroen.dropProfilesBeforeIap2)
        assertFalse(citroen.openEaSessions)
        assertEquals(listOf(7000), citroen.fallbackAirplayPorts)
        assertFalse(ReceiverCompatibility.isDesktopReceiver(citroen.id, "Marelli CARLINE_1"))
    }

    @Test fun wildlanderRequiresCurrentActivationEvenWithAnOlderRemoteProfile() {
        val toyota = HeadUnitProfiles.TOYOTA_WILDLANDER
        assertTrue(toyota.requireAirplayActivation)
        val stale = toyota.copy(requireAirplayActivation = false, pairingHint = "旧版首次连接说明").connectionPolicy()
        assertTrue(stale.requireAirplayActivation)
        assertFalse(stale.requireFreshCtrlInvite)
        assertTrue(stale.allowOutboundIap2)
        assertEquals(listOf(7000), stale.fallbackAirplayPorts)
        assertEquals(toyota.pairingHint, stale.pairingHint)
        assertFalse(HeadUnitProfiles.GENERIC.connectionPolicy().requireAirplayActivation)
    }

    @Test fun volkswagenRejectsOldMissingAndFutureInvites() {
        val vw = HeadUnitProfiles.VOLKSWAGEN
        assertFalse(HeadUnitActivationPolicy.acceptsInvitation(vw, 0, 50_000))
        assertFalse(HeadUnitActivationPolicy.acceptsInvitation(vw, 7_000, 50_000))
        assertFalse(HeadUnitActivationPolicy.acceptsInvitation(vw, 50_001, 50_000))
        assertTrue(HeadUnitActivationPolicy.acceptsInvitation(vw, 43_000, 50_000))
        assertTrue(HeadUnitActivationPolicy.acceptsInvitation(vw, 30_000, 50_000))
        assertFalse(HeadUnitActivationPolicy.acceptsInvitation(vw, 29_999, 50_000))
        assertFalse(HeadUnitActivationPolicy.acceptsInvitation(vw, 49_000, 50_000, sameNetwork = false))
        assertTrue(HeadUnitActivationPolicy.acceptsInvitation(HeadUnitProfiles.BMW_ID85, 7_000, 50_000))
    }

    @Test fun currentWifiAdvertisingRequiresAnExplicitMatchingPeer() {
        val vw = HeadUnitProfiles.VOLKSWAGEN
        val target = "AA:BB:CC:DD:EE:01"
        assertFalse(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(vw, null, null))
        assertFalse(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(vw, "invalid", null))
        assertFalse(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(vw, target, "AA:BB:CC:DD:EE:02"))
        assertTrue(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(vw, target, null))
        assertTrue(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(vw, target, target.lowercase()))
        assertFalse(HeadUnitActivationPolicy.canAdvertiseCurrentWifi(HeadUnitProfiles.BMW_ID85, target, null))
    }
}
