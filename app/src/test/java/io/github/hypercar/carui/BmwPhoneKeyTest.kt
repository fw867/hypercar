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
        val rebound = BmwPhoneTarget(activeWx.call, CALL_STATE_IDLE, WechatRoute(1, 3, Any()), 940)
        assertFalse(gate.claim(rebound, END, true, 950))
        assertTrue(gate.mirroredHook(BmwPhoneTarget(notice.popup, CALL_STATE_IDLE, rebound.route, 940), 950))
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

    @Test fun confirmedCallCanRingAgainBeforeItsRecorderReportsEnd() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val old = WechatNotice(raw)
        val update = raw.copy(popup = raw.popup.copy(notificationTime = 2), postedAt = 2)
        assertSame(old, WechatNotice.next(old, raw) { true })
        assertSame(old.keyLifetime, WechatNotice.next(old, update) { false }!!.keyLifetime)
        val fresh = WechatNotice.next(old, update) { it === old.keyLifetime }!!
        assertNotSame(old.keyLifetime, fresh.keyLifetime)
        val pending = BmwPendingAnswer(fresh, fresh.observedAt)
        old.keyLifetime.end()
        val ready = BmwPhoneTarget(fresh.popup, CALL_STATE_IDLE, null, fresh.observedAt + 100, fresh.keyLifetime)
        assertTrue(pending.matches(ready, fresh, fresh.observedAt + 100))
    }

    @Test fun sameTimeRefreshKeepsTheOriginalRingDeadlineAndUsesTheLatestControls() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val old = WechatNotice(raw)
        val route = WechatRoute(1, 2, old.keyLifetime)
        val second = WechatNotice.next(old, raw.copy(popup = raw.popup.copy(notificationTime = 2), postedAt = 2))!!
        val start = second.observedAt
        var bound = true
        val check = WechatRingRecheck(second, route) { bound }
        val refreshed = WechatNotice.next(second, second.raw.copy(
            popup = second.raw.popup.copy(notificationActions = listOf(ANSWER))))!!
        assertSame(refreshed, check.resolve(refreshed, route, start + 50))
        assertNull(check.resolve(refreshed, route.copy(attempt = 3), start + 51))
        val newer = requireNotNull(WechatNotice.next(refreshed, refreshed.raw.copy(postedAt = 3)))
        assertNull(check.resolve(newer, route, start + 52))
        val confirmed = check.resolve(refreshed, route, start + 100, ringing = true)!!
        assertNotSame(old.keyLifetime, confirmed.keyLifetime)
        assertSame(refreshed.raw, confirmed.raw)
        assertFalse(confirmed.matches(refreshed.popup))
        old.keyLifetime.end()
        val afterEnd = check.resolve(refreshed, null, start + 999)!!
        assertNotSame(old.keyLifetime, afterEnd.keyLifetime)
        assertFalse(afterEnd.keyLifetime.ended)
        assertNull(check.resolve(refreshed, null, start + 1000))
        bound = false
        assertNull(check.resolve(refreshed, null, start + 999, ringing = true))
    }

    @Test fun recorderEndCanConfirmAPendingRepostWithoutAnotherNotificationOrRingtone() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val old = WechatNotice(raw)
        val route = WechatRoute(1, 2, old.keyLifetime)
        val pending = requireNotNull(WechatNotice.next(old, raw.copy(postedAt = 2)))
        val check = WechatRingRecheck(pending, route)
        val start = pending.observedAt
        assertFalse(check.confirmed(ringing = false))
        assertSame(pending, check.resolve(pending, route, start + 100))
        old.keyLifetime.end()
        assertTrue(check.confirmed(ringing = false))
        val fresh = requireNotNull(check.resolve(pending, null, start + 200, ringing = false))
        assertNotSame(old.keyLifetime, fresh.keyLifetime)
        assertSame(pending.raw, fresh.raw)
        assertNull(check.resolve(fresh, null, start + 201))
        assertNull(check.resolve(pending, route.copy(attempt = 3), start + 202))
        assertNull(check.resolve(pending, null, start + 1000))
    }

    @Test fun ordinaryPhoneRingingCannotProveASecondWechatInvitation() {
        val ringtone = android.media.AudioManager.MODE_RINGTONE
        assertFalse(confirmedWechatRingtone(android.media.AudioManager.MODE_IN_COMMUNICATION) { error("not ringing") })
        assertFalse(confirmedWechatRingtone(ringtone) { CALL_STATE_RINGING })
        assertFalse(confirmedWechatRingtone(ringtone) { null })
        assertTrue(confirmedWechatRingtone(ringtone) { CALL_STATE_IDLE })
    }

    @Test fun delayedRingtoneCanFollowRecorderEndButNotARebindOrAnotherPosting() {
        val raw = DialerCallNotification(CarCallPopup("wx", RINGING, null, 1, wechat = true), null, null, 1)
        val notice = WechatNotice(raw, observedAt = 100)
        val active = WechatRoute(1, 2, notice.keyLifetime)
        val check = WechatRingRecheck(notice, active)
        assertTrue(check.valid(notice, active, 101))
        assertFalse(check.valid(notice, null, 102))
        notice.keyLifetime.end()
        assertTrue(check.valid(notice, null, 1099))
        assertFalse(check.valid(notice, null, 1100))
        assertFalse(check.valid(notice, active.copy(attempt = 3), 200))
        assertFalse(check.valid(WechatNotice(raw), null, 200))
        assertFalse(check.valid(null, null, 200))
        val confirmed = WechatNotice(raw)
        val target = BmwPhoneTarget(confirmed.popup, CALL_STATE_IDLE, null, 210, confirmed.keyLifetime)
        assertFalse(BmwPendingAnswer(notice, 150).matches(target, confirmed, 220))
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
        assertTrue(key.matches(target, notice, 1100))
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
