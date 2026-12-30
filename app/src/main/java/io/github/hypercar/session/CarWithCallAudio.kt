package io.github.hypercar.session

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.SystemClock
import io.github.hypercar.bluetooth.CarHfpAudio
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.shizuku.ShizukuAuthorization
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.CallAudioOfferEnd
import io.github.hypercar.spike.ICallAudioRoute
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

internal object CarWithCallAudio {
    private const val REBIND_INTERVAL_MS = 2_000L
    private val monitorLock = Mutex()

    private class Offer(val id: Long, val lease: String, val routeGeneration: Long?) {
        var withdrawn = false
            private set

        fun withdraw(token: Long) {
            if (withdrawn) return
            withdrawn = true
            runCatching { SpikeShell.revokeCallAudio(token, id) }
        }
    }

    private class ForegroundCall(val retryKey: String, val rates: CallAudioRates, var routeGeneration: Long?, val diagnosticId: Long) {
        var offer: Offer? = null
        var returnedFromHfpPending = false
    }

    suspend fun monitor(context: Context, token: Long, rate: Int, current: () -> Boolean,
                        receiver: String?, muteCompat: Boolean, watchWechat: Boolean = false,
                        onOfferLink: (Long, Long, Boolean?) -> Unit = { _, _, _ -> },
                        log: (String) -> Unit) {
        fun armed() = current() && RustCoreBridge.nativeCallAudioArmed(token)
        withArmedMonitor(::armed) {
            coroutineScope {
                val shellOffer = AtomicReference<Offer?>()
                val hfp = receiver?.takeIf { it.isNotBlank() }?.let { address ->
                    CarHfpAudio(context, address, current) { generation ->
                        val offer = shellOffer.get()
                        if (offer != null && offer.routeGeneration?.let { it < generation } == true) {
                            // Telecom reads on the monitor thread can still be in flight.
                            launch(Dispatchers.IO) { runCatching { SpikeShell.revokeCallAudio(token, offer.id) } }
                        }
                    }
                }
                val watcher = if (watchWechat) launch(Dispatchers.IO) {
                    if (!io.github.hypercar.iap2.Iap2InCallService.hasPhoneStatePermission(context)) {
                        log("WECHAT-AUDIO: Car+ skipped, phone state unavailable")
                        return@launch
                    }
                    watchWechatGrants(ShizukuTools.grantFlow, ::armed) { grant, live ->
                        SpikeShell.watchCarPlusWechat(context, token, grant, live, log) {
                            io.github.hypercar.carui.CarCellularCall.readPhoneState(context) ==
                                android.telephony.TelephonyManager.CALL_STATE_IDLE
                        }
                    }
                } else null
                try {
                    monitorCall(context, token, rate, ::armed, receiver, hfp, shellOffer, muteCompat, onOfferLink, log)
                } finally {
                    watcher?.cancel()
                    hfp?.close()
                }
            }
        }
    }

    // The engine can stay armed while Shizuku restarts. Join the old watcher's
    // finally block before registering a new one, including a direct grant swap.
    internal suspend fun watchWechatGrants(grants: StateFlow<ShizukuAuthorization.Grant?>,
                                           armed: () -> Boolean,
                                           watch: suspend (ShizukuAuthorization.Grant, () -> Boolean) -> Unit) {
        grants.collectLatest { grant ->
            if (grant != null && grants.value === grant && armed()) {
                watch(grant) { grants.value === grant && armed() }
            }
        }
    }

    internal fun usesCarHfp(inCall: Boolean, receiver: String?, hasSco: (String) -> Boolean): Boolean =
        inCall && !receiver.isNullOrBlank() && hasSco(receiver)

    internal suspend fun withArmedMonitor(armed: () -> Boolean, monitor: suspend () -> Unit) {
        // The shell has one endpoint slot. Keep it until the previous monitor's cleanup finishes.
        monitorLock.withLock {
            if (armed()) monitor()
        }
    }

