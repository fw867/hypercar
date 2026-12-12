package io.github.hypercar.carui

import android.app.Notification
import io.github.hypercar.R
import io.github.hypercar.iap2.Iap2CallState.*
import org.junit.Assert.*
import org.junit.Test

class WechatCallsTest {
    @Test fun legacyRingNeedsTheFullWeChatSignature() {
        val channel = "user#voip_ringtone_channel_1797094748065"
        assertEquals(RINGING, wechatNotificationState(channel, true, true, true, 0))
        assertNull(wechatNotificationState("reminder_channel_id", true, true, true, 0))
        assertNull(wechatNotificationState(channel, false, true, true, 0))
        assertNull(wechatNotificationState(channel, true, false, true, 0))
        assertNull(wechatNotificationState(channel, true, true, false, 0))
        assertEquals(ACTIVE, wechatNotificationState(null, true, false, false, Notification.CallStyle.CALL_TYPE_ONGOING))
    }

    @Test fun personTitleAndInvitationAreIndependentSources() {
        assertEquals("小李", wechatCallerName("小李", "小张", null))
        assertEquals("小李", wechatCallerName(null, " 小李 ", "邀请你进行语音通话"))
        assertEquals("小李", wechatCallerName(null, "微信", "小李 邀请你语音通话"))
        assertEquals("小李", wechatCallerName(null, "小李邀请你视频通话", null))
        assertEquals("小李", wechatCallerName(null, null, null, listOf("小李", "邀请你进行语音通话", "接听", "拒绝")))
        assertEquals("Sam", wechatCallerName(null, "WeChat", "Sam is calling you..."))
    }

    @Test fun noChatBodyButtonsHiddenNamesOrAmbiguousLabels() {
        assertNull(wechatCallerName(null, "微信", "私人内容"))
        assertNull(wechatCallerName(null, null, "邀请你进行语音通话", listOf("小王", "小李")))
        assertNull(wechatCallerName(null, "未知", "微信通话"))
        assertNull(wechatCallerName(null, "微信", null, listOf("拒绝", "接听")))
        assertNull(wechatCallerName(null, "小王\n第二行", null))
        assertNull(wechatCallerName(null, "小王\u202e", null))
    }

    @Test fun readOnlyPopupCannotDispatchCellularCommands() {
        val call = CarCallPopup("41", RINGING, null, 5L, notificationActions = emptyList(),
            wechat = true, wechatCaller = "小李")
        assertEquals("小李", call.callerLabel)
        assertEquals(R.string.car_wechat_incoming, call.titleRes)
        assertTrue(call.actions.isEmpty())
        assertNull(call.copy(notificationActions = listOf(CarCallAction.END)).command(CarCallAction.END))
        assertNull(wechatAction("打开微信", true))
        assertNull(wechatAction("接听", false))
        assertEquals(CarCallAction.ANSWER, wechatAction("接听", true))
        assertEquals(CarCallAction.END, wechatAction("拒绝", true))
        assertNull(call.copy(wechatCaller = null).callerLabel)
    }
}
