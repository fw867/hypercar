package io.github.hypercar.carui

import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import io.github.hypercar.R
import java.util.Locale
import org.junit.Test

class CarCallPopupTest {
    @Test fun fallbackAcceptIsNeverAHookToggleAndMustTargetTheCurrentCall() {
        val call = CarCallPopup("42", Iap2CallState.RINGING, null)
        val accept = Iap2CallCommand.Accept("42", false)
        assertEquals(CarCallAction.ANSWER, call.fallbackAction(accept))
        assertNull(call.fallbackAction(accept.copy(endAndAccept = true)))
        assertNull(call.fallbackAction(accept.copy(id = "old")))
        assertNull(call.copy(id = null).fallbackAction(accept))
        val active = call.copy(state = Iap2CallState.ACTIVE)
        assertNull(active.fallbackAction(accept))
        assertNull(active.fallbackAction(Iap2CallCommand.End("old")))
        assertEquals(CarCallAction.END, active.fallbackAction(Iap2CallCommand.End("42")))
        assertNull(active.copy(wechat = true).fallbackAction(Iap2CallCommand.End(null)))
        assertEquals(CarCallAction.END, active.hidAction(0xb0020))
    }

    @Test fun carWithCanUseLiveCellularStateWithoutAnOpenPopupButNeverGuessAnId() {
        val answer = Iap2CallCommand.Accept(null, false)
        val ringing = android.telephony.TelephonyManager.CALL_STATE_RINGING
        val active = android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
        val target = CarCallPopup.carWithTarget(null, ringing)!!
        assertEquals(CarCallAction.ANSWER, target.fallbackAction(answer, carWith = true))
        assertNull(target.fallbackAction(answer.copy(id = "old"), carWith = true))
        assertNull(CarCallPopup.carWithTarget(null, active)!!.fallbackAction(answer, carWith = true))
        assertNull(CarCallPopup.carWithTarget(target, active))
        assertNull(CarCallPopup.carWithTarget(null, null))
        assertNull(CarCallPopup.carWithTarget(target.copy(wechat = true), ringing))
    }

    @Test fun oldCallActionExpiresAndCannotFollowTheSameNumberIntoANewCall() {
        val popup = CarCallPopup("old", Iap2CallState.RINGING, "10086")
        val epoch = Any()
        val ticket = CarCallActionTicket(popup, epoch, 1000)
        assertEquals(true, ticket.accepts(popup, epoch, 1100))
        assertEquals(false, ticket.accepts(popup.copy(id = "new"), epoch, 1100))
        assertEquals(false, ticket.accepts(popup, Any(), 1100))
        assertEquals(false, ticket.accepts(popup, epoch, 2000))
        assertEquals(false, ticket.accepts(popup, epoch, 999))
    }
    @Test fun phoneHidSelectsAnActionFromTheCurrentCallWithoutDialingAtIdle() {
        val ringing = CarCallPopup("a", Iap2CallState.RINGING, null)
        assertEquals(CarCallAction.ANSWER, ringing.hidAction(0xb0020))
        assertEquals(CarCallAction.END, ringing.hidAction(0xb0026))
        val active = ringing.copy(state = Iap2CallState.ACTIVE)
        assertEquals(CarCallAction.END, active.hidAction(0xb0020))
        assertNull(active.hidAction(0x20))
        assertNull(active.copy(controlsAvailable = false).hidAction(0xb0026))
        assertNull(active.copy(state = Iap2CallState.HELD).hidAction(0xb0020))
    }
    @Test fun ringingCallTakesPriorityOverActiveCallAndUsesItsOwnId() {
        val active = Iap2CallReport(Iap2CallState.ACTIVE, id = "active")
        val incoming = Iap2CallReport(Iap2CallState.RINGING, id = "incoming", number = "+8610010")
        val popup = checkNotNull(CarCallPopup.select(listOf(active, incoming)))

        assertEquals("+8610010", popup.number)
        assertEquals(Iap2CallCommand.Accept("incoming", false), popup.command(CarCallAction.ANSWER))
        assertEquals(Iap2CallCommand.End("incoming"), popup.command(CarCallAction.END))
    }

