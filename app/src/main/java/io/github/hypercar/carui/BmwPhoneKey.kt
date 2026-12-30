package io.github.hypercar.carui

import android.content.Context
import android.os.Binder
import android.telephony.TelephonyManager
import io.github.hypercar.iap2.Iap2CallCommand
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2InCallService
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.WechatCallOffers
import io.github.hypercar.session.WechatRoute
import io.github.hypercar.spike.IWechatClickGuard
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class BmwPhoneTarget(
    val call: CarCallPopup,
    val phone: Int,
    val route: WechatRoute?,
    val since: Long,
    val lifetime: Any = route ?: call.wechatInvite ?: Any(),
) {
    fun action(usage: Int, command: Iap2CallCommand?): CarCallAction? {
        val ringing = call.state == Iap2CallState.RINGING
        if (call.wechat) {
            if (phone != TelephonyManager.CALL_STATE_IDLE || ringing && route != null) return null
        } else {
            if (call.id == null || route != null || phone != (if (ringing) TelephonyManager.CALL_STATE_RINGING
                    else TelephonyManager.CALL_STATE_OFFHOOK)) return null
        }
        fun matches(id: String?) = id == null || !call.wechat && id == call.id
        val action = when (command) {
            is Iap2CallCommand.Accept -> if (ringing && !command.endAndAccept && matches(command.id))
                CarCallAction.ANSWER else null
            is Iap2CallCommand.End -> if (matches(command.id)) CarCallAction.END else null
            null -> when (usage) {
                0xb0020 -> when (call.state) {
                    Iap2CallState.RINGING -> CarCallAction.ANSWER
                    Iap2CallState.ACTIVE, Iap2CallState.CONNECTING, Iap2CallState.SENDING -> CarCallAction.END
                    else -> null
                }
                0xb0026 -> CarCallAction.END
                else -> null
            }
            else -> null
        } ?: return null
        if (call.wechat && call.state == Iap2CallState.ACTIVE && route == null) return null
        return action.takeIf { it in call.actions ||
            (call.wechat && route != null && call.state == Iap2CallState.ACTIVE && it == CarCallAction.END) }
    }

    fun accepts(received: Long, now: Long) = received >= since && now - received in 0 until 1000

    fun sameCall(other: BmwPhoneTarget) = call.wechat == other.call.wechat &&
        lifetime === other.lifetime && (call.wechat || call.id == other.call.id)
}

// Only a ringing notification already observed at key-down can bridge the gap
// between the previous route ending and the new popup gaining controls.
internal class BmwPendingAnswer(val notice: WechatNotice, val received: Long) {
    fun matches(target: BmwPhoneTarget?, current: WechatNotice?, now: Long): Boolean =
        current === notice && !notice.keyLifetime.ended && received >= notice.observedAt && now - received in 0L until 1000L &&
            notice.popup.state == Iap2CallState.RINGING && target != null &&
            target.lifetime === notice.keyLifetime && notice.matches(target.call) &&
            target.action(0xb0020, null) == CarCallAction.ANSWER
}

// Per projection. A mirrored hook after answering must not become a hang-up.
// An explicit drop or a new incoming call must still work immediately.
internal class BmwKeyGate {
    private var last: BmwPhoneTarget? = null
    private var action: CarCallAction? = null
    private var at = -1L

    private fun debouncing(received: Long): Boolean {
        val age = received - at
        return age in 0L until 900L || (age == 900L && last?.call?.wechat == true)
    }

    @Synchronized fun repeatedAnswer(notice: WechatNotice, received: Long): Boolean =
        action == CarCallAction.ANSWER && last?.lifetime === notice.keyLifetime && debouncing(received)

    // The ringing UI can disappear before the duplex recorder is ready (>=650ms).
    // A duplicate HID hook in that gap must not escape through the native gateway.
    @Synchronized fun mirroredHook(target: BmwPhoneTarget?, received: Long): Boolean {
        val old = last ?: return false
        if (action != CarCallAction.ANSWER || !debouncing(received)) return false
        if (target == null) return true
        if (old.call.wechat != target.call.wechat) return false
        // A replacement recorder or repost can have a different invitation even
        // during the same call. Only a new, answerable ring can bypass the guard.
        if (target.call.wechat && target.route != null) return true
        if (target.call.state == Iap2CallState.RINGING) return old.sameCall(target)
        return target.call.wechat || old.call.id == target.call.id
    }

    @Synchronized fun claim(target: BmwPhoneTarget, key: CarCallAction, hook: Boolean, received: Long): Boolean {
        if (received < at) return false
        if (last?.sameCall(target) == true && key == action && debouncing(received)) return false
        if (hook && key == CarCallAction.END && mirroredHook(target, received)) return false
        last = target
        action = key
        at = received
        return true
    }
}

