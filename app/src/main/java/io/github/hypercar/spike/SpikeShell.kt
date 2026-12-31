package io.github.hypercar.spike

import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Surface
import android.view.MotionEvent
import io.github.hypercar.BuildConfig
import io.github.hypercar.carui.AmapEntry
import io.github.hypercar.carui.MapPresentation
import io.github.hypercar.carui.WechatCalls
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.WechatCallOffers
import io.github.hypercar.shizuku.ShizukuAuthorization
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import java.io.File

/**
 * SPIKE-P0：绑定 Shizuku UserService（shell 进程），在那里建 D2。
 *
 * Shizuku 绑定事务在后台执行，宿主确认后在主线程发布可用的 shell 服务。
 */
object SpikeShell {
    internal const val MEDIA_CARD_DISPLAY_NAME = "hypercar-media-card"
    internal const val OWN_DISPLAY_GROUP_FLAG = 1 shl 11
    internal const val ALWAYS_UNLOCKED_DISPLAY_FLAG = 1 shl 12
    private val acceptedDisplayFlags = Regex("^OK id=\\d+ flags=0x([0-9a-fA-F]+)\\b")

    private fun grantedCreationFlags(result: String): Int =
        acceptedDisplayFlags.find(result)?.groupValues?.get(1)?.toIntOrNull(16) ?: 0

    internal fun usedAlwaysUnlockedDisplayFlag(result: String): Boolean =
        grantedCreationFlags(result) and ALWAYS_UNLOCKED_DISPLAY_FLAG != 0

    internal fun hasHomeDisplayIsolation(result: String): Boolean =
        grantedCreationFlags(result) and (OWN_DISPLAY_GROUP_FLAG or ALWAYS_UNLOCKED_DISPLAY_FLAG) != 0

    @Volatile
    private var service: ISpikeShell? = null
    @Volatile private var serviceBroker: IBinder? = null

    @Volatile private var binding: UserServiceBinding? = null
    @Volatile private var serviceDeath: Pair<IBinder, IBinder.DeathRecipient>? = null
    private var outputJournalDelivery: OutputJournalDelivery? = null
    private val outputJournalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindMutex = Mutex()
    private val bindingState = Any()
    private val bindingRpcs = UserServiceBindings()
    private val mapRpcs = UserServiceBindings()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val wifiProbeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    @OptIn(ExperimentalCoroutinesApi::class)
    private val callAudioProbeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    @OptIn(ExperimentalCoroutinesApi::class)
    private val callRetirementScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val callOffers = CallAudioOfferSlot { cleanup -> callRetirementScope.launch { cleanup() } }
    @OptIn(ExperimentalCoroutinesApi::class)
    private val hfpIdentityProbeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private data class CallDiagnosticBinding(val binder: IBinder, val delivery: CallAudioDiagnosticDelivery)
    private val callDiagnosticBindingLock = Any()
    private var callDiagnosticBinding: CallDiagnosticBinding? = null
    private val processHost = Binder()
    private val hostProbeLock = Any()
    private var hostProbe: Pair<IBinder, Deferred<Boolean>>? = null
    private val displayOwner = Binder()
    @Volatile var isBinding: Boolean = false
        private set

    private data class ConnectedBinding(val ticket: UserServiceBinding, val service: ISpikeShell, val broker: IBinder)

    private fun currentBinding(): ConnectedBinding? = synchronized(bindingState) {
        val ticket = binding ?: return null
        val bound = service ?: return null
        val broker = serviceBroker ?: return null
        val binder = bound.asBinder()
        if (serviceDeath?.first != binder || !binder.isBinderAlive || !broker.isBinderAlive || broker != Shizuku.getBinder())
            return null
        ConnectedBinding(ticket, bound, broker)
    }

    internal fun shortVideoService(): ISpikeShell? = currentBinding()?.service
    internal val userServiceBinder: IBinder? get() = currentBinding()?.service?.asBinder()

    fun isConnected(): Boolean = userServiceBinder != null

    // null only before dispatch. Once the transaction starts, losing its reply
    // must not cause a second seek through the app's MediaController.
    internal fun seekAppleMusic(token: android.media.session.MediaSession.Token, mediaId: String,
                                positionMs: Long, current: () -> Boolean): Boolean? {
        val grant = ShizukuTools.currentGrant ?: return null
        val bound = currentBinding() ?: return null
        val admission = object : IPlaybackMediaRefreshAdmission.Stub() {
            override fun isCurrent() = current() && ShizukuTools.currentGrant === grant &&
                currentBinding() == bound
        }
        if (!admission.isCurrent()) return false
        return bound.service.seekAppleMusic(token, mediaId, positionMs, admission)
    }

    internal fun divertedPlaybackCounts(strict: Boolean): IntArray? {
        val bound = currentBinding() ?: return null
        return runCatching {
            if (strict) bound.service.corsairDivertedPlaybackCounts() else bound.service.divertedPlaybackCounts()
        }.getOrNull()
            ?.takeIf { currentBinding()?.service === bound.service }
    }

    fun startAudioCapture(owner: IBinder): android.os.ParcelFileDescriptor? = service?.startAudioCapture(owner)
    fun startSplitAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? =
        service?.startSplitAudioCapture(owner, navigationUid)
    fun startTimedAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? =
        service?.startTimedAudioCapture(owner, navigationUid)
    // Keep watch registration off the cellular monitor thread. The broker may only
    // acknowledge attachCallAudioBroker after connect() has returned.
    // A rebind may reuse both Binder proxies. Pin this registration as well as the
    // binding ticket. The callback runs under the route lock and must not take bindingState.
    private fun carPlusWechatBinding(grant: ShizukuAuthorization.Grant): Pair<ISpikeShell, () -> Boolean>? =
        synchronized(bindingState) {
            val snapshot = currentBinding() ?: return null
            val registration = serviceDeath ?: return null
            // Do not adopt a newer grant between the loop check and registering the watcher.
            if (ShizukuTools.currentGrant !== grant || grant.binder !== snapshot.broker) return null
            outputJournalDelivery?.request()
            snapshot.service to {
                binding === snapshot.ticket && service === snapshot.service && serviceBroker === snapshot.broker &&
                    registration.first.isBinderAlive && ShizukuTools.currentGrant === grant &&
                    serviceDeath === registration
            }
        }

