package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2DialDtmfTest {
    private val destination = Iap2Csm.string(1, "+15550100")
    private val dial = Iap2Csm.u8(0, 0) + destination

    @Test fun absentServiceDefaultsToTelephonyForDestinationDial() {
        val expected = Iap2CallCommand.Dial("+15550100")
        assertEquals(expected, Iap2CallCommand.parse(0x415a, dial))
        assertEquals(expected, Iap2CallCommand.parse(0x415a, dial + Iap2Csm.u8(2, 1)))
        assertEquals(expected, Iap2CallCommand.parse(0x415a, dial + Iap2Csm.string(3, "phonebook")))
    }

    @Test fun rejectsUnsupportedDialTypesServicesAndDestinations() {
        for (type in listOf(1, 2)) {
            assertNull(Iap2CallCommand.parse(0x415a, Iap2Csm.u8(0, type) + destination))
        }
        for (service in listOf(0, 2, 3, 255)) {
            assertNull(Iap2CallCommand.parse(0x415a, dial + Iap2Csm.u8(2, service)))
        }
        assertNull(Iap2CallCommand.parse(0x415a, dial + Iap2Csm.param(2, byteArrayOf())))
        assertNull(Iap2CallCommand.parse(0x415a, dial + Iap2Csm.param(2, byteArrayOf(1, 1))))
        assertNull(Iap2CallCommand.parse(0x415a, dial + Iap2Csm.u8(2, 1) + Iap2Csm.u8(2, 1)))
        assertNull(Iap2CallCommand.parse(0x415a, Iap2Csm.u8(0, 0)))
        assertNull(Iap2CallCommand.parse(0x415a, Iap2Csm.u8(0, 0) + Iap2Csm.string(1, "*21#")))
    }

    @Test fun sendDtmfAcceptsTheProtocolToneRange() {
        assertTrue(Iap2CallCommand.handles(0x4161))
        "0123456789*#".forEachIndexed { tone, digit ->
            assertEquals(Iap2CallCommand.Dtmf(null, digit), Iap2CallCommand.parse(0x4161, Iap2Csm.u8(0, tone)))
        }
        val id = "901608cb-cc88-48e5-8081-306be0094912"
        val tone = Iap2Csm.u8(0, 11)
        assertEquals(Iap2CallCommand.Dtmf(id, '#'), Iap2CallCommand.parse(0x4161, tone + Iap2Csm.string(1, id)))
    }

    @Test fun dtmfRequiresOngoingCallAccess() {
        val tone = Iap2CallCommand.Dtmf(null, '*')
        assertFalse(Iap2CallAccess(phoneState = true, callPhone = true, manageOngoingCalls = false).allows(tone))
        assertFalse(Iap2CallAccess(phoneState = false, callPhone = false, manageOngoingCalls = true).allows(tone))
        assertTrue(Iap2CallAccess(phoneState = true, callPhone = false, manageOngoingCalls = true).allows(tone))
    }

    @Test fun malformedDtmfCannotFallBackToAnUntargetedDigit() {
        val tone = Iap2Csm.u8(0, 1)
        assertNull(Iap2CallCommand.parse(0x4161, byteArrayOf()))
        assertNull(Iap2CallCommand.parse(0x4161, Iap2Csm.u8(0, 12)))
        assertNull(Iap2CallCommand.parse(0x4161, Iap2Csm.u8(0, 255)))
        assertNull(Iap2CallCommand.parse(0x4161, Iap2Csm.param(0, byteArrayOf(0, 1))))
        assertNull(Iap2CallCommand.parse(0x4161, tone + tone))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.u8(2, 1)))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.param(1, byteArrayOf(0))))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.param(1, byteArrayOf(65))))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.param(1, byteArrayOf(0xc0.toByte(), 0))))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.string(1, "A") + Iap2Csm.string(1, "A")))
        assertNull(Iap2CallCommand.parse(0x4161, tone + Iap2Csm.string(1, "A") + byteArrayOf(0)))
    }
}
