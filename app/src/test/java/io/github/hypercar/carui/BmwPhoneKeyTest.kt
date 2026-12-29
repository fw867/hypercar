package io.github.hypercar.carui

import android.telephony.TelephonyManager.*
import io.github.hypercar.carui.CarCallAction.*
import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallState.*
import io.github.hypercar.session.WechatRoute
import org.junit.Assert.*
import org.junit.Test

class BmwPhoneKeyTest {
    private val ringing = BmwPhoneTarget(CarCallPopup("10", RINGING, null), CALL_STATE_RINGING, null, 100)
    private val active = BmwPhoneTarget(CarCallPopup("10", ACTIVE, null), CALL_STATE_OFFHOOK, null, 200)

    @Test fun rejectRingingAndNeverTurnAnExplicitAnswerIntoHangup() {
        assertEquals(ANSWER, ringing.action(0xb0020, null))
        assertEquals(END, ringing.action(0xb0026, null))
        assertEquals(END, ringing.action(0, Iap2CallCommand.End("10")))
        assertEquals(END, active.action(0xb0020, null))
        assertNull(active.action(0, Iap2CallCommand.Accept("10", false)))
        assertNull(ringing.action(0, Iap2CallCommand.Accept("10", true)))
        assertNull(active.action(0, Iap2CallCommand.End("11")))
        assertNull(active.action(0xcf, null))
        assertNull(BmwPhoneTarget(ringing.call, CALL_STATE_OFFHOOK, null, 100).action(0xb0020, null))
    }

    @Test fun repeatedKeysAreScopedToTheCallAndTheProjection() {
        val gate = BmwKeyGate()
        assertTrue(gate.claim(ringing, ANSWER, true, 110))
        assertFalse(gate.claim(ringing, ANSWER, false, 150))
        assertFalse(gate.claim(active, END, true, 230))
        assertTrue(gate.claim(active, END, false, 240))
        assertFalse(gate.claim(active, END, true, 239))
        val next = BmwPhoneTarget(ringing.call, CALL_STATE_RINGING, null, 250)
        assertTrue(gate.claim(next, ANSWER, true, 250))
        assertTrue(BmwKeyGate().claim(next, ANSWER, true, 251))
        assertFalse(next.accepts(249, 260))
        assertTrue(next.accepts(250, 1249))
        assertFalse(next.accepts(250, 1250))
    }

    @Test fun mirroredHookCannotTurnIntoHangupDuringDuplexStartupOrNoticeRefresh() {
        val notice = WechatNotice(DialerCallNotification(
            CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1))
        val gate = BmwKeyGate()
        fun incoming(n: WechatNotice) = BmwPhoneTarget(n.popup, CALL_STATE_IDLE, null, 20, n.keyLifetime)
        assertTrue(gate.claim(incoming(notice), ANSWER, false, 50))
        val refreshed = WechatNotice.next(notice,
            notice.raw.copy(popup = notice.raw.popup.copy(notificationTime = 2), postedAt = 2))!!
        assertFalse(notice.matches(refreshed.popup))
        assertFalse(gate.claim(incoming(refreshed), ANSWER, true, 100))
        assertTrue(gate.mirroredHook(null, 400))
        val activeWx = BmwPhoneTarget(notice.popup.copy(state = ACTIVE), CALL_STATE_IDLE,
            WechatRoute(1, 2, refreshed.keyLifetime), 700)
        assertFalse(gate.claim(activeWx, END, true, 710))
        assertTrue(gate.mirroredHook(activeWx, 949))
        assertTrue(gate.repeatedAnswer(refreshed, 950))
        assertFalse(gate.repeatedAnswer(refreshed, 951))
        assertTrue(gate.mirroredHook(null, 950))
        assertTrue(gate.mirroredHook(activeWx, 950))
        assertFalse(gate.claim(incoming(refreshed), ANSWER, false, 950))
        assertFalse(gate.claim(activeWx, END, true, 950))
        assertFalse(gate.mirroredHook(activeWx, 951))
        assertTrue(gate.claim(activeWx, END, true, 951))
        assertFalse(gate.claim(BmwPhoneTarget(activeWx.call.copy(notificationTime = 4),
            CALL_STATE_IDLE, activeWx.route, 960), END, false, 970))
    }