    internal suspend fun watchCarPlusWechat(context: Context, token: Long, grant: ShizukuAuthorization.Grant,
                                           current: () -> Boolean, log: (String) -> Unit, phoneIdle: () -> Boolean) {
        if (runCatching { context.packageManager.getApplicationInfo(WechatCalls.PACKAGE, 0) }.isFailure) {
            log("WECHAT-AUDIO: Car+ package unavailable")
            return
        }
        var failures = 0
        while (current() && ShizukuTools.isReady) {
            try {
                if (!isConnected()) connect(context, reuseConnected = true, current = current)
                if (!current()) return
                val connection = carPlusWechatBinding(grant)
                val offer = connection?.let { WechatCallOffers.carPlusOffer(token, it.second, phoneIdle) }
                if (connection != null && offer != null) {
                    val (bound, registered) = connection
                    val owner = Binder()
                    try {
                        if (bound.watchCarPlusWechat(owner, token, offer)) {
                            failures = 0
                            log("WECHAT-AUDIO: Car+ listener ready")
                            while (current() && registered() && ShizukuTools.isReady) delay(1000)
                            log("WECHAT-AUDIO: Car+ listener retired")
                        }
                    } finally {
                        offer.close()
                        runCatching { bound.stopCarPlusWechat(owner) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (failures == 0) log("WECHAT-AUDIO: Car+ listener failed ${e.javaClass.simpleName}")
            }
            if (!current()) break
            if (++failures >= 4) {
                log("WECHAT-AUDIO: Car+ listener unavailable, keep handset audio")
                break
            }
            delay(500L * failures)
        }
    }

    internal fun matchesCarPlusWechat(token: Long, attempt: Long) =
        currentBinding()?.service?.matchesCarPlusWechat(token, attempt) == true

    internal fun endCarPlusWechat(token: Long, attempt: Long, guard: IWechatClickGuard) =
        currentBinding()?.service?.endCarPlusWechat(token, attempt, guard) == true

    internal fun startWechatSplitCapture(owner: IBinder, navUid: Int, wxUid: Int, offer: IWechatAudioOffer) =
        requestOutputJournal()?.startWechatSplitCapture(owner, navUid, wxUid, offer)
    internal fun findWechatVoiceWindow(caller: String): Boolean =
        currentBinding()?.service?.findWechatVoiceWindow(caller) == true

    internal fun clickWechatVoiceButton(caller: String, answer: Boolean, guard: IWechatClickGuard) =
        currentBinding()?.service?.clickWechatVoiceButton(caller, answer, guard) == true

    /** Synchronous and optional. Never bind or request permission for a guidance read. */
    internal fun readBaiduGuidance(displayId: Int, current: () -> Boolean = { true }): String? {
        if (displayId <= 0 || android.os.Looper.myLooper() == android.os.Looper.getMainLooper() ||
            WechatCalls.notice.value != null || !current()) return null
        val bound = currentBinding() ?: return null
        val grant = ShizukuTools.currentGrant?.takeIf { it.binder === bound.broker } ?: return null
        fun valid() = WechatCalls.notice.value == null && currentBinding() == bound &&
            ShizukuTools.currentGrant === grant && current()
        if (ShizukuTools.verifyGrant() !== grant || !valid()) return null
        return runCatching { bound.service.readBaiduGuidance(displayOwner, displayId) }.getOrNull()
            ?.takeIf { valid() && ShizukuTools.verifyGrant() === grant && valid() }
    }

    internal fun setWechatIncoming(owner: IBinder, incoming: Boolean) {
        service?.setWechatIncoming(owner, incoming)
    }
    fun stopAudioCapture() { service?.stopAudioCapture() }
    fun requestPlaybackMediaRefresh(owner: IBinder, admission: IPlaybackMediaRefreshAdmission): Boolean =
        service?.requestPlaybackMediaRefresh(owner, admission) == true
    internal fun pollCallAudioIdentity(verify: Boolean, log: (String) -> Unit): CallAudioBridgeIdentity? {
        val bound = (if (verify) requestOutputJournal() else service) ?: return null
        return pollCallAudioIdentity(bound, verify, log)
    }

    internal fun probeHfpCallIdentity(stillOnHfp: () -> Boolean, log: (String) -> Unit): Deferred<String?>? {
        val bound = currentBinding()?.service ?: return null
        return hfpIdentityProbeScope.async {
            if (service !== bound || !stillOnHfp()) return@async null
            val call = runCatching { pollCallAudioIdentity(bound, verify = true, log) }.getOrNull()
            call?.retryKey?.takeIf { service === bound && stillOnHfp() }
        }
    }

    private fun pollCallAudioIdentity(bound: ISpikeShell, verify: Boolean, log: (String) -> Unit): CallAudioBridgeIdentity? {
        val delivery = synchronized(callDiagnosticBindingLock) {
            if (service !== bound) return null
            val binder = bound.asBinder()
            val current = callDiagnosticBinding?.takeIf { it.binder == binder }
                ?: CallDiagnosticBinding(binder, CallAudioDiagnosticDelivery()).also { callDiagnosticBinding = it }
            current.delivery
        }
        val snapshot = bound.pollCallAudioIdentity(verify, delivery.publishedThrough) ?: return null
        if (service !== bound || snapshot.size < 3) return null
        val firstSequence = snapshot[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        delivery.publish(CallAudioDiagnosticBatch(firstSequence, snapshot.drop(3))) { log("CALL-AUDIO: $it") }
        if (service !== bound || snapshot[0].isEmpty() || snapshot[1].isEmpty()) return null
        return CallAudioBridgeIdentity(snapshot[0], snapshot[1])
    }

    internal suspend fun flushCallAudioDiagnosticsForExport(log: (String) -> Unit) {
        val bound = service ?: return
        val read = callAudioProbeScope.async {
            runCatching { pollCallAudioIdentity(bound, verify = false, log) }
        }
        try { withTimeoutOrNull(500L) { read.await() } }
        finally { read.cancel() }
    }

    // Rebinding can reuse the same Binder. Pin its registration before reading
    // the lease, and keep the original remote for teardown even after disconnect().
    internal fun callAudioBinding(): CallAudioBinding? = synchronized(bindingState) {
        val snapshot = currentBinding() ?: return null
        val registration = serviceDeath ?: return null
        val grant = ShizukuTools.currentGrant?.takeIf { it.binder === snapshot.broker } ?: return null
        CallAudioBinding(snapshot.service, registration.first) {
            // The route callback must never enter bindingState.
            binding === snapshot.ticket && service === snapshot.service && serviceBroker === snapshot.broker &&
                registration.first.isBinderAlive && snapshot.broker.isBinderAlive &&
                ShizukuTools.currentGrant === grant && serviceDeath === registration
        }
    }

    fun callAudioStatus(): String? = service?.callAudioStatus()
    fun callAudioStatus(token: Long, offer: Long): String? {
        val binding = callOffers.owner(token, offer) ?: return null
        if (!binding.current()) return null
        return binding.service.callAudioStatus()?.takeIf { binding.current() }
    }

    suspend fun awaitCallAudioOfferStatus(token: Long, offer: Long): String? {
        val bound = callOffers.owner(token, offer) ?: return null
        if (!bound.current()) return null
        // Bound outstanding Binder reads while leaving room for a replacement service.
        val read = callAudioProbeScope.async {
            while (bound.current()) {
                val status = runCatching { bound.readStatus(token, offer) }.getOrElse { return@async null }
                if (status != null) return@async status
                delay(100L)
            }
            null
        }
        return try { withTimeoutOrNull(500L) { read.await() }?.takeIf { bound.current() } }
        finally { read.cancel() }
    }
    fun callAudioOpenNeedsIdentity(token: Long, offer: Long): Boolean {
        val bound = callOffers.owner(token, offer) ?: return true
        if (!bound.current()) return true
        val status = runCatching { callAudioStatus(token, offer) }.getOrNull()
        return !bound.current() || status?.endsWith(" endpoint=${ShellCallAudio.OPEN_IDENTITY_UNCONFIRMED}") == true
    }

    internal fun openCallAudio(expected: CallAudioBinding, owner: IBinder, token: Long, offer: Long, callId: String, rate: Int,
                               route: ICallAudioRoute): android.os.ParcelFileDescriptor? {
        if (!callOffers.attach(token, offer, expected)) return null
        return requestOutputJournal()?.takeIf { it === expected.service && expected.current() }
            ?.openCallAudio(owner, token, offer, callId, rate, route)
    }
    fun closeCallAudio(token: Long, offer: Long) = callOffers.close(token, offer)
    fun revokeCallAudio(token: Long, offer: Long) = callOffers.revoke(token, offer)
    fun audioCaptureStatus(): String = service?.audioCaptureStatus() ?: "shell disconnected"
    fun startBluetoothDiscoverable(owner: IBinder, token: String, seconds: Int): String =
        call("startBluetoothDiscoverable") { it.startBluetoothDiscoverable(owner, token, seconds) }
    fun stopBluetoothDiscoverable(token: String): String =
        call("stopBluetoothDiscoverable") { it.stopBluetoothDiscoverable(token) }

    fun renewBluetoothDiscoverable(token: String): String =
        call("renewBluetoothDiscoverable") { it.renewBluetoothDiscoverable(token) }
    fun startWifiSelection(owner: IBinder, token: String, ssid: String, bssid: String, uid: Int, protocolFrequency: Int): String =
        call("startWifiSelection") { it.startWifiSelection(owner, token, ssid, bssid, uid, protocolFrequency) }
    fun stopWifiSelection(token: String): String =
        call("stopWifiSelection") { it.stopWifiSelection(token) }

    suspend fun hasSavedWifiWithAutojoin(ssid: String, remainingMs: Long): Boolean? =
        readWifiState(remainingMs.coerceAtMost(200L)) { it.hasSavedWifiWithAutojoin(ssid) }

    suspend fun isWifiStationJoiningOrConnected(ssid: String): Boolean =
        readWifiState(200L) { it.isWifiStationJoiningOrConnected(ssid) } == true

    suspend fun isWifiSelectionAwaitingChoice(token: String): Boolean =
        readWifiState(200L) { it.isWifiSelectionAwaitingChoice(token) } == true

    private suspend fun readWifiState(waitMs: Long, query: (ISpikeShell) -> Boolean): Boolean? {
        val bound = service ?: return null
        if (waitMs <= 0) return null
        // Binder reads cannot be interrupted. A stalled read must not hold up a new endpoint.
        val read = wifiProbeScope.async { runCatching { query(bound) }.getOrNull() }
        return try { withTimeoutOrNull(waitMs) { read.await() } }
        finally { read.cancel() }
    }

    fun updateDisplaySurface(id: Int, surface: Surface?, width: Int, height: Int, dpi: Int): String =
        call("updateDisplaySurface") { it.updateDisplaySurface(id, surface, width, height, dpi) }

    internal fun updateDisplaySurface(id: Int, surface: Surface?, width: Int, height: Int, dpi: Int, owner: IBinder): String =
        runCatching {
            val bound = currentBinding()?.service?.takeIf { it.asBinder() == owner }
                ?: return "ERR display owner changed"
            bound.updateDisplaySurface(id, surface, width, height, dpi)
        }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    fun touchEvent(displayId: Int, event: MotionEvent): String =
        call("touchEvent") { it.touchEvent(displayId, event) }

    internal fun touchMapCard(displayId: Int, event: MotionEvent, admission: IMapCardTouchAdmission, owner: IBinder?): String =
        call("touchMapCard") {
            if (displayId <= 0 || owner == null || it.asBinder() !== owner) "ERR display owner changed"
            else it.touchMapCard(displayId, event, admission)
        }

    internal fun touchProjection(expected: IBinder, id: Int, event: MotionEvent, media: Boolean,
                                 finish: Boolean, admission: IMapCardTouchAdmission): String =
        call("touchProjection") {
            if (id <= 0 || it.asBinder() !== expected) "ERR display owner changed"
            else it.touchProjection(displayOwner, id, event, media, finish, admission)
        }

    internal fun restoreProjectionFocus(expected: IBinder, id: Int, taskId: Int, pkg: String, media: Boolean,
                                        issuedMs: Long, current: () -> Boolean): String {
        val shell = currentBinding()?.service?.takeIf { it.asBinder() === expected } ?: return "stale"
        if (id <= 0 || taskId <= 0 || !current()) return "stale"
        return runCatching { shell.restoreProjectionFocus(displayOwner, id, taskId, pkg, media, issuedMs, projectionAdmission(current)) }
            .getOrElse { "unconfirmed_${it.javaClass.simpleName}" }
    }

    internal fun startAmapActivity(id: Int, layout: MapPresentation, entry: AmapEntry, current: () -> Boolean): String =
        call("startAmapActivity") { service ->
            service.startAmapActivity(id, layout.mode, entry.ordinal, object : IMapCardTouchAdmission.Stub() {
                override fun isCurrent() = current()
            })
        }

    fun prepareProjection(retainedMapName: String, owner: IBinder): String =
        call("prepareProjection") {
            if (it.asBinder() !== owner) "ERR display owner changed" else it.prepareProjection(retainedMapName)
        }

    internal fun currentInstrumentTask(id: Int, mapId: String): Int {
        val bound = currentBinding()?.service ?: return 0
        return runCatching { bound.currentInstrumentTask(displayOwner, id, mapId) }.getOrDefault(0)
    }

    internal fun captureInstrumentMap(id: Int, w: Int, h: Int, plan: InstrumentMapCapture): android.graphics.Bitmap? {
        val shell = service ?: return null
        return readMapPixels(plan) { memory ->
            shell.captureInstrumentMap(displayOwner, id, w, h, plan.areaWidth, plan.areaHeight,
                plan.fillBackground, plan.left, plan.top, memory)
        }
    }

    internal fun observeCarWithMap(expected: IBinder, owner: String): Array<String>? {
        val bound = mapService()?.takeIf { it.asBinder() === expected } ?: return null
        return runCatching {
            when (owner) {
                io.github.hypercar.session.CarWithSourceProvider.Xiaomi.packageName -> bound.observeCarWithMap()
                io.github.hypercar.session.CarWithSourceProvider.Oppo.packageName -> bound.observeCarPlusMap()
                else -> bound.observeSystemCarLifeMap(owner)
            }
        }.getOrNull().takeIf { mapServiceBinder === expected }
    }

    internal fun readCarWithBaiduGuidance(expected: IBinder, source: CarWithMapIdentity): String? {
        if (!source.xiaomiBaidu || !source.verifiedXiaomiHost() || WechatCalls.notice.value != null ||
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
        val bound = mapService()?.takeIf { it.asBinder() === expected } ?: return null
        return runCatching { bound.readCarWithBaiduGuidance(processHost, source.wire()) }.getOrNull()
            ?.takeIf { mapServiceBinder === expected && WechatCalls.notice.value == null }
    }

    internal fun matchesCarWithMapWindow(expected: IBinder, source: CarWithMapIdentity): Boolean {
        val bound = mapService()?.takeIf { it.asBinder() === expected } ?: return false
        return source.requiresWindowProof && runCatching { bound.matchesCarWithMapWindow(processHost, source.wire()) }
            .getOrDefault(false) && mapServiceBinder === expected
    }

    internal fun captureCarWithMap(expected: IBinder, source: CarWithMapIdentity, plan: InstrumentMapCapture,
        reuse: CarPlusFrameMemory? = null,
        onWindowLost: () -> Unit): android.graphics.Bitmap? {
        val bound = mapService()?.takeIf { it.asBinder() === expected } ?: return null
        val image = readMapPixels(plan, reuse) { memory ->
            bound.captureCarWithMap(processHost, source.wire(), plan.areaWidth, plan.areaHeight,
                plan.fillBackground, plan.left, plan.top, memory).also { size ->
                if ((source.windowToken != null || source.amapWindowToken != null) &&
                    size?.isEmpty() == true && mapServiceBinder === expected) onWindowLost()
            }
        } ?: return null
        if (mapServiceBinder === expected) return image
        image.recycle()
        return null
    }

    private fun readMapPixels(plan: InstrumentMapCapture, reuse: CarPlusFrameMemory? = null,
        capture: (android.os.SharedMemory) -> IntArray?): android.graphics.Bitmap? {
        fun read(memory: android.os.SharedMemory): android.graphics.Bitmap? {
            val size = capture(memory) ?: return null
            if (size.size != 2 || !plan.accepts(size[0], size[1])) return null
            val buffer = memory.mapReadOnly()
            try {
                // A legacy capture may still include a side panel outside the final crop.
                if (plan.isFallback && !plan.hasMapPixels(buffer.asIntBuffer(), size[0], size[1])) return null
                val bitmap = android.graphics.Bitmap.createBitmap(size[0], size[1], android.graphics.Bitmap.Config.ARGB_8888)
                return try { bitmap.apply { copyPixelsFromBuffer(buffer) } }
                catch (error: Throwable) { bitmap.recycle(); throw error }
            } finally { android.os.SharedMemory.unmap(buffer) }
        }
        return runCatching {
            if (reuse != null && plan.fillBackground) reuse.capture(plan.byteCount, ::read)
            else android.os.SharedMemory.create("hypercar-instrument-map", plan.byteCount).use(::read)
        }.getOrNull()
    }

    /** 绑定（幂等）。返回人话结果，写进 spike 报告。 */
    suspend fun connect(context: Context, mapOnly: Boolean = false, reuseConnected: Boolean = false,
                        current: () -> Boolean = { true }): String {
        return bindMutex.withLock {
            if (!current()) return@withLock "expired"
            // A shared host published during desktop backoff may already be capturing audio.
            if (reuseConnected && isConnected()) return@withLock SHARED_REUSED
            if (confirmCurrentHost(::currentBinding) { confirmHost(it.service, 750) }) {
                requestOutputJournal()
                return@withLock "已连接"
            }
            if (!current()) return@withLock "expired"
            disconnect()
            isBinding = true
            try {
                val result = connectUnlocked(context, mapOnly)
                if (result != HOST_UNAVAILABLE) return@withLock result
                // The idle process can reject transactions just before Shizuku sees its death.
                disconnect()
                delay(800)
                if (!current()) return@withLock "expired"
                connectUnlocked(context, mapOnly)
            } catch (cancelled: CancellationException) {
                disconnect()
                throw cancelled
            } finally {
                if (!isConnected()) disconnect()
                isBinding = false
            }
        }
    }

    private suspend fun confirmHost(bound: ISpikeShell, timeoutMs: Long): Boolean {
        val binder = bound.asBinder()
        val probe = synchronized(hostProbeLock) {
            hostProbe?.takeIf { it.first == binder && it.second.isActive }?.second ?: outputJournalScope.async {
                runCatching { bound.attachHost(processHost) }.getOrDefault(false)
            }.also { hostProbe = binder to it }
        }
        // The independent probe may still be inside Binder when the waiting connection expires.
        return awaitHostAttachment(probe, timeoutMs)
    }

    private suspend fun connectUnlocked(context: Context, mapOnly: Boolean): String {
        val broker = Shizuku.getBinder()?.takeIf { it.isBinderAlive } ?: return "Shizuku 未运行"
        val deferred = CompletableDeferred<String>()
        val attempt = UserServiceBinding()
        val started = android.os.SystemClock.elapsedRealtime()
        val conn = object : IShizukuServiceConnection.Stub() {
            private var callbackVersion = 0L

            override fun connected(binder: IBinder?) {
                if (binder == null) {
                    died()
                    return
                }
                val version = synchronized(bindingState) {
                    if (binding !== attempt) return
                    attempt.callbackReceived.complete(Unit)
                    clearServiceDeath()
                    if (!broker.isBinderAlive || broker != Shizuku.getBinder()) {
                        died()
                        return
                    }
                    val death = IBinder.DeathRecipient {
                        synchronized(bindingState) { if (serviceDeath?.first == binder) died() }
                    }
                    try { binder.linkToDeath(death, 0) }
                    catch (_: android.os.RemoteException) { died(); return }
                    serviceDeath = binder to death
                    ++callbackVersion
                }
                val bound = service?.takeIf { it.asBinder() == binder } ?: ISpikeShell.Stub.asInterface(binder)
                outputJournalScope.launch {
                    if (!attempt.finished.await()) return@launch
                    val attached = confirmHost(bound, 4_000)
                    attempt.hostChecked = true
                    withContext(Dispatchers.Main.immediate) {
                        synchronized(bindingState) {
                            if (binding !== attempt || callbackVersion != version) return@withContext
                            if (!attached || !binder.isBinderAlive || !broker.isBinderAlive || broker != Shizuku.getBinder()) {
                                deferred.complete(HOST_UNAVAILABLE)
                                return@withContext
                            }
                            if (service !== bound || serviceBroker != broker) {
                                outputJournalDelivery?.close()
                                outputJournalDelivery = newOutputJournalDelivery(context.applicationContext, bound, broker)
                            }
                            serviceBroker = broker
                            service = bound
                            outputJournalDelivery?.request()
                            deferred.complete("connected")
                        }
                    }
                }
            }

            override fun died() {
                synchronized(bindingState) {
                    if (binding !== attempt) return
                    attempt.callbackReceived.complete(Unit)
                    callbackVersion++
                    clearServiceDeath()
                    service = null
                    serviceBroker = null
                    outputJournalDelivery?.close()
                    outputJournalDelivery = null
                    deferred.complete(HOST_UNAVAILABLE)
                }
                SpikeReport.add("SHELL", "user service 断开")
            }
        }
        synchronized(bindingState) { binding = attempt }
        register(context, broker, attempt, conn, isolated = false)
        val result = awaitUserServiceBinding(attempt.finished, deferred, 12_000,
            attempt::stage, attempt.callbackReceived.takeIf { mapOnly })
        val outcome = synchronized(bindingState) {
            // A callback may have committed just as the deadline expired.
            if (binding === attempt && isConnected()) "connected"
            else {
                if (binding === attempt) disconnect()
                if (result == "connected") HOST_UNAVAILABLE else result
            }
        }
        SpikeReport.add("SHELL", "bind 结果: $outcome elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        return outcome
    }

    private fun register(context: Context, broker: IBinder, attempt: UserServiceBinding,
                         conn: IShizukuServiceConnection, isolated: Boolean) {
        val remote = IShizukuService.Stub.asInterface(broker)
        val component = ComponentName(context.packageName, SpikeShellService::class.java.name)
        val identity = Bundle().apply {
            putParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT, component)
            val tag = if (isolated) "map-u${Process.myUid() / 100_000}" else userServiceTag(Process.myUid())
            tag?.let { putString(ShizukuApiConstants.USER_SERVICE_ARG_TAG, it) }
        }
        val options = Bundle(identity).apply {
            putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DAEMON, false)
            putString(ShizukuApiConstants.USER_SERVICE_ARG_PROCESS_NAME, if (isolated) "spike_map" else "spike")
            putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DEBUGGABLE, BuildConfig.DEBUG)
            // UserService revisions also distinguish local installs sharing the same versionCode.
            putInt(ShizukuApiConstants.USER_SERVICE_ARG_VERSION_CODE, BuildConfig.VERSION_CODE + 53)
        }
        SpikeReport.add("SHELL", "bindUserService lane=${if (isolated) "map" else "shared"}")
        // The SDK caches callbacks by component and unbind(false) clears the whole set. Use the
        // same AIDL and service identity, but keep both transactions on this broker and callback.
        var canDetach = false
        val rpcs = if (isolated) mapRpcs else bindingRpcs
        rpcs.start(broker, attempt, bind = {
            runCatching {
                if (Shizuku.getBinder() != broker) return@runCatching false
                val version = Shizuku.getVersion()
                // Match the pinned 13.1.5 SDK's unbind(false) gate. Earlier servers
                // do not support detaching just this callback.
                @android.annotation.SuppressLint("RestrictedApi")
                val supportsDetach = version >= 14 || (version == 13 && Shizuku.getServerPatchVersion() >= 4)
                if (attempt.closed.isCompleted || Shizuku.getBinder() != broker) return@runCatching false
                if (isolated && !supportsDetach) return@runCatching false
                canDetach = supportsDetach
                remote.addUserService(conn, options)
                true
            }
                .onFailure { SpikeReport.add("SHELL", "bindUserService 异常: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrDefault(false)
        }, unbind = {
            if (canDetach && broker.isBinderAlive) runCatching {
                val remove = Bundle(identity).apply {
                    putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_REMOVE, false)
                }
                remote.removeUserService(conn, remove)
            }
        })
    }

    // Only map observation and capture may use this extra instance. Never publish it as the
    // audio/display service or remove a shared Shizuku record to recover a missing callback.
    private class MapHost(val service: ISpikeShell, val current: () -> Boolean)
    private val mapHost = java.util.concurrent.atomic.AtomicReference<MapHost?>()
    private fun mapService(): ISpikeShell? = currentBinding()?.service ?: mapHost.get()?.let {
        if (it.service.asBinder().isBinderAlive && it.current()) it.service else null
    }
    internal val mapServiceBinder: IBinder? get() = mapService()?.asBinder()

    internal suspend fun bindIsolatedMap(context: Context, expected: Any, current: () -> Boolean): String {
        val broker = Shizuku.getBinder()?.takeIf { it === expected && it.isBinderAlive } ?: return "expired"
        if (!current() || isConnected()) return "expired"
        val attempt = UserServiceBinding()
        val callback = CompletableDeferred<IBinder?>()
        val conn = object : IShizukuServiceConnection.Stub() {
            override fun connected(binder: IBinder?) { callback.complete(binder) }
            override fun died() {
                callback.complete(null)
                attempt.close()
            }
        }
        fun eligible() = !attempt.closed.isCompleted && broker.isBinderAlive &&
            Shizuku.getBinder() === broker && current() && !isConnected()
        var retained = false
        try {
            register(context, broker, attempt, conn, isolated = true)
            val result = awaitMapHost(attempt.finished, callback, ::eligible) { binder ->
                ISpikeShell.Stub.asInterface(binder).takeIf { confirmHost(it, 4_000) }
            }
            val bound = result.host ?: return result.diagnostic
            if (!eligible() || !bound.asBinder().isBinderAlive) return "expired"
            val host = MapHost(bound, ::eligible)
            mapHost.set(host)
            retained = true
            outputJournalScope.launch {
                try {
                    while (mapHost.get() === host && bound.asBinder().isBinderAlive && eligible()) delay(500)
                } finally {
                    mapHost.compareAndSet(host, null)
                    attempt.close()
                }
            }
            return "connected"
        } finally {
            if (!retained) attempt.close()
        }
    }

    private fun requestOutputJournal(): ISpikeShell? = synchronized(bindingState) {
        outputJournalDelivery?.request()
        service
    }

    private fun newOutputJournalDelivery(context: Context, bound: ISpikeShell, broker: IBinder): OutputJournalDelivery {
        var watchingBroker = false
        return OutputJournalDelivery(outputJournalScope, deliver = {
            runCatching {
                if (service !== bound || serviceBroker != broker || !broker.isBinderAlive) return@runCatching false
                if (!watchingBroker) watchingBroker = bound.attachCallAudioBroker(broker)
                if (!watchingBroker) return@runCatching false
                if (bound.hasCallOutputJournal()) return@runCatching true
                val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
                val file = File(context.noBackupFilesDir, "call-output-recovery")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE)
                    .use { descriptor ->
                        // Binder transfers the locked open file description, and the shell retains its copy.
                        RustCoreBridge.nativeTryCallOutputJournalLock(descriptor.fd) &&
                            bound.setCallOutputJournal(descriptor, boot)
                    }
            }.getOrDefault(false)
        }, onWaiting = { SpikeReport.add("CALL-AUDIO", "output recovery journal waiting for shell acknowledgement") })
    }

    /** Never send the second half of a reattach to a replacement UserService. */
    internal fun updateProjectionSurface(expected: IBinder, id: Int, surface: Surface?): String {
        val bound = currentBinding()?.service?.takeIf { id > 0 && it.asBinder() === expected }
            ?: return "ERR display owner changed"
        return runCatching { bound.updateDisplaySurface(id, surface, 0, 0, 0) }
            .getOrElse { "ERR ${it.javaClass.simpleName}" }
    }

    internal fun refreshProjectionSurface(expected: IBinder, id: Int, surface: Surface, map: Boolean,
                                          current: () -> Boolean): Boolean {
        val shell = currentBinding()?.service?.takeIf { id > 0 && it.asBinder() === expected && surface.isValid }
            ?: return false
        return runCatching {
            current() && shell.refreshLockedProjectionSurface(displayOwner, id, surface, map, projectionAdmission(current))
        }.getOrDefault(false)
    }

    internal fun reconnectLockedHomeSurface(expected: IBinder, id: Int, surface: Surface, current: () -> Boolean): String {
        return reconnectProjection(expected, id, surface, false, current)
    }

    internal fun reconnectAmapSurface(expected: IBinder, id: Int, surface: Surface, current: () -> Boolean): String =
        reconnectProjection(expected, id, surface, true, current)

    private fun reconnectProjection(expected: IBinder, id: Int, surface: Surface, map: Boolean, current: () -> Boolean): String {
        val shell = currentBinding()?.service?.takeIf { id > 0 && it.asBinder() === expected && surface.isValid }
            ?: return "stale"
        return runCatching {
            if (!current()) "stale"
            else if (map) shell.reconnectAmapSurface(displayOwner, id, surface, projectionAdmission(current))
            else shell.reconnectLockedHomeSurface(displayOwner, id, surface, projectionAdmission(current))
        }.getOrElse { "failed=${it.javaClass.simpleName}" }
    }

    private fun projectionAdmission(current: () -> Boolean) = object : IMapCardTouchAdmission.Stub() {
        override fun isCurrent() = current()
    }

    internal fun detachMapSurface(expected: IBinder, id: Int, current: () -> Boolean): String {
        val shell = currentBinding()?.service?.takeIf { id > 0 && it.asBinder() === expected }
            ?: return "stale"
        return runCatching { shell.detachMapSurface(displayOwner, id, projectionAdmission(current)) }
            .getOrElse { "ERR ${it.javaClass.simpleName}" }
    }

    internal fun restoreProjectionDisplayPower(expected: IBinder, id: Int, current: () -> Boolean): String {
        val shell = currentBinding()?.service?.takeIf { id > 0 && it.asBinder() === expected }
            ?: return "stale"
        return runCatching { shell.restoreCurrentProjectionPower(displayOwner, id, projectionAdmission(current)) }
            .getOrElse { "failed=${it.javaClass.simpleName}" }
    }

    fun createDisplay(
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
        flags: Int = 0,
        name: String = "hypercar-d2",
        expectedOwner: IBinder? = null,
    ): String = runCatching {
        val bound = service ?: return "ERR 未连接"
        if (expectedOwner != null && bound.asBinder() !== expectedOwner) return "ERR display owner changed"
        bound.createDisplay(displayOwner, surface, width, height, dpi, flags, name)
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    fun releaseDisplay(): String = runCatching {
        service?.releaseDisplay() ?: "ERR 未连接"
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    internal data class MediaCardDisplay(val id: Int, val owner: ISpikeShell, val movesToPrimary: Boolean = false)

    internal fun restoreMediaDisplayPower(target: MediaCardDisplay, current: () -> Boolean): String? {
        if (target.id <= 0 || userServiceBinder !== target.owner.asBinder() || !current()) return null
        return runCatching {
            target.owner.restoreCurrentMediaPower(displayOwner, target.id, projectionAdmission(current))
                // A persistent service-side rejection (e.g. lost lease) must still back off.
                ?.takeUnless { it == "already_changed" || it == "stale" && !current() }
        }.getOrElse { "failed=${it.javaClass.simpleName}" }
    }

    internal fun createMediaCardDisplay(surface: Surface, width: Int, height: Int, dpi: Int) = runCatching {
        val owner = checkNotNull(service) { "shell disconnected" }
        val result = owner.createDisplay(displayOwner, surface, width, height, dpi, 0, MEDIA_CARD_DISPLAY_NAME)
        val id = result.removePrefix("OK id=").substringBefore(' ').toIntOrNull()
        check(id != null && id > 0) { result }
        MediaCardDisplay(id, owner, result.startsWith("OK id=$id moveToPrimary=true "))
    }

    /** P2：只释放指定副屏（D1/D2 并存）。 */
    fun releaseDisplay(displayId: Int): String = runCatching {
        service?.releaseDisplayById(displayId) ?: "ERR 未连接"
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /** Delayed cleanup must call the checked service even if Shizuku rebinds during the RPC. */
    internal fun releaseDisplay(displayId: Int, owner: IBinder): String = runCatching {
        val bound = currentBinding()?.service?.takeIf { it.asBinder() == owner }
            ?: return "ERR display owner changed"
        bound.releaseDisplayById(displayId)
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    internal fun closeUcarDisplay(id: Int, expected: IBinder, retiring: Boolean, finishUcar: Boolean,
                                  lastAttempt: Boolean, current: () -> Boolean): String = runCatching {
        val bound = currentBinding()?.service?.takeIf { it.asBinder() === expected } ?: return "stale"
        if (!current()) return "stale"
        bound.closeUcarDisplay(displayOwner, id, retiring, finishUcar, lastAttempt, projectionAdmission(current))
    }.getOrElse { "ERR ${it.javaClass.simpleName}" }

    // Only for a newly created, unpublished map reservation. A rebind may have
    // replaced currentBinding() before createDisplay returned. Never use the new service.
    internal fun releaseReservedDisplay(id: Int, creator: IBinder) {
        if (id <= 0 || !creator.isBinderAlive) return
        val result = runCatching { ISpikeShell.Stub.asInterface(creator).releaseDisplayById(id) }
            .getOrElse { "ERR ${it.javaClass.simpleName}" }
        if (!result.startsWith("OK")) Log.w("SpikeShell", "Reserved display cleanup failed id=$id $result")
    }

    fun status(): String = runCatching {
        service?.status() ?: "ERR 未连接"
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /** 真息屏：物理面板断电（系统保持唤醒），false=断电，true=点亮。 */
    fun setPhysicalScreenPower(on: Boolean): Boolean = runCatching {
        service?.setPhysicalScreenPower(on) ?: false
    }.getOrDefault(false)

    fun motion(displayId: Int, action: Int, x: Int, y: Int, downTimeMs: Long): String =
        call("motion") { it.motion(displayId, action, x, y, downTimeMs) }

    fun tap(displayId: Int, x: Int, y: Int): String =
        call("tap") { it.tap(displayId, x, y) }

    fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String =
        call("swipe") { it.swipe(displayId, x1, y1, x2, y2, durationMs) }

    fun pinch(displayId: Int, cx: Int, cy: Int, from: Int, to: Int, steps: Int): String =
        call("pinch") { it.pinch(displayId, cx, cy, from, to, steps) }

    fun inputState(): String = call("inputState") { it.inputState() }

    fun readDisplayImePolicy(displayId: Int): String = call("readDisplayImePolicy") { it.readDisplayImePolicy(displayId) }

    fun consoleKey(displayId: Int, keyCode: Int, metaState: Int): String =
        call("consoleKey") { it.consoleKey(displayId, keyCode, metaState) }

    private inline fun call(name: String, block: (ISpikeShell) -> String): String =
        runCatching { service?.let(block) ?: "ERR 未连接" }.getOrElse {
            "ERR $name ${it.javaClass.simpleName}: ${it.message}"
        }

    // Called under bindingState. Drop the death registration even when the remote process survives a retry.
    private fun clearServiceDeath() {
        serviceDeath?.let { (binder, death) -> runCatching { binder.unlinkToDeath(death, 0) } }
        serviceDeath = null
    }

    private fun disconnect() {
        synchronized(bindingState) {
            binding?.close()
            binding = null
            clearServiceDeath()
            service = null
            serviceBroker = null
            outputJournalDelivery?.close()
            outputJournalDelivery = null
        }
    }

    private const val HOST_UNAVAILABLE = "宿主 Binder 注册失败"
}

internal class CallAudioBinding(val service: ISpikeShell, val remote: Any = service, val current: () -> Boolean) {
    fun readStatus(token: Long, offer: Long): String? {
        if (!current()) return null
        return service.callAudioOfferStatus(token, offer)?.takeIf { current() }
    }
}

/** The cellular monitor serializes opens. Never redirect cleanup to the latest UserService. */
internal class CallAudioOfferSlot(private val retireAsync: (() -> Unit) -> Unit) {
    private class Entry(val token: Long, val offer: Long, val binding: CallAudioBinding)
    @Volatile private var active: Entry? = null
    private val closing = mutableListOf<Entry>()

    fun attach(token: Long, offer: Long, binding: CallAudioBinding): Boolean {
        if (!binding.current()) return false
        return synchronized(closing) {
            // A new proxy may still address the same shell's single occupied
            // slot. Defer opening without spending a rate or blocking other shells.
            if (active != null || closing.any { it.binding.remote === binding.remote }) return false
            active = Entry(token, offer, binding)
            true
        }
    }

    private fun find(token: Long, offer: Long) = active?.takeIf { it.token == token && it.offer == offer }
    fun owner(token: Long, offer: Long) = find(token, offer)?.binding

    fun revoke(token: Long, offer: Long) {
        val binding = owner(token, offer) ?: return
        cleanup(binding) { it.revokeCallAudio(token, offer) }
    }

    fun close(token: Long, offer: Long) {
        val entry = synchronized(closing) {
            val old = find(token, offer) ?: return
            active = null
            closing += old
            old
        }
        cleanup(entry.binding) {
            try { it.closeCallAudio(token, offer) }
            finally { synchronized(closing) { closing.remove(entry) } }
        }
    }

    private fun cleanup(binding: CallAudioBinding, action: (ISpikeShell) -> Unit) {
        if (binding.current()) action(binding.service)
        else retireAsync { runCatching { action(binding.service) } }
    }
}

// Shizuku keys its records by package and tag (class name by default), across all Android users.
internal fun userServiceTag(uid: Int): String? {
    val user = uid / 100_000 // Android UserHandle.PER_USER_RANGE
    return if (user == 0) null else "spike-u$user"
}

internal class OutputJournalDelivery(
    private val scope: CoroutineScope,
    private val deliver: () -> Boolean,
    private val onWaiting: () -> Unit,
) {
    @Volatile private var finished = false
    private var worker: Job? = null

    @Synchronized fun request() {
        if (finished || worker?.isActive == true) return
        worker = scope.launch {
            // A persistent OFD contention or filesystem failure must let an unused shell retire.
            for (waitMs in longArrayOf(0, 250, 500, 1_000, 1_000)) {
                delay(waitMs)
                if (deliver()) {
                    finished = true
                    return@launch
                }
                if (waitMs == 0L) onWaiting()
            }
        }
    }

    @Synchronized fun close() {
        finished = true
        worker?.cancel()
    }
}

internal suspend fun awaitHostAttachment(probe: Deferred<Boolean>, timeoutMs: Long): Boolean =
    withTimeoutOrNull(timeoutMs) { probe.await() } == true

internal suspend fun <T : Any> confirmCurrentHost(current: () -> T?, confirm: suspend (T) -> Boolean): Boolean {
    val bound = current() ?: return false
    return confirm(bound) && current() == bound
}

internal const val SHARED_REUSED = "shared_reused"
internal const val CALLBACK_TIMEOUT = "绑定超时 stage=callback"

internal suspend fun awaitUserServiceBinding(
    request: Deferred<Boolean>, callback: Deferred<String>, timeoutMs: Long,
    phase: () -> String = { "callback" },
    mapCallback: Deferred<Unit>? = null,
): String {
    var registered = false
    return withTimeoutOrNull(timeoutMs) {
        registered = request.await()
        if (!registered) return@withTimeoutOrNull "bindUserService 调用失败"
        // Two normal, fast registrations with missing callbacks plus backoff should
        // leave time for an isolated map host inside the existing 20 s stream grace.
        if (mapCallback != null && withTimeoutOrNull(4_000) { mapCallback.await() } == null &&
            !mapCallback.isCompleted) return@withTimeoutOrNull CALLBACK_TIMEOUT
        callback.await()
    } ?: "绑定超时 stage=" + if (registered) phase() else "request"
}
