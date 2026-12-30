package io.github.hypercar.session

import android.telephony.TelephonyManager.*
import io.github.hypercar.carui.WechatNotice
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

    @Test fun carPlusCannotAdoptAnotherEngineAndSelfCaptureCannotTakeCarPlus() {
        val owner = WechatRouteOwner()
        owner.arm(4, carPlus = true) { true }
        assertEquals(0L, owner.active())
        assertEquals(0L, owner.offer(4) { error("stale desktop capture") })
        val first = owner.watch(4)!!
        assertEquals(4L, owner.active(first))
        val old = owner.offer(4, first) { true }
        assertNull(owner.connected.value)
        owner.arm(5, carPlus = true) { true }
        val fresh = owner.watch(5)!!
        assertEquals(0L, owner.active(first))
        assertEquals(0L, owner.offer(5, first) { error("old Car+ watcher") })
        val current = owner.offer(5, fresh) { true }
        assertFalse(owner.confirm(first, old, null))
        assertTrue(owner.confirm(fresh, current, null))
        owner.ended(4, old, first)
        assertEquals(WechatRoute(5, current), owner.connected.value)
        owner.arm(6) { true }
        assertEquals(6L, owner.active())
        assertNull(owner.watch(6))
        assertEquals(0L, owner.active(fresh))
    }

    @Test fun sameEngineRebindRetiresMissingEndAndIgnoresOldCleanup() {
        val owner = WechatRouteOwner()
        owner.arm(7, carPlus = true) { true }
        val first = owner.watch(7)!!
        val attempt = owner.offer(7, first) { true }
        assertTrue(owner.confirm(first, attempt, null))
        val second = owner.watch(7)!!
        assertNull(owner.connected.value)
        assertEquals(0L, owner.offer(7, first) { error("old service") })
        val replacement = owner.offer(7, second) { true }
        owner.retire(first)
        assertFalse(owner.confirm(first, replacement, null))
        assertTrue(owner.confirm(second, replacement, null))
        owner.ended(7, attempt, first)
        assertEquals(WechatRoute(7, replacement), owner.connected.value)
        owner.retire(second)
        assertNull(owner.connected.value)
        assertEquals(0L, owner.active(second))
    }

    @Test fun rebindDuringPhoneCheckSubmitOrConfirmRejectsTheOldRecorder() {
        val owner = WechatRouteOwner()
        owner.arm(7, carPlus = true) { true }
        var binding = 1
        val first = owner.watch(7) { binding == 1 }!!
        assertEquals(7L, owner.active(first))
        binding = 2
        assertEquals(0L, owner.offer(7, first) { error("disconnected during phone state check") })
        val second = owner.watch(7) { binding == 2 }!!
        assertEquals(0L, owner.offer(7, second) { binding = 3; true })
        val third = owner.watch(7) { binding == 3 }!!
        val old = owner.offer(7, third) { true }
        binding = 4
        assertFalse(owner.confirm(third, old, null))
        assertNull(owner.connected.value)
        val fresh = owner.watch(7) { binding == 4 }!!
        val key = WechatNotice.KeyLifetime()
        val id = owner.offer(7, fresh, key) { true }
        assertTrue(owner.confirm(fresh, id, key))
        assertNull(owner.watch(7) { binding == 3 })
        owner.ended(7, old, third)
        owner.ended(7, id, third)
        owner.ended(7, id) // a self-capture callback has no Car+ watcher
        owner.retire(third)
        assertFalse(key.ended)
        assertEquals(WechatRoute(7, id, key), owner.connected.value)
        owner.ended(7, id, fresh)
        assertTrue(key.ended)
        assertNull(owner.connected.value)
    }

    @Test fun hangingUpDuringSubmissionCannotPublishAnOldRouteOverANewInvitation() {
        val owner = WechatRouteOwner()
        owner.arm(9, carPlus = true) { true }
        val watch = owner.watch(9)!!
        val next = Any()
        val stale = owner.offer(9, watch, Any()) { true }
        assertEquals(0L, owner.offer(9, watch) { error("duplicate while confirming") })
        assertFalse(owner.confirm(watch, stale, next))
        assertNull(owner.connected.value)
        owner.ended(9, stale, watch)
        val newAttempt = owner.offer(9, watch, next) { true }
        assertFalse(owner.confirm(watch, stale, next))
        assertTrue(owner.confirm(watch, newAttempt, next))
        assertEquals(0L, owner.offer(9, watch) { error("duplicate during transfer") })
        owner.ended(9, stale, watch)
        assertSame(next, owner.connected.value?.invitation)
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
