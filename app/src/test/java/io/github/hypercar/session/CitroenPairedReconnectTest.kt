package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CitroenPairedReconnectTest {
    private val car = "00:01:02:03:04:05"
    private val other = "10:11:12:13:14:15"
    private val ssid = "My Citroen"
    private val saved = setOf("$ssid|$car")

    @Test fun onlyUniquePreviouslyPairedReceiverMatchesAllCurrentIdentities() {
        assertEquals(car, CitroenPairedReconnect.pairedReceiver(ssid, saved, car, null, car) { true })
        assertNull(CitroenPairedReconnect.pairedReceiver(ssid, saved, null, car, null) { false })
        assertNull(CitroenPairedReconnect.pairedReceiver(ssid, saved, other, null, car) { true })
        assertNull(CitroenPairedReconnect.pairedReceiver(ssid, saved, car, other, car) { true })
        assertNull(CitroenPairedReconnect.pairedReceiver(ssid, saved, car, null, other) { true })
        assertNull(CitroenPairedReconnect.pairedReceiver(ssid, saved + "$ssid|$other", car, null, car) { true })
    }

    @Test fun waitsForTheSameRouteAndOnlyFallsBackOnce() {
        val policy = CitroenPairedReconnect<Int>()
        val first = CitroenPairedReconnect.Route(1, ssid, car, "192.168.3.1")
        val second = first.copy(network = 2)
        assertNull(policy.candidate(first, 0))
        assertNull(policy.candidate(null, 2_999))
        assertNull(policy.candidate(second, 3_000))
        assertNull(policy.candidate(second, 5_999))
        assertEquals(second, policy.candidate(second, 6_000))
        assertTrue(policy.beginDial(second, 6_000))
        assertFalse(policy.beginDial(second, 6_001))
        assertNull(policy.candidate(first, 10_000))
    }

    @Test fun activationPreemptingDiscoveryLeavesTheDialAvailableOnTheNextVerifiedRoute() {
        val policy = CitroenPairedReconnect<Int>()
        val first = CitroenPairedReconnect.Route(1, ssid, car, "192.168.3.1")
        val replacement = first.copy(gateway = "192.168.3.2")
        assertNull(policy.candidate(first, 0))
        assertEquals(first, policy.candidate(first, 3_000))
        assertEquals(first, policy.candidate(first, 3_001))
        assertNull(policy.candidate(null, 3_002))
        assertFalse(policy.beginDial(first, 3_003))
        assertNull(policy.candidate(replacement, 3_004))
        assertFalse(policy.beginDial(replacement, 3_004))
        assertEquals(replacement, policy.candidate(replacement, 6_004))
        assertTrue(policy.beginDial(replacement, 6_004))
        assertNull(policy.candidate(replacement, 8_000))
    }
}
