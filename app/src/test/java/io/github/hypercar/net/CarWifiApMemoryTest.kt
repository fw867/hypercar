package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class CarWifiApMemoryTest {
    @Test fun redactedBmwStationRequiresAnUnambiguousConnectedName() {
        val header = "Wifi is connected to \"car\""
        val status = header + "\n" + info()
        assertEquals("car", CarWifiApMemory.singleConnectedSsid(status))
        assertEquals("car", CarWifiApMemory.singleConnectedSsid(header))
        for (ambiguous in listOf(
            "Wifi is disconnected to \"car\"", "not connected to \"car\"",
            status + "\nWifi is connected to \"home\"",
            status + "\n" + info().replace("\"car\"", "\"home\""),
            header + "\n" + info().replace("\"car\"", "\"home\""),
            status.replace("COMPLETED", "ASSOCIATING"),
            "Wifi is connected to \"<unknown ssid>\""
        )) assertNull(ambiguous, CarWifiApMemory.singleConnectedSsid(ambiguous))
    }

    @Test fun shellRecordMustMatchTheExactSsidEvenWhenAddressesOverlap() {
        val addresses = setOf("172.16.1.2")
        assertNull(CarWifiApMemory.recordFromStatus(info().replace("\"car\"", "\"other\""), addresses, "car"))
        assertEquals("3a:f9:f5:c6:8c:3c", CarWifiApMemory.recordFromStatus(
            info().replace("\"car\"", "\"other\"") + "\n" + info(), addresses, "car")?.bssid)
    }

    @Test fun shellRecoveryOnlyUsesCompletedStationRowsWithAddresses() {
        val status = info() + "\n" + info("192.168.1.2").replace("COMPLETED", "ASSOCIATING") +
            "\n" + info().replace("172.16.1.2", "127.0.0.1")
        assertEquals(listOf("car" to "172.16.1.2"),
            CarWifiApMemory.stationsFromStatus(status).filter { it.address != "127.0.0.1" }
                .map { it.ssid to it.address })
    }

    @Test fun storageIsScopedToReceiverAndExactSsidWithoutDelimiterCollisions() {
        val car = "9C:DF:03:5D:FB:90"
        val key = CarWifiApMemory.key(car, "车机|Wi-Fi")!!
        assertEquals(key, CarWifiApMemory.key(car.lowercase(), "车机|Wi-Fi"))
        assertNotEquals(key, CarWifiApMemory.key("9c:df:03:5d:fb:91", "车机|Wi-Fi"))
        assertNotEquals(key, CarWifiApMemory.key(car, "车机"))
        assertNull(CarWifiApMemory.key("not-a-receiver", "car"))
        assertNull(CarWifiApMemory.key(car, ""))
    }

    private fun info(ip: String = "172.16.1.2", bssid: String = "3a:f9:f5:c6:8c:3c") =
        "WifiInfo: SSID: \"car\", BSSID: $bssid, MAC: 06:12:34:56:78:90, IP: /$ip, Supplicant state: COMPLETED"

    @Test fun preservesOldRecordsAndPairsTheObservedFrequencyWithTheSameAp() {
        val bssid = "3a:f9:f5:c6:8c:3c"
        val raw = info() + ", Frequency: 5785MHz"
        assertEquals(CarWifiApMemory.AccessPoint(bssid, null), CarWifiApMemory.decode(bssid))
        assertEquals(CarWifiApMemory.AccessPoint(bssid, 5785), CarWifiApMemory.decode("$bssid|5785"))
        assertEquals(CarWifiApMemory.AccessPoint(bssid, 5785), CarWifiApMemory.recordFromStatus(raw, setOf("172.16.1.2"), "car"))
        assertEquals(CarWifiApMemory.AccessPoint(bssid, null), CarWifiApMemory.decode("$bssid|99"))
        assertNull(CarWifiApMemory.recordFromStatus(raw, setOf("172.16.2.2"), "car"))
    }

    @Test fun learnsTheActualApOfTheSuccessfulNetworkNotPhoneOrReceiverMac() {
        assertEquals("3a:f9:f5:c6:8c:3c", CarWifiApMemory.recordFromStatus(info(), setOf("172.16.1.2"), "car")?.bssid)
        assertNull(CarWifiApMemory.recordFromStatus(info(), setOf("192.168.1.2"), "car"))
        assertEquals("3a:f9:f5:c6:8c:3c", CarWifiApMemory.recordFromStatus(
            info("192.168.1.2", "12:22:33:44:55:66") + "\n" + info(), setOf("172.16.1.2"), "car")?.bssid)
        assertNull(CarWifiApMemory.recordFromStatus(info() + "\n" + info(bssid = "12:22:33:44:55:66"), setOf("172.16.1.2"), "car"))
        assertNull(CarWifiApMemory.recordFromStatus(info(), emptySet(), "car"))
    }

    @Test fun malformedPlaceholderAndQuotedMetadataCannotBecomeAnApHint() {
        for (value in listOf("02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "01:22:33:44:55:66", "invalid")) {
            assertNull(CarWifiApMemory.recordFromStatus(info(bssid = value), setOf("172.16.1.2"), "car"))
        }
        assertNull(CarWifiApMemory.recordFromStatus(
            "WifiInfo: SSID: \"fake, BSSID: 12:22:33:44:55:66, IP: /172.16.1.2\"", setOf("172.16.1.2"), "car"))
        assertNull(CarWifiApMemory.recordFromStatus(info().replace("COMPLETED", "DISCONNECTED"), setOf("172.16.1.2"), "car"))
    }
}