    private suspend fun monitorCall(context: Context, token: Long, rate: Int, armed: () -> Boolean,
                                    receiver: String?, bluetooth: CarHfpAudio?, shellOffer: AtomicReference<Offer?>,
                                    muteCompat: Boolean, onOfferLink: (Long, Long, Boolean?) -> Unit, log: (String) -> Unit) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val owner = Binder()
        var foreground: ForegroundCall? = null
        var callSequence = 0L
        var offerId = 0L
        var nextBindAt = 0L
        var reportedUnavailable: String? = null
        var tracingHfpEpisode = false
        var lastScoStatus: Boolean? = null
        var awaitingHfp = bluetooth != null
        var identityPolled = false
        val hfpHistory = HfpCallHistory()
        var hfpIdentityProbe: Deferred<String?>? = null
        var nextHfpIdentityProbeAt = 0L
        fun diagnosticStatus() = runCatching { SpikeShell.callAudioStatus() }.getOrNull() ?: "shell_status_unavailable"
        fun flushIdentityDiagnostics() {
            if (!identityPolled) return
            identityPolled = false
            runCatching { SpikeShell.pollCallAudioIdentity(verify = false, log) }
        }
        suspend fun awaitRouteChange() {
            if (bluetooth == null) delay(250) else bluetooth.awaitChange(250)
        }

