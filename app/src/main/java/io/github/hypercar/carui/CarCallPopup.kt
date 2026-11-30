package io.github.hypercar.carui

import android.content.Context
import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2InCallService
import kotlinx.coroutines.flow.combine

internal enum class CarCallAction(val label: String, val color: Long) {
    ANSWER("接听", 0xFF17643C),
    END("挂断", 0xFFAB282E),
}

internal data class CarCallPopup(
    val id: String, val state: Iap2CallState, val number: String?, val notificationTime: Long? = null,
    val controlsAvailable: Boolean = true,
) {
    val caller get() = number ?: "号码未显示"
    val title get() = when (state) {
        Iap2CallState.RINGING -> "来电"
        Iap2CallState.ACTIVE -> "通话中"
        Iap2CallState.HELD -> "通话已保持"
        else -> "呼叫中"
    }
    val actions = when {
        !controlsAvailable -> emptyList()
        state == Iap2CallState.RINGING -> listOf(CarCallAction.ANSWER, CarCallAction.END)
        else -> listOf(CarCallAction.END)
    }

    fun command(action: CarCallAction): Iap2CallCommand? {
        if (action !in actions) return null
        return when (action) {
            CarCallAction.ANSWER -> Iap2CallCommand.Accept(id, endAndAccept = false)
            CarCallAction.END -> Iap2CallCommand.End(id)
        }
    }

    fun dispatch(context: Context, action: CarCallAction, current: () -> Boolean) {
        if (action !in actions) return
        fun stillSelected() = current() && Companion.current(context) == this
        if (notificationTime != null) {
            MusicNotificationListener.dispatchCall(this, action, ::stillSelected)
            return
        }
        val command = command(action) ?: return
        Iap2InCallService.dispatch(context, command, ::stillSelected)
    }

    companion object {
        fun updates(context: Context) =
            Iap2InCallService.callReports.combine(MusicNotificationListener.dialerCall) { reports, dialer ->
                select(context, reports, dialer?.popup)
            }

        fun current(context: Context): CarCallPopup? = select(context, Iap2InCallService.callReports.value,
            MusicNotificationListener.dialerCall.value?.popup)

        private fun select(context: Context, reports: List<Iap2CallReport>?, dialer: CarCallPopup?) =
            select(reports, dialer, !reports.isNullOrEmpty() && Iap2InCallService.access(context).canManage)

        fun select(reports: List<Iap2CallReport>?, dialer: CarCallPopup? = null, canManage: Boolean = true): CarCallPopup? {
            if (!canManage && dialer != null) return dialer
            val identified = reports.orEmpty().filter { !it.id.isNullOrBlank() }
            val report = sequenceOf(Iap2CallState.RINGING, Iap2CallState.ACTIVE,
                Iap2CallState.SENDING, Iap2CallState.CONNECTING, Iap2CallState.HELD)
                .firstNotNullOfOrNull { state -> identified.firstOrNull { it.state == state } } ?: return dialer
            return CarCallPopup(checkNotNull(report.id), report.state, report.number, controlsAvailable = canManage)
        }
    }
}
