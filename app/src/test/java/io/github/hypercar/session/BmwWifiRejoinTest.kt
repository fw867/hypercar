package io.github.hypercar.session

import io.github.hypercar.net.CarWifiRequestIdentity
import org.junit.Assert.*
import org.junit.Test

class BmwWifiRejoinTest {
    private val old = CarWifiRequestIdentity("DIRECT-BMW", "test-password", 2)
    private val ap = "00:11:22:33:44:55"

    @Test fun retryRequiresTheExactAccessPointFromThisSession() {
        assertEquals(ap, BmwWifiRejoin.exactBssid(old, ap))
        assertNull(BmwWifiRejoin.exactBssid(old, null))
        assertNull(BmwWifiRejoin.exactBssid(old, "02:00:00:00:00:00"))
        assertNull(BmwWifiRejoin.exactBssid(CarWifiRequestIdentity(old.ssid, old.passphrase, 2, ap), "00:11:22:33:44:66"))
    }

    @Test fun retryOnlyAcceptsANewNetworkAndMatchingVisibleIdentity() {
        assertTrue(BmwWifiRejoin.acceptsNetwork(5L, 6L, old.ssid, ap, old.ssid, ap))
        assertTrue(BmwWifiRejoin.acceptsNetwork(5L, 6L, old.ssid, ap, null, null))
        assertFalse(BmwWifiRejoin.acceptsNetwork(5L, 5L, old.ssid, ap, old.ssid, ap))
        assertFalse(BmwWifiRejoin.acceptsNetwork(5L, 6L, old.ssid, ap, old.ssid, "00:11:22:33:44:66"))
        assertFalse(BmwWifiRejoin.acceptsNetwork(5L, 6L, old.ssid, ap, "other", ap))
    }
}
