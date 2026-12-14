package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarHotspotPhasePolicyTest {
    @Test
    fun awaitPhase1BlocksCacheResume() {
        assertEquals("await_bluetooth_phase1", CarHotspotPhasePolicy.cacheResumeBlockReason(awaitBluetoothPhase1 = true,
            outboundIap2Active = false, outboundHasFreshWifiCredentials = false))
    }

    @Test
    fun outboundHandshakeBlocksCacheUntilFreshCredentials() {
        assertEquals("outbound_iap2_in_progress", CarHotspotPhasePolicy.cacheResumeBlockReason(awaitBluetoothPhase1 = false,
            outboundIap2Active = true, outboundHasFreshWifiCredentials = false))
        assertNull(CarHotspotPhasePolicy.cacheResumeBlockReason(awaitBluetoothPhase1 = false,
            outboundIap2Active = true, outboundHasFreshWifiCredentials = true))
    }
}