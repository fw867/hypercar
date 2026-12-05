package io.github.hypercar.iap2

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val MAX_CALL_STATE_LINES = 16

/** AIS R32 table 95-48. Registry samples contain only aggregate state. */
internal enum class Iap2CallState(val wireValue: Int) {
    DISCONNECTED(0), SENDING(1), RINGING(2), CONNECTING(3), ACTIVE(4), HELD(5), DISCONNECTING(6);

    companion object {
        private val preciseState = Regex("(Ringing|Foreground|Background) call state: (-?\\d+)")
        fun fromTelephonyRegistry(text: String): Iap2CallState? {
            val lines = text.lineSequence().map(String::trim)
                .filter { it.startsWith("mCallState=") || it.startsWith("mPreciseCallState=") }
                .take(MAX_CALL_STATE_LINES + 1).toList()
            if (lines.size > MAX_CALL_STATE_LINES) return null
            val coarse = mutableListOf<Int>()
            val precise = mutableSetOf<Int>()
            for (line in lines) {
                if (line.startsWith("mCallState=")) {
                    val state = line.substringAfter('=').trim().toIntOrNull()?.takeIf { it in 0..2 } ?: return null
                    coarse += state
                } else {
                    val matches = preciseState.findAll(line).toList()
                    if (matches.size != 3 || matches.map { it.groupValues[1] }.toSet().size != 3) return null
                    for (match in matches) {
                        val state = match.groupValues[2].toIntOrNull()?.takeIf { it in -1..8 } ?: return null
                        precise += state
                    }
                }
            }
            // AOSP PreciseCallState. Telephony's coarse OFFHOOK alone can mean dialing,
            // active or on hold. Report the most prominent state across cellular subscriptions.
            return when {
                5 in precise || 6 in precise || 1 in coarse -> RINGING
                3 in precise || 4 in precise -> SENDING
                1 in precise -> ACTIVE
                2 in precise -> HELD
                8 in precise -> DISCONNECTING
                2 in coarse -> null
                coarse.isNotEmpty() && coarse.all { it == 0 } -> DISCONNECTED
                precise.isNotEmpty() && precise.all { it == 0 || it == 7 } -> DISCONNECTED
                else -> null
            }
        }
    }
}

internal sealed interface Iap2CallSample {
    data object Pending : Iap2CallSample
    data object Unavailable : Iap2CallSample
    data class Known(val state: Iap2CallState, val startedAt: Long? = null,
        val calls: List<Iap2CallReport>? = null, val sourceCurrent: (() -> Boolean)? = null) : Iap2CallSample {
        fun reports() = calls?.takeIf { it.isNotEmpty() } ?: listOf(Iap2CallReport(state))
    }
}

