package io.github.hypercar.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.hypercar.iap2.Iap2CallSample
import io.github.hypercar.iap2.Iap2CallStateSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Read-only diagnostics, independent of AirPlay call-audio enablement and SCO routing. */
internal class CarHfpTimeline(private val scope: CoroutineScope, private val log: (String) -> Unit,
    private val logSample: (String) -> Boolean) {
    private val active = AtomicReference<Round?>()

    fun start(context: Context, attempt: Long, engine: Long, receiver: String?, bridgeEnabled: Boolean,
        receiverCurrent: () -> Boolean): Round {
        val round = Round(context.applicationContext, attempt, engine, receiver, receiverCurrent)
        active.getAndSet(round)?.close()
        round.start(bridgeEnabled)
        return round
    }

    fun retire(engine: Long) {
        val round = active.get() ?: return
        if (round.engine == engine && active.compareAndSet(round, null)) round.close()
    }
    fun forEngine(engine: Long) = active.get()?.takeIf { it.engine == engine }

    fun iap2CallState(id: Long, state: String) {
        active.get()?.takeIf { it.iap2Id == id }?.callState("iap2_4155", state)
    }

    private data class Checkpoint(val reason: String, val eventAt: Long)

    inner class Round(
        private val context: Context, private val attempt: Long, val engine: Long, private val receiver: String?,
        private val receiverCurrent: () -> Boolean,
    ) : BluetoothProfile.ServiceListener {
        private val checkpoints = Channel<Checkpoint>(12)
        private val lock = Any()
        @Volatile private var adapter: BluetoothAdapter? = null
        private val droppedSamples = AtomicInteger()
        private val routeRevision = AtomicLong()
        private val iap2CallStatus = AtomicReference<String?>()
        private val phoneStatus = AtomicReference<String?>()
        private val offers = linkedMapOf<Pair<Long, Long>, String>()
        private var headset: BluetoothHeadset? = null
        private var available = false
        private var closed = false
        private var registered = false
        private val broadcasts = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isInitialStickyBroadcast && isCurrent()) broadcast(intent, now())
            }
        }
        @Volatile var iap2Id: Long? = null
            private set

        fun start(bridgeEnabled: Boolean) {
            emit("begin", now(), "peer_known=${receiver != null} broadcast_coverage=unknown airplay_call_bridge=$bridgeEnabled")
            scope.launch {
                if (!isCurrent()) return@launch
                val watching = registerBroadcasts()
                val phonePermission = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                    PackageManager.PERMISSION_GRANTED
                emit("phone_state_access", now(), "permission=$phonePermission")
                if (!phonePermission || !watching) watchReadOnlyCallState()
                checkpoint("start", now())
                if (receiver != null) {
                    val requested = runCatching {
                        adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                        if (!isCurrent()) return@launch
                        adapter?.getProfileProxy(context, this@Round, BluetoothProfile.HEADSET) == true
                    }.getOrDefault(false)
                    if (!requested) emit("headset_proxy", now(), "state=unavailable")
                }
                for (request in checkpoints) {
                    if (!isCurrent()) break
                    snapshot(request)
                }
            }
        }

        private fun registerBroadcasts(): Boolean {
            val installed = runCatching {
                ContextCompat.registerReceiver(context, broadcasts, IntentFilter().apply {
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
                }, ContextCompat.RECEIVER_EXPORTED)
            }.isSuccess
            val watching = synchronized(lock) {
                registered = installed && !closed
                registered
            }
            if (installed && !watching) runCatching { context.unregisterReceiver(broadcasts) }
            emit("broadcast_coverage", now(), "state=${if (watching) "registered" else "unknown"}")
            return watching
        }

        private fun watchReadOnlyCallState() = scope.launch {
            val source = Iap2CallStateSource()
            val audio = context.getSystemService(AudioManager::class.java)
            var lastEvidence: Pair<String, String>? = null
            try {
                source.setSubscribed(true)
                while (isCurrent()) {
                    val sampled = source.snapshot() as? Iap2CallSample.Known
                    val mode = if (sampled == null) runCatching { audio?.mode }.getOrNull() else null
                    val evidence = when {
                        sampled != null -> "telephony_registry" to sampled.state.name
                        mode == AudioManager.MODE_RINGTONE -> "audio_mode" to "RINGTONE"
                        mode == AudioManager.MODE_IN_CALL -> "audio_mode" to "IN_CALL"
                        else -> "read_only" to "unknown"
                    }
                    if (lastEvidence != evidence) {
                        lastEvidence = evidence
                        val at = sampled?.startedAt ?: now()
                        emit("call_state", at, "source=${evidence.first} state=${evidence.second}")
                        if (evidence.second != "unknown") checkpoint("readonly_call_state", at)
                    }
                    delay(500)
                }
            } finally {
                source.setSubscribed(false)
            }
        }

        fun bindIap2(id: Long) {
            iap2Id = id
            emit("wifi_iap2_started", now())
        }

        fun nativeLine(line: String) {
            val event = nativeEvent(line) ?: return
            if (event == "wifi_iap2_ready") {
                val readyId = value(line, "iap")?.toLongOrNull() ?: return
                if (readyId != iap2Id) return
            }
            val measuredAt = value(line, "mono_ms")?.toLongOrNull()
            val at = measuredAt ?: now()
            val detail = when {
                line.startsWith("HFP-NATIVE: ") -> line.substringAfter("mono_ms=").substringAfter(' ', "")
                event == "disable_bluetooth_reply" -> line.substringAfter("disableBluetooth ")
                event.startsWith("airplay_") -> offerDetails(line)
                else -> ""
            }
            val source = if (measuredAt != null) "native_boundary" else "native_log"
            emit(event, at, "source=$source $detail".trimEnd())
            if (event == "disable_bluetooth_written" || event == "wifi_iap2_ready") checkpoint(event, at)
        }

        fun linkOffer(token: Long, offer: Long, call: Long, knownHfpReturn: Boolean?) {
            val detail = "call=$call known_hfp_return=${knownHfpReturn ?: "unknown"}"
            synchronized(offers) {
                offers[token to offer] = detail
                if (offers.size > 16) offers.remove(offers.keys.first())
            }
            emit("airplay_offer_link", now(), "token=$token offer=$offer $detail")
        }

        private fun offerDetails(line: String): String {
            val token = value(line, "token")?.toLongOrNull()
            val offer = value(line, "offer")?.toLongOrNull()
            val stream = value(line, "stream")?.toLongOrNull()
            val linked = if (token != null && offer != null) synchronized(offers) { offers[token to offer] } else null
            return "token=${token ?: "-"} offer=${offer ?: "-"} stream=${stream ?: "-"} ${linked ?: "call=unknown"}"
        }

        fun bridgeLine(line: String, token: Long) {
            val event = bridgeEvent(line) ?: return
            val at = now()
            val details = if (event == "airplay_call_offered") offerDetails(line)
                else "token=$token"
            emit(event, at, details)
            checkpoint(event, at)
        }

        fun callState(source: String, state: String, at: Long = now()) {
            val last = if (source == "iap2_4155") iap2CallStatus else phoneStatus
            if (last.getAndSet(state) == state) return
            emit("call_state", at, "source=$source state=$state")
            if (state == "RINGING" || state == "OFFHOOK" || state == "ACTIVE") checkpoint("call_$state", at)
        }

        fun broadcast(intent: Intent, at: Long) {
            if (intent.action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (state == "RINGING" || state == "OFFHOOK" || state == "IDLE") callState("android", state, at)
                return
            }
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return
            if (receiver == null || !receiver.equals(runCatching { device.address }.getOrNull(), ignoreCase = true)) return
            routeRevision.incrementAndGet()
            val current = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            val previous = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
            when (intent.action) {
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ->
                    emit("hfp_profile", at, "source=broadcast previous=${profileState(previous)} state=${profileState(current)}")
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED ->
                    emit("sco_audio", at, "source=broadcast previous=${scoState(previous)} state=${scoState(current)}")
                BluetoothDevice.ACTION_ACL_CONNECTED -> emit("acl", at, "state=connected")
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> emit("acl", at, "state=disconnected")
            }
        }

        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HEADSET || proxy !is BluetoothHeadset) return
            val release = synchronized(lock) {
                if (closed) proxy else headset?.takeUnless { it === proxy }.also {
                    headset = proxy
                    available = true
                }
            }
            routeRevision.incrementAndGet()
            release?.let(::releaseProxy)
            if (release !== proxy) checkpoint("headset_proxy_ready", now())
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HEADSET) return
            synchronized(lock) { available = false }
            routeRevision.incrementAndGet()
            emit("headset_proxy", now(), "state=lost")
        }

        fun close() {
            val at = now()
            checkpoints.close()
            val (proxy, unregister) = synchronized(lock) {
                closed = true
                (headset to registered).also {
                    headset = null
                    registered = false
                }
            }
            proxy?.let(::releaseProxy)
            if (unregister) scope.launch { runCatching { context.unregisterReceiver(broadcasts) } }
            log("HFP-TIMELINE: attempt=$attempt engine=$engine iap=${iap2Id ?: "-"} mono_ms=$at event=end")
        }

        private fun releaseProxy(proxy: BluetoothHeadset) {
            scope.launch { runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) } }
        }

        private fun checkpoint(reason: String, at: Long) {
            if (isCurrent() && checkpoints.trySend(Checkpoint(reason, at)).isFailure) {
                if (droppedSamples.getAndIncrement() == 0) {
                    emit("profile_snapshot", now(), "reason=queue_full coverage=unknown")
                }
            }
        }

        @Suppress("MissingPermission") // The diagnostic reports denied or unavailable profile reads as unknown.
        private fun snapshot(request: Checkpoint) {
            val proxy = synchronized(lock) { headset.takeIf { available } }
            val at = now()
            val revision = routeRevision.get()
            val reading = runCatching {
                val device = receiver?.let { adapter?.getRemoteDevice(it) }
                if (device == null || proxy == null || adapter?.isEnabled != true ||
                    !sampleFresh(request.eventAt, at)) null else {
                    val profile = proxy.getConnectionState(device)
                    val sco = proxy.isAudioConnected(device)
                    if ((!sco || profile == BluetoothProfile.STATE_CONNECTED) &&
                        profile == proxy.getConnectionState(device) && sco == proxy.isAudioConnected(device) &&
                        synchronized(lock) { available && headset === proxy } &&
                        routeRevision.get() == revision && sampleFresh(request.eventAt, now())) {
                        "profile_reported=${profileState(profile)} sco=${if (sco) "connected" else "not_connected_reported"}"
                    } else null
                }
            }.getOrNull()
            val dropped = droppedSamples.getAndSet(0)
            val detail = "reason=${request.reason} trigger_mono_ms=${request.eventAt} " +
                (if (reading != null && dropped == 0) reading else "profile_reported=unknown sco=unknown") +
                " dropped_samples=$dropped"
            if (!isCurrent()) return
            if (reading == null || dropped != 0) emit("profile_snapshot", at, detail)
            else if (!logSample(line("profile_snapshot", at, detail))) {
                emit("profile_snapshot", at, "reason=${request.reason} profile_reported=unknown sco=unknown dropped_sample=true")
            }
        }

        private fun emit(event: String, at: Long, detail: String = "") {
            if (!isCurrent()) return
            log(line(event, at, detail))
        }

        private fun isCurrent(): Boolean = active.get() === this && receiverCurrent()

        private fun line(event: String, at: Long, detail: String) =
            "HFP-TIMELINE: attempt=$attempt engine=$engine iap=${iap2Id ?: "-"} mono_ms=$at event=$event $detail".trimEnd()
    }

    companion object {
        internal fun bridgeEvent(line: String): String? = when {
            line.startsWith("CALL-AUDIO: target car SCO active;") -> "hfp_route_selected"
            line == "CALL-AUDIO: target car SCO no longer active" -> "hfp_route_released"
            line == "CALL-AUDIO: target car SCO status unknown" -> "hfp_route_unknown"
            line.startsWith("CALL-AUDIO: phone audio offered ") -> "airplay_call_offered"
            else -> null
        }

        private fun now() = System.nanoTime() / 1_000_000L

        internal fun nativeEvent(line: String): String? = when {
            line.startsWith("HFP-NATIVE: disable_bluetooth_written ") -> "disable_bluetooth_written"
            line.startsWith("HFP-NATIVE: wifi_iap2_ready ") -> "wifi_iap2_ready"
            line.startsWith("HANDOFF: MGU disableBluetooth rtsp_status=") ||
                line.startsWith("HANDOFF: disableBluetooth rtsp_status=") -> "disable_bluetooth_reply"
            line.startsWith("HANDOFF: MGU disableBluetooth failed:") ||
                line.startsWith("HANDOFF: disableBluetooth failed:") -> "disable_bluetooth_failed"
            line.startsWith("CALL-AUDIO: telephony SETUP ready ") -> "airplay_call_setup"
            line.startsWith("CALL-AUDIO: car confirmed telephony downlink RTP ") -> "airplay_car_confirmed_audio"
            line.startsWith("CALL-AUDIO: telephony cleanup complete ") -> "airplay_call_closed"
            else -> null
        }

        private fun value(line: String, key: String): String? =
            line.substringAfter(" $key=", "").substringBefore(' ').takeIf { it.isNotEmpty() }

        internal fun sampleFresh(trigger: Long, sampled: Long): Boolean = sampled - trigger in 0L..500L

        internal fun profileState(state: Int) = when (state) {
            BluetoothProfile.STATE_CONNECTED -> "connected"
            BluetoothProfile.STATE_CONNECTING -> "connecting"
            BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
            BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
            else -> "unknown"
        }

        private fun scoState(state: Int) = when (state) {
            BluetoothHeadset.STATE_AUDIO_CONNECTED -> "connected"
            BluetoothHeadset.STATE_AUDIO_CONNECTING -> "connecting"
            BluetoothHeadset.STATE_AUDIO_DISCONNECTED -> "disconnected"
            else -> "unknown"
        }
    }
}