        try {
            while (armed()) {
                val inCall = audio.mode == AudioManager.MODE_IN_CALL
                if (inCall && awaitingHfp) {
                    awaitingHfp = false
                    bluetooth?.awaitInitialState()
                    continue
                }
                val routeBeforeCheck = bluetooth?.routeGeneration
                var observedSco: Boolean? = null
                val hfp = usesCarHfp(inCall, receiver) {
                    observedSco = bluetooth?.readCallAudioState()
                    observedSco == true
                }
                if (!armed()) break
                val checkedRoute = bluetooth?.routeGeneration
                if (!hfp && checkedRoute != routeBeforeCheck) continue
                if (!inCall) {
                    hfpIdentityProbe?.cancel()
                    hfpIdentityProbe = null
                    nextHfpIdentityProbeAt = 0L
                    hfpHistory.clear()
                } else {
                    hfpIdentityProbe?.takeIf { it.isCompleted }?.let {
                        hfpHistory.observe(it.await())
                        hfpIdentityProbe = null
                    }
                }
                if (hfp || tracingHfpEpisode) {
                    if (lastScoStatus != observedSco) {
                        log(when (observedSco) {
                            true -> "CALL-AUDIO: target car SCO active; Android handles the call"
                            false -> "CALL-AUDIO: target car SCO no longer active"
                            null -> "CALL-AUDIO: target car SCO status unknown"
                        })
                    }
                    tracingHfpEpisode = inCall && observedSco != false
                    lastScoStatus = observedSco.takeIf { tracingHfpEpisode }
                }
                foreground?.let { call ->
                    val offer = call.offer
                    val generation = checkedRoute
                    if (hfp || call.routeGeneration != generation) call.returnedFromHfpPending = true
                    call.routeGeneration = generation
                    if (offer != null) {
                        if (hfp || offer.routeGeneration != generation) offer.withdraw(token)
                        val result = RustCoreBridge.nativeTakeCallAudioResult(token, offer.id)
                        if (result != 0) {
                            val status = SpikeShell.awaitCallAudioOfferStatus(token, offer.id)
                            log("CALL-AUDIO: native offer=${offer.id} result=$result ${status ?: "shell_status_unavailable"}")
                            call.rates.completeOffer(
                                result,
                                withdrawn = offer.withdrawn || offer.routeGeneration != bluetooth?.routeGeneration,
                                endpointEnd = CallAudioOfferEnd.fromStatus(status),
                            )
                            shellOffer.compareAndSet(offer, null)
                            call.offer = null
                            runCatching { SpikeShell.closeCallAudio(token, offer.id) }
                        }
                    }
                }
                if (hfp) {
                    flushIdentityDiagnostics()
                    reportedUnavailable = null
                    hfpHistory.observe(null)
                    val now = SystemClock.elapsedRealtime()
                    if (hfpIdentityProbe == null && now >= nextHfpIdentityProbeAt && ShizukuTools.isReady) {
                        nextHfpIdentityProbeAt = now + REBIND_INTERVAL_MS
                        hfpIdentityProbe = SpikeShell.probeHfpCallIdentity(stillOnHfp = {
                            bluetooth != null && bluetooth.routeGeneration == checkedRoute &&
                                bluetooth.readCallAudioState() == true && bluetooth.routeGeneration == checkedRoute &&
                                audio.mode == AudioManager.MODE_IN_CALL && armed()
                        }, log = log)
                    }
                    awaitRouteChange()
                    continue
                }
                val shellReady = inCall && ShizukuTools.isReady
                if (!shellReady) nextBindAt = 0L
                if (!inCall) reportedUnavailable = null
                if (shellReady && !SpikeShell.isConnected() && SystemClock.elapsedRealtime() >= nextBindAt) {
                    foreground?.offer?.withdraw(token)
                    try {
                        SpikeShell.connect(context)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        log("CALL-AUDIO: call audio service bind failed ${error.javaClass.simpleName}")
                    } finally {
                        nextBindAt = SystemClock.elapsedRealtime() + REBIND_INTERVAL_MS
                    }
                }
                if (!armed()) return
                val identity = if (shellReady) {
                    identityPolled = true
                    runCatching { SpikeShell.pollCallAudioIdentity(verify = true, log) }.getOrNull()
                } else {
                    flushIdentityDiagnostics()
                    null
                }
                // A new SCO connection during the Telecom read invalidates this attempt, even
                // if that SCO connection has already ended by the time Telecom replies.
                if (bluetooth?.routeGeneration != checkedRoute) continue
                val activeOffer = foreground?.offer
                if (activeOffer != null && activeOffer.lease != identity?.lease) {
                    if (!activeOffer.withdrawn) log("CALL-AUDIO: phone call identity changed ${diagnosticStatus()}")
                    activeOffer.withdraw(token)
                    awaitRouteChange()
                    continue
                }
                if (identity != null && foreground?.retryKey != identity.retryKey) {
                    val advertisedRates = runCatching {
                        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }?.sampleRates?.toSet()
                    }.getOrNull().orEmpty()
                    foreground = ForegroundCall(identity.retryKey, CallAudioRates(rate, advertisedRates), checkedRoute, ++callSequence)
                }
                val call = foreground
                if (identity == null || call == null) {
                    if (inCall) {
                        val reason = if (shellReady) diagnosticStatus() else "shizuku_unavailable"
                        if (reportedUnavailable != reason) {
                            reportedUnavailable = reason
                            log("CALL-AUDIO: active cellular call identity unavailable $reason; keep phone call route")
                        }
                    }
                } else {
                    reportedUnavailable = null
                    if (call.offer == null && (call.rates.canOffer || call.returnedFromHfpPending)) {
                        while (armed() && audio.mode == AudioManager.MODE_IN_CALL) {
                            val routeGeneration = checkedRoute
                            fun routeAllowsStart() = armed() && audio.mode == AudioManager.MODE_IN_CALL &&
                                (bluetooth == null || bluetooth.mayStart(checkNotNull(routeGeneration)))
                            if (!routeAllowsStart()) break
                            if (call.returnedFromHfpPending) {
                                call.returnedFromHfpPending = false
                                call.rates.resumeAfterHfp()
                            }
                            if (!call.rates.canOffer) break
                            val captureRate = call.rates.currentRate
                            if (captureRate == null) {
                                call.rates.reject()
                                log("CALL-AUDIO: phone audio endpoint unavailable ${diagnosticStatus()}")
                                break
                            }
                            val offer = Offer(++offerId, identity.lease, routeGeneration)
                            val route = object : ICallAudioRoute.Stub() {
                                override fun mayStart(): Boolean {
                                    val caller = Binder.clearCallingIdentity()
                                    return try { routeAllowsStart() }
                                    finally { Binder.restoreCallingIdentity(caller) }
                                }
                            }
                            shellOffer.set(offer)
                            onOfferLink(offer.id, call.diagnosticId, hfpHistory.knownReturn(call.retryKey, observedSco))
                            try {
                                val socket = try {
                                    SpikeShell.openCallAudio(owner, token, offer.id, identity.lease, captureRate, route)
                                } catch (error: Exception) {
                                    call.rates.reject()
                                    log("CALL-AUDIO: call audio service failed ${error.javaClass.simpleName}")
                                    break
                                }
                                if (socket == null) {
                                    if (!routeAllowsStart() || SpikeShell.callAudioOpenNeedsIdentity()) break
                                    call.rates.advance()
                                    continue
                                }
                                socket.use {
                                    if (routeAllowsStart() &&
                                        RustCoreBridge.nativeOfferCallAudio(token, offer.id, captureRate, it.detachFd(), muteCompat)) {
                                        call.offer = offer
                                        log("CALL-AUDIO: phone audio offered token=$token offer=${offer.id} rate=$captureRate")
                                    }
                                }
                                break
                            } finally {
                                if (call.offer == null) {
                                    shellOffer.compareAndSet(offer, null)
                                    runCatching { SpikeShell.closeCallAudio(token, offer.id) }
                                }
                            }
                        }
                    }
                }
                awaitRouteChange()
            }
        } finally {
            hfpIdentityProbe?.cancel()
            shellOffer.set(null)
            foreground?.offer?.let { offer -> runCatching { SpikeShell.closeCallAudio(token, offer.id) } }
            flushIdentityDiagnostics()
        }
    }
}

