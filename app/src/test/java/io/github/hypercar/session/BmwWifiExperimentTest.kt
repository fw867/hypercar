package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BmwWifiExperimentTest {
    @Test fun onlyAOneShotRequestForTheVerifiedPairedCarCanUseItsRememberedAddress() {
        val car = "00:11:22:33:44:55"
        val saved = requireNotNull(RememberedAirplayEndpoint.format(AirplayTarget("172.16.222.97", 7000), "BMW"))
        fun endpoint(target: String? = car, paired: String? = car, proof: String? = car, ssid: String? = "BMW") =
            BmwWifiExperiment.endpoint(saved, ssid, target, paired, proof)
        assertEquals("172.16.222.97" to 7000, endpoint())
        assertNull(endpoint(target = null))
        assertNull(endpoint(paired = null))
        assertNull(endpoint(proof = "00:11:22:33:44:66"))
        assertNull(endpoint(ssid = "Other"))
    }
}
