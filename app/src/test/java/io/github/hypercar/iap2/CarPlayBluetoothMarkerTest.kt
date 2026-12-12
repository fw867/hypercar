package io.github.hypercar.iap2

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayBluetoothMarkerTest {
    private val phone = UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a")
    private val discovery = UUID.fromString("02030302-1d19-415f-86f2-22a2106a0a77")

    @Test fun bothLiveMarkersAllowImmediateDiscoveryAndEitherCanRevokeReadiness() {
        val primary = RecoveringListener.Diagnostics(registrations = 1)
        val gate = CarPlayDiscoveryGate {}
        assertFalse(gate.ready(null, true, true, 0))
        assertTrue(gate.ready(primary, true, true, 1))
        assertFalse(gate.ready(primary, false, true, 2))
        assertTrue(gate.ready(primary, true, true, 5_002))
        assertFalse(gate.ready(primary, true, false, 6_003))
        assertTrue(gate.ready(primary, true, true, 11_003))
    }

    @Test fun partialRecoverySharesOneDeadlineAndTimeoutCannotReplaceTheMainListener() {
        val messages = mutableListOf<String>()
        val gate = CarPlayDiscoveryGate { messages += it }
        val primary = RecoveringListener.Diagnostics(registrations = 1)
        assertFalse(gate.ready(primary, false, false, 0))
        assertFalse(gate.ready(primary, true, false, 5_999))
        assertTrue(gate.ready(primary, true, false, 6_000))
        assertTrue(gate.ready(primary, true, false, 6_001))
        assertEquals(1, messages.count { "waited_ms=6000" in it && "phone_registered=false" in it })
        assertFalse(CarPlayDiscoveryGate {}.ready(primary, false, true, 7_000))
        assertFalse(gate.ready(primary.copy(), false, true, 7_000))
        assertFalse(gate.ready(null, false, false, 14_000))
    }

    @Test fun bmwProfilesPublishDiscoveryBeforePhoneAndKeepTheExistingInboundRoute() {
        for (profile in listOf("bmw_id6", "bmw_id85", "bmw_id9", "bmw_custom")) {
            val markers = CarPlayBluetoothMarker.forProfile(profile)
            assertEquals(profile, listOf(discovery, phone), markers.map { it.uuid })
            assertEquals(profile, listOf(phone), markers.filter { it.acceptsIap2 }.map { it.uuid })
        }
    }

    @Test fun otherAndUnknownProfilesKeepOnlyTheOriginalPhoneMarker() {
        for (profile in listOf("mercedes_mbux", "audi_mib3", "volkswagen_mib", "generic", "winplay", "")) {
            assertEquals(listOf(phone), CarPlayBluetoothMarker.forProfile(profile).map { it.uuid })
        }
    }

    @Test fun phoneMarkerStartsAfterTheFirstDiscoveryRegistrationAttempt() {
        val services = CarPlayBluetoothMarker.forProfile("bmw_id85")
        fun required(discoveryStatus: RecoveringListener.Diagnostics?) =
            CarPlayBluetoothMarker.registrationPrefix(services) { service ->
                discoveryStatus.takeIf { service.uuid == discovery }
            }.map { it.uuid }

        assertEquals(listOf(discovery), required(null))
        assertEquals(listOf(discovery), required(RecoveringListener.Diagnostics()))
        assertEquals(listOf(discovery, phone), required(RecoveringListener.Diagnostics(registrations = 1)))
        assertEquals(listOf(discovery, phone), required(RecoveringListener.Diagnostics(registerFailures = 1)))
        assertEquals(listOf(discovery, phone), required(RecoveringListener.Diagnostics(registrations = 1, acceptFailures = 1)))
    }
}
