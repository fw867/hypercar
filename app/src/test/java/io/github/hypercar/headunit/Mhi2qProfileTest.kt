package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class Mhi2qProfileTest {
    @Test fun distinctProfileKeepsGenericProtocolAndPrefersStock210() {
        val p = HeadUnitProfiles.builtin.single { it.id == "audi_mhi2q" }.connectionPolicy()
        assertEquals("audi", p.listing.brandId)
        assertEquals("generic", p.protocolProfileId)
        assertTrue(p.preferMdnsAirplay && p.sendCarPlayAvailability && p.offersCompatibilityCaff)
        assertEquals(listOf(5000, 7000), p.fallbackAirplayPorts)
        assertEquals(listOf(5000, 7000), p.gatewayPorts(7000))
        assertEquals(listOf(5000, 7000), p.invitationPorts(null))
        assertEquals(listOf(5000, 7000), p.invitationPorts(0))
        for (port in listOf(5000, 7000, 7123)) assertEquals(listOf(port), p.invitationPorts(port))
        assertTrue(HeadUnitProfiles.builtin.indexOf(HeadUnitProfiles.AUDI_MHI2Q) + 1 ==
            HeadUnitProfiles.builtin.indexOf(HeadUnitProfiles.AUDI_MIB3))
        assertFalse(p.verified)
        assertEquals(listOf(7000), HeadUnitProfiles.GENERIC.fallbackAirplayPorts)
        for (original in HeadUnitProfiles.builtin.filter { it.id != p.id }) {
            assertEquals(listOf(7000), original.gatewayPorts(7000))
            assertEquals(listOf(original.fallbackAirplayPorts.firstOrNull() ?: 7000), original.invitationPorts(7123))
        }
    }
}