/** Asynchronous call-state sampling while the transport is subscribed. */
internal class Iap2CallStateSource(private val fastInitialSample: Boolean = false,
    private val companionContext: Context? = null, private val contactReceiverCurrent: (() -> Boolean)? = null) {
    private class Observation(val contacts: Iap2CallContacts?) {
        @Volatile var sample: Iap2CallSample = Iap2CallSample.Pending
        @Volatile var mayReadTelecomCalls = false
        var job: Job? = null
    }

    @Volatile private var observation: Observation? = null

    fun setSubscribed(subscribed: Boolean) {
        if (subscribed) {
            if (observation == null) startObservation()
            return
        }
        val previous = observation
        observation = null
        previous?.job?.cancel()
    }

    private fun startObservation() {
        val active = Observation(companionContext?.let { context ->
            contactReceiverCurrent?.let { current -> Iap2CallContacts(context, current) }
        })
        observation = active
        active.job = worker.launch {
            val fallback = companionContext?.let(::CellularCallCallbacks)
            try {
                var retryInitialFailure = fastInitialSample
                while (isActive) {
                    val startedAt = nowMillis()
                    val ready = ShizukuTools.isReady
                    val telecomCalls = companionContext?.let { Iap2InCallService.snapshot() }
                    active.mayReadTelecomCalls = companionContext != null &&
                        Iap2InCallService.hasPhoneStatePermission(companionContext) &&
                        (telecomCalls == null || Iap2InCallService.hasManageOngoingCallsPermission(companionContext))
                    val calls = telecomCalls.takeIf { active.mayReadTelecomCalls }
                    val state = if (calls != null) {
                        calls.firstOrNull()?.state ?: Iap2CallState.DISCONNECTED
                    } else if (ready) {
                        // Only whitelist state lines in the shell. Numbers and call history stay on device.
                        val result = ShizukuTools.exec(
                            "set -o pipefail; timeout 1 dumpsys telephony.registry | " +
                                "grep -E '^[[:space:]]*m(CallState|PreciseCallState)=' | sed -n '1,${MAX_CALL_STATE_LINES + 1}p'",
                            1_500,
                            canStart = { observation === active },
                        )
                        result.out.takeIf { result.code == 0 }?.let(Iap2CallState::fromTelephonyRegistry)
                    } else null
                    if (!isActive || observation !== active) break
                    active.sample = state?.let { Iap2CallSample.Known(it, startedAt, calls) }
                        ?: fallback?.snapshot(startedAt) ?: Iap2CallSample.Unavailable
                    active.contacts?.refresh(this, calls, startedAt)
                    val retryNow = retryInitialFailure && state == null
                    retryInitialFailure = false
                    delay(if (retryNow || calls != null) 150 else (startedAt + 1_000 - nowMillis()).coerceAtLeast(0))
                }
            } finally {
                fallback?.close()
            }
        }
    }

    fun snapshot(): Iap2CallSample {
        val active = observation ?: return Iap2CallSample.Unavailable
        val sample = active.sample
        val telecomCalls = if (active.mayReadTelecomCalls) Iap2InCallService.snapshot() else null
        return if (sample is Iap2CallSample.Known && (nowMillis() >= sample.writeDeadline ||
            sample.sourceCurrent?.invoke() == false || telecomCalls != sample.calls)) {
            Iap2CallSample.Unavailable
        } else if (sample is Iap2CallSample.Known && telecomCalls != null && active.contacts != null) {
            sample.copy(calls = active.contacts.enrich(telecomCalls, nowMillis()))
        } else sample
    }

    /** Android's polling APIs can return IDLE after IPC failure. Use confirmed per-SIM callbacks. */
    private class CellularCallCallbacks(private val context: Context) {
        private class Listener : TelephonyCallback(), TelephonyCallback.CallStateListener {
            @Volatile var state: Int? = null
            override fun onCallStateChanged(state: Int) { this.state = state }
        }
        private val listeners = mutableMapOf<Int, Pair<TelephonyManager, Listener>>()
        private var simRevision = -1L

        @Suppress("MissingPermission")
        fun snapshot(startedAt: Long): Iap2CallSample.Known? = runCatching {
            if (!Iap2InCallService.hasPhoneStatePermission(context)) {
                close()
                return null
            }
            val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return null
            val manager = context.getSystemService(TelephonyManager::class.java) ?: return null
            val revision = Iap2CommunicationsSource.simRevision
            if (revision != simRevision) {
                close()
                simRevision = revision
            }
            val ids = subscriptions.activeSubscriptionInfoList?.map { it.subscriptionId }?.toSet() ?: return null
            for (id in listeners.keys.toSet() - ids) {
                listeners.remove(id)?.let { (phone, listener) -> phone.unregisterTelephonyCallback(listener) }
            }
            for (id in ids - listeners.keys) {
                val phone = manager.createForSubscriptionId(id)
                val listener = Listener()
                phone.registerTelephonyCallback({ it.run() }, listener)
                listeners[id] = phone to listener
            }
            val observed = ids.mapNotNull { listeners[it]?.second?.let { listener -> listener to listener.state } }
            val states = observed.map { it.second }
            val state = when {
                TelephonyManager.CALL_STATE_RINGING in states -> Iap2CallState.RINGING
                states.isNotEmpty() && states.all { it == TelephonyManager.CALL_STATE_IDLE } -> Iap2CallState.DISCONNECTED
                else -> null
            }
            state?.let { Iap2CallSample.Known(it, startedAt, sourceCurrent = {
                revision == Iap2CommunicationsSource.simRevision && observed.all { (listener, state) ->
                    listener.state == state
                }
            }) }
        }.getOrNull()

        fun close() {
            listeners.values.forEach { (phone, listener) -> runCatching { phone.unregisterTelephonyCallback(listener) } }
            listeners.clear()
        }
    }

    private companion object {
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob())
        fun nowMillis() = System.nanoTime() / 1_000_000L
    }
}

internal val Iap2CallSample.Known.writeDeadline: Long
    get() = checkNotNull(startedAt) + 2_500
