package io.github.hypercar.iap2

import android.content.ContentResolver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal data class Iap2Communications(
    val signal: Int? = null,
    val registration: Int? = null,
    val airplane: Boolean? = null,
    val carrier: String? = null,
    val microphoneMuted: Boolean? = null,
    val cellularSupported: Boolean? = null,
    val telephonyEnabled: Boolean? = null,
    val currentCallCount: Int? = null,
    val callActions: Map<Int, Boolean> = emptyMap(),
)

internal object Iap2CommunicationsSource {
    private val simChanges = AtomicLong()
    val simRevision get() = simChanges.get()
    @Volatile private var lastVoiceSim: Int? = null
    @Volatile private var settings: ContentResolver? = null
    @Volatile private var telephonyManager: TelephonyManager? = null
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var packageManager: PackageManager? = null
    @Volatile private var application: Context? = null

    fun init(context: Context) {
        val app = context.applicationContext
        application = app
        settings = app.contentResolver
        telephonyManager = app.getSystemService(TelephonyManager::class.java)
        audioManager = app.getSystemService(AudioManager::class.java)
        packageManager = app.packageManager
        runCatching {
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { simChanges.incrementAndGet() }
            }, IntentFilter().apply {
                addAction("android.intent.action.SIM_STATE_CHANGED")
                addAction("android.intent.action.ACTION_DEFAULT_VOICE_SUBSCRIPTION_CHANGED")
                addAction(SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED)
            }, ContextCompat.RECEIVER_EXPORTED)
        }
    }

    @Synchronized private fun confirmSim(id: Int, observedRevision: Long): Boolean {
        if (observedRevision != simRevision) return false
        val previous = lastVoiceSim
        lastVoiceSim = id
        if (previous != null && previous != id) simChanges.incrementAndGet()
        return previous == null || previous == id
    }

    @Suppress("DEPRECATION", "MissingPermission")
    fun snapshot(
        requested: Set<Int>,
        detailedCalls: Boolean = false,
        reportCellularRadio: Boolean = false,
    ): Iap2Communications {
        val airplane = if (2 in requested) runCatching {
            settings?.let { Settings.Global.getInt(it, Settings.Global.AIRPLANE_MODE_ON) != 0 }
        }.getOrNull() else null
        val muted = if (9 in requested) runCatching { audioManager?.isMicrophoneMute }.getOrNull() else null
        val context = application?.takeIf { detailedCalls && requested.any { it in callFields } }
        val callAccess = context?.let(Iap2InCallService::access)
        val calls = if (callAccess?.canManage == true) Iap2InCallService.snapshot() else null
        val cellular = if (5 in requested) runCatching {
            when {
                reportCellularRadio -> packageManager?.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
                !detailedCalls -> null
                Build.VERSION.SDK_INT >= 35 -> packageManager?.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)
                else -> telephonyManager?.isVoiceCapable
            }
        }.getOrNull() else null
        val partial = Iap2Communications(airplane = airplane, microphoneMuted = muted, cellularSupported = cellular,
            telephonyEnabled = true.takeIf { detailedCalls && 6 in requested && calls.orEmpty().any { it.service == 1 } },
            currentCallCount = if (detailedCalls && 10 in requested) calls?.countLiveCalls() else null,
            callActions = if (detailedCalls) availableCallActions(calls).filterKeys { it in requested } else emptyMap())
        val wantsNetworkState = 0 in requested || 1 in requested
        val wantsTelephony = detailedCalls && (6 in requested || 12 in requested)
        if (!wantsNetworkState && 4 !in requested && !wantsTelephony) return partial

        val telephony = telephonyManager ?: return partial
        return runCatching {
            val revision = simRevision
            val id = SubscriptionManager.getDefaultVoiceSubscriptionId()
            fun currentSim(): Boolean = SubscriptionManager.getDefaultVoiceSubscriptionId() == id &&
                confirmSim(id, revision)
            if (!SubscriptionManager.isValidSubscriptionId(id)) {
                val slots = if (wantsNetworkState) telephony.activeModemCount else 0
                val noSim = slots > 0 && (0 until slots).all { telephony.getSimState(it) == TelephonyManager.SIM_STATE_ABSENT }
                val current = currentSim()
                return@runCatching if (noSim && current) {
                    partial.copy(signal = 0, registration = 1)
                } else partial
            }
            val voice = telephony.createForSubscriptionId(id)
            val operator = voice.networkOperator
            val registered = operator.length in 5..6 && operator.all { it in '0'..'9' }
            if (!registered && wantsNetworkState) {
                val slot = SubscriptionManager.getSlotIndex(id)
                if (slot >= 0 && telephony.getSimState(slot) == TelephonyManager.SIM_STATE_ABSENT &&
                    voice.networkOperator == operator && currentSim()) {
                    return@runCatching partial.copy(signal = 0, registration = 1)
                }
            }
            val signal = if (0 in requested && registered) runCatching { voice.signalStrength?.level }.getOrNull() else null
            // MGU uses 1 for unregistered, 4 for registered and 5 for roaming.
            // An empty operator alone cannot distinguish lost service from unavailable information.
            val registration = if (1 in requested && registered) runCatching {
                if (voice.isNetworkRoaming) 5 else 4
            }.getOrNull() else null
            val carrier = if (4 in requested && registered) runCatching { voice.networkOperatorName }.getOrNull() else null
            if (voice.networkOperator != operator || !currentSim()) {
                return@runCatching partial
            }
            val enabled = if (wantsTelephony) runCatching {
                true.takeIf { voice.serviceState?.state == ServiceState.STATE_IN_SERVICE }
            }.getOrNull() else null
            if (!currentSim()) return@runCatching partial
            val dialAvailable = if (12 in requested && enabled == true && callAccess?.canDial == true) {
                runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall == false }.getOrDefault(false)
            } else false
            partial.copy(signal = signal, registration = registration, carrier = carrier,
                telephonyEnabled = partial.telephonyEnabled ?: enabled?.takeIf { 6 in requested },
                callActions = partial.callActions + if (detailedCalls && 12 in requested) mapOf(12 to dialAvailable) else emptyMap())
        }.getOrElse { partial }
    }

    internal val callFields = setOf(6, 10, 12, 14, 15, 17)

    internal fun availableCallActions(calls: List<Iap2CallReport>?): Map<Int, Boolean> {
        val live = calls?.filter { it.state != Iap2CallState.DISCONNECTED } ?: return emptyMap()
        val activeCanHold = live.singleOrNull { it.state == Iap2CallState.ACTIVE }?.canHold == true
        return mapOf(
            14 to (live.size == 2 && activeCanHold && live.any { it.state == Iap2CallState.RINGING }),
            15 to (live.size == 2 && activeCanHold && live.any { it.state == Iap2CallState.HELD && it.canHold }),
            17 to (live.size == 1 && activeCanHold),
        )
    }
}

