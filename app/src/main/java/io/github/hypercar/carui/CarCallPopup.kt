package io.github.hypercar.carui

import android.content.Context
import android.telephony.TelephonyManager
import io.github.hypercar.R
import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2InCallService
import kotlinx.coroutines.flow.combine

internal enum class CarCallAction(@androidx.annotation.StringRes val labelRes: Int, val color: Long) {
    ANSWER(R.string.car_answer, 0xFF17643C),
    END(R.string.car_end_call, 0xFFAB282E),
}

internal data class CarCallActionTicket(val popup: CarCallPopup, val epoch: Any, val receivedAtMillis: Long) {
    fun accepts(current: CarCallPopup?, currentEpoch: Any, nowMillis: Long): Boolean =
        current == popup && currentEpoch == epoch && nowMillis - receivedAtMillis in 0 until 1_000
}

internal data class CarCallPopup(
    val id: String?, val state: Iap2CallState, val number: String?, val notificationTime: Long? = null,
    val controlsAvailable: Boolean = true, val notificationActions: List<CarCallAction>? = null,
    val wechat: Boolean = false,
    val wechatCaller: String? = null,
    val wechatWindowReady: Boolean = false,
    val wechatInvite: Any? = null,
) {
    @get:androidx.annotation.StringRes
    val titleRes get() = if (wechat && wechatCaller != null) {
        if (state == Iap2CallState.RINGING) R.string.car_wechat_incoming else R.string.car_wechat_active
    } else when (state) {
        Iap2CallState.RINGING -> R.string.car_call_incoming
        Iap2CallState.ACTIVE -> R.string.car_call_active
        Iap2CallState.HELD -> R.string.car_call_held
        Iap2CallState.CONNECTING -> if (id == null) R.string.car_call_generic else R.string.car_call_outgoing
        else -> R.string.car_call_outgoing
    }
    val callerLabel get() = if (wechat) wechatCaller else number
    val fallbackLabelRes get() = if (wechat) R.string.car_wechat_call else R.string.car_number_hidden
    val canFindWechatButtons get() = wechat && state == Iap2CallState.RINGING && controlsAvailable &&
        !wechatCaller.isNullOrBlank() && notificationTime != null && id != null && notificationActions?.isEmpty() == true

    fun actionLabel(action: CarCallAction) = if (wechat && state == Iap2CallState.RINGING && action == CarCallAction.END)
        R.string.car_wechat_decline else action.labelRes

    val actions = when {
        canFindWechatButtons && wechatWindowReady -> listOf(CarCallAction.ANSWER, CarCallAction.END)
        !controlsAvailable -> emptyList()
        notificationActions != null -> notificationActions
        state == Iap2CallState.RINGING -> listOf(CarCallAction.ANSWER, CarCallAction.END)
        else -> listOf(CarCallAction.END)
    }

    fun command(action: CarCallAction): Iap2CallCommand? {
        if (wechat || id == null || notificationTime != null || action !in actions) return null
        return when (action) {
            CarCallAction.ANSWER -> Iap2CallCommand.Accept(id, endAndAccept = false)
            CarCallAction.END -> Iap2CallCommand.End(id)
        }
    }

    // iAP2 specifies the action, unlike a physical hook button which toggles.
    fun fallbackAction(command: Iap2CallCommand, carWith: Boolean = false): CarCallAction? {
        val action = when (command) {
            is Iap2CallCommand.Accept -> {
                if (command.endAndAccept || state != Iap2CallState.RINGING ||
                    (command.id != null && command.id != id)) return null
                CarCallAction.ANSWER
            }
            is Iap2CallCommand.End -> {
                if (wechat || (command.id != null && command.id != id)) return null
                CarCallAction.END
            }
            else -> return null
        }
        return action.takeIf { if (carWith) !wechat else it in actions }
    }

    fun hidAction(usage: Int): CarCallAction? = when (usage) {
        0xb0020 -> when (state) {
            Iap2CallState.RINGING -> CarCallAction.ANSWER
            Iap2CallState.ACTIVE, Iap2CallState.SENDING, Iap2CallState.CONNECTING -> CarCallAction.END
            else -> null
        }
        0xb0026 -> CarCallAction.END
        else -> null
    }?.takeIf { it in actions && (!wechat || it == CarCallAction.ANSWER) }

    fun dispatch(context: Context, action: CarCallAction, current: () -> Boolean) {
        if (action !in actions) return
        val ticket = CarCallActionTicket(this, epoch(wechat), android.os.SystemClock.elapsedRealtime())
        fun stillSelected() = current() && ticket.accepts(Companion.current(context), epoch(wechat),
            android.os.SystemClock.elapsedRealtime())
        if (notificationTime != null) {
            MusicNotificationListener.dispatchCall(this, action, ::stillSelected)
            return
        }
        val command = command(action) ?: return
        Iap2InCallService.dispatch(context, command, ::stillSelected)
    }

    companion object {
        internal fun epoch(includeWechat: Boolean = true): Any = Triple(
            Iap2InCallService.callEpoch(), MusicNotificationListener.callEpoch,
            CarCellularCall.epoch to if (includeWechat) WechatCalls.epoch else null,
        )
        fun updates(context: Context) =
            combine(Iap2InCallService.callReports, MusicNotificationListener.dialerCall,
                CarCellularCall.states(context), WechatCalls.popup) { reports, dialer, cellular, wechat ->
                select(context, reports, dialer?.popup, cellular) ?: wechat
            }

        // CarWith can run without subscribers to the self-rendered phone overlay.
        // A live cellular state can confirm the action but cannot supply a missing call ID.
        fun carWithTarget(popup: CarCallPopup?, phoneState: Int?): CarCallPopup? {
            if (popup?.wechat == true) return null
            val state = when (phoneState) {
                TelephonyManager.CALL_STATE_RINGING -> Iap2CallState.RINGING
                TelephonyManager.CALL_STATE_OFFHOOK -> Iap2CallState.CONNECTING
                null -> return popup
                else -> return null
            }
            if (popup == null) return CarCallPopup(null, state, null, controlsAvailable = false)
            return popup.takeIf { (it.state == Iap2CallState.RINGING) == (state == Iap2CallState.RINGING) }
        }

        fun current(context: Context): CarCallPopup? = select(context, Iap2InCallService.callReports.value,
            MusicNotificationListener.dialerCall.value?.popup, CarCellularCall.states(context).value) ?: WechatCalls.popup.value

        private fun select(context: Context, reports: List<Iap2CallReport>?, dialer: CarCallPopup?,
            cellular: Iap2CallState?) =
            select(reports, dialer, !reports.isNullOrEmpty() && Iap2InCallService.access(context).canManage, cellular)

        fun select(reports: List<Iap2CallReport>?, dialer: CarCallPopup? = null, canManage: Boolean = true,
            cellular: Iap2CallState? = null): CarCallPopup? {
            if (!canManage && dialer != null) return dialer
            val identified = reports.orEmpty().filter { !it.id.isNullOrBlank() }
            val report = liveStates.firstNotNullOfOrNull { state -> identified.firstOrNull { it.state == state } }
            if (report != null) return CarCallPopup(report.id, report.state, report.number, controlsAvailable = canManage)
            return dialer ?: cellular?.takeIf { it in liveStates }?.let {
                CarCallPopup(null, it, null, controlsAvailable = false)
            }
        }

        private val liveStates = listOf(Iap2CallState.RINGING, Iap2CallState.ACTIVE,
            Iap2CallState.SENDING, Iap2CallState.CONNECTING, Iap2CallState.HELD)
    }
}