internal class BmwPhoneKeys(private val context: Context, private val wechat: Boolean,
                            private val current: () -> Boolean) {
    private val gate = BmwKeyGate()
    private val selection = MutableStateFlow<BmwPhoneTarget?>(null)
    private fun now() = System.nanoTime() / 1_000_000L
    private val startedAt = now()

    @Volatile private var windowScope: CoroutineScope? = null

    suspend fun observe() = coroutineScope {
        windowScope = this
        try {
            combine(CarCallPopup.updates(context), CarCellularCall.rawStates(context),
                WechatCallOffers.connected) { call, phone, route ->
                if (call == null || phone == null || call.wechat && !wechat) null
                else {
                    val lifetime = when {
                        !call.wechat -> CarCellularCall.epoch
                        route != null -> route
                        else -> WechatCalls.notice.value?.takeIf { it.matches(call) }?.keyLifetime
                            ?: call.wechatInvite ?: Any()
                    }
                    BmwPhoneTarget(call, phone, route, now(), lifetime)
                }
            }.collect { next ->
                val old = selection.value
                if (old == null || next == null || old.call != next.call ||
                    old.phone != next.phone || old.route != next.route || !old.sameCall(next)) selection.value = next
            }
        } finally {
            selection.value = null
            windowScope = null
        }
    }

    fun prepare(usage: Int, received: Long, command: Iap2CallCommand? = null, live: () -> Boolean): Runnable? {
        val target = selection.value
        val hook = command == null && usage == 0xb0020
        val answer = hook || command is Iap2CallCommand.Accept && command.id == null && !command.endAndAccept
        if (wechat && answer && (target == null || target.call.wechat)) {
            val notice = WechatCalls.notice.value
            if (notice != null && notice.popup.state == Iap2CallState.RINGING &&
                (notice.popup.canFindWechatButtons || CarCallAction.ANSWER in notice.popup.actions) &&
                CarCellularCall.rawStates(context).value == TelephonyManager.CALL_STATE_IDLE &&
                (target == null || !notice.matches(target.call) || received < target.since ||
                    target.action(usage, command) == null)) {
                if (received < startedAt || received < notice.observedAt || notice.keyLifetime.ended ||
                    gate.repeatedAnswer(notice, received)) return Runnable {}
                return awaitAnswer(BmwPendingAnswer(notice, received), usage, command, live)
            }
        }
        if (hook && gate.mirroredHook(target, received)) return Runnable {}
        return prepareTarget(target ?: return null, usage, received, command, live)
    }

    private fun awaitAnswer(pending: BmwPendingAnswer, usage: Int, command: Iap2CallCommand?,
                            live: () -> Boolean): Runnable {
        val phoneEpoch = CarCellularCall.epoch
        fun stillLive() = CarCellularCall.epoch === phoneEpoch && live()
        return Runnable {
            windowScope?.launch {
                val age = now() - pending.received
                if (age !in 0L until 1000L || !current() || !stillLive()) return@launch
                val ready = withTimeoutOrNull(1000L - age) {
                    selection.first { pending.matches(it, WechatCalls.notice.value, now()) }
                } ?: return@launch
                prepareTarget(ready, usage, pending.received, command, ::stillLive, pending)?.run()
            }
        }
    }

    private fun prepareTarget(target: BmwPhoneTarget, usage: Int, received: Long, command: Iap2CallCommand?,
                              live: () -> Boolean, pending: BmwPendingAnswer? = null): Runnable? {
        val hook = command == null && usage == 0xb0020
        val call = target.call
        val action = target.action(usage, command) ?: return null
        val epoch = CarCallPopup.epoch(call.wechat)
        val route = target.route
        fun valid() = selection.value === target && current() && live() &&
            (pending?.matches(target, WechatCalls.notice.value, now()) ?: target.accepts(received, now())) &&
            CarCallPopup.epoch(call.wechat) == epoch && WechatCallOffers.connected.value == route &&
            CarCellularCall.readPhoneState(context) == target.phone && CarCallPopup.current(context) == call &&
            when {
                !call.wechat -> CarCellularCall.epoch === target.lifetime &&
                    Iap2InCallService.callReports.value.orEmpty().size <= 1
                call.state == Iap2CallState.RINGING -> WechatCalls.notice.value?.let {
                    it.matches(call) && !it.keyLifetime.ended && it.keyLifetime === target.lifetime
                } == true
                else -> WechatCalls.notice.value?.popup?.state != Iap2CallState.RINGING
            }
        // Leave ambiguous cellular controls to the existing call-ID-aware handler.
        if (!call.wechat && Iap2InCallService.callReports.value.orEmpty().size > 1) return null
        return Runnable {
            if (!valid() || !gate.claim(target, action, hook, received)) return@Runnable
            HyperCarRepo.log("BMW-KEY: source=${if (command == null) "HID" else "iAP2"} wechat=${call.wechat} action=$action")
            if (!call.wechat || route == null) {
                call.dispatch(context, action, ::valid)
            } else if (action == CarCallAction.END) {
                windowScope?.launch(Dispatchers.IO) {
                    if (action in call.actions) {
                        // A notification can outlive its audio session. Never fall through
                        // to a window click after attempting a PendingIntent.
                        if (valid() && runCatching { SpikeShell.matchesCarPlusWechat(route.token, route.attempt) }
                                .getOrDefault(false) && valid()) call.dispatch(context, action, ::valid)
                        return@launch
                    }
                    val guard = object : IWechatClickGuard.Stub() {
                        override fun isCurrent(): Boolean {
                            if (Binder.getCallingUid() != 2000) return false
                            val identity = Binder.clearCallingIdentity()
                            return try { valid() } finally { Binder.restoreCallingIdentity(identity) }
                        }
                    }
                    val sent = runCatching {
                        valid() && SpikeShell.endCarPlusWechat(route.token, route.attempt, guard)
                    }.getOrDefault(false)
                    HyperCarRepo.log("BMW-KEY: WeChat window hangup sent=$sent")
                }
            }
        }
    }
}
