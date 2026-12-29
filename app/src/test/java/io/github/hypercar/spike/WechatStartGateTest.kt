package io.github.hypercar.spike

import org.junit.Test
import org.junit.Assert.assertEquals
import io.github.hypercar.spike.WechatStartGate.Action.*

class WechatStartGateTest {
    @Test fun ringIsNotConversation() {
        val gate = WechatStartGate()
        assertEquals(WAIT, gate.check(0, null, true))
        assertEquals(WAIT, gate.check(7000, 12, true))
        assertEquals(WAIT, gate.check(7649, 12, true))
        assertEquals(OPEN, gate.check(7650, 12, true))
    }
    @Test fun requireStablePlayback() {
        val gate = WechatStartGate()
        gate.check(0, 7, true)
        assertEquals(WAIT, gate.check(700, 7, false))
        assertEquals(WAIT, gate.check(900, 7, true))
        assertEquals(OPEN, gate.check(1100, 7, true))
    }
    @Test fun lostOrChangedRecorderStopsStartup() {
        for (other in listOf(null, 13)) {
            val gate = WechatStartGate()
            gate.check(0, 12, true)
            assertEquals(STOP, gate.check(900, other, true))
        }
    }
}
