package io.github.hypercar.session

import android.telephony.TelephonyManager.*
import org.junit.Assert.*
import org.junit.Test

class WechatRouteOwnerTest {
    @Test fun lateCallbacksCannotRetireNewOffersOrSessions() {
        val owner = WechatRouteOwner()
        val old = owner.arm(1) { true }!!
        val first = owner.offer(1) { true }
        val second = owner.offer(1) { true }
        owner.ended(1, first)
        assertEquals(WechatRoute(1, second), owner.connected.value)
        val fresh = owner.arm(2) { true }!!
        assertNull(owner.connected.value)
        val third = owner.offer(2) { true }
        old.close()
        owner.ended(1, second)
        assertEquals(WechatRoute(2, third), owner.connected.value)
        assertEquals(0L, owner.offer(1) { error("expired") })
        fresh.close()
        assertNull(owner.connected.value)
        assertEquals(0L, owner.active())
    }

    @Test fun rejectedAndExpiredOffersNeverPublish() {
        val owner = WechatRouteOwner()
        var live = true
        owner.arm(3) { live }
        assertEquals(0L, owner.offer(3) { false })
        live = false
        assertEquals(0L, owner.offer(3) { error("expired") })
        assertNull(owner.arm(4) { false })
        assertNull(owner.connected.value)
    }

    @Test fun repeatNoticeKeepsOneRingAndCellularTakesPriority() {
        val gate = CarRingtone()
        fun ring(state: Int?, id: String?) = gate.select(state, null, emptySet(), id)
        val first = ring(CALL_STATE_IDLE, "41")
        assertTrue(first.serial > 0)
        assertEquals(first, ring(CALL_STATE_IDLE, "41"))
        assertEquals(RingRequest(0), ring(CALL_STATE_IDLE, null))
        val next = ring(null, "41")
        assertTrue(next.serial > first.serial)
        val cell = ring(CALL_STATE_RINGING, "41")
        assertTrue(cell.serial > next.serial)
        assertNull(cell.wechatId)
        assertEquals(RingRequest(-1), ring(CALL_STATE_OFFHOOK, "41"))
    }
}
