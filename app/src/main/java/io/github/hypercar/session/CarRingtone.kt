package io.github.hypercar.session

import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import io.github.hypercar.carui.CarCellularCall
import io.github.hypercar.carui.WechatCalls
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2InCallService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Positive values identify a ring, zero stops it, -1 gives the call bridge first refusal. */
internal class CarRingtone {
    private var serial = 0L
    private var ringing = false
    private var blocked = false
    private var callId: String? = null
    private var wechatId: String? = null

    fun select(state: Int?, reports: List<Iap2CallReport>?, silenced: Set<String>,
               incomingWechat: String?): RingRequest {
        val phone = update(state, reports, silenced)
        if (incomingWechat == null || (state != null && state != TelephonyManager.CALL_STATE_IDLE) ||
            reports.orEmpty().any { it.state != Iap2CallState.DISCONNECTED }) {
            wechatId = null
            return RingRequest(phone)
        }
        if (wechatId != incomingWechat) serial++
        wechatId = incomingWechat
        return RingRequest(serial, incomingWechat)
    }

    fun update(state: Int?, reports: List<Iap2CallReport>?, silenced: Set<String>): Long {
        if (state != TelephonyManager.CALL_STATE_RINGING) {
            ringing = false
            callId = null
            blocked = state == TelephonyManager.CALL_STATE_OFFHOOK
            return if (blocked) -1 else 0
        }
        val live = reports?.filter { it.state != Iap2CallState.DISCONNECTED }
        val call = live?.singleOrNull()
        if (!ringing || (callId != null && call?.id != null && callId != call.id)) {
            serial++
            ringing = true
        }
        if (call?.id != null) callId = call.id
        // A second incoming call must not replace the connected call's main stream.
        if ((live?.size ?: 0) > 1 || call?.direction == 2 ||
            call?.state in setOf(Iap2CallState.ACTIVE, Iap2CallState.HELD, Iap2CallState.DISCONNECTING) ||
            (callId != null && call == null)) blocked = true
        return when {
            live?.any { it.state == Iap2CallState.ACTIVE } == true -> -1
            blocked || callId in silenced || (live != null && call?.state != Iap2CallState.RINGING) -> 0
            else -> serial
        }
    }
}

internal data class RingRequest(val serial: Long, val wechatId: String? = null)

internal suspend fun observeCarRingtone(context: Context, publish: (Long) -> Unit) {
    val silence = Iap2InCallService.ringerSilenced
    val gate = CarRingtone()
    val audio = context.getSystemService(AudioManager::class.java)
    val raw = CarCellularCall.rawStates(context)
    combine(raw, Iap2InCallService.callReports, silence, WechatCalls.popup) { phone, reports, muted, wechat ->
        gate.select(phone, reports, muted, wechat?.takeIf { it.state == Iap2CallState.RINGING }?.id)
    }.distinctUntilChanged().collectLatest { request ->
        val state = request.serial
        if (state <= 0) {
            publish(state)
            return@collectLatest
        }
        // Verify cached broadcasts on reconnect and stop even if the end broadcast was lost.
        var started = false
        while (true) {
            val current = CarCellularCall.readPhoneState(context)
            val inCall = current == TelephonyManager.CALL_STATE_OFFHOOK || audio?.mode == AudioManager.MODE_IN_CALL
            val communication = request.wechatId != null && audio?.mode == AudioManager.MODE_IN_COMMUNICATION
            val stillRinging = if (request.wechatId == null) current == TelephonyManager.CALL_STATE_RINGING
                else (current == null || current == TelephonyManager.CALL_STATE_IDLE) &&
                    WechatCalls.popup.value?.id == request.wechatId && !communication
            if (inCall || !stillRinging) {
                publish(if (inCall || communication) -1 else 0)
                break
            }
            if (!started) publish(state)
            started = true
            delay(500)
        }
    }
}