    @Test fun anonymousCallHidesNumberAndConnectedCallOnlyOffersEnd() {
        val popup = checkNotNull(CarCallPopup.select(listOf(Iap2CallReport(Iap2CallState.ACTIVE, id = "active"))))

        assertNull(popup.number)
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

        assertEquals(R.string.car_call_incoming, popup.titleRes)
        assertEquals(emptyList<CarCallAction>(), popup.actions)
        assertNull(popup.command(CarCallAction.ANSWER))
        assertNull(popup.command(CarCallAction.END))

        val overlay = MapCallPopup.layout(popup, DisplayRect(120, 40, 1000, 600))
        val area = overlay.bounds
        assertNull(overlay.actionAt(area.x + area.width / 2, area.y + area.height * 3 / 4))
    }

    @Test fun cellularStatesShowWithoutAnIdentifiedCallOrNotification() {
        for ((state, title) in listOf(
            Iap2CallState.RINGING to R.string.car_call_incoming,
            Iap2CallState.CONNECTING to R.string.car_call_generic,
            Iap2CallState.SENDING to R.string.car_call_outgoing,
            Iap2CallState.ACTIVE to R.string.car_call_active,
        )) {
            val popup = checkNotNull(CarCallPopup.select(null, cellular = state))
            assertEquals(title, popup.titleRes)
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
        assertEquals("+8610010", popup.number)
        assertEquals(listOf(CarCallAction.ANSWER), popup.actions)
        assertNull(popup.command(CarCallAction.END))
    }

    // Read from the installed Xiaomi InCallUI's base and zh-CN resources.
    private val chinese = XiaomiCallActionLabels("接听", "忽略", "挂断")
    private val english = XiaomiCallActionLabels("Answer", "Dismiss", "Hang up")

    @Test fun xiaomiIncomingAndOngoingActionsFollowTheDialerLanguage() {
        fun labelsForPhone(locale: Locale) = xiaomiCallLabels(listOf(locale)) {
            when (it) {
                Locale.SIMPLIFIED_CHINESE -> chinese
                Locale.ENGLISH -> english
                else -> error("Unexpected test locale: $it")
            }
        }
        val englishPhone = labelsForPhone(Locale.ENGLISH)
        val chinesePhone = labelsForPhone(Locale.SIMPLIFIED_CHINESE)
        assertEquals(XiaomiCallActions(Iap2CallState.RINGING, answer = 2, end = 0),
            englishPhone.matchCallActions(listOf("忽略", "免提", "接听")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 1),
            englishPhone.matchCallActions(listOf("免提", "挂断")))
        assertEquals(XiaomiCallActions(Iap2CallState.RINGING, answer = 0, end = 1),
            chinesePhone.matchCallActions(listOf("Answer", "Dismiss")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 0),
            chinesePhone.matchCallActions(listOf("Hang up")))
    }

    @Test fun xiaomiRejectsMixedLanguagesAndConflictingOrDuplicateActions() {
        val labels = listOf(chinese, english)
        assertNull(labels.matchCallActions(listOf("忽略", "接受升级")))
        assertNull(labels.matchCallActions(listOf("接听", "忽略", "挂断")))
        assertNull(labels.matchCallActions(listOf("挂断", "挂断")))
        assertNull(labels.matchCallActions(listOf("Answer", "忽略")))
        assertNull(labels.matchCallActions(listOf("Answer", "Dismiss", "挂断")))
        assertNull(labels.matchCallActions(listOf("接听", "忽略", "Answer")))
        val reversed = XiaomiCallActionLabels("Dismiss", "Answer", "Hang up")
        assertNull(listOf(english, reversed).matchCallActions(listOf("Dismiss", "Answer")))
        assertEquals(XiaomiCallActions(Iap2CallState.ACTIVE, answer = null, end = 0),
            listOf(english, reversed).matchCallActions(listOf("Hang up")))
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