internal class HfpCallHistory {
    private var observedHfp = false
    private var confirmedCall: String? = null

    fun observe(retryKey: String?) {
        observedHfp = true
        if (retryKey != null) confirmedCall = retryKey
    }

    fun knownReturn(retryKey: String, observedSco: Boolean?): Boolean? = when {
        confirmedCall == retryKey -> true
        observedHfp || observedSco != false -> null
        else -> false
    }

    fun clear() {
        observedHfp = false
        confirmedCall = null
    }
}

internal class CallAudioRates(preferred: Int, advertised: Set<Int> = emptySet()) {
    // App and shell device inventories can differ. The shell still validates every endpoint.
    private val rates = listOf(preferred, 16_000, 24_000, 48_000, 44_100).distinct()
        .sortedBy { it !in advertised }
    private var index = 0
    private var retriedStream = false
    private var retriedAfterHfp = false
    var canOffer = true
        private set

    val currentRate: Int? get() = rates.getOrNull(index)

    fun advance() { index++ }

    fun reject() { canOffer = false }

    fun completeOffer(result: Int, withdrawn: Boolean, endpointEnd: CallAudioOfferEnd = CallAudioOfferEnd.OTHER) {
        when {
            result == OFFER_REJECTED -> reject()
            withdrawn || endpointEnd == CallAudioOfferEnd.WITHDRAWN -> return
            result == OFFER_WITHDRAWN || endpointEnd == CallAudioOfferEnd.IDENTITY_UNCONFIRMED ->
                canOffer = retry(RETRY_STREAM)
            else -> canOffer = retry(result)
        }
    }

    fun resumeAfterHfp() {
        if ((!canOffer || currentRate == null) && retryAfterHfp()) canOffer = true
    }

    fun retryAfterHfp(): Boolean {
        if (retriedAfterHfp) return false
        retriedAfterHfp = true
        index = 0
        retriedStream = false
        return true
    }

    fun retry(reason: Int): Boolean = when (reason) {
        RETRY_STREAM -> if (retriedStream) false else {
            retriedStream = true
            currentRate != null
        }
        RETRY_NEXT_RATE -> {
            advance()
            currentRate != null
        }
        else -> false
    }

    private companion object {
        const val RETRY_STREAM = 1
        const val RETRY_NEXT_RATE = 2
        // Keep these in sync with OfferResult in call_audio.rs.
        const val OFFER_REJECTED = 3
        const val OFFER_WITHDRAWN = 4
    }
}
