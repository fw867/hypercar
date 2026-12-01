package io.github.hypercar.yadea

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YadeaApTest {
    @Test
    fun `instrument recommendation uses the original Bluetooth name after renaming`() {
        val device = YadeaBleDevice("YD02030405", "AA:01:02:03:04:05", "我的电动车")
        assertTrue(device.matchesInstrumentName("yd02030405ICM"))
        assertFalse(device.matchesInstrumentName("我的电动车ICM"))
    }

    @Test
    fun `a same name from a different address cannot reuse a remembered target`() {
        val target = YadeaRememberedTarget("YD02030405ICM", "AA:01:02:03:04:05")
        assertTrue(target.matches("YD02030405ICM", "aa:01:02:03:04:05"))
        assertFalse(target.matches("YD02030405ICM", "AA:01:02:03:04:06"))
        assertFalse(target.copy(address = null).matches("YD02030405ICM", "AA:01:02:03:04:05"))
    }

    @Test
    fun `matches yadea instrument name`() {
        assertTrue(matchesYadeaName("YD02030405ICM"))
        assertTrue(matchesYadeaName("yd0000icm"))
        assertTrue(matchesYadeaName("YDICM"))
        assertFalse(matchesYadeaName("YDIC"))
        assertFalse(matchesYadeaName("02030405ICM"))
        assertFalse(matchesYadeaName("YD0203ICMX"))
    }

    @Test
    fun `password from ap assembles C1 bssid and ssid suffix`() {
        assertEquals(
            "Yadea@C1:BB:CC:DD:EE:05",
            YadeaAp.passwordFromAp("YD02030405ICM", "AA:BB:CC:DD:EE:FF"),
        )
    }

    @Test
    fun `password from ap falls back to bssid when suffix is not hex`() {
        assertEquals(
            "Yadea@AA:BB:CC:DD:EE:FF",
            YadeaAp.passwordFromAp("YDXXXXICM", "AA:BB:CC:DD:EE:FF"),
        )
    }

    @Test
    fun `profile from ble mac derives ssid and wifi mac`() {
        val profile = YadeaAp.profileFromBleMac("AA:01:02:03:04:05")
        assertEquals("YD02030405ICM", profile?.ssid)
        assertEquals("Yadea@AA:83:02:03:04:05", profile?.password)
        assertEquals("AA:83:02:03:04:05", profile?.wifiMac)
    }

    @Test
    fun `profile from ble mac rejects invalid addresses`() {
        assertNull(YadeaAp.profileFromBleMac("AA:01:02"))
        assertNull(YadeaAp.profileFromBleMac("AA:01:02:03:04:ZZ"))
    }
}