/** The protocol worker only reads the last sample or requests background work. */
internal class Iap2CommunicationsSampler(
    private val read: (Set<Int>) -> Iap2Communications = { Iap2CommunicationsSource.snapshot(it) },
    private val submit: (Runnable) -> Unit = worker::execute,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val simRevision: () -> Long = { Iap2CommunicationsSource.simRevision },
) {
    internal class Sample(val validUntil: Long, val simRevision: Long?, val values: Iap2Communications)

    private var fields = emptySet<Int>()
    private var generation = 0L
    private var inFlight = false
    @Volatile private var sample: Sample? = null
    private var nextReadAt = 0L

    @Synchronized fun reset() {
        generation++
        inFlight = false
        fields = emptySet()
        sample = null
        nextReadAt = 0L
    }

    fun snapshot(requested: Set<Int>): Iap2Communications = snapshotForReply(requested)?.values ?: Iap2Communications()

    fun isCurrent(candidate: Sample): Boolean = sample === candidate && clock() < candidate.validUntil &&
        (candidate.simRevision == null || simRevision() == candidate.simRevision) &&
        (candidate.values.currentCallCount == null ||
            Iap2InCallService.snapshot()?.countLiveCalls() == candidate.values.currentCallCount) &&
        candidate.values.callActions.all { (id, available) ->
            id == 12 || Iap2CommunicationsSource.availableCallActions(Iap2InCallService.snapshot())[id] == available
        }

    @Synchronized fun snapshotForReply(requested: Set<Int>): Sample? {
        val live = requested.intersect(liveFields)
        if (live != fields) {
            reset()
            fields = live
        }
        if (live.isEmpty()) return null
        val now = clock()
        val sim = if (live.any { it in simFields }) simRevision() else null
        if (sample?.let { it.simRevision != sim } == true) {
            sample = null
            nextReadAt = 0L
        }
        if (sample?.let { !isCurrent(it) } == true) nextReadAt = 0L
        if (!inFlight && now >= nextReadAt) {
            val current = generation
            inFlight = true
            nextReadAt = now + SAMPLE_INTERVAL_MILLIS
            try {
                submit(Runnable {
                    if (synchronized(this) { generation != current }) return@Runnable
                    val startedAt = clock()
                    val value = runCatching { read(live) }.getOrNull()
                    synchronized(this) {
                        if (generation == current) {
                            inFlight = false
                            if (sim == null || sim == simRevision()) {
                                sample = value?.let { Sample(startedAt + MAX_SAMPLE_AGE_MILLIS, sim, it) }
                            } else nextReadAt = 0L
                        }
                    }
                })
            } catch (_: RejectedExecutionException) {
                inFlight = false
                nextReadAt = now + CACHE_POLL_MILLIS
            }
        }
        return sample?.takeIf(::isCurrent)
    }

    companion object {
        val liveFields = setOf(0, 1, 2, 4, 5, 6, 9, 10, 12, 14, 15, 17)
        val simFields = setOf(0, 1, 4, 6, 12)
        const val CACHE_POLL_MILLIS = 100L
        private const val SAMPLE_INTERVAL_MILLIS = 2_000L
        private const val MAX_SAMPLE_AGE_MILLIS = 4_000L
        private val worker = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "iap2-communications").apply { isDaemon = true }
        }
    }
}

internal fun List<Iap2CallReport>.countLiveCalls() = count { it.state != Iap2CallState.DISCONNECTED }.coerceAtMost(255)
