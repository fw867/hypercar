package io.github.hypercar.carui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import io.github.hypercar.iap2.Iap2CallSample
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2CallStateSource
import io.github.hypercar.iap2.Iap2InCallService
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive

/** Read-only aggregate evidence shared by the home and map overlays. */
internal object CarCellularCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var states: StateFlow<Iap2CallState?>? = null
    private var rawStates: StateFlow<Int?>? = null
    private val phoneEpoch = CarCallEpoch(TelephonyManager.CALL_STATE_IDLE)
    val epoch: Any get() = phoneEpoch.current

    @Synchronized fun states(context: Context): StateFlow<Iap2CallState?> =
        states ?: observe(context.applicationContext).also { states = it }

    @Synchronized fun rawStates(context: Context): StateFlow<Int?> = rawStates ?: phoneStates(context.applicationContext)
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null).also { rawStates = it }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observe(context: Context) = rawStates(context).flatMapLatest { state ->
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> flowOf(Iap2CallState.RINGING)
            TelephonyManager.CALL_STATE_OFFHOOK -> offhookStates()
            else -> flowOf(null)
        }
    }.distinctUntilChanged().onEach { HyperCarRepo.log("CARUI-CALL: aggregate=${it?.name ?: "none"}") }
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)

    private fun phoneStates(context: Context) = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                // Read the overall state on IDLE so a SIM ending one call cannot hide another SIM's call.
                val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                    TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                    TelephonyManager.EXTRA_STATE_IDLE -> readPhoneState(context) ?: TelephonyManager.CALL_STATE_IDLE
                    else -> return
                }
                phoneEpoch.update(state)
                trySend(state)
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        val initial = readPhoneState(context)
        initial?.let(phoneEpoch::update)
        trySend(initial)
        awaitClose { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }

    @Suppress("DEPRECATION", "MissingPermission") // Aggregate observation, including calls already in progress.
    fun readPhoneState(context: Context): Int? = if (!Iap2InCallService.hasPhoneStatePermission(context)) null
        else runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()

    private fun offhookStates() = flow {
        val precise = Iap2CallStateSource(fastInitialSample = true)
        emit(Iap2CallState.CONNECTING) // OFFHOOK also covers dialing and holding.
        precise.setSubscribed(true)
        try {
            while (currentCoroutineContext().isActive) {
                val sample = precise.snapshot() as? Iap2CallSample.Known
                emit(sample?.state ?: Iap2CallState.CONNECTING)
                delay(250)
            }
        } finally {
            precise.setSubscribed(false)
        }
    }
}
