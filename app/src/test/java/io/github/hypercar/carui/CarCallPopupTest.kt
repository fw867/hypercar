package io.github.hypercar.carui

import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarCallPopupTest {
    @Test fun ringingCallTakesPriorityOverActiveCallAndUsesItsOwnId() {
        val active = Iap2CallReport(Iap2CallState.ACTIVE, id = "active")
        val incoming = Iap2CallReport(Iap2CallState.RINGING, id = "incoming", number = "+8610010")
        val popup = checkNotNull(CarCallPopup.select(listOf(active, incoming)))

        assertEquals("+8610010", popup.caller)
        assertEquals(Iap2CallCommand.Accept("incoming", false), popup.command(CarCallAction.ANSWER))
        assertEquals(Iap2CallCommand.End("incoming"), popup.command(CarCallAction.END))
    }

    @Test fun anonymousCallHidesNumberAndConnectedCallOnlyOffersEnd() {
        val popup = checkNotNull(CarCallPopup.select(listOf(Iap2CallReport(Iap2CallState.ACTIVE, id = "active"))))

        assertEquals("号码未显示", popup.caller)
        assertEquals(listOf(CarCallAction.END), popup.actions)
        assertNull(popup.command(CarCallAction.ANSWER))
    }

    @Test fun endedAndUnidentifiedCallsHaveNoPopup() {
        assertNull(CarCallPopup.select(listOf(
            Iap2CallReport(Iap2CallState.DISCONNECTING, id = "ending"),
            Iap2CallReport(Iap2CallState.DISCONNECTED, id = "ended"),
            Iap2CallReport(Iap2CallState.RINGING),
        )))
    }

    @Test fun dialerNotificationTakesOverWhenTelecomCannotControlTheCall() {
        val report = Iap2CallReport(Iap2CallState.RINGING, id = "telecom")
        val dialer = CarCallPopup("notification", Iap2CallState.RINGING, null, notificationTime = 42)

        assertEquals(dialer, CarCallPopup.select(listOf(report), dialer, canManage = false))
        assertEquals("telecom", CarCallPopup.select(listOf(report), dialer, canManage = true)?.id)
        assertEquals(dialer, CarCallPopup.select(emptyList(), dialer, canManage = true))
    }

    @Test fun unmanageableTelecomCallWithoutDialerNotificationIsDisplayOnly() {
        val report = Iap2CallReport(Iap2CallState.RINGING, id = "telecom")
        val popup = checkNotNull(CarCallPopup.select(listOf(report), null, canManage = false))

        assertEquals("来电", popup.title)
        assertEquals(emptyList<CarCallAction>(), popup.actions)
        assertNull(popup.command(CarCallAction.ANSWER))
        assertNull(popup.command(CarCallAction.END))

        val overlay = MapCallPopup.layout(popup, DisplayRect(120, 40, 1000, 600))
        val area = overlay.bounds
        assertNull(overlay.actionAt(area.x + area.width / 2, area.y + area.height * 3 / 4))
    }

    @Test fun cellularStatesShowWithoutAnIdentifiedCallOrNotification() {
        for ((state, title) in listOf(
            Iap2CallState.RINGING to "来电",
            Iap2CallState.CONNECTING to "通话",
            Iap2CallState.SENDING to "呼叫中",
            Iap2CallState.ACTIVE to "通话中",
        )) {
            val popup = checkNotNull(CarCallPopup.select(null, cellular = state))
            assertEquals(title, popup.title)
            assertNull(popup.number)
            assertEquals(emptyList<CarCallAction>(), popup.actions)
        }
        assertNull(CarCallPopup.select(null, cellular = Iap2CallState.DISCONNECTED))
    }

    @Test fun cellularFallbackPreservesVerifiedDialerNumberAndActions() {
        val dialer = CarCallPopup("notification", Iap2CallState.RINGING, "+8610010", notificationTime = 42,
            notificationActions = listOf(CarCallAction.ANSWER))

        val popup = checkNotNull(CarCallPopup.select(null, dialer, cellular = Iap2CallState.RINGING))
        assertEquals(dialer, popup)
        assertEquals("+8610010", popup.caller)
        assertEquals(listOf(CarCallAction.ANSWER), popup.actions)
        assertNull(popup.command(CarCallAction.END))
    }

    @Test fun xiaomiLegacyCallActionsMatchExactLocalizedLabels() {
        val labels = XiaomiCallActionLabels("接听", "拒接", "挂断")
        assertEquals(XiaomiCallActions(Iap2CallState.RINGING, answer = 2, end = 0),
            labels.match(listOf("拒接", "免提", "接听")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 1),
            labels.match(listOf("免提", "挂断")))
        assertNull(labels.match(listOf("拒接", "接受升级")))
        assertNull(labels.match(listOf("接听", "拒接", "挂断")))
        assertNull(labels.match(listOf("挂断", "挂断")))
    }

    @Test fun fullscreenAnswerAndRejectHitDifferentTargetsInsideSafeArea() {
        val popup = MapCallPopup.layout(
            CarCallPopup("incoming", Iap2CallState.RINGING, null), DisplayRect(120, 40, 1000, 600),
        )
        val area = popup.bounds
        val buttonY = area.y + area.height * 3 / 4

        assertEquals(CarCallAction.ANSWER, popup.actionAt(area.x + area.width / 4, buttonY))
        assertEquals(CarCallAction.END, popup.actionAt(area.x + area.width * 3 / 4, buttonY))
        assertNull(popup.actionAt(area.x + area.width / 2, buttonY))
        assertNull(popup.actionAt(area.x + area.width / 4, area.y))
    }
}
