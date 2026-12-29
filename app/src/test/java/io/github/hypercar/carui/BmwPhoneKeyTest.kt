package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class BmwPhoneKeyTest {
    @Test fun hookFollowsCallState() {
        assertEquals(CarCallAction.ANSWER, bmwPhoneAction(0xb0020,true,false,false))
        assertEquals(CarCallAction.END, bmwPhoneAction(0xb0020,false,true,false))
        assertEquals(CarCallAction.END, bmwPhoneAction(0xb0026,false,true,false))
        assertNull(bmwPhoneAction(0xb0020,false,false,false))
        assertNull(bmwPhoneAction(0xb0020,false,true,true))
        assertNull(bmwPhoneAction(0xb0026,true,false,false))
        assertNull(bmwPhoneAction(0xcf,false,true,false))
    }
    @Test fun duplicatePressDoesNotHangUpAfterAnswer() {
        val gate = BmwKeyGate()
        assertTrue(gate.claim(5000))
        assertFalse(gate.claim(5200))
        assertTrue(gate.claim(6000))
    }
}
