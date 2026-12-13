package io.github.hypercar.carui

import android.media.AudioManager
import kotlinx.coroutines.test.runTest
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.spike.WechatButtons
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WechatWindowTest {
    @Test fun unlockWithScreenAlreadyOnRechecksButtonsOnlyOncePerInvitation() {
        val scan = WechatWindowScan()
        val attempts = (0..100).filter { scan.due(it, interactive = true, locked = it < 40 || it in 60..70) }
        assertEquals(listOf(3, 10, 26, 40, 47), attempts)
    }

    @Test fun secondInviteCanRingAfterSlowVoipRelease() = runTest {
        for (ready in listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE)) {
            val release = testScheduler.currentTime + 3_000
            assertTrue(awaitWechatRingWindow(release + 1_000,
                { if (testScheduler.currentTime < release) AudioManager.MODE_IN_COMMUNICATION else ready },
                { true }, { testScheduler.currentTime }))
            assertEquals(release, testScheduler.currentTime)
        }
    }

    @Test fun withdrawnOrExpiredInviteCannotRingWhenAudioRecovers() = runTest {
        val mode = { if (testScheduler.currentTime < 3_000) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL }
        assertFalse(awaitWechatRingWindow(90_000, mode, { testScheduler.currentTime < 1_800 }, { testScheduler.currentTime }))
        assertEquals(1_800L, testScheduler.currentTime)
        assertFalse(awaitWechatRingWindow(2_400, mode, { true }, { testScheduler.currentTime }))
        assertFalse(awaitWechatRingWindow(90_000, { AudioManager.MODE_IN_CALL }, { true }, { testScheduler.currentTime }))
    }

    private val ring = CarCallPopup("41", Iap2CallState.RINGING, null, 12L,
        notificationActions = emptyList(), wechat = true, wechatCaller = "小张")
    private fun match(vararg labels: String, name: String = "小张", pkg: String = "com.tencent.mm") =
        WechatButtons<Int>("小张").apply {
            label(name)
            label("邀请你进行语音通话")
            labels.forEachIndexed { i, text -> button(pkg, text, i) }
        }.pair()

    @Test fun requiresBothExplicitButtonsAndExactCallerInOneWechatWindow() {
        assertEquals(1 to 0, match("拒绝", "接听"))
        assertEquals(0 to 1, match("Accept", "Decline"))
        assertNull(match("接听", "挂断"))
        assertNull(match("接听", "拒绝", "接听"))
        assertNull(match("接听", "拒绝", name = "小张同事"))
        assertNull(match("接听", "拒绝", pkg = "com.android.incallui"))
    }

    @Test fun videoAndUnidentifiedWindowsCannotBeAnswered() {
        val buttons = WechatButtons<Int>("Sam")
        buttons.label("Sam")
        buttons.button("com.tencent.mm", "Accept", 1)
        buttons.button("com.tencent.mm", "Decline", 2)
        assertNull(buttons.pair())
        buttons.label("Video call")
        buttons.label("Voice call")
        assertNull(buttons.pair())
    }

    @Test fun sameCallerAndKeyStillNeedANewTouchAfterRepostOrWithdrawal() {
        val raw = DialerCallNotification(ring, null, null, 12L)
        val old = WechatNotice.next(null, raw)!!
        val shown = old.popup.copy(wechatWindowReady = true)
        assertTrue(old.matches(shown))
        assertSame(old, WechatNotice.next(old, raw))
        val newTime = WechatNotice.next(old, raw.copy(popup = ring.copy(notificationTime = 13L), postedAt = 13L))!!
        assertFalse(newTime.matches(shown))
        val removed = WechatNotice.next(old, null)
        val sameTime = WechatNotice.next(removed, raw)!!
        assertFalse(sameTime.matches(shown))
        assertFalse(CarCallActionTicket(shown, 1, 0).accepts(sameTime.popup.copy(wechatWindowReady = true), 1, 100))
    }

    @Test fun touchAndSteeringKeyCanClaimOnlyOneActionPerInvitation() {
        val raw = DialerCallNotification(ring, null, null, 12L)
        val first = WechatNotice(raw)
        val second = WechatNotice(raw)
        assertFalse(first.dispatchOnce { false })
        assertTrue(first.dispatchOnce {
            assertFalse(first.dispatchOnce { true })
            assertTrue(second.dispatchOnce { true })
            true
        })
        assertFalse(first.dispatchOnce { true })
        assertFalse(second.dispatchOnce { true })
    }

    @Test fun wakeAfterBothEarlyAttemptsStillGetsABoundedScan() {
        val scan = WechatWindowScan()
        val attempts = (0..60).filter { scan.due(it, interactive = it >= 30) }
        assertEquals(listOf(3, 10, 26, 30, 37), attempts)
        assertFalse(scan.due(70, false))
        assertFalse(scan.due(75, true))
    }

    @Test fun lostGuardOrChangedButtonsBetweenResolutionAndDispatchNeverClick() {
        val sent = mutableListOf<Int>()
        fun dispatch(next: Pair<Int, Int>?, alive: () -> Boolean) =
            io.github.hypercar.spike.dispatchWechatButton(1 to 2, true, alive, { next }) { sent.add(it) }
        var count = 0
        assertFalse(dispatch(1 to 2) { ++count == 1 })
        assertFalse(dispatch(3 to 4) { true })
        assertFalse(dispatch(null) { true })
        assertTrue(sent.isEmpty())
        assertTrue(dispatch(1 to 2) { true })
        assertEquals(listOf(1), sent)
    }

    @Test fun wechatPhoneKeyIsAnswerOnlyEvenWhenNotificationOffersHangup() {
        val buttons = ring.copy(notificationActions = listOf(CarCallAction.ANSWER, CarCallAction.END))
        assertEquals(CarCallAction.ANSWER, buttons.hidAction(0xb0020))
        assertNull(buttons.hidAction(0xb0026))
        assertNull(buttons.copy(state = Iap2CallState.ACTIVE).hidAction(0xb0020))
        assertNull(buttons.hidAction(0xcf))
        assertEquals(CarCallAction.END, buttons.copy(wechat = false).hidAction(0xb0026))
    }

    @Test fun invitationInsideOneLabelAndAmbiguousButtons() {
        val buttons = WechatButtons<Int>("小张")
        buttons.label("小张邀请你进行语音通话")
        buttons.button("com.tencent.mm", "接听", 1)
        buttons.button("com.tencent.mm", "拒绝", 2)
        assertEquals(1 to 2, buttons.pair())
        val other = WechatButtons<Int>("小张")
        other.label("小张同事邀请你进行语音通话")
        other.button("com.tencent.mm", "接听", 1)
        other.button("com.tencent.mm", "拒绝", 2)
        assertNull(other.pair())
    }

    @Test fun windowActionsOnlyAppearOnReadOnlyIncomingWechatCalls() {
        assertTrue(ring.actions.isEmpty())
        val ready = ring.copy(wechatWindowReady = true)
        assertEquals(listOf(CarCallAction.ANSWER, CarCallAction.END), ready.actions)
        assertNull(ready.command(CarCallAction.ANSWER))
        assertEquals(CarCallAction.ANSWER, ready.hidAction(0xb0020))
        assertNull(ready.hidAction(0xb0026))
        assertNull(ready.hidAction(0x20))
        assertNull(ready.hidAction(0xcf))
        assertNull(ready.hidAction(0x30002))
        assertNull(ring.hidAction(0xb0020))
        assertNull(ready.copy(state = Iap2CallState.ACTIVE).hidAction(0xb0020))
        assertTrue(ready.copy(state = Iap2CallState.ACTIVE).actions.isEmpty())
        assertTrue(ready.copy(wechatCaller = null).actions.isEmpty())
        assertTrue(ready.copy(wechat = false).actions.isEmpty())
        assertEquals(listOf(CarCallAction.END), ready.copy(notificationActions = listOf(CarCallAction.END)).actions)
        assertFalse(CarCallActionTicket(ready, 1, 2).accepts(ready.copy(notificationTime = 13), 1, 3))
    }
}