    @Test fun newInvitationWithReusedKeyCanBeAnsweredImmediately() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 10, wechat = true), null, null, 10)
        val old = WechatNotice(raw)
        val next = WechatNotice.next(WechatNotice.next(old, null), raw)!!
        val gate = BmwKeyGate()
        fun invite(n: WechatNotice) = BmwPhoneTarget(n.popup, CALL_STATE_IDLE, null, 100, n.keyLifetime)
        assertTrue(gate.claim(invite(old), ANSWER, true, 130))
        assertTrue(gate.mirroredHook(null, 150))
        assertFalse(gate.repeatedAnswer(next, 150))
        assertFalse(gate.mirroredHook(invite(next), 150))
        assertTrue(gate.claim(invite(next), ANSWER, true, 150))
    }

    @Test fun explicitEndAndFreshRingWithSameCallerDoNotWaitForDebounce() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val old = WechatNotice(raw)
        val gate = BmwKeyGate()
        fun incoming(n: WechatNotice) = BmwPhoneTarget(n.popup, CALL_STATE_IDLE, null, 20, n.keyLifetime)
        assertTrue(gate.claim(incoming(old), ANSWER, true, 50))
        val talking = BmwPhoneTarget(old.popup.copy(state = ACTIVE), CALL_STATE_IDLE,
            WechatRoute(7, 9, old.keyLifetime), 700)
        assertTrue(gate.claim(talking, END, false, 710))
        old.keyLifetime.end()
        assertSame(old, WechatNotice.next(old, raw))
        val fresh = WechatNotice.next(old, raw.copy(popup = raw.popup.copy(notificationTime = 2), postedAt = 2))!!
        assertNotSame(old.keyLifetime, fresh.keyLifetime)
        assertTrue(gate.claim(incoming(fresh), ANSWER, true, 711))
        assertFalse(gate.claim(incoming(fresh), ANSWER, false, 712))
    }

    @Test fun answerDuringPopupLagCannotFollowAReplacementOrBecomeAnEnd() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val notice = WechatNotice(raw, observedAt = 100)
        val key = BmwPendingAnswer(notice, 101)
        val target = BmwPhoneTarget(notice.popup, CALL_STATE_IDLE, null, 300, notice.keyLifetime)
        assertFalse(key.matches(null, notice, 110))
        assertTrue(key.matches(target, notice, 300))
        assertFalse(key.matches(target, WechatNotice(raw), 301))
        assertFalse(key.matches(target, null, 301))
        assertFalse(key.matches(BmwPhoneTarget(notice.popup.copy(state = ACTIVE), CALL_STATE_IDLE,
            WechatRoute(1, 2), 310), notice, 320))
        assertFalse(key.matches(BmwPhoneTarget(notice.popup, CALL_STATE_RINGING, null, 300,
            notice.keyLifetime), notice, 320))
        assertFalse(BmwPendingAnswer(notice, 99).matches(target, notice, 300))
        assertFalse(key.matches(target, notice, 1101))
        notice.keyLifetime.end()
        assertFalse(key.matches(target, notice, 330))
    }

    @Test fun wechatNeedsCurrentNoticeOrVerifiedActiveRouteAndIdleCellular() {
        val call = CarCallPopup("wx", RINGING, null, 5, notificationActions = emptyList(),
            wechat = true, wechatCaller = "caller", wechatInvite = Any())
        fun target(popup: CarCallPopup, route: WechatRoute? = null, phone: Int = CALL_STATE_IDLE) =
            BmwPhoneTarget(popup, phone, route, 200)
        assertNull(target(call).action(0xb0020, null))
        val ready = target(call.copy(wechatWindowReady = true))
        assertEquals(ANSWER, ready.action(0xb0020, null))
        assertEquals(END, ready.action(0xb0026, null))
        assertNull(ready.action(0, Iap2CallCommand.End("wx")))
        val routed = WechatRoute(2, 3)
        val talking = call.copy(state = ACTIVE)
        assertNull(target(talking).action(0xb0026, null))
        assertEquals(END, target(talking, routed).action(0xb0026, null))
        assertNull(target(talking, routed, CALL_STATE_RINGING).action(0xb0026, null))
        assertNull(target(ready.call, routed).action(0xb0020, null))
    }
}
