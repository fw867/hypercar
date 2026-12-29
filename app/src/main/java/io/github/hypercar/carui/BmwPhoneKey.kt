package io.github.hypercar.carui

import android.content.Context
import android.os.SystemClock
import android.telephony.TelephonyManager
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.WechatCallOffers
import io.github.hypercar.spike.IWechatClickGuard
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.*

internal fun bmwPhoneAction(usage: Int, ringing: Boolean, active: Boolean, answerOnly: Boolean): CarCallAction? = when {
    ringing && usage == 0xb0020 -> CarCallAction.ANSWER
    !ringing && active && !answerOnly && (usage == 0xb0020 || usage == 0xb0026) -> CarCallAction.END
    else -> null
}

internal class BmwKeyGate {
    private var last: Long? = null
    @Synchronized fun claim(now: Long): Boolean {
        if (last?.let { now - it in 0 until 900 } == true) return false
        last = now
        return true
    }
}

internal object BmwPhoneKey {
    private val gate = BmwKeyGate()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun prepare(context: Context, usage: Int, allowWechat: Boolean, answerOnly: Boolean = false,
                current: () -> Boolean): Runnable? {
        val start = SystemClock.elapsedRealtime()
        val phone = CarCellularCall.readPhoneState(context) ?: return null
        val wx = phone == TelephonyManager.CALL_STATE_IDLE
        val popup = CarCallPopup.current(context)
        val route = WechatCallOffers.connected.value
        if (wx && (!allowWechat || popup?.wechat != true && route == null)) return null
        if (!wx && popup?.wechat != true && popup != null &&
            (popup.state == Iap2CallState.RINGING) != (phone == TelephonyManager.CALL_STATE_RINGING)) return Runnable {}
        val ringing = if (wx) route == null && popup?.state == Iap2CallState.RINGING
            else phone == TelephonyManager.CALL_STATE_RINGING
        val active = if (wx) route != null || popup?.state == Iap2CallState.ACTIVE
            else phone == TelephonyManager.CALL_STATE_OFFHOOK
        val action = bmwPhoneAction(usage, ringing, active, answerOnly)
        val epoch = CarCallPopup.epoch(wx)
        fun valid() = current() && SystemClock.elapsedRealtime() - start in 0 until 1000 &&
            CarCellularCall.readPhoneState(context) == phone && CarCallPopup.epoch(wx) == epoch &&
            (!wx || WechatCallOffers.connected.value == route)
        return Runnable {
            if (action == null || !valid() || !gate.claim(start)) return@Runnable
            val direct = popup != null && popup.wechat == wx && action in popup.actions &&
                (popup.state == Iap2CallState.RINGING) == ringing
            HyperCarRepo.log("BMW-KEY: usage=$usage wechat=$wx action=$action direct=$direct")
            if (direct) {
                popup.dispatch(context, action, ::valid)
            } else if (!wx || active && route != null) {
                scope.launch {
                    val guard = object : IWechatClickGuard.Stub() {
                        override fun isCurrent() = android.os.Binder.getCallingUid() == 2000 && valid()
                    }
                    val sent = runCatching {
                        valid() && SpikeShell.bmwPhoneAction(action == CarCallAction.ANSWER, wx, guard)
                    }.getOrDefault(false)
                    HyperCarRepo.log("BMW-KEY: shell action=$action wechat=$wx sent=$sent")
                }
            }
        }
    }
}
