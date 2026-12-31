package io.github.hypercar.iap2

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothSocketException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import io.github.hypercar.bluetooth.BtProfiles
import io.github.hypercar.bluetooth.CarAclPolicy
import io.github.hypercar.bluetooth.CarProfileGuard
import io.github.hypercar.bluetooth.CarProfilePolicy
import io.github.hypercar.bluetooth.CarTargetPolicy
import io.github.hypercar.bluetooth.LinkDialBudget
import io.github.hypercar.bluetooth.isBmwBluetoothName
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.session.T113Reconnect
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.net.PhoneIdentitySnapshot
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Closed set for the connection summary. No peer names, addresses or raw exceptions. */
enum class BluetoothStep {
    AUTO, SELECTED_BONDED, SELECTED_UNPAIRED, SELECTED_PAIRING, SELECTED_UNKNOWN,
    BOND_LIST_DENIED, NO_BONDS, SDP_CHECK, SDP_PRESENT, SDP_ABSENT, SDP_TIMEOUT, SDP_UNAVAILABLE,
    NO_CANDIDATE, CANDIDATE, DISCOVERY_BUSY, SOCKET_CREATE_FAILED, RFCOMM_CONNECT, CONNECT_FAILED,
    RFCOMM_CONNECTED, INBOUND, INBOUND_OTHER_TARGET, STANDBY_REPLAY, HANDSHAKE_START, FIRST_RX, FIRST_TX, HANDSHAKE_COMPLETE
}

data class RfcommStamp(val attempt: Long, val uptime: Long, val carSelection: Long? = null) {
    internal fun isForCarSelection(current: Long?): Boolean = carSelection == null || carSelection == current
}

data class RfcommCarSelection(val generation: Long, val target: String?) {
    internal fun isCurrent(revision: Long, address: String?): Boolean =
        generation == revision && target.equals(address, ignoreCase = true)

    internal fun isCurrent(current: RfcommCarSelection?): Boolean =
        current != null && isCurrent(current.generation, current.target)

    internal fun admits(arrival: RfcommStamp, peer: String?): Boolean =
        arrival.carSelection == generation && io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(target, peer)
}

/**
 * iAP2 蓝牙 RFCOMM 出站客户端 + 入站服务端（合并实现）。
 *
 * 真实无线 CarPlay 建链方向（cardeck 真车实测）：
 * - 手机与车机完成系统级蓝牙配对后，由**手机主动连入**车机 SDP 广播的配件端服务
 *   （UUID …decacaff，奥迪 MIB3 SDP 实测存在）；车机未就绪时连接会持续失败。
 * - BMW iD8.5/MGU-86 实测相反：车机**主动连入**手机监听的服务（…decacafe），
 *   我方出站每 3s 失败——所以两条路径必须并存，谁先通谁跑会话。
 *
 * 三条硬约束（cardeck 实测教训）：
 *  1. **只配对、不连接**：车机处于 HFP/A2DP 已连接状态时不开放 iAP2 服务窗口——
 *     出站连接前先断目标设备的音频/通话配置文件（且**只对声明 iAP2 服务或用户
 *     选定的设备做**，别误伤耳机）。
 *  2. **出站候选只保留已配对且声明 iAP2 服务的设备**（SDP 缓存 …caff 判定），
 *     否则未指定目标时会去连蓝牙耳机、白断它们的 HFP/A2DP。
 *  3. **世代号防线程泄漏**：start()/stop() 都递增世代；卡在阻塞 connect() 里的
 *     线程被 stop() 解除阻塞（关闭 connecting socket）后，因世代不符直接退出——
 *     防止「stop 后线程残活、新旧两代并发连车机」（多僵尸线程并发 RFCOMM 会让
 *     车机频繁拆链）。connect 前登记 socket，保证 stop 能打断阻塞的 connect。
 */
class Iap2Bluetooth internal constructor(
    context: Context,
    /** 用户选定车机 MAC；null = 自动（全部已配对且声明 iAP2 服务的设备）。 */
    private val targetProvider: () -> String?,
    /** 本机真实蓝牙 MAC（会话里 0x4300/0x4E0E 用）。 */
    private val bluetoothMacProvider: (String?) -> PhoneIdentitySnapshot.Identity,
    private val profile: io.github.hypercar.headunit.HeadUnitProfile,
    private val canStartSession: () -> Boolean,
    /**
     * 会话是否已在途（车机已应答：CarPlay 已被激活、Wi-Fi 链路或投屏已建立）。
     * 出站循环的第三道闸门：车机把会话搬到 Wi-Fi 后蓝牙侧已经没有 RFCOMM 会话，
     * 只看 [isSessionActive] 会误判成「车机没连」而再敲一次门——那条多余的 RFCOMM
     * 只会和正在跑的会话互相踩（2026-12-17 17:58:53 实测：敲门 60 秒无应答）。
     */
    private val sessionInFlight: () -> Boolean = { false },
    private val preferredProvider: () -> String? = { null },
    private val log: (String) -> Unit,
    /** 每次拿到/更新端点即回调（0x5703 凭据与 0x4301 端点都会触发，可能多次）。 */
    private val onEndpoint: (Iap2EndpointProposal) -> Boolean,
    /** 会话结束（拿到端点后链路断开，或中途失败）——上层用来收尾/重排。 */
    private val onSessionEnded: (String) -> Unit,
    private val onInboundSession: (String?, RfcommStamp, RfcommStamp) -> Unit = { _, _, _ -> },
    private val captureRfcommStamp: (Long) -> RfcommStamp = { RfcommStamp(0L, it) },
    private val onBluetoothStep: (RfcommStamp, BluetoothStep) -> Unit = { _, _ -> },
    private val carSelectionProvider: (() -> RfcommCarSelection?)? = null,
    private val wifiCredentialHistory: () -> Iap2WifiCredentialHistory = { Iap2WifiCredentialHistory() },
    /** 车机此刻是否在范围内（蓝牙链路已连上，或手机正连着它的 Wi-Fi）；只有启动时敲门才用。 */
    private val carPresent: (String) -> Boolean,
    private val onMfiResult: (Long, Boolean, () -> Boolean) -> Unit = { _, _, _ -> },
    private val silentAttempt: () -> Long? = { null },
) {
    private val profileId = profile.protocolProfileId
    private val ccnc = profile.id == HeadUnitProfiles.HYUNDAI_CCNC_ID

    /** 被动档案的敲门模式：车机蓝牙连上（或刚配对完成）时主动连一次，次数有预算，
     *  不轮询其它已配对设备；启动时只在车机此刻在范围内才敲门。 */
    private val linkDial = profile.usesLinkedDial

    /**
     * 第三道闸门：会话已在途时不敲门。只约束敲门模式（[linkDial]）——
     * 其它档案的出站循环保持原有行为，不因这道闸门改变。
     */
    private fun knockBlockedBySession() = linkDial && sessionInFlight()

    companion object {
        private val bluetoothIds = AtomicLong()
        private val HANDSHAKE_IDS = java.util.concurrent.atomic.AtomicLong(0)
        /** 手机侧（我们监听）的 iAP2 服务 UUID；配件端（车机监听）是 …decacaff。 */
        val IPHONE_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val ACCESSORY_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")

        /** cafe 记录的 SDP 服务名。车机按 UUID 查找，这个名字不参与其它 Profile。 */
        private const val SDP_NAME = "Wireless iAP"
        private const val SESSION_TIMEOUT_MILLIS = 90_000L
        private const val BMW_INBOUND_HANDOFF_MILLIS = 1_200L
        private val cafeHandoffTimer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "iap2-bmw-handoff-timer").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val dialTimer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "iap2-dial-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val rfcommCleanup = Executors.newCachedThreadPool { task ->
            Thread(task, "iap2-rfcomm-cleanup").apply { isDaemon = true }
        }
        private val admissionLogs = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(128),
            { task -> Thread(task, "iap2-admission-log").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
        private const val RETRY_DELAY_MILLIS = 3_000L
        private const val FAILURE_LOG_THROTTLE_MILLIS = 15_000L
        private const val PROFILE_LOG_THROTTLE_MILLIS = 15_000L

        /**
         * 首轮出站前的「等车机主动连入」宽限：BMW 是车机拨我们（…cafe）。
         * 若我们先走「只配对、不连接」（断它的 HFP/A2DP），车机往往把整条 ACL 也拽掉，
         * 于是系统广播 ACL 断开 → 上层拆会话 → 再连、再断（2026-10-24 实车 10:55~11:01
         * 那串「蓝牙已连接——已断开 / 车机蓝牙连上 / 断开」刷屏就是这个自激环）。
         * 只等**首轮**：等到了就不碰配置文件；等不到照旧走 outbound（Audi 是这条）。
         */
        private const val INBOUND_GRACE_MILLIS = 8_000L

        /** 无本车凭证才附加首次说明；已有凭证时不要把这行读成首次配对。 */
        internal fun handshakeBeginLine(
            direction: String,
            target: String,
            identityPresent: Boolean,
            receiverCredentialPresent: Boolean,
        ): String {
            val line = "BEGIN direction=$direction target=$target identity=$identityPresent receiverCredential=$receiverCredentialPresent"
            return if (receiverCredentialPresent) line
            else "$line；无本车凭证=首次或未知，不主动断系统配置文件"
        }
    }

    private val appContext = context.applicationContext

    private val bluetoothId = bluetoothIds.incrementAndGet()
    private val generation = AtomicLong(0)

    @Volatile
    private var running = false

    /** 当前会话占用的 socket（stop/notifyBluetoothLost 关它来打断阻塞读写）。 */
    private val rfcomm = RfcommConnections<BluetoothSocket>()
    private var bmwProbe: BmwCaffProbe? = null
    private val id85Inbound = Id85InboundGuard { captureRfcommStamp(SystemClock.uptimeMillis()).attempt }
    private var activeCaffSocket: RfcommTransport<BluetoothSocket>? = null
    private var activeCaffAttempt = 0L
    @Volatile private var activePrimaryInbound: RfcommTransport<BluetoothSocket>? = null
    private val cafeReservations = BmwCafeReservations<RfcommTransport<BluetoothSocket>>(::cancelAdmittedSocket)
    private var legacyReplacement: RfcommTransport<BluetoothSocket>? = null
    private val lastInboundAdmission = AtomicReference<RfcommStamp?>()

    private class AcceptWorker(
        val generation: Long,
        val listener: RecoveringListener<BluetoothServerSocket, BluetoothSocket>,
        val thread: Thread,
        val links: LinkDialBudget?,
    ) {
        val ccncLink = CcncLink()
        val admitting = AtomicLong()
        val accepted = AtomicLong()
        val rejected = AtomicLong()
        val outboundRetry = ArrayBlockingQueue<Unit>(1)
        @Volatile var autoScan: AutoServiceWake? = null
        @Volatile var lastAcceptAt = 0L
        @Volatile var lastWorkerAt = 0L

        fun awaitOutboundRetry(millis: Long): Boolean = try {
            outboundRetry.poll(millis, TimeUnit.MILLISECONDS)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

    @Volatile private var acceptWorker: AcceptWorker? = null
    private data class HeldInbound(val transport: RfcommTransport<BluetoothSocket>, val worker: AcceptWorker, val tag: String,
                                   val arrival: RfcommStamp, val ticket: Long)
    private class InboundPreparation(val attempt: Long, val peer: String?) {
        var held: HeldInbound? = null
    }
    private var inboundPreparation: InboundPreparation? = null
    private val carPlayMarkers = mutableMapOf<CarPlayBluetoothMarker.Service, CarPlayBluetoothMarker>()
    private val markerLock = Any()
    @Volatile private var markerEnabled = false

    @Volatile
    private var clientThread: Thread? = null

    /**
     * The admission monitor publishes one RFCOMM owner. An old worker releases only its own
     * reference, including when a bounded handoff has already passed ownership to a successor.
     */
    private val sessionOwner = AtomicReference<RfcommTransport<BluetoothSocket>?>()
    // EOF can leave an accepted route usable. A later admission retires the old producer.
    private var previousSession: RfcommTransport<BluetoothSocket>? = null
    private val sessions = Iap2SessionGate()
    fun diagnosticSummary(): String = diagnosticSummary(acceptWorker) + synchronized(markerLock) {
        CarPlayBluetoothMarker.forProfile(profileId).joinToString("") { service ->
            val marker = carPlayMarkers[service]
            val stats = marker?.registrationDiagnostics
            val name = service.name.lowercase()
            " ${name}_registered=${marker?.isRegistered == true} ${name}_registrations=${stats?.registrations ?: 0}" +
                " ${name}_register_failures=${stats?.registerFailures ?: 0} ${name}_accept_failures=${stats?.acceptFailures ?: 0}" +
                " ${name}_last_recovery_ms=${stats?.lastRecoveryMs ?: "none"}"
        }
    }

    private fun diagnosticSummary(worker: AcceptWorker?): String {
        val now = SystemClock.elapsedRealtime()
        fun age(at: Long?) = if (at == null || at == 0L) "none" else "${now - at}ms"
        val sdp = worker?.listener?.diagnostics
        val acceptThreadState = worker?.thread?.state
        val gate = sessions.diagnostics()
        val outboundPaused = sessions.outboundPausedForWifi
        val sessionRunning = isSessionActive
        val active = worker != null && worker === acceptWorker && worker.generation == generation.get() && running
        return "bluetooth_id=$bluetoothId generation=${worker?.generation ?: "none"} running=$active " +
            "registered=${active && worker?.listener?.isRegistered == true} " +
            "sdp_scope=local sdp_registrations=${sdp?.registrations ?: 0} " +
            "sdp_register_failures=${sdp?.registerFailures ?: 0} rfcomm_accept_failures=${sdp?.acceptFailures ?: 0} " +
            "last_listener_failure=${sdp?.lastFailure?.name?.lowercase() ?: "none"} " +
            "acceptThread=$acceptThreadState alive=${acceptThreadState != null && acceptThreadState != Thread.State.NEW && acceptThreadState != Thread.State.TERMINATED} " +
            (if (active) "$gate outboundPausedForWifi=$outboundPaused active=$sessionRunning " else "") +
            "accepted=${worker?.accepted?.get() ?: 0} rejected=${worker?.rejected?.get() ?: 0} " +
            "acceptAge=${age(worker?.lastAcceptAt)} workerAge=${age(worker?.lastWorkerAt)}"
    }

    private fun rejectSocket(transport: RfcommTransport<BluetoothSocket>, tag: String, reason: String,
                             worker: AcceptWorker?, handoff: BmwCaffHandoff<RfcommTransport<BluetoothSocket>>? = null) {
        val socket = transport.socket
        worker?.rejected?.incrementAndGet()
        if (handoff == null) cancelAdmittedSocket(transport) else handoff.cancel()
        logAdmission("BT-REJECT: entry=$tag reason=$reason peer=${safeAddress(socket.remoteDevice)} ${diagnosticSummary(worker)}")
    }

    private fun logAdmission(line: String) { admissionLogs.execute { log(line) } }

    private fun cancelAdmittedSocket(transport: RfcommTransport<BluetoothSocket>) {
        transport.markLocalStop()
        rfcommCleanup.execute { transport.cancelSocket() }
    }

    private fun closeAfterAdmission(snapshot: RfcommClose, afterClose: () -> Unit = {}) {
        snapshot.markBeforeDeferredClose()
        rfcommCleanup.execute {
            snapshot.close()
            afterClose()
        }
    }

    /** This runs before the admission monitor, so a blocked handler is observable too. */
    private fun acceptSocket(socket: BluetoothSocket, worker: AcceptWorker, tag: String,
                             staged: RfcommStamp? = null) {
        if (profile.id != HeadUnitProfiles.BMW_ID85.id) return admitAcceptedSocket(socket, worker, tag)
        // BT-S and BT-MARKER may accept concurrently. Cover the interval
        // before the target and stamp can be checked and published.
        worker.admitting.incrementAndGet()
        try {
            admitAcceptedSocket(socket, worker, tag, staged)
        } finally {
            worker.admitting.decrementAndGet()
        }
    }

    private fun admitAcceptedSocket(socket: BluetoothSocket, worker: AcceptWorker, tag: String,
                                    staged: RfcommStamp? = null) {
        val accepted = staged ?: captureRfcommStamp(SystemClock.uptimeMillis())
        val acceptedAt = accepted.uptime
        val carSelection = carSelectionProvider?.invoke()
        val transport = rfcomm.register(socket)
        val acceptedTicket = sessions.inboundTicket()
        val current = running && generation.get() == worker.generation && acceptWorker === worker
        val peerAddress = safeAddress(socket.remoteDevice)
        val arrival = if (!current) RfcommStamp(0L, acceptedAt, carSelection?.generation)
            else if (staged != null) staged // Never restamp a rollback accept with a newer car selection.
            else if (carSelection != null) accepted.copy(carSelection = carSelection.generation) else accepted
        val acceptsTarget = if (carSelectionProvider != null) matchesArrivalSelection(arrival, peerAddress)
            else io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(targetProvider(), peerAddress)
        val admittable = current && sessions.admitInbound(acceptedTicket) != null && acceptsTarget
        if (admittable && !(profileId == HeadUnitProfiles.BMW_ID6.id && tag == "BT-MARKER" && isSessionActive)) {
            worker.links?.inbound(peerAddress, carSelection ?: outboundCarSelection())
            if (ccnc) worker.ccncLink.restart(peerAddress)
            noteInboundAdmission(arrival)
        }
        if (current) onBluetoothStep(arrival, if (acceptsTarget) BluetoothStep.INBOUND else BluetoothStep.INBOUND_OTHER_TARGET)
        val elapsedAt = SystemClock.elapsedRealtime()
        worker.accepted.incrementAndGet()
        worker.lastAcceptAt = elapsedAt
        logAdmission("BT-ACCEPT: entry=$tag attempt=${arrival.attempt} acceptedUptimeMs=${arrival.uptime} " +
            "elapsedMs=$elapsedAt epochMs=${System.currentTimeMillis()} listenerGeneration=${worker.generation} " +
            "acceptTicket=${acceptedTicket ?: "none"} " +
            "peer=$peerAddress ${diagnosticSummary(worker)}")
        handleIncomingSocket(transport, worker, tag, arrival, acceptedTicket)
    }

    private fun matchesArrivalSelection(arrival: RfcommStamp, peer: String?): Boolean =
        carSelectionProvider == null || carSelectionProvider.invoke()?.admits(arrival, peer) == true

    private fun outboundCarSelection(): RfcommCarSelection? =
        if (carSelectionProvider != null) carSelectionProvider.invoke()
        else RfcommCarSelection(targetRevision.get(), targetProvider())

    private fun noteInboundAdmission(arrival: RfcommStamp) {
        lastInboundAdmission.updateAndGet { previous ->
            if (id85Inbound.stale(arrival)) return@updateAndGet previous
            val generation = arrival.carSelection ?: 0L
            val previousGeneration = previous?.carSelection ?: 0L
            if (previous != null && (previousGeneration > generation ||
                    previousGeneration == generation && previous.uptime > arrival.uptime)) previous else arrival
        }
    }

    @Synchronized internal fun prepareInbound(attempt: Long, peer: String?) {
        if (!running || sessions.ticket() != null || inboundPreparation?.attempt == attempt) return
        inboundPreparation?.let { cancelPreparedInbound(it.attempt) }
        inboundPreparation = InboundPreparation(attempt, peer)
        sessions.prepareInbound()
    }

    @Synchronized internal fun cancelPreparedInbound(attempt: Long) {
        val preparation = inboundPreparation?.takeIf { it.attempt == attempt } ?: return
        inboundPreparation = null
        sessions.setEnabled(false)
        preparation.held?.let { rejectSocket(it.transport, it.tag, "inbound-preparation-ended", it.worker) }
    }

    @Synchronized fun setSessionEnabled(enabled: Boolean, reason: String = "caller", closeCurrent: Boolean = true,
                                        inboundAttempt: Long? = null) {
        val previous = sessions.diagnostics()
        val preparation = inboundPreparation
        val promote = enabled && preparation != null && preparation.attempt == inboundAttempt
        if (promote) inboundPreparation = null
        else preparation?.let { cancelPreparedInbound(it.attempt) }
        sessions.setEnabled(enabled)
        if (enabled) acceptWorker?.outboundRetry?.offer(Unit)
        if (!enabled) {
            cancelBmwProbe("sessions disabled")
            cafeReservations.clear()
            cancelLegacyReplacement()
        }
        if (previous != sessions.diagnostics()) logAdmission("BT-GATE: reason=$reason before=[$previous] after=[${sessions.diagnostics()}] generation=${generation.get()}")
        if (!enabled && closeCurrent) dropCurrentSession()
        if (promote) preparation?.held?.let {
            handleIncomingSocket(it.transport, it.worker, it.tag, it.arrival, it.ticket, promoted = true)
        }
    }

    /** 「蓝牙已连接→已断开」日志节流（车机可能反复自动重连，避免刷屏）。 */
    @Volatile
    private var lastProfileLogAt = 0L

    @Volatile
    private var lastFailureLogAt = 0L

    /** 「档案不要求断配置文件」只打一行日志。 */
    @Volatile
    private var profileDropSkippedLogged = false

    /**
     * 本轮会话是否已拿到「可用凭据/端点」。false = 还在等 0x5703/0x4301 的空转轮次，
     * 这种轮次**允许被车机的新连入顶替**（见 acceptLoop），这样既不用主动拆链
     * （拆链会让车机收起 CarPlay 图标），也不会把车机的下一轮挡在门外。
     */
    @Volatile
    private var sessionEndpoints = Iap2RfcommEndpointState()

    /** 「是否提供 iAP2 服务」结论缓存（地址→结论）：SDP 查询不便宜，勿每 3s 重查。 */
    internal data class ServiceResult(val revision: Long, val available: Boolean, val checkedAt: Long) {
        fun canReuse(currentRevision: Long, now: Long): Boolean =
            revision == currentRevision && (available || now - checkedAt in 0 until CarTargetPolicy.SDP_MISS_MS)

        companion object {
            fun fromProbe(revision: Long, result: String, cached: Boolean, checkedAt: Long): ServiceResult =
                ServiceResult(revision, result == "present" || cached, checkedAt)
        }
    }
    private val iap2ServiceCache = ConcurrentHashMap<String, ServiceResult>()
    private val targetRevision = java.util.concurrent.atomic.AtomicLong()

    /** 「无 iAP2 服务→跳过」日志去重（每地址一次即可，重复轮询不刷屏）。 */
    private val skippedNoService: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    @Synchronized fun setOutboundPausedForWifi(paused: Boolean) {
        if (sessions.outboundPausedForWifi == paused) return
        sessions.outboundPausedForWifi = paused
        if (paused) cancelBmwProbe("Wi-Fi handoff")
        else acceptWorker?.outboundRetry?.offer(Unit)
        logAdmission("BT-HANDOFF: outboundPausedForWifi=$paused generation=${generation.get()}")
    }

    val isRunning: Boolean get() = running

    /** 当前是否有会话在跑（上层诊断用）。 */
    internal val activeRegistration: Long? get() = rfcomm.session.get()?.registration
    internal val activeEndpointSource get() = rfcomm.session.get()?.endpointSource
    internal fun markTrackBoundary() { rfcomm.session.get()?.markTrackBoundary() }
    internal fun trackKeys(peer: String?, attempt: Long): Iap2TrackKeys? {
        val owner = sessionOwner.get() ?: return null
        return owner.trackKeys(peer, attempt)?.takeIf { rfcomm.session.get() === owner && sessionOwner.get() === owner }
    }
    internal fun confirmsId9U12(peer: String?, attempt: Long): Boolean {
        val owner = sessionOwner.get() ?: return false
        return owner.confirmsId9U12(peer, attempt) && rfcomm.session.get() === owner && sessionOwner.get() === owner
    }
    internal val endedRegistration: Long? get() = synchronized(this) {
        previousSession?.takeIf { it.endedByIo && rfcomm.session.get() == null }?.registration
    }
    val activePeerAddress: String?
        get() = rfcomm.session.get()?.let { runCatching { safeAddress(it.socket.remoteDevice) }.getOrNull() }

    val isSessionActive: Boolean get() = sessionOwner.get() != null
    internal fun claimStandbySteps(stamp: RfcommStamp, target: String?) {
        sessionOwner.get()?.claimStandbySteps(stamp, target)
    }
    val isListening: Boolean get() = running && acceptWorker?.listener?.isRegistered == true

    internal fun discoveryReady(gate: CarPlayDiscoveryGate): Boolean {
        if (!CarPlayBluetoothMarker.usesDiscoveryMarker(profileId)) return isListening
        return synchronized(markerLock) {
            val worker = acceptWorker
            val registration = worker?.listener?.takeIf { it.isRegistered }?.diagnostics
            gate.ready(
                registration,
                discovery = carPlayMarkers[CarPlayBluetoothMarker.Service.DISCOVERY]?.isRegistered == true,
                phone = carPlayMarkers[CarPlayBluetoothMarker.Service.PHONE]?.isRegistered == true,
                now = SystemClock.elapsedRealtime(),
            ) && worker === acceptWorker && isListening
        }
    }

    val rfcommAccepting: Boolean get() = acceptWorker?.let {
        it.listener.isRegistered && it.thread.isAlive && sessions.inboundTicket() != null
    } == true

    /** 只变更额外标记，不重建主服务、不打断当前会话。 */
    fun setCarPlayMarkerEnabled(enabled: Boolean) = synchronized(markerLock) {
        markerEnabled = enabled
        if (!enabled || !running) {
            closeMarkers()
            return
        }
        startMarkerWhenListening(generation.get())
    }

    private fun startMarkerWhenListening(epoch: Long): Unit = synchronized(markerLock) {
        if (generation.get() != epoch || !markerEnabled) return
        if (!isListening) {
            if (CarPlayBluetoothMarker.usesDiscoveryMarker(profileId)) closeMarkers()
            return
        }
        val adapter = adapterOrNull() ?: return
        val worker = acceptWorker ?: return
        val required = CarPlayBluetoothMarker.registrationPrefix(CarPlayBluetoothMarker.forProfile(profileId)) {
            carPlayMarkers[it]?.registrationDiagnostics
        }
        for (service in required) {
            if (service in carPlayMarkers) continue
            val marker = CarPlayBluetoothMarker(
                adapter = adapter,
                service = service,
                ownerAlive = { running && markerEnabled && generation.get() == epoch },
                primaryReady = { isListening },
                onRegistrationChanged = { startMarkerWhenListening(epoch) },
                onConnection = { socket -> acceptSocket(socket, worker, "BT-MARKER") },
                log = { message -> log("$message bluetooth_id=$bluetoothId generation=$epoch") },
            )
            carPlayMarkers[service] = marker
            marker.start()
        }
    }

    private fun closeMarkers() {
        carPlayMarkers.values.forEach { it.close() }
        carPlayMarkers.clear()
    }

    /** 本次 start() 以来成功建过几轮 iAP2 会话（0 = 车机从未连入/从未连上，诊断用）。 */
    val sessionStartCount: Int get() = sessionStarts.get()

    private val sessionStarts = java.util.concurrent.atomic.AtomicInteger(0)

    fun hasPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** 启动监听（入站）+ 出站循环。返回 false 表示蓝牙不可用/缺权限。 */
    @SuppressLint("MissingPermission")
    @Synchronized fun start(): Boolean {
        if (running) return true
        if (!hasPermission()) {
            log("BT: 缺少 BLUETOOTH_CONNECT 权限")
            return false
        }
        val adapter = adapterOrNull()
        if (adapter == null) {
            log("BT: 蓝牙不可用")
            return false
        }
        // 每轮启动重置 SDP 结论与跳过日志（新配对/换固件后重新探测）
        targetRevision.incrementAndGet()
        iap2ServiceCache.clear()
        skippedNoService.clear()
        running = true
        val myGeneration = generation.incrementAndGet()
        val target = targetProvider()
        log(
            "BT: 启动——监听 $SDP_NAME（…cafe，等车机连入）" +
                when {
                    profile.allowOutboundIap2 -> " + 出站尝试车机 iAP2 服务（…caff）"
                    linkDial -> "，被动监听；车机蓝牙连上后敲一次门（最多 ${LinkDialBudget.ATTEMPTS} 次，不轮询其它设备）"
                    else -> "，仅被动监听"
                } +
                if (target != null) {
                    "，目标：$target（只连/只收该设备）"
                } else {
                    when {
                        profile.allowOutboundIap2 -> "（自动：只尝试已配对且声明 iAP2 服务的设备）"
                        linkDial -> "（自动：只敲已配对且声明 iAP2 服务的设备）"
                        else -> "（等车机发起，不操作其它已配对设备）"
                    }
                },
        )
        val lastErrorAt = mutableMapOf<RecoveringListener.FailureStage, Long>()
        var lastRegistrationAt: Long? = null
        val newListener = RecoveringListener(
            ownerAlive = { running && generation.get() == myGeneration },
            open = {
                try {
                    if (!adapter.isEnabled) throw IOException("蓝牙未开启，等待系统恢复")
                    adapter.listenUsingRfcommWithServiceRecord(SDP_NAME, IPHONE_IAP2_UUID)
                } catch (error: SecurityException) {
                    throw IOException("蓝牙权限不可用", error)
                }
            },
            accept = { socket: BluetoothServerSocket -> socket.accept() },
            onRegistered = {
                val now = SystemClock.elapsedRealtime()
                if (lastRegistrationAt == null || now - lastRegistrationAt!! >= 30_000) {
                    log("BT: SDP 监听已注册 bluetooth_id=$bluetoothId generation=$myGeneration " +
                        "uuid=$IPHONE_IAP2_UUID scope=local peer_sdp_eir=unverified")
                    lastRegistrationAt = now
                }
                startMarkerWhenListening(myGeneration)
            },
            onFailure = { stage, error ->
                if (CarPlayBluetoothMarker.usesDiscoveryMarker(profileId)) startMarkerWhenListening(myGeneration)
                val now = SystemClock.elapsedRealtime()
                val previous = lastErrorAt[stage]
                if (previous == null || now - previous >= 30_000) {
                    val operation = if (stage == RecoveringListener.FailureStage.REGISTER) "SDP 注册失败" else "RFCOMM accept 失败"
                    log("BT: $operation bluetooth_id=$bluetoothId generation=$myGeneration " +
                        "uuid=$IPHONE_IAP2_UUID error=${error.message}；保留会话任务，1s 后重新注册")
                    lastErrorAt[stage] = now
                }
            },
            awaitRetry = { sleepQuietly(1_000) },
        )
        lateinit var worker: AcceptWorker
        val acceptThread = Thread({ try { acceptLoop(worker) } finally { newListener.close() } }, "iap2-bt-accept").apply {
            isDaemon = true
        }
        worker = AcceptWorker(myGeneration, newListener, acceptThread, if (linkDial) LinkDialBudget() else null)
        acceptWorker = worker
        acceptThread.start()
        if (profile.allowOutboundIap2 || linkDial) {
            Thread({ connectLoop(worker) }, "iap2-bt-client").apply {
                isDaemon = true
                clientThread = this
                start()
            }
        } else {
            log("BT: 被动监听模式——保留系统蓝牙连接，不扫描、不出站拨号、不主动断开配置文件")
        }
        return true
    }

    /**
     * 终态停止：关 RFCOMM、关监听、递增世代（过期线程自杀）。
     * 只在用户断开时调用；「ACL 断开但保留监听」用 [dropCurrentSession]。
     */
    fun stop() {
        val worker = synchronized(this) {
            if (!running) return
            running = false
            inboundPreparation?.let { cancelPreparedInbound(it.attempt) }
            sessions.setEnabled(false)
            generation.incrementAndGet()
            previousSession?.revokeEndpointPublication()
            previousSession = null
            cafeReservations.clear()
            cancelLegacyReplacement()
            cancelBmwProbe("listener stopped")
            val retiring = acceptWorker
            acceptWorker = null
            dropCurrentSession()
            clientThread?.interrupt()
            clientThread = null
            retiring
        }
        worker?.listener?.close()
        worker?.thread?.interrupt()
        synchronized(markerLock) { closeMarkers() }
        log("BT: 已停止（监听与出站均已关闭）")
    }

    // ACL broadcasts identify a device, not an RFCOMM generation. A pending dial also
    // reports isConnected=false, so only inspect a socket published by runSession.
    @SuppressLint("MissingPermission")
    fun captureBluetoothLost(address: String): (() -> Unit)? =
        PeerDisconnectCleanup.capture(rfcomm.session,
            matches = { owner -> runCatching { owner.socket.remoteDevice.address.equals(address, true) }.getOrDefault(false) },
            disconnected = { owner -> runCatching { !owner.socket.isConnected }.getOrDefault(false) },
        ) { owner ->
            owner.endIo()
            log("BT: ACL 断开，已清理 $address 的旧 RFCOMM")
        }

    internal fun captureSessionClose(): RfcommClose =
        rfcomm.captureClose { owners ->
            synchronized(this) {
                if (cafeReservations.pending?.incoming in owners) cafeReservations.clear()
            }
        }

    internal fun captureWifiClose(registration: Long): RfcommClose = rfcomm.captureWifiClose(registration)

    internal fun completeFirstPair(registration: Long): Boolean = rfcomm.completeFirstPair(registration)

    internal fun invalidatePhoneIdentity(retired: RfcommClose?, snapshot: PhoneIdentitySnapshot, keepListening: Boolean) =
        rfcomm.invalidatePhoneIdentity(retired, snapshot, keepListening)

    private fun dropCurrentSession() = closeAfterAdmission(captureSessionClose())

    /** Called under the admission monitor. The old worker may still be blocked in read(). */
    private fun releaseSupersededFirstPair() {
        val old = rfcomm.retireSupersededFirstPair() ?: return
        sessionOwner.compareAndSet(old, null)
        if (previousSession === old) previousSession = null
        if (activeCaffSocket === old) activeCaffSocket = null
        rfcommCleanup.execute { old.cancelSocket() }
        logAdmission("BT: first-pair target changed, released RFCOMM registration=${old.registration}")
    }

    @Synchronized fun onTargetChanged() {
        inboundPreparation?.let { cancelPreparedInbound(it.attempt) }
        cafeReservations.clear()
        cancelLegacyReplacement()
        cancelBmwProbe("target changed")
        targetRevision.incrementAndGet()
        iap2ServiceCache.clear()
        skippedNoService.clear()
        acceptWorker?.links?.reset()
        if (ccnc) acceptWorker?.ccncLink?.restart(null)
        releaseSupersededFirstPair()
        // Other admitted sessions stay in place. Cancel an unfinished outbound dial.
        rfcomm.pending.getAndSet(null)?.let(::cancelAdmittedSocket)
        logAdmission("BT: 已清理旧目标的待处理连接 active=$isSessionActive")
    }

    fun wakeOutboundForTarget() { acceptWorker?.outboundRetry?.offer(Unit) }

    // ---- 入站：车机连入 ----

    @SuppressLint("MissingPermission")
    private fun acceptLoop(worker: AcceptWorker) {
        while (running && generation.get() == worker.generation) {
            val socket = worker.listener.acceptNext() ?: break
            acceptSocket(socket, worker, "BT-S")
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized private fun handleIncomingSocket(transport: RfcommTransport<BluetoothSocket>, worker: AcceptWorker, tag: String,
                                                  arrival: RfcommStamp, acceptedTicket: Long?, promoted: Boolean = false) {
        val socket = transport.socket
        fun reject(reason: String) = rejectSocket(transport, tag, reason, worker = worker)
        if (transport.localStopRequested) {
            reject("transport-cancelled")
            return
        }
        if (!running || generation.get() != worker.generation) {
            reject("stale-listener-generation")
            return
        }
        val peerAddress = safeAddress(socket.remoteDevice)
        if (!matchesArrivalSelection(arrival, peerAddress)) {
            reject("target-selection-expired")
            return
        }
        val preparation = inboundPreparation?.takeIf { sessions.canHoldInbound(acceptedTicket) }
        val ticket = sessions.admitInbound(acceptedTicket) ?: acceptedTicket?.takeIf { preparation != null }
        if (ticket == null) {
            reject(if (acceptedTicket == null) "sessions-disabled" else "stale-session-ticket")
            return
        }
        // 指定了目标车机时拒绝其它设备的连入（多台车机场景：非目标的控制器
        // 也会周期回连，放行会抢占/误建会话）。地址比对，大小写不敏感。
        val target = targetProvider()
        if (carSelectionProvider == null && !io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(target, peerAddress)) {
            logAdmission("$tag: 忽略非目标设备连入 addr=${peerAddress ?: "?"}（当前目标：$target）")
            reject("non-target")
            return
        }
        if (!canStartSession()) {
            reject("profile-no-longer-available")
            return
        }
        if (id85Inbound.stale(arrival)) {
            reject("id85-inbound-attempt-retired")
            return
        }
        if (preparation != null) {
            if (!io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(preparation.peer, peerAddress)) {
                reject("non-target-inbound-preparation")
                return
            }
            val held = preparation.held
            if (held != null) {
                val samePeer = peerAddress != null && peerAddress.equals(safeAddress(held.transport.socket.remoteDevice), true)
                val preferred = tag == "BT-S" && (held.tag != "BT-S" || samePeer)
                if (!preferred) {
                    reject("inbound-preparation-already-held")
                    return
                }
                rejectSocket(held.transport, held.tag, "primary-inbound-preferred", held.worker)
            }
            preparation.held = HeldInbound(transport, worker, tag, arrival, ticket)
            logAdmission("$tag: 保留入站 RFCOMM，等待本轮端点处理就绪 attempt=${preparation.attempt} ticket=$ticket")
            return
        }
        releaseSupersededFirstPair()
        if (profileId == HeadUnitProfiles.BMW_ID6.id && isSessionActive && tag == "BT-MARKER") {
            reject("duplicate-marker")
            return
        }
        if (promoted) {
            worker.links?.inbound(peerAddress, outboundCarSelection())
            if (ccnc) worker.ccncLink.restart(peerAddress)
            noteInboundAdmission(arrival.copy(uptime = SystemClock.uptimeMillis()))
        }
        cancelBmwProbe("inbound $tag")
        if (cafeReservations.pending != null || legacyReplacement != null) {
            reject("inbound-handoff-already-pending")
            return
        }
        val restart = if (profile.id == HeadUnitProfiles.LANTONDA_T113_ID && tag == "BT-S" && peerAddress != null)
            io.github.hypercar.session.HyperCarRepo.t113Reconnect.outbound(peerAddress) else null
        if (restart != null) {
            val old = sessionOwner.get()
            if (arrival.attempt != restart.attempt || old != null &&
                (!restart.peer.equals(safeAddress(old.socket.remoteDevice), true) ||
                    io.github.hypercar.session.HyperCarRepo.hasAirPlayTransport || sessionEndpoints.hasCurrentEndpoint) ||
                !restart.reserveInbound(transport.registration, old?.registration)) {
                reject("t113-inbound-not-current")
                return
            }
            // The old socket may be blocked in close() at the silence deadline.
            // Retire only its registration, never a snapshot containing the newcomer.
            if (old != null) {
                old.revokeEndpointPublication()
                rfcomm.forget(old)
                sessionOwner.compareAndSet(old, null)
                cancelAdmittedSocket(old)
            }
            logAdmission("BT-PHASE1: T113 入站接管 old=${old?.registration} new=${transport.registration}")
            startInboundWorker(transport, worker, tag, ticket, arrival, reconnect = restart)
            return
        }
        if (isSessionActive) {
            // 额外身份入口只补充发现，不能用它的探测替换正在建立的主 iAP2 会话。
            if (tag == "BT-MARKER") {
                logAdmission("$tag: 已有 iAP2 会话，关闭额外入口连接并保留原会话")
                reject("duplicate-marker")
                return
            }
            // **本轮已拿到凭据（端点）**才拒绝新连入；还在等凭据的「空转轮次」必须让位：
            // 车机只有在**新一轮** iAP2 里才会给档案 B 的能力清单，而我们又不肯为了
            // 换轮去主动拆链（拆链会让车机收起 CarPlay 图标，2026-10-25 现场定谳）。
            // 所以由车机发起的新连接来顶替旧会话——既不拆链，也不挡路。
            // The invitation can arrive on Wi-Fi without fresh Bluetooth credentials.
            // Once AirPlay owns a transport, let the car retire the active RFCOMM.
            if (io.github.hypercar.session.HyperCarRepo.hasAirPlayTransport) {
                reject("active-session-during-airplay")
                return
            }
            if (profileId == "bmw_id85" && tag == "BT-S" && peerAddress != null) {
                val retained = cafeReservations.reserveAfterPeerClose(
                    arrival.attempt, activePrimaryInbound, transport,
                    sameBondedPeer = { old, incoming -> sameBondedPeer(old, incoming, peerAddress) },
                ) { handoff -> startInboundWorker(transport, worker, tag, ticket, arrival, handoff) }
                if (retained != null) {
                    if (retained) {
                        armCafeDeadline(worker, ticket)
                        cafeReservations.pending?.old?.takeUnless { it.socketClosed }?.let { old ->
                            rfcommCleanup.execute { old.endIo() }
                        }
                        logAdmission("$tag: 保留同一车机的入站 RFCOMM，等待已断开的旧 …cafe 会话退出 peer=$peerAddress")
                    } else {
                        reject("inbound-handoff-attempt-retired")
                    }
                    return
                }
            }
            val previousOwner = sessionOwner.get()
            val sameBmwPeer = profileId == "bmw_id85" && tag == "BT-S" && previousOwner != null &&
                peerAddress != null && sameBondedPeer(previousOwner.socket, socket, peerAddress)
            if (sessionEndpoints.hasCurrentEndpoint &&
                !(sameBmwPeer && io.github.hypercar.session.HyperCarRepo.endedAirPlayOwnsRfcomm(previousOwner.registration))) {
                logAdmission("$tag: 已有 iAP2 会话在跑且已拿到凭据，忽略新的连入 addr=${peerAddress ?: "?"}")
                reject("productive-session")
                return
            }
            val old = activeCaffSocket
            if (tag == "BT-S" && old != null && peerAddress != null &&
                (profileId == "bmw_id85" || profileId == HeadUnitProfiles.BMW_ID6.id)) {
                val samePeer = peerAddress.equals(safeAddress(old.socket.remoteDevice), true)
                val ready = { handoff: BmwCaffHandoff<RfcommTransport<BluetoothSocket>> ->
                    startInboundWorker(transport, worker, tag, ticket, arrival, handoff)
                }
                // A first-pair Detect may be in flight. Wait for that registration to exit
                // instead of guessing when its reader will release the session.
                val retained = when {
                    profileId == HeadUnitProfiles.BMW_ID6.id -> cafeReservations.reserveId6FirstPair(
                        arrival.attempt, activeCaffAttempt, old, transport, samePeer, ready)
                    samePeer -> cafeReservations.reserve(activeCaffAttempt, old, transport, ready)
                    else -> null
                }
                if (retained != null) {
                    if (!retained) {
                        reject("inbound-handoff-attempt-retired")
                        return
                    }
                    activeCaffSocket = null // Discard late endpoint callbacks from the retiring worker.
                    armCafeDeadline(worker, ticket)
                    logAdmission("$tag: 保留入站 RFCOMM，等待旧 …caff 握手退出 profile=$profileId attempt=$activeCaffAttempt")
                    cancelAdmittedSocket(old)
                    return
                }
            }
            if (sameBmwPeer) {
                val retained = cafeReservations.reserve(arrival.attempt, previousOwner, transport) { handoff ->
                    startInboundWorker(transport, worker, tag, ticket, arrival, handoff)
                }
                if (!retained) {
                    reject("inbound-handoff-attempt-retired")
                    return
                }
                armCafeDeadline(worker, ticket)
                cancelAdmittedSocket(previousOwner)
                return
            }
            logAdmission("$tag: 车机重新连入（上一轮仍在等凭据）——结束旧会话让位给新一轮 addr=${peerAddress ?: "?"}")
            legacyReplacement = transport
            val deadline = cafeHandoffTimer.schedule({
                synchronized(this) {
                    if (legacyReplacement === transport) {
                        legacyReplacement = null
                        reject("previous-session-close-timeout")
                    }
                }
            }, BMW_INBOUND_HANDOFF_MILLIS, TimeUnit.MILLISECONDS)
            closeAfterAdmission(rfcomm.captureClose(includeWaiting = false)) {
                sleepQuietly(500)
                synchronized(this) {
                    if (legacyReplacement !== transport) return@closeAfterAdmission
                    legacyReplacement = null
                    deadline.cancel(false)
                    if (isSessionActive) reject("previous-session-still-closing")
                    else startInboundWorker(transport, worker, tag, ticket, arrival)
                }
            }
            return
        }
        startInboundWorker(transport, worker, tag, ticket, arrival)
    }

    @Synchronized fun retireCafeHandoff(attempt: Long, reason: String, currentInvite: (() -> Boolean)?, peer: String?) {
        val retired = cafeReservations.retire(attempt,
            matchesPeer = { peer == null || peer.equals(safeAddress(it.socket.remoteDevice), true) },
            currentInvite = currentInvite)
        if (retired) logAdmission("BT-CAFF#$attempt: 撤销尚未接管的 …cafe reason=$reason")
    }

    private fun sameBondedPeer(old: BluetoothSocket, next: BluetoothSocket, peer: String): Boolean =
        peer.equals(safeAddress(old.remoteDevice), true) && isBonded(next.remoteDevice)

    private fun cancelLegacyReplacement() {
        val held = legacyReplacement ?: return
        legacyReplacement = null
        cancelAdmittedSocket(held)
    }

    private fun armCafeDeadline(worker: AcceptWorker, ticket: Long) {
        val held = cafeReservations.pending ?: return
        held.setDeadline(cafeHandoffTimer.schedule({
            val expired = synchronized(this) {
                cafeReservations.expire(held) { old ->
                    if (!running || acceptWorker !== worker || generation.get() != worker.generation ||
                        !sessions.allows(ticket) ||
                        !old.canReleaseForCafe(profileId == HeadUnitProfiles.BMW_ID6.id)) return@expire false
                    val owner = sessionOwner.get()
                    if (owner != null && owner !== old) return@expire false
                    old.revokeEndpointPublication()
                    rfcomm.forget(old)
                    sessionOwner.compareAndSet(old, null)
                    if (activePrimaryInbound === old) activePrimaryInbound = null
                    true
                }
            }
            if (expired) logAdmission("BT-S: …cafe 交接等待旧线程超时 oldSocketClosed=${held.old.socketClosed}")
        }, BMW_INBOUND_HANDOFF_MILLIS, TimeUnit.MILLISECONDS))
    }

    @Synchronized private fun caffWorkerExited(transport: RfcommTransport<BluetoothSocket>) {
        if (activeCaffSocket !== transport) return
        // finishWhenSocketClosed still owns retirement if another thread is closing the socket.
        if (profileId == HeadUnitProfiles.BMW_ID6.id && transport.firstPairPending &&
            sessionOwner.get() === transport) return
        activeCaffSocket = null
    }

    private fun startInboundWorker(transport: RfcommTransport<BluetoothSocket>, worker: AcceptWorker, tag: String,
                                   ticket: Long, arrival: RfcommStamp, handoff: BmwCaffHandoff<RfcommTransport<BluetoothSocket>>? = null,
                                   reconnect: T113Reconnect.Round? = null) {
        Thread({
            try {
                runSession(transport, tag, ticket, arrival, socketWorker = worker, handoff = handoff, reconnect = reconnect)
            } finally {
                if (reconnect?.inboundEnded(transport.registration) == true) {
                    logAdmission("BT-PHASE1: T113 入站未取得凭据，恢复剩余出站机会 attempt=${reconnect.attempt}")
                    worker.outboundRetry.offer(Unit)
                }
            }
        }, "iap2-bt-session").apply {
            isDaemon = true
            start()
        }
    }

    // ---- 出站：主动连入车机 ----

    @Synchronized private fun cancelBmwProbe(reason: String) {
        val probe = bmwProbe ?: return
        if (!probe.finished) logAdmission("BT-CAFF#${probe.attempt}: yield reason=$reason")
        probe.cancel()
        bmwProbe = null
    }

    /** Local service records only. Never stop the transport or change the session ticket. */
    private fun republishMguSdp(worker: AcceptWorker, ticket: Long, tag: String, mode: String,
                                probe: BmwCaffProbe, peer: String, selection: RfcommCarSelection?,
                                current: () -> Boolean) {
        val accepted = worker.accepted.get()
        val prefix = "$tag: stage=local_sdp_republish mode=$mode bluetooth_id=$bluetoothId " +
            "generation=${worker.generation} scope=local peer_sdp_eir=unverified"
        fun sameListener() = running && acceptWorker === worker && generation.get() == worker.generation &&
            markerEnabled && sessions.allowsOutbound(ticket)
        fun busy() = isSessionActive || rfcomm.session.get() != null || rfcomm.pending.get() != null
        fun inbound() = worker.admitting.get() != 0L || worker.accepted.get() != accepted
        var withdrawn = "listener_changed"
        fun idle(): Boolean {
            withdrawn = when {
                !sameListener() -> "listener_retired"
                busy() -> "iap2_busy"
                sessionInFlight() -> "ctrl_or_airplay"
                inbound() -> "inbound"
                !current() -> "reconnect_superseded"
                else -> return true
            }
            return false
        }

        val (discovery, phone) = synchronized(markerLock) {
            carPlayMarkers[CarPlayBluetoothMarker.Service.DISCOVERY] to
                carPlayMarkers[CarPlayBluetoothMarker.Service.PHONE]
        }
        if (discovery == null || phone == null || !discovery.isRegistered || !phone.isRegistered) {
            logAdmission("$prefix result=skipped reason=markers_not_ready")
            return
        }
        val started = SystemClock.elapsedRealtime()
        var failure: String? = null
        var queued = "none"
        fun withdraw(server: BluetoothServerSocket, primary: Boolean) {
            if (!sameListener() || busy() || probe.finished || sessionInFlight()) return
            // No accept worker has ever owned this server. Bound the last read
            // to the rollback path, outside all monitors, never on a live listener.
            val socket = runCatching { server.accept(10) }.getOrNull() ?: return
            val entry = if (primary) "BT-S" else "BT-MARKER"
            var handedOff = false
            try {
                val arrival = captureRfcommStamp(SystemClock.uptimeMillis())
                val remote = safeAddress(socket.remoteDevice)
                synchronized(this) {
                    // Any accept can interrupt publication, including a rejected
                    // peer. Only an admitted car can supersede a queued socket.
                    if (bmwProbe !== probe || !sameListener() || busy() || sessionInFlight()) return@synchronized
                    val stamp = probe.stagedArrival(arrival, selection, peer, remote, lastInboundAdmission.get())
                    if (stamp != null && matchesArrivalSelection(stamp, peer)) {
                        acceptSocket(socket, worker, entry, stamp)
                        handedOff = true
                    }
                }
            } finally {
                queued = if (handedOff) entry else "stale"
                if (!handedOff) runCatching { socket.close() }
            }
        }
        val published = worker.listener.refreshWithMarkers(discovery.listener, phone.listener, ::idle, ::withdraw) { index, error ->
            val service = when (index) {
                0 -> "cafe"
                1 -> "discovery"
                else -> "phone"
            }
            failure = "failed service=$service ${bluetoothError(error)}"
        }
        val result = if (published) "published" else failure ?: "withdrawn reason=$withdrawn"
        logAdmission("$prefix order=cafe,discovery,phone result=$result queued_inbound=$queued " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - started} accepted_delta=${worker.accepted.get() - accepted}")
    }

    /** Called on the attempt's IO job. The Bluetooth accept thread remains available during SDP/connect. */
    @SuppressLint("MissingPermission")
    internal fun pollBmwProbe(probe: BmwCaffProbe, device: BluetoothDevice, since: Long, ctrlReady: Boolean,
                              targetAclOnline: (() -> Boolean?)?, id6TargetCurrent: (() -> Boolean)?,
                              firstDetectCurrent: (() -> Boolean)?,
                              reconnect: BmwCaffProbe.ReconnectCheck?,
                              valid: () -> Boolean) {
        val ticket = sessions.ticket() ?: return
        val id6 = profileId == HeadUnitProfiles.BMW_ID6.id
        val selectionRevision = targetRevision.get()
        val selection = carSelectionProvider?.invoke()
        if (carSelectionProvider != null && selection == null) return
        val address = device.address
        val compatibilityTarget = profile.compatibilityCaffTarget
        val compatibility = compatibilityTarget != null
        fun targetCurrent() = when {
            selection != null && !selection.isCurrent(carSelectionProvider?.invoke()) -> false
            id6 -> targetRevision.get() == selectionRevision && selection != null && address.equals(selection.target, true)
            compatibility -> compatibilityTarget.equals(address, true) && compatibilityTarget.equals(targetProvider(), true)
            else -> true
        }
        fun inboundWon() = lastInboundAdmission.get()?.let {
            it.isForCarSelection(selection?.generation) && it.uptime >= since && !id85Inbound.stale(it)
        } == true
        fun eligible() = running && isListening && sessions.allowsOutbound(ticket) && valid() &&
            !probe.finished && !isSessionActive && !inboundWon() &&
            (!(id6 || compatibility) || rfcommAccepting) && targetCurrent() &&
            device.bondState == BluetoothDevice.BOND_BONDED
        fun id6DialCurrent() = !id6 || valid() && targetCurrent()
        if (!eligible()) return
        val profiles = BtProfiles.connectedNames(appContext, device.address, classicOnly = true)
        val pairedCtrl = probe.id85Reconnect && ctrlReady && targetAclOnline == null &&
            BmwCaffProbe.isPairedMgu(profile.id, compatibility, SettingsStore.isCarPaired(address))
        // Never fall through to the legacy cache path when proof/observation
        // was lost between the session snapshot and this profile sample.
        if (pairedCtrl != (reconnect != null)) return
        val fresh = reconnect?.takeIf { profiles.isNotEmpty() || it.offlineDue }
        val onlineQuery = fresh != null && profiles.isNotEmpty()
        fun reconnectCurrent() = fresh == null || rfcommAccepting && fresh.current()
        fun mayContinue() = reconnectCurrent() && eligible() && targetAclOnline?.invoke() != false
        fun canStart(worker: AcceptWorker?): Boolean {
            if (reconnect == null) return true
            if (worker == null) return false
            val accepted = worker.accepted.get()
            return reconnectCurrent() && targetCurrent() && !probe.finished &&
                reconnect.mayStart({
                    worker !== acceptWorker || worker.admitting.get() != 0L || worker.accepted.get() != accepted
                }) { !inboundWon() && valid() }
        }
        val origin: AcceptWorker?
        synchronized(this) {
            if (!eligible()) return
            origin = acceptWorker
            if (!canStart(origin)) return
            if (bmwProbe !== probe) {
                cancelBmwProbe("new attempt")
                bmwProbe = probe
                if (compatibility) {
                    logAdmission("BT-CAFF#${probe.attempt}: 兼容模式等待车机拨入 ${probe.inboundGraceMs}ms，随后只查询本轮目标的 SDP")
                } else if (!id6) {
                    logAdmission("BT-CAFF#${probe.attempt}: stage=first_profile_sample peer=${device.address} " +
                        "classic_profiles=$profiles ctrl_ready=$ctrlReady " +
                        "dial_gate=${if (profiles.isEmpty()) "waiting_for_classic_profile" else "inbound_grace"}")
                }
            }
            val online = compatibility || (targetAclOnline?.invoke() ?: profiles.isNotEmpty())
            when (probe.poll(device.address.takeIf { online }, SystemClock.uptimeMillis(), ctrlReady,
                    freshOnline = onlineQuery)) {
                BmwCaffProbe.Decision.WAIT -> if (online || fresh == null) return
                BmwCaffProbe.Decision.CHECK_ONLINE -> Unit
                BmwCaffProbe.Decision.ENTER_CTRL_GRACE -> {
                    logAdmission("BT-CAFF#${probe.attempt}: 本车 Wi-Fi ctrl 已注册并监听；优先等 …cafe/ctrl，ctrl 连续就绪 ${BmwCaffProbe.CTRL_GRACE_MS}ms 或经典配置文件连续在线达到此时长后才兜底，上线至少等 ${probe.inboundGraceMs}ms（尚未收到邀请）")
                    return
                }
                BmwCaffProbe.Decision.DIAL -> id85Inbound.dialing(probe)
            }
        }
        val tag = "BT-CAFF#${probe.attempt}"
        val sdpStarted = SystemClock.elapsedRealtime()
        val mode = if (onlineQuery) "online" else "offline"
        fun checkReconnect(stage: String): Pair<Boolean, Boolean>? {
            if (fresh == null || !mayContinue() || !canStart(origin)) return null
            val verified = fresh.verify()
            val audio = if (verified) BtProfiles.classicAudioState(appContext, address,
                allowPartialOnline = onlineQuery) else null
            val reason = when {
                !verified -> "target_or_hotspot_unverified"
                audio == null -> "profiles_unknown"
                (audio.first || audio.second) != onlineQuery -> "classic_changed"
                !mayContinue() || !canStart(origin) -> "superseded"
                else -> return audio
            }
            if (probe.noteReconnectBlock("$mode:$reason"))
                logAdmission("$tag: ${mode}_reconnect stage=$stage skip=$reason")
            return null
        }
        var cacheReads = 0
        fun readCache(): Boolean {
            if (!probe.id85FirstPair) return hasCachedIap2Service(device)
            val uuids = runCatching { device.uuids?.map { it.uuid } }.getOrNull()
            logAdmission("$tag: SDP first_pair=${probe.id85FirstPair} cache_read=${++cacheReads} ${bmwUuidSummary(uuids)}")
            return uuids?.contains(ACCESSORY_IAP2_UUID) == true
        }
        val query = if (fresh != null) {
            val state = checkReconnect("before_sdp") ?: return
            val request = (if (onlineQuery) probe.startOnlineQuery(state) else probe.startOfflineQuery(state)) ?: return
            logAdmission("$tag: ${mode}_reconnect ctrl_grace_ms=${BmwCaffProbe.CTRL_GRACE_MS} " +
                "target_verified=true hfp=${state.first} a2dp=${state.second} fresh_sdp=true inbound_priority=true")
            request
        } else null
        val service = if (query != null) {
            // Do not accept a cached UUID before the fetch, after a timeout or on an explicit absence.
            try {
                fun waitingForSdp() = !query.invalidated && !sessionInFlight() && mayContinue() && canStart(origin)
                if (!waitingForSdp()) return
                if (origin != null && probe.claimLocalSdp(query)) {
                    // Do not arm ACTION_UUID until local publication and its Binder calls have finished.
                    republishMguSdp(origin, ticket, tag, mode, probe, address, selection) {
                        canStart(origin) && !query.invalidated && !probe.finished
                    }
                    if (query.invalidated || checkReconnect("after_republish") == null) return
                }
                BmwCaffProbe.Service(freshIap2Service(device, ::waitingForSdp,
                    tag, query = query), "$mode-fresh")
            } finally {
                probe.finishReconnectQuery(query)
            }
        } else probe.resolveService(id6, compatibility, ::mayContinue,
            cached = ::readCache,
            confirmOnline = {
                BtProfiles.connectedNames(appContext, address, classicOnly = true).isNotEmpty() &&
                    !io.github.hypercar.session.PairingEvidence.read(appContext.filesDir, address).receiverCredentialPresent
            },
            onQuickAbsent = { elapsed ->
                logAdmission("$tag: SDP quick_absent elapsed_ms=$elapsed delay_ms=${BmwCaffProbe.CONFIRM_DELAY_MS} inbound_priority=true")
            },
            fetch = { timeout ->
                if (!probe.id85FirstPair) freshIap2Service(device, ::mayContinue, tag, timeout, probe.sdpDone)
                else probe.newUuidQuery()?.let { firstPairQuery ->
                    freshIap2Service(device, ::mayContinue, tag, timeout, query = firstPairQuery)
                } ?: "cancelled"
            },
        )
        logAdmission("$tag: SDP result=${service.result} source=${service.source} " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - sdpStarted} profiles=$profiles")
        if (query != null) {
            if (service.result != "present" || query.invalidated || !mayContinue() || !canStart(origin)) return
        } else {
            if (!probe.recordSdp(service.result == "present")) return
            val stillOnline = compatibility || (targetAclOnline?.invoke()
                ?: BtProfiles.connectedNames(appContext, device.address, classicOnly = true).isNotEmpty())
            if (!mayContinue() || !stillOnline) {
                logAdmission("$tag: RFCOMM skipped; attempt superseded or target Bluetooth offline")
                probe.cancel()
                return
            }
        }
        logAdmission("$tag: RFCOMM stage=socket_create uuid=…caff")
        val socket = try {
            device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID)
        } catch (error: Exception) {
            if (error !is IOException && error !is SecurityException) throw error
            logAdmission("$tag: RFCOMM stage=socket_create failed ${bluetoothError(error)}")
            if (query == null) probe.cancel()
            return
        }
        val transport = rfcomm.register(socket)
        // Creating the socket may race a profile reconnect. Reserve the single
        // dial only after that Binder call, leaving the regular online path intact.
        if (query != null) {
            var claimed = false
            try {
                val audio = checkReconnect("before_connect") ?: return
                synchronized(this) {
                    if (bmwProbe !== probe || transport.localStopRequested ||
                        !probe.claimReconnectDial(query, service.result, audio) { canStart(origin) }) return
                    id85Inbound.dialing(probe)
                    claimed = true
                }
            } finally {
                if (!claimed) transport.cancelSocket()
            }
        }
        if (!probe.attach { cancelAdmittedSocket(transport) }) {
            logAdmission("$tag: RFCOMM stage=socket_attach result=cancelled")
            transport.cancelSocket()
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val connectStarted = SystemClock.elapsedRealtime()
        val timeout = Runnable {
            if (!probe.expireDial()) return@Runnable
            logAdmission("$tag: RFCOMM stage=connect result=timeout elapsed_ms=${SystemClock.elapsedRealtime() - connectStarted} budget_ms=8000")
        }
        handler.postDelayed(timeout, 8_000)
        var handedToWorker = false
        fun id85Waiting() = reconnectCurrent() && targetCurrent() && valid() && !inboundWon() && !transport.localStopRequested
        try {
            // checkReconnect already sampled the bond immediately before the shared
            // claim. Only fast admission reads should follow that reservation.
            if (query == null && !mayContinue()) return
            logAdmission("$tag: RFCOMM stage=connect peer=${device.address} uuid=…caff budget_ms=8000")
            try {
                if (!id6DialCurrent() || (id6 && transport.localStopRequested)) return
                if (probe.id85Dial) {
                    if (!probe.connectId85(::id85Waiting, { canStart(origin) }, socket::connect)) {
                        logAdmission("$tag: RFCOMM stage=connect result=withdrawn")
                        return
                    }
                } else socket.connect()
            } catch (error: Exception) {
                if (error !is IOException && error !is SecurityException) throw error
                logAdmission("$tag: RFCOMM stage=connect failed ${bluetoothError(error)} " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - connectStarted} cancelled=${probe.finished} timeout=${probe.dialTimedOut}")
                return
            }
            val stillEligible = mayContinue()
            logAdmission("$tag: RFCOMM stage=connect result=connected elapsed_ms=${SystemClock.elapsedRealtime() - connectStarted} current=$stillEligible")
            if (!stillEligible) return
            Thread({
                try {
                    runSession(transport, tag, ticket, caffAttempt = probe.attempt,
                        probeAdmission = {
                            (mayContinue() && id6DialCurrent() && probe.promote(::id85Waiting)).also {
                                logAdmission("$tag: RFCOMM stage=handshake_admission result=${if (it) "accepted" else "withdrawn"}")
                            }
                        }, socketWorker = origin,
                        probeFirstPairTarget = {
                            targetRevision.get() == selectionRevision && targetCurrent() &&
                                (!id6 || id6TargetCurrent?.invoke() != false)
                        },
                        initialDetectAllowed = firstDetectCurrent?.takeIf { id6 }?.let { isCurrent ->
                            { !probe.cancelled && targetCurrent() && isCurrent() }
                        })
                } finally {
                    probe.cancel()
                    caffWorkerExited(transport)
                }
            }, "iap2-bmw-caff").apply { isDaemon = true; start() }
            handedToWorker = true
        } finally {
            handler.removeCallbacks(timeout)
            if (!handedToWorker) probe.cancel()
        }
    }

    private fun bluetoothError(error: Throwable): String {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            (error as? BluetoothSocketException)?.errorCode
        } else null
        return "exception=${error.javaClass.simpleName} error_code=${code ?: "unavailable"} message=${error.message}"
    }

    @SuppressLint("MissingPermission")
    private fun ccncTarget(device: BluetoothDevice, peer: String, selection: RfcommCarSelection): Boolean {
        selection.target?.let { return it.equals(peer, true) }
        val candidate = autoPeer(device, SettingsStore.isCarPaired(peer))
        return CcncLink.automaticCar(candidate.copy(cachedIap2 = hasCachedIap2Service(device)))
    }

    @SuppressLint("MissingPermission")
    private fun refreshCcncBond(worker: AcceptWorker, device: BluetoothDevice, peer: String) {
        val selection = outboundCarSelection() ?: return
        val ticket = sessions.ticket() ?: return
        if (!ccncTarget(device, peer, selection) || !selection.isCurrent(outboundCarSelection())) return
        val revision = worker.ccncLink.restart(peer)
        val launch = silentAttempt()
        worker.outboundRetry.offer(Unit)
        val baseline = sessionStartCount
        fun current() = running && acceptWorker === worker && worker.ccncLink.revision == revision &&
            sessions.allowsOutbound(ticket) && selection.isCurrent(outboundCarSelection()) &&
            sessionStartCount == baseline && !isSessionActive && !sessionInFlight()
        Thread({
            sleepQuietly(200)
            if (!current() || runCatching { device.bondState }.getOrNull() != BluetoothDevice.BOND_BONDED) return@Thread
            var refreshError: IOException? = null
            val replaced = worker.listener.refresh(::current) { refreshError = it }
            if (!current()) return@Thread
            val reason = refreshError?.let { " refresh_error=${bluetoothError(it)}" }.orEmpty()
            log("BT-CCNC: paired listener_refreshed=$replaced listening=$isListening inbound_grace_ms=8000$reason")
            val token = "ccnc-" + java.util.UUID.randomUUID()
            val owner = android.os.Binder()
            val result = runCatching {
                io.github.hypercar.spike.SpikeShell.startBluetoothDiscoverable(owner, token, 180)
            }.getOrNull()
            log("BT-CCNC: discoverable=180s result=${result?.substringBefore(' ') ?: "unavailable"}")
            if (result?.startsWith("OK") == true) {
                try {
                    val end = SystemClock.elapsedRealtime() + 180_000
                    while (current() && SystemClock.elapsedRealtime() < end) sleepQuietly(500)
                } finally {
                    runCatching { io.github.hypercar.spike.SpikeShell.stopBluetoothDiscoverable(token) }
                    java.lang.ref.Reference.reachabilityFence(owner)
                }
            } else if (result?.startsWith("SKIP") != true && current()) {
                // Bond refresh has its own Activity fallback outside ReconnectDiscoverability.
                // Never dismiss an explicit manual request or the first pairing of another car.
                if (!CcncLink.allowBondPrompt(launch, silentAttempt(), SettingsStore.isCarPaired(peer))) {
                    log("BT-CCNC: skipped discoverability prompt for silent or retired launch")
                    return@Thread
                }
                runCatching {
                    appContext.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { log("BT-CCNC: discoverable prompt failed ${it.javaClass.simpleName}") }
            }
        }, "iap2-ccnc-bond").apply { isDaemon = true; start() }
    }

    @SuppressLint("MissingPermission")
    private fun noteCcncAclConnected(worker: AcceptWorker, device: BluetoothDevice, peer: String) {
        if (acceptWorker !== worker) return
        val selection = outboundCarSelection() ?: return
        if (ccncTarget(device, peer, selection) && selection.isCurrent(outboundCarSelection()) &&
            worker.ccncLink.connected(peer)) worker.outboundRetry.offer(Unit)
    }

    private fun connectLoop(worker: AcceptWorker) {
        val bondReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!running || generation.get() != worker.generation) return
                if (intent.action == BluetoothDevice.ACTION_UUID) {
                    val scan = worker.autoScan
                    if (scan == null && !linkDial) return
                    @Suppress("DEPRECATION")
                    val other = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    if (targetProvider() != null) return
                    @Suppress("DEPRECATION")
                    val services = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                    if (services?.any { (it as? android.os.ParcelUuid)?.uuid == ACCESSORY_IAP2_UUID } == true &&
                        runCatching { other.bondState }.getOrNull() == BluetoothDevice.BOND_BONDED &&
                        autoPeer(other, SettingsStore.isCarPaired(other.address)).eligible) {
                        if (linkDial) signalLink(worker, other.address, LinkDialBudget.Event.SERVICE)
                        else if (scan != null && worker.autoScan === scan) scan.report(other.address)
                    }
                    return
                }
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val bonded = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) ==
                    BluetoothDevice.BOND_BONDED
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val peer = safeAddress(device)
                val target = targetProvider()
                if (ccnc && bonded && device != null && peer != null &&
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR) == BluetoothDevice.BOND_BONDING)
                    refreshCcncBond(worker, device, peer)
                if (CarTargetPolicy.matchesSelectedBond(target, peer, bonded)) worker.outboundRetry.offer(Unit)
                else if (bonded && target == null && device != null && peer != null) {
                    val scan = worker.autoScan
                    if (scan != null && autoPeer(device, SettingsStore.isCarPaired(peer)).eligible) scan.bonded(peer)
                }
                if (linkDial && bonded && peer != null) signalLink(worker, peer, LinkDialBudget.Event.BONDED)
            }
        }
        val linkReceiver = if (linkDial || ccnc) object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                val type = runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
                if (!CarAclPolicy.isClassicCarLink(transport, type)) return
                val peer = safeAddress(device) ?: return
                when (intent.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        if (linkDial) signalLink(worker, peer, LinkDialBudget.Event.CONNECTED)
                        if (ccnc) noteCcncAclConnected(worker, device, peer)
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (ccnc) {
                        worker.ccncLink.disconnected(peer)
                    } else if (linkDial) synchronized(this@Iap2Bluetooth) {
                        if (acceptWorker !== worker) return
                        worker.links?.disconnect(peer)
                        io.github.hypercar.bluetooth.CarProfileGuard.onCorsairDisconnected(peer)
                        worker.outboundRetry.offer(Unit)
                    }
                }
            }
        } else null
        fun register(receiver: BroadcastReceiver, action: String, unavailable: String,
            extraAction: String? = null): Boolean = runCatching {
            val filter = IntentFilter(action).apply { if (extraAction != null) addAction(extraAction) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
        }.onFailure { log("BT-C: $unavailable ${bluetoothError(it)}") }.isSuccess
        val bondRegistered = register(bondReceiver, BluetoothDevice.ACTION_BOND_STATE_CHANGED,
            "配对状态监听不可用，继续定时检查", BluetoothDevice.ACTION_UUID)
        val linkRegistered = linkReceiver?.let {
            register(it, BluetoothDevice.ACTION_ACL_CONNECTED, "蓝牙链路监听不可用",
                BluetoothDevice.ACTION_ACL_DISCONNECTED)
        } ?: false
        try {
            val links = worker.links
            if (links == null) dialOutbound(worker) else dialLinked(worker, links)
        } catch (_: InterruptedException) {
            // stop() interrupts this dedicated thread, including waits in the Bluetooth stack.
            Thread.currentThread().interrupt()
        } finally {
            if (bondRegistered) runCatching { appContext.unregisterReceiver(bondReceiver) }
            if (linkReceiver != null && linkRegistered) runCatching { appContext.unregisterReceiver(linkReceiver) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun dialOutbound(worker: AcceptWorker) {
        val myGeneration = worker.generation
        val adapter = adapterOrNull() ?: return
        var inboundGraceDone = false
        val selectedDiagnostics = SelectedServiceDiagnostics()
        val fallback = if (ccnc) CcncFallback() else null
        while (running && generation.get() == myGeneration) {
            if (Thread.currentThread().isInterrupted) return
            // 会话期间静默：两条 RFCOMM 会互相踩（见 sessionOwner 注释）
            val ticket = sessions.ticket()
            if (ticket == null || sessions.outboundPausedForWifi || isSessionActive || !canStartSession()) {
                if (!worker.awaitOutboundRetry(2_000)) return
                continue
            }
            // 首轮先给车机主动连入的机会——但只对「会因此断配置文件」的档案有意义：
            // 宝马档案压根不断 HFP/A2DP（车机自己会在 ACL 连上后 ~4s 连入 iAP2），
            // 等这 8s 只会白白推迟出站探测。
            if (profile.dropProfilesBeforeIap2 && !inboundGraceDone) {
                inboundGraceDone = true
                val deadline = SystemClock.uptimeMillis() + INBOUND_GRACE_MILLIS
                while (running && generation.get() == myGeneration &&
                    sessions.allowsOutbound(ticket) && !isSessionActive && SystemClock.uptimeMillis() < deadline
                ) {
                    sleepQuietly(250)
                }
                if (!sessions.allowsOutbound(ticket) || isSessionActive || !running || generation.get() != myGeneration) continue
                log("BT-C: ${INBOUND_GRACE_MILLIS / 1000}s 内车机未主动连入——改走出站（会先断开该车机的 HFP/A2DP）")
            }
            worker.outboundRetry.poll()
            // Bind even a slow target lookup to the attempt that started it.
            val stamp = captureRfcommStamp(SystemClock.uptimeMillis())
            val selection = outboundCarSelection()
            if (selection == null) {
                if (!worker.awaitOutboundRetry(RETRY_DELAY_MILLIS)) return
                continue
            }
            val explicitTarget = selection.target
            val preferred = preferredProvider()
            val baseline = sessionStartCount
            val round = fallback?.let { CcncFallback.Round(ticket, selection, stamp.attempt, baseline, worker.ccncLink.revision) }
            if (fallback != null && round != null) {
                val delay = fallback.remaining(round, SystemClock.elapsedRealtime())
                if (delay > 0 || !fallback.available(round) || sessionInFlight()) {
                    if (!worker.awaitOutboundRetry(if (delay > 0) delay.coerceAtMost(1000) else 1000)) return
                    continue
                }
            }
            fun candidateCurrent(dialling: String?) = running && acceptWorker === worker && !Thread.currentThread().isInterrupted &&
                sessions.allowsOutbound(ticket) && !isSessionActive && sessionStartCount == baseline &&
                selection.isCurrent(outboundCarSelection()) &&
                (if (round == null) preferredProvider() == preferred else
                    CcncLink.preferenceCurrent(preferred, preferredProvider(), dialling) &&
                        worker.ccncLink.revision == round.linkRevision && !sessionInFlight())
            fun current() = candidateCurrent(null)
            // Explicit selections already identify the peer. Read its system bond directly;
            // SDP and the adapter's bonded-device list are only needed for auto discovery.
            val targetDevice = explicitTarget?.let { runCatching { adapter.getRemoteDevice(it) }.getOrNull() }
            val targetBond = targetDevice?.let { runCatching { it.bondState }.getOrNull() }
            val scan = if (explicitTarget == null) AutoServiceWake { worker.outboundRetry.offer(Unit) } else null
            worker.autoScan = scan
            val devices = when {
                scan != null -> candidateDevices(adapter, preferred, stamp, scan) {
                    current() && worker.outboundRetry.isEmpty()
                }
                CarTargetPolicy.matchesSelectedBond(explicitTarget, safeAddress(targetDevice),
                    targetBond == BluetoothDevice.BOND_BONDED) -> listOfNotNull(targetDevice).asSequence()
                else -> emptySequence()
            }
            if (explicitTarget != null) onBluetoothStep(stamp, when (targetBond) {
                BluetoothDevice.BOND_NONE -> BluetoothStep.SELECTED_UNPAIRED
                BluetoothDevice.BOND_BONDING -> BluetoothStep.SELECTED_PAIRING
                BluetoothDevice.BOND_BONDED -> BluetoothStep.SELECTED_BONDED
                else -> BluetoothStep.SELECTED_UNKNOWN
            })
            val candidates = devices.iterator()
            val found = candidates.hasNext()
            val stillCurrent = current()
            if (found || !stillCurrent) {
                scan?.close()
                worker.autoScan = null
            }
            if (!stillCurrent) continue
            onBluetoothStep(stamp, if (found) BluetoothStep.CANDIDATE else BluetoothStep.NO_CANDIDATE)
            if (!found) {
                if (explicitTarget != null) {
                    val state = when (targetBond) {
                        BluetoothDevice.BOND_NONE -> "系统尚未配对"
                        BluetoothDevice.BOND_BONDING -> "系统正在配对，等待确认"
                        else -> "无法读取系统配对状态"
                    }
                    log("BT-C: 目标 $explicitTarget $state；确认配对后尝试 RFCOMM")
                } else {
                    log("BT-C: 自动查找未确认已配对且提供 iAP2 服务的车机。已配对时请在车机上打开无线 CarPlay 连接页")
                }
                val retry = worker.awaitOutboundRetry(RETRY_DELAY_MILLIS * 4)
                val hint = scan?.close()
                worker.autoScan = null
                if (!retry) return
                if (hint != null && current()) {
                    val device = runCatching { adapter.getRemoteDevice(hint) }.getOrNull() ?: continue
                    scan.awaitCache(::current, { hasCachedIap2Service(device) }) { ms ->
                        worker.outboundRetry.poll(ms, TimeUnit.MILLISECONDS) != null
                    }
                }
                continue
            }
            var connected: RfcommTransport<BluetoothSocket>? = null
            var reconnect: T113Reconnect.Round? = null
            var lastFailureAt: Long? = null
            for (device in candidates) {
                if (!running || generation.get() != myGeneration) return
                if (!current()) break
                if (device.bondState != BluetoothDevice.BOND_BONDED) continue
                // SDP may have filled in a previously unknown name or class.
                fun eligible() = explicitTarget != null || autoPeer(device, SettingsStore.isCarPaired(device.address)).eligible
                if (!eligible()) continue
                // 系统正进行发现/配对时让路，不能由后台循环全局取消发现。
                if (adapter.isDiscovering) {
                    onBluetoothStep(stamp, BluetoothStep.DISCOVERY_BUSY)
                    break
                }
                // 「只配对、不连接」：断开该车机的 HFP/A2DP/LeAudio——车机在音频配置
                // 文件在线时不开放 iAP2 服务窗口（奥迪 MIB3 实测每 3s 连接失败）。
                // **宝马档案不做这一步**：它的 HFP/A2DP 在线时照样主动连入 iAP2，而断开
                // 会连带把 ACL 拽掉（车机反复重连），反而再也不发起 CarPlay。
                if (!sessions.allowsOutbound(ticket) || !canStartSession()) break
                val evidence = io.github.hypercar.session.PairingEvidence.read(appContext.filesDir, device.address)
                if (!current()) break
                val confirmed = CarProfilePolicy.confirmedForDrop(profile.id, evidence.mayDropProfiles) {
                    SettingsStore.isCarPaired(device.address)
                }
                if (profile.dropProfilesBeforeIap2 && confirmed) {
                    val mayDial = sessions.prepareOutboundProfiles(
                        ticket,
                        current = ::current,
                        preserveAudio = {
                            (profile.id == HeadUnitProfiles.HONDA_HFT1_ID && CarProfileGuard.protectsHondaAudio(device.address)) ||
                                (profile.preserveAudioAfterRfcomm && io.github.hypercar.session.HyperCarRepo.preserveHcp3Audio(device.address))
                        },
                    ) { allowed -> disconnectAudioBeforeDial(device, allowed) }
                    if (Thread.currentThread().isInterrupted) return
                    if (!mayDial) break
                } else if (!profileDropSkippedLogged) {
                    profileDropSkippedLogged = true
                    log("BT-C: 保留 HFP/A2DP：档案允许断开=${profile.dropProfilesBeforeIap2} 身份=${evidence.identityPresent} 本车凭证=${evidence.receiverCredentialPresent}；首配/未知状态不主动断配置文件")
                }
                val restart = if (profile.id == HeadUnitProfiles.LANTONDA_T113_ID)
                    io.github.hypercar.session.HyperCarRepo.t113Reconnect.outbound(device.address) else null
                if (restart?.canDial(SystemClock.elapsedRealtime()) == false) continue
                if (fallback != null && round != null) {
                    val present = awaitIap2Service(device, stamp, ::current, selectedCcnc = explicitTarget != null)
                    if (!fallback.claim(round, SystemClock.elapsedRealtime(), present, ::current)) continue
                    if (!worker.ccncLink.beginDial(round.linkRevision, device.address)) break
                    log("BT-CCNC: inbound_grace_elapsed=true accessory_sdp=present fallback=1/1 preserve_hfp_a2dp=true")
                }
                val socket = tryConnect(device, ticket, worker, selection, restart, stamp,
                    stillCandidate = { eligible() && candidateCurrent(if (ccnc) device.address else null) }) {
                    lastFailureAt = SystemClock.elapsedRealtime()
                }
                if (round != null) worker.ccncLink.finishDial(round.linkRevision, connected = socket != null)
                if (socket != null) {
                    connected = socket
                    reconnect = restart
                    break
                }
                if (ccnc) break
                val failedAt = lastFailureAt
                if (failedAt != null && explicitTarget != null && current() &&
                    selectedDiagnostics.claim(ticket, stamp.attempt, selection)) {
                    // Leave room to report a full 2.5 s SDP timeout before the 3 s retry.
                    selectedDiagnostics.schedule(failedAt + RETRY_DELAY_MILLIS,
                        SystemClock::elapsedRealtime, { current() && worker.outboundRetry.isEmpty() }) { valid ->
                        diagnoseSelectedService(device, stamp, evidence.receiverCredentialPresent, valid)
                    }
                }
            }
            if (connected != null) runSession(connected, "BT-C", ticket, socketWorker = worker,
                outboundSelection = selection, outboundStamp = stamp, reconnect = reconnect, ccncRound = round)
            // Any SDP work after the last failed dial uses the existing retry interval.
            val retryDelay = if (connected != null) RETRY_DELAY_MILLIS else lastFailureAt?.let {
                (RETRY_DELAY_MILLIS - (SystemClock.elapsedRealtime() - it)).coerceAtLeast(0)
            } ?: RETRY_DELAY_MILLIS
            val retry = worker.awaitOutboundRetry(retryDelay)
            selectedDiagnostics.cancel()
            if (!retry) return
        }
    }

    // BtProfiles marks self-induced ACL losses and rechecks ownership before each profile drop.
    @SuppressLint("MissingPermission")
    private fun disconnectAudioBeforeDial(device: BluetoothDevice, allowed: () -> Boolean) {
        val dropped = BtProfiles.disconnect(appContext, device, allowed, keepCallAudio = profile.keepCallAudioProfile)
        if (dropped.isEmpty() || !allowed()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastProfileLogAt <= PROFILE_LOG_THROTTLE_MILLIS) return
        val left = BtProfiles.stillConnected(appContext, device.address)
        if (!allowed()) return
        lastProfileLogAt = now
        val name = safeName(device) ?: device.address
        log(
            "BT-C: $name 蓝牙已连接（${dropped.joinToString("/")}）——已断开" +
                if (left.isEmpty()) "" else "（仍有 ${left.joinToString("/")} 在线）",
        )
    }

    @SuppressLint("MissingPermission")
    private fun autoPeer(device: BluetoothDevice, knownCar: Boolean) = CarTargetPolicy.Peer(
        address = device.address, knownCar = knownCar, cachedIap2 = false, name = safeName(device),
        deviceClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull(),
        type = runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN),
    )

    @SuppressLint("MissingPermission")
    private fun candidateDevices(
        adapter: android.bluetooth.BluetoothAdapter,
        preferred: String?,
        stamp: RfcommStamp,
        scan: AutoServiceWake,
        current: () -> Boolean,
    ): Sequence<BluetoothDevice> {
        onBluetoothStep(stamp, BluetoothStep.AUTO)
        val bonded =
            try {
                adapter.bondedDevices?.toList().orEmpty()
            } catch (_: SecurityException) {
                onBluetoothStep(stamp, BluetoothStep.BOND_LIST_DENIED)
                return emptySequence()
            }
        if (bonded.isEmpty()) onBluetoothStep(stamp, BluetoothStep.NO_BONDS)
        val byAddress = bonded.associateBy { it.address }
        val revision = targetRevision.get()
        val known = SettingsStore.pairedCars.mapTo(mutableSetOf()) { it.substringBefore('|').uppercase() }
        val ordered = byAddress.keys.sortedByDescending { it.uppercase() in known }
        fun readPeer(address: String): CarTargetPolicy.Peer {
            val device = byAddress.getValue(address)
            val previous = iap2ServiceCache[address]?.takeIf { it.revision == revision }
            val peer = autoPeer(device, address.uppercase() in known).copy(
                cachedIap2 = previous?.available == true || hasCachedIap2Service(device),
                lastMiss = previous?.checkedAt)
            if (!peer.eligible && skippedNoService.add(address)) {
                log("BT-C: 自动筛选跳过外设 class=${peer.deviceClass} type=${peer.type} caff=${peer.cachedIap2} acl_hint=${address.equals(preferred, true)}")
            }
            if (peer.eligible && peer.cachedIap2) onBluetoothStep(stamp, BluetoothStep.SDP_PRESENT)
            return peer
        }
        val addresses = CarTargetPolicy.automaticOutgoingCandidates(preferred, ordered, SystemClock.elapsedRealtime(),
            current, ::readPeer) { address ->
            val device = byAddress.getValue(address)
            onBluetoothStep(stamp, BluetoothStep.SDP_CHECK)
            scan.begin(address)
            var found = false
            try {
                found = awaitIap2Service(device, stamp, current)
            } finally {
                scan.finish(found)
            }
            if (!found && current() && skippedNoService.add(address)) {
                log("BT-C: 暂不尝试「${safeName(device) ?: address}」（尚未确认 iAP2 服务，保持其音频连接）")
            }
            found
        }
        return addresses.map(byAddress::getValue)
    }

    @Synchronized private fun signalLink(worker: AcceptWorker, address: String, event: LinkDialBudget.Event) {
        if (!running || acceptWorker !== worker) return
        val selection = outboundCarSelection() ?: return
        if (worker.links?.signal(address, selection, event, SystemClock.elapsedRealtime(), isSessionActive) == true) {
            worker.outboundRetry.offer(Unit)
        }
    }

    /** Corsair only. A cold start may have missed ACL_CONNECTED. Never poll other bonds for SDP. */
    @SuppressLint("MissingPermission")
    private fun seedInitialLinks(adapter: android.bluetooth.BluetoothAdapter, links: LinkDialBudget) {
        val selection = outboundCarSelection() ?: return
        for (device in runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())) {
            if (!running || !selection.isCurrent(outboundCarSelection()) || isSessionActive || sessionInFlight()) return
            val peer = safeAddress(device) ?: continue
            if (!CarTargetPolicy.linkedDialCandidate(selection.target, peer, isBonded(device),
                    hasIap2 = hasCachedIap2Service(device))) continue
            if (selection.target == null && !autoPeer(device, SettingsStore.isCarPaired(peer)).eligible) continue
            if (carPresent(peer)) synchronized(this) {
                if (!selection.isCurrent(outboundCarSelection()) || isSessionActive) return
                links.signal(peer, selection, LinkDialBudget.Event.SEED, SystemClock.elapsedRealtime())
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun dialLinked(worker: AcceptWorker, links: LinkDialBudget) {
        val adapter = adapterOrNull() ?: return
        seedInitialLinks(adapter, links)
        fun active() = running && acceptWorker === worker && !Thread.currentThread().isInterrupted
        while (active()) {
            val ticket = sessions.ticket()
            val selection = outboundCarSelection()
            // A new ACL may already be waiting while the previous RFCOMM is closing.
            // Its owner retired its own round at admission, not at exit.
            val bluetoothBusy = isSessionActive
            val wifiBusy = !bluetoothBusy && sessionInFlight()
            if (wifiBusy) links.retire()
            if (bluetoothBusy || wifiBusy || ticket == null || selection == null ||
                sessions.outboundPausedForWifi || !canStartSession()) {
                if (!worker.awaitOutboundRetry(2_000)) return
                continue
            }
            val check = links.nextCheck()
            val link = check ?: links.ready(selection, SystemClock.elapsedRealtime())
            if (link == null) {
                if (!worker.awaitOutboundRetry(links.waitMillis(selection, SystemClock.elapsedRealtime()))) return
                continue
            }
            fun current() = active() && links.current(link, outboundCarSelection()) &&
                sessions.allowsOutbound(ticket) && !isSessionActive && !sessionInFlight() && canStartSession()
            if (!current()) continue
            val device = adapter.getRemoteDevice(link.address)
            val stamp = captureRfcommStamp(SystemClock.uptimeMillis())
            val automatic = link.selection.target == null
            if (!isBonded(device) || automatic && !autoPeer(device, SettingsStore.isCarPaired(link.address)).eligible) {
                links.invalidate(link)
                continue
            }
            if (check != null) {
                // A new bond or positive UUID can supersede a transient miss. Never use the
                // log deduplication set as a service blacklist, or probe before bonding.
                if (automatic) {
                    iap2ServiceCache.remove(link.address)
                    if (!awaitIap2Service(device, stamp, ::current)) continue
                }
                if (current() && links.confirm(link, outboundCarSelection())) {
                    log("BT-C: Corsair 已确认目标，优先等车机入站 8s，最多主动拨号 3 次，失败间隔 10s")
                }
                continue
            }
            if (runCatching { adapter.isDiscovering }.getOrDefault(true)) {
                onBluetoothStep(stamp, BluetoothStep.DISCOVERY_BUSY)
                if (!worker.awaitOutboundRetry(1_000)) return
                continue
            }
            val evidence = io.github.hypercar.session.PairingEvidence.read(appContext.filesDir, link.address)
            if (profile.dropProfilesBeforeIap2 && evidence.mayDropProfiles &&
                !sessions.prepareOutboundProfiles(ticket, ::current, { false }) { disconnectAudioBeforeDial(device, it) }) continue
            if (!current()) continue
            val socket = tryConnect(device, ticket, worker, link.selection, null, stamp,
                linkedDial = link, stillCandidate = { isBonded(device) && current() }, onConnectFailed = {})
            if (socket != null) {
                try {
                    runSession(socket, "BT-C", ticket, socketWorker = worker,
                        outboundSelection = link.selection, outboundStamp = stamp, linkedDial = link)
                } finally {
                    links.releaseDial(link, socket.registration)
                }
            } else if (current()) {
                val left = links.failed(link, SystemClock.elapsedRealtime()) ?: continue
                log(if (left == 0) "BT-C: Corsair 本轮主动拨号已用尽，等待下次蓝牙连接"
                    else "BT-C: Corsair 至少 10s 后重试，剩余 $left 次")
            }
        }
    }

    /**
     * 设备是否提供配件端 iAP2 服务（…caff）：先读系统 uuids 缓存，缺失再
     * `fetchUuidsWithSdp` 触发一次 SDP 查询并等 `ACTION_UUID` 广播（超时按无服务）。
     * 肯定结果缓存到下次 start()/目标切换；否定结果短期缓存，允许稍后重新发现。
     * 权限：调用方已校验 BLUETOOTH_CONNECT；SecurityException 由 runCatching 吸收。
     */
    @SuppressLint("MissingPermission")
    private fun awaitIap2Service(device: BluetoothDevice, stamp: RfcommStamp, allowed: () -> Boolean,
                                 selectedCcnc: Boolean = false): Boolean {
        val revision = targetRevision.get()
        fun current(): Boolean = targetRevision.get() == revision && allowed()
        val previous = iap2ServiceCache[device.address]?.takeIf { it.canReuse(revision, SystemClock.elapsedRealtime()) }
        if (previous?.available == true) {
            onBluetoothStep(stamp, BluetoothStep.SDP_PRESENT)
            return current()
        }

        val cached = hasCachedIap2Service(device)
        if (!cached && previous != null) {
            onBluetoothStep(stamp, BluetoothStep.SDP_UNAVAILABLE)
            return false
        }
        val probe = if (cached) "present" else freshIap2Service(device, ::current)
        val evidence = ServiceResult.fromProbe(revision, probe, cached || hasCachedIap2Service(device), SystemClock.elapsedRealtime())
        if (!current()) return false
        iap2ServiceCache[device.address] = evidence
        // Only attribute a fresh result to the car when it was explicitly selected.
        if (selectedCcnc && !evidence.available) {
            log("BT-CCNC: attempt=${stamp.attempt} selected_bond=true sdp=$probe caff=unconfirmed action=wait_inbound")
        }
        onBluetoothStep(stamp, when {
            evidence.available -> BluetoothStep.SDP_PRESENT
            probe == "timeout" -> BluetoothStep.SDP_TIMEOUT
            probe == "absent" -> BluetoothStep.SDP_ABSENT
            else -> BluetoothStep.SDP_UNAVAILABLE
        })
        return evidence.available
    }

    @SuppressLint("MissingPermission")
    private fun hasCachedIap2Service(device: BluetoothDevice): Boolean = runCatching {
        device.uuids?.any { it.uuid == ACCESSORY_IAP2_UUID } == true
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun diagnoseSelectedService(device: BluetoothDevice, stamp: RfcommStamp, credential: Boolean,
                                        current: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        val summary = SelectedServiceDiagnostics.inspect(
            knownCar = credential || SettingsStore.isCarPaired(device.address),
            current = current,
            cache = { runCatching { device.uuids?.map { it.uuid } }.getOrNull() },
            fetch = { freshIap2Service(device, current) },
        ) ?: return
        val elapsed = SystemClock.elapsedRealtime() - started
        admissionLogs.execute {
            if (current()) log("BT-C: SDP selected attempt=${stamp.attempt} after=connect_failed $summary " +
                "elapsed_ms=$elapsed diagnostic_only=true")
        }
    }

    @SuppressLint("MissingPermission")
    private fun freshIap2Service(
        device: BluetoothDevice,
        allowed: () -> Boolean,
        tag: String? = null,
        timeoutMillis: Long = BmwCaffProbe.DEFAULT_SDP_MS,
        latch: CountDownLatch = CountDownLatch(1),
        query: Id85UuidQuery? = null,
    ): String {
        var result = "timeout"
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    receiverContext: Context,
                    intent: Intent,
                ) {
                    @Suppress("DEPRECATION")
                    val hit = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (hit?.address != device.address) return
                    @Suppress("DEPRECATION")
                    val services = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                    if (query != null) {
                        query.report(services?.mapNotNull { (it as? android.os.ParcelUuid)?.uuid })
                        return
                    }
                    result = when {
                        services == null -> "unknown"
                        services.any { (it as? android.os.ParcelUuid)?.uuid == ACCESSORY_IAP2_UUID } -> "present"
                        else -> "absent"
                    }
                    latch.countDown()
                }
            }
        if (!allowed()) {
            query?.close()
            return "cancelled"
        }
        val start = SystemClock.elapsedRealtime()
        var stage = "register_receiver"
        val started =
            runCatching {
                val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    appContext.registerReceiver(receiver, filter)
                }
                stage = "fetch_uuids"
                // Registration crosses Binder. Never dispatch the other mode's query.
                if (query?.requireReport == true) {
                    val online = query.mode == Id85UuidQuery.Mode.ONLINE
                    val audio = BtProfiles.classicAudioState(appContext, device.address, allowPartialOnline = online)
                    if (audio == null || (audio.first || audio.second) != online) {
                        logAdmission("$tag: SDP mode=${query.mode} stage=fetch_uuids skip=classic_changed_or_unknown")
                        return@runCatching false
                    }
                }
                if (tag != null) logAdmission("$tag: SDP stage=fetch_uuids timeout_ms=$timeoutMillis")
                allowed() && query?.arm() != false && device.fetchUuidsWithSdp()
            }.onFailure { error ->
                if (tag != null) logAdmission("$tag: SDP stage=$stage failed ${bluetoothError(error)}")
            }.getOrDefault(false)
        val outcome = try {
            if (!started) "not-started"
            else if (query != null) query.await(timeoutMillis, allowed) { hasCachedIap2Service(device) }
            else if (tag == null) {
                // Release the outbound worker promptly on selection changes or an inbound handoff.
                val deadline = SystemClock.elapsedRealtime() + timeoutMillis
                while (allowed()) {
                    val left = deadline - SystemClock.elapsedRealtime()
                    if (left <= 0 || latch.await(minOf(100L, left), TimeUnit.MILLISECONDS)) break
                }
                if (allowed()) result else "cancelled"
            }
            else if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) "timeout"
            else result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "cancelled"
        } finally {
            query?.close()
            runCatching { appContext.unregisterReceiver(receiver) }
        }
        if (query != null) {
            logAdmission("$tag: SDP first_pair=${!query.requireReport} mode=${query.mode} " +
                "fetch=${query.round} elapsed_ms=${SystemClock.elapsedRealtime() - start} " +
                "response=$outcome uuid_wakeups=${query.notifications} last_uuid_ms=${query.responseMs ?: "-"} " +
                "cache_rechecks=${query.cacheRechecks} cache_caff=${outcome == "present"} ${bmwUuidSummary(query.lastUuids)}")
        }
        return outcome
    }

    @SuppressLint("MissingPermission")
    private fun tryConnect(device: BluetoothDevice, ticket: Long, worker: AcceptWorker,
                           selection: RfcommCarSelection, reconnect: T113Reconnect.Round?, stamp: RfcommStamp,
                           linkedDial: LinkDialBudget.Link? = null,
                           stillCandidate: () -> Boolean, onConnectFailed: () -> Unit): RfcommTransport<BluetoothSocket>? {
        fun failed(stage: String, error: IOException, registration: Long? = null) {
            onBluetoothStep(stamp, if (stage == "create_socket") BluetoothStep.SOCKET_CREATE_FAILED else BluetoothStep.CONNECT_FAILED)
            if (reconnect != null && sessions.allowsOutbound(ticket)) {
                reconnect.connectFailed(registration)
                if (reconnect.waitingInbound) {
                    log("BT-PHASE1: T113 出站暂停 attempt=${reconnect.attempt} stage=$stage ${bluetoothError(error)}，保留入站监听")
                    return
                }
            }
            noteOutboundFailure(device, ticket, stage, error)
        }
        fun current() = !Thread.currentThread().isInterrupted && running && acceptWorker === worker &&
            selection.isCurrent(outboundCarSelection()) &&
            (linkedDial == null || worker.links?.current(linkedDial, selection) == true)
        fun mayDial() = current() && sessions.allowsOutbound(ticket) && !isSessionActive &&
            !knockBlockedBySession() && canStartSession()
        if (!mayDial()) return null
        val socket =
            try {
                device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID)
            } catch (error: IOException) {
                if (current()) failed("create_socket", error)
                return null
            }
        val transport = rfcomm.register(socket)
        // 连接前就登记：connect() 是阻塞调用（SDP 查询 + 建链最长可达数十秒），
        // stop()/dropCurrentSession() 只有拿到 socket 引用才能 close() 打断它。
        synchronized(this) {
            if (!mayDial() || reconnect?.beginDial(transport.registration, SystemClock.elapsedRealtime()) {
                    cancelAdmittedSocket(transport)
                } == false) {
                cancelAdmittedSocket(transport)
                return null
            }
            rfcomm.current.set(transport)
            rfcomm.pending.set(transport)
        }
        var readyForAdmission = false
        return try {
            if (reconnect?.isRetry(transport.registration) == true) {
                log("BT-PHASE1: T113 零收发延迟重试 1/1 attempt=${reconnect.attempt} registration=${transport.registration}")
            }
            if (!stillCandidate() || transport.localStopRequested || !mayDial() ||
                reconnect?.dialCurrent(transport.registration) == false) return null
            onBluetoothStep(stamp, BluetoothStep.RFCOMM_CONNECT)
            if (linkedDial != null) {
                val links = worker.links ?: return null
                if (!mayDial()) return null
                val started = links.beginDial(linkedDial, transport.registration, SystemClock.elapsedRealtime()) {
                    cancelAdmittedSocket(transport)
                }
                if (!started || transport.localStopRequested) return null
            }
            if (linkedDial != null) {
                // Link-based probes have their own ACL handoff and retry policy.
                socket.connect()
            } else {
                PendingDialTimeout().connect(
                    dialTimer, rfcommCleanup,
                    connected = { socket.isConnected },
                    abort = transport::endIo,
                    dial = {
                        if (ccnc && (!stillCandidate() || !mayDial())) throw IOException("ccNC fallback superseded")
                        socket.connect()
                    },
                )
            }
            // Keep the connected socket cancellable until runSession claims it.
            readyForAdmission = current() && (!ccnc || stillCandidate()) && sessions.allows(ticket) && !transport.localStopRequested &&
                reconnect?.dialCurrent(transport.registration) != false
            if (readyForAdmission) onBluetoothStep(stamp, BluetoothStep.RFCOMM_CONNECTED)
            transport.takeIf { readyForAdmission }
        } catch (error: IOException) {
            // A timeout may have marked End.IO before inbound takeover could mark a local stop.
            val expired = error is PendingDialTimeout.Expired
            if (current() && !transport.localStopRequested && (!expired ||
                    !isSessionActive && sessions.allowsOutbound(ticket) && rfcomm.pending.get() === transport &&
                        reconnect?.dialCurrent(transport.registration) != false)) {
                val stage = if (expired) "connect_timeout_8s" else "connect"
                failed(stage, error, transport.registration)
                onConnectFailed()
            }
            null
        } finally {
            if (!readyForAdmission) {
                if (linkedDial != null) worker.links?.releaseDial(linkedDial, transport.registration)
                reconnect?.releaseDial(transport.registration)
                rfcomm.forget(transport)
                transport.endIo()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun noteOutboundFailure(device: BluetoothDevice, ticket: Long, stage: String, error: IOException) {
        val now = SystemClock.uptimeMillis()
        if (!sessions.allowsOutbound(ticket) || now - lastFailureLogAt <= FAILURE_LOG_THROTTLE_MILLIS) return
        lastFailureLogAt = now
        val peer = safeName(device) ?: device.address
        val retry = if (linkDial || ccnc) "" else "；${RETRY_DELAY_MILLIS / 1000}s 后重试"
        log("BT-C: $peer RFCOMM stage=$stage ${bluetoothError(error)}$retry")
    }

    // ---- 会话 ----

    private fun runSession(
        transport: RfcommTransport<BluetoothSocket>,
        tag: String,
        ticket: Long,
        inbound: RfcommStamp? = null,
        caffAttempt: Long = 0L,
        probeAdmission: (() -> Boolean)? = null,
        socketWorker: AcceptWorker? = null,
        handoff: BmwCaffHandoff<RfcommTransport<BluetoothSocket>>? = null,
        probeFirstPairTarget: (() -> Boolean)? = null,
        initialDetectAllowed: (() -> Boolean)? = null,
        outboundSelection: RfcommCarSelection? = null,
        outboundStamp: RfcommStamp? = null,
        linkedDial: LinkDialBudget.Link? = null,
        reconnect: T113Reconnect.Round? = null,
        ccncRound: CcncFallback.Round? = null,
    ) {
        val socket = transport.socket
        val workerEndpoints = Iap2RfcommEndpointState()
        val inboundAt = inbound?.uptime
        val id6Inbound = inboundAt != null && profileId == HeadUnitProfiles.BMW_ID6.id
        val admissionAddress = safeAddress(socket.remoteDevice)
        val inboundTarget = inbound?.takeIf { it.carSelection != null }
            ?.let { arrival -> { matchesArrivalSelection(arrival, admissionAddress) } }
        val outboundTarget = outboundSelection?.let { selection -> { selection.isCurrent(outboundCarSelection()) } }
        val proposedTarget = probeFirstPairTarget ?: inboundTarget ?: outboundTarget
        val earlyEvidence = if (proposedTarget != null || profile.id == HeadUnitProfiles.HONDA_HFT1_ID) {
            io.github.hypercar.session.PairingEvidence.read(appContext.filesDir, admissionAddress)
        } else null
        val hondaFirstPair = profile.id == HeadUnitProfiles.HONDA_HFT1_ID && admissionAddress != null &&
            !CarProfilePolicy.confirmedForDrop(profile.id, earlyEvidence?.mayDropProfiles == true) {
                SettingsStore.isCarPaired(admissionAddress)
            }
        val firstPairTarget = proposedTarget?.takeIf {
            admissionAddress != null && earlyEvidence?.receiverCredentialPresent == false &&
                !io.github.hypercar.settings.SettingsStore.isCarPaired(admissionAddress)
        }
        firstPairTarget?.let(transport::bindFirstPairTarget)
        fun currentForDiagnostics() = sessionOwner.get() === transport && sessions.allows(ticket) &&
            reconnect?.owns(transport.registration) != false
        // Publish the socket atomically with the pause check, so pausing can always close it.
        val admitted: RfcommStamp
        synchronized(this) {
            val rejected = when {
                transport.localStopRequested -> "transport-cancelled"
                !transport.firstPairTargetIsCurrent || inbound != null &&
                    !matchesArrivalSelection(inbound, admissionAddress) -> "target-selection-expired"
                !running -> "not-running"
                outboundSelection != null && (socketWorker !== acceptWorker || rfcomm.pending.get() !== transport ||
                    !outboundSelection.isCurrent(outboundCarSelection())) -> "outbound-target-expired"
                ccncRound != null && (socketWorker?.ccncLink?.revision != ccncRound.linkRevision ||
                    sessionStartCount != ccncRound.starts || sessionInFlight() || !sessions.allowsOutbound(ticket)) ->
                    "ccnc-outbound-superseded"
                linkedDial != null && (socketWorker?.links?.current(linkedDial, outboundCarSelection()) != true ||
                    sessionInFlight()) -> "corsair-link-expired"
                inboundAt != null && socketWorker != null && generation.get() != socketWorker.generation -> "stale-worker-generation"
                inbound != null && id85Inbound.stale(inbound) -> "id85-inbound-attempt-retired"
                !sessions.allows(ticket) -> "stale-session-ticket"
                !canStartSession() -> "profile-no-longer-available"
                id6Inbound && carSelectionProvider == null &&
                    !io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(targetProvider(), admissionAddress) -> "non-target"
                cafeReservations.pending !== handoff -> "inbound-handoff-superseded"
                handoff != null && (!cafeReservations.canClaim(handoff) ||
                    io.github.hypercar.session.HyperCarRepo.prefersCtrlOverCafe(
                        safeAddress(socket.remoteDevice))) -> "inbound-handoff-ctrl-invited"
                handoff != null && (io.github.hypercar.session.HyperCarRepo.hasAirPlayTransport ||
                    !io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(targetProvider(), safeAddress(socket.remoteDevice))) ->
                    "inbound-handoff-no-longer-needed"
                probeAdmission != null && !probeAdmission() -> "probe-superseded"
                isSessionActive -> "session-already-active"
                reconnect != null && !(if (inbound != null) reconnect.owns(transport.registration)
                    else reconnect.claimOutbound(transport.registration)) -> "t113-round-retired"
                handoff != null && !handoff.claim(transport) -> "inbound-handoff-not-ready"
                linkedDial != null && socketWorker?.links?.claimDial(linkedDial, transport.registration) != true ->
                    "corsair-inbound-won"
                else -> null
            }
            if (handoff != null) cafeReservations.finish(handoff)
            if (rejected != null) {
                if (outboundSelection != null) {
                    reconnect?.releaseDial(transport.registration)
                    rfcomm.forget(transport)
                }
                rejectSocket(transport, tag, rejected, socketWorker, handoff)
                return
            }
            if (reconnect != null) transport.bindEndpointOwner { reconnect.owns(transport.registration) }
            previousSession?.revokeEndpointPublication()
            previousSession = transport
            if (hondaFirstPair) CarProfileGuard.protectHondaFirstPair(admissionAddress)
            if (profile.preserveAudioAfterRfcomm) {
                BtProfiles.dropGate.admit {
                    sessionOwner.set(transport)
                    CarProfileGuard.cancelPendingDrops()
                }
            } else sessionOwner.set(transport)
            socketWorker?.lastWorkerAt = SystemClock.elapsedRealtime()
            activeCaffSocket = if (probeAdmission != null) transport else null
            activeCaffAttempt = caffAttempt
            activePrimaryInbound = transport.takeIf { profileId == "bmw_id85" && tag == "BT-S" }
            rfcomm.admit(transport)
            sessionStarts.incrementAndGet()
            sessionEndpoints = workerEndpoints
            // Install before sampling the attempt. If publication already happened
            // the stamp below is live, otherwise the publisher can claim the buffer.
            if (inbound?.attempt == 0L && admissionAddress != null) {
                transport.prepareStandbySteps(inbound, admissionAddress, ::currentForDiagnostics, onBluetoothStep)
            }
            val stamp = captureRfcommStamp(SystemClock.uptimeMillis())
            admitted = if (caffAttempt == 0L) stamp else stamp.copy(attempt = caffAttempt)
            if (inbound != null) id85Inbound.admitted(inbound, admitted, primary = tag == "BT-S")
        }
        val attempt = admitted.attempt
        if (profile.id == HeadUnitProfiles.AUDI_MIB3.id || profile.id == HeadUnitProfiles.CHERY_H3_ID) {
            transport.discoveryAttempt = attempt
            transport.allowStandbyDiscovery = profile.id == HeadUnitProfiles.CHERY_H3_ID && attempt == 0L
        }
        fun ownsSession() = sessionOwner.get() === transport && sessions.allows(ticket) &&
            reconnect?.owns(transport.registration) != false &&
            !transport.localStopRequested && transport.firstPairTargetIsCurrent
        val sessionStep = transport.sessionSteps(inbound ?: outboundStamp, admitted,
            ::currentForDiagnostics, onBluetoothStep)
        val wifiHistory = wifiCredentialHistory()
        val handshakeId = HANDSHAKE_IDS.incrementAndGet()
        val started = SystemClock.elapsedRealtime()
        val sessionLog: (String) -> Unit = { line ->
            val now = SystemClock.elapsedRealtime()
            val timing = if (profile.id == "bmw_id85" && line.startsWith("iap2 tx=0x4300 ")) " elapsedMs=$now" else ""
            log("HS#$handshakeId +${now - started}ms attempt=$attempt $line$timing")
        }
        var channel: RfcommLinkChannel? = null
        try {
            if (!ownsSession()) throw InterruptedIOException("RFCOMM 接入已取消")
            inbound?.let { onInboundSession(safeAddress(socket.remoteDevice), it, admitted) }
            log("BT-WORKER: entry=$tag acceptAttempt=${inbound?.attempt ?: "none"} handshakeAttempt=$attempt " +
                "handshake=$handshakeId acceptedUptimeMs=${inboundAt ?: "none"} handshakeUptimeMs=${admitted.uptime} " +
                "ticket=$ticket peer=${safeAddress(socket.remoteDevice)} ${diagnosticSummary(socketWorker)}")
            // 记住本轮对端车机（ACL 广播可能没收到，记录「已配对车机」要靠它拿 MAC）
            val receiver = socket.remoteDevice
            val receiverAddress = admissionAddress ?: safeAddress(receiver)
            val receiverName = runCatching { safeName(receiver) }.getOrNull()
            if (outboundSelection != null) {
                log("BT-C: ✓ 已连入 ${receiverName ?: receiverAddress ?: "unknown"} 的 iAP2 服务（RFCOMM 建立）")
            }
            if (inbound != null) {
                val admission = if (handoff == null) "车机已连入" else "接管保留的入站 RFCOMM"
                log("$tag: $admission name=${receiverName ?: receiverAddress ?: "unknown"}，开始 iAP2 发送端会话")
            }
            if (firstPairTarget != null) synchronized(this) {
                if (!ownsSession()) throw InterruptedIOException("RFCOMM 目标已切换")
                Iap2Peer.remember(receiverAddress, receiverName)
            } else runCatching { Iap2Peer.remember(receiverAddress, receiverName) }
            val evidence = earlyEvidence ?: io.github.hypercar.session.PairingEvidence.read(appContext.filesDir, receiverAddress)
            val detectGuard = initialDetectAllowed?.takeIf { firstPairTarget != null }
                ?.let { stillSelected -> { ownsSession() && stillSelected() } }
            sessionLog(handshakeBeginLine(tag, targetProvider() ?: "自动", evidence.identityPresent, evidence.receiverCredentialPresent))
            if (hondaFirstPair) sessionLog("BT-GUARD: 本田首配或配对未完成，本轮保留 HFP/A2DP")
            if (profile.id == HeadUnitProfiles.AUDI_HCP3_ID) {
                sessionLog("HCP3: trial=${profile.hcp3Trial} EA=${profile.openEaSessions} " +
                    "keepAudio=${profile.preserveAudioAfterRfcomm} auto4300=${profile.allowAvailabilityFallback}")
            }
            val deviceName = io.github.hypercar.bluetooth.LocalDeviceName.snapshot()
            val service = if (probeAdmission != null || tag == "BT-C") "…caff" else "…cafe"
            sessionLog("ROLE: iAP2 Device/iPhone，SDP=$service，deviceName=$deviceName，保留无线可用性/传输身份声明")
            val restart = reconnect?.takeIf { outboundSelection != null && it.attempt == attempt && it.peer.equals(receiverAddress, true) }
            if (restart != null) sessionLog("BT-PHASE1: T113 手动重连 retry=${restart.isRetry(transport.registration)} " +
                "silenceTimeoutMs=${T113Reconnect.SILENCE_MS} registration=${transport.registration}")
            val openedChannel = RfcommLinkChannel(
                transport, sessionLog, lincolnBootstrap = profile.id == HeadUnitProfiles.LINCOLN_ID,
                initialDetectAllowed = detectGuard,
                firstByte = restart?.let { T113Reconnect.FirstByte(it) },
                firstIo = sessionStep,
            )
            channel = openedChannel
            transport.channel = openedChannel
            val phoneIdentity = if (profile.id == HeadUnitProfiles.BMW_ID85.id) {
                rfcomm.phoneIdentityFor(transport, receiverAddress, { workerEndpoints.hasCurrentEndpoint }) {
                    bluetoothMacProvider(receiverAddress)
                }.also { identity ->
                    sessionLog("BMW-IDENTITY: stage=rfcomm registration=${transport.registration} peer=${receiverAddress ?: "-"} " +
                        "address=${identity.address} source=${identity.source} controllerMatchEvidence=${if (identity.controllerMatched) "confirmed" else "unverified"}")
                }
            } else bluetoothMacProvider(receiverAddress)
            val session =
                Iap2SenderSession(
                    channel = openedChannel,
                    onMfiResult = { verified ->
                        onMfiResult(attempt, verified) { ownsSession() && !workerEndpoints.hasCurrentEndpoint }
                    },
                    log = sessionLog,
                    bluetoothMac = phoneIdentity.address,
                    instrumentEvent = { event ->
                        if (ownsSession()) with(io.github.hypercar.session.HyperCarRepo) {
                            noteInstrument(projectionOwner.value, event)
                        }
                    },
                    nowPlayingProvider = Iap2NowPlayingSource::metadataSnapshot,
                    nowPlayingArtworkProvider = Iap2NowPlayingSource::snapshot,
                    mediaOutput = openedChannel.mediaOutput,
                    onSeek = { position, track, current ->
                        io.github.hypercar.session.HyperCarRepo.onCarMediaSeek(position, track) { ownsSession() && current() }
                    },
                    deviceName = deviceName,
                    onIdentification = { ident ->
                        val remember = {
                            if (ownsSession()) Iap2Peer.rememberIdentification(receiverAddress,
                                listOfNotNull(ident.name, ident.model, ident.manufacturer).joinToString(" "), ident.model,
                                ident.manufacturer)
                        }
                        if (firstPairTarget != null) synchronized(this, remember) else remember()
                    },
                    // 端点回调顺手标记「本轮已拿到凭据」：acceptLoop 用它决定是否允许
                    // 车机的新连入顶替本轮（空转轮次可顶替，有凭据的不许抢）
                    publishEndpoint = { propose ->
                        val current = ownsSession() && (probeAdmission == null || synchronized(this) {
                            activeCaffSocket === transport
                        })
                        current && onEndpoint {
                            if (!ownsSession()) null else propose()?.let { update ->
                                Iap2EndpointUpdate(update.endpoint, { released ->
                                    update.commitDeferred(released)
                                    workerEndpoints.accepted(released)
                                }) {
                                    update.commit()
                                    workerEndpoints.accepted(update.endpoint)
                                }
                            }
                        }
                    },
                    context = appContext,
                    receiverAddress = receiverAddress,
                    receiverBluetoothName = receiverName,
                    activationObserved = {
                        sessionOwner.get() !== transport || transport.localStopRequested || workerEndpoints.hasCurrentEndpoint ||
                            io.github.hypercar.session.HyperCarRepo.hasCarPlayActivation()
                    },
                    wifiHistory = wifiHistory.forReceiver(receiverAddress),
                    pairedReceiver = evidence.identityPresent && evidence.receiverCredentialPresent,
                    bondedBmwInbound = inboundAt != null &&
                        isBmwBluetoothName(receiverName) && isBonded(receiver),
                    navigationEnabled = { ownsSession() && io.github.hypercar.session.HyperCarRepo.hudNavigationAllowed },
                    navigationCue = { io.github.hypercar.navigation.NavigationSources.snapshot() },
                    onGuardedMediaKey = { usage, receivedNanos, current ->
                        io.github.hypercar.session.HyperCarRepo.onIap2MediaKey(usage, wifiIap2 = false, receivedNanos = receivedNanos) { ownsSession() && current() }
                    },
                    profile = profile,
                )
            try {
                if (profile.id == HeadUnitProfiles.BMW_ID85.id) {
                    transport.trackObserver = { peer ->
                        if (peer.equals(receiverAddress, true)) session.trackKeys(transport.endpointSource) else null
                    }
                }
                sessionStep(BluetoothStep.HANDSHAKE_START)
                session.run(SESSION_TIMEOUT_MILLIS)
                sessionStep(BluetoothStep.HANDSHAKE_COMPLETE)
                session.pumpIncomingForever()
            } finally {
                transport.trackObserver = null
                session.deviceUuidLink.close()
            }
            onSessionEnded("链路断开")
        } catch (profileA: NoCarPlayWindowException) {
            // 档案 A（仅在 profile.abortWhenCarPlayWindowClosed=true 时抛出）：这一轮车机
            // 没给机会，放掉 RFCOMM 让车机下次连入被 accept 接住。默认档案不会走这里。
            log("$tag ${profileA.message}——结束本轮，等车机下一次连入")
            onSessionEnded(profileA.message ?: "档案 A")
        } catch (error: IOException) {
            if (error is InterruptedIOException) {
                log("$tag SESSION 已取消: ${error.message}")
                onSessionEnded("已取消")
            } else {
                log("$tag SESSION 失败: ${error.message}")
                onSessionEnded(error.message ?: "IO 错误")
            }
        } catch (error: Throwable) {
            // 协议解析/异常路径不能只落 logcat（本机型 logcat 受限）——收进会话结束回调
            log("$tag SESSION 异常: ${error.javaClass.simpleName}: ${error.message}")
            onSessionEnded("异常: ${error.javaClass.simpleName}")
        } finally {
            channel?.let { opened ->
                runCatching { sessionLog("END alive=${opened.isAlive} cancelled=${opened.isCancelled} reason=${opened.closeReason ?: "会话层退出"}") }
            }
            transport.finish()
            transport.finishWhenSocketClosed {
                synchronized(this) {
                    rfcomm.forget(transport)
                    if (sessionOwner.compareAndSet(transport, null) && linkDial) {
                        socketWorker?.outboundRetry?.offer(Unit)
                    }
                    if (activePrimaryInbound === transport) activePrimaryInbound = null
                    if (activeCaffSocket === transport) activeCaffSocket = null
                    cafeReservations.exited(transport)
                }
                log("$tag 会话结束（RFCOMM 已关闭；监听与出站循环仍在运行）")
            }
        }
    }

    // ---- 工具 ----

    private fun adapterOrNull(): android.bluetooth.BluetoothAdapter? =
        try {
            appContext.getSystemService(BluetoothManager::class.java)?.adapter
        } catch (_: Exception) {
            null
        }

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice?): String? =
        try {
            device?.name
        } catch (_: SecurityException) {
            null
        }

    @SuppressLint("MissingPermission")
    private fun safeAddress(device: BluetoothDevice?): String? =
        try {
            device?.address
        } catch (_: SecurityException) {
            null
        }

    @SuppressLint("MissingPermission")
    private fun isBonded(device: BluetoothDevice?): Boolean =
        try {
            device?.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            false
        }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
        }
    }
}

/**
 * RFCOMM 之上的 iAP2 链路通道：一个读线程 + 一个节奏线程驱动 [Iap2LinkEngine]，
 * 向会话层暴露阻塞式的 sendControl/recvControl/awaitReady。
 *
 * 心跳：链路进入 NORMAL 后，引擎按对端声明的 ackTimeout 自动发裸 ACK 保活
 * （无对端值时 1s 兜底），本通道只负责按 nextDeadlineMillis 定时 advanceTime。
 */
private class RfcommLinkChannel(
    private val transport: RfcommTransport<BluetoothSocket>,
    private val log: (String) -> Unit,
    lincolnBootstrap: Boolean,
    private val initialDetectAllowed: (() -> Boolean)?,
    private val firstByte: T113Reconnect.FirstByte?,
    private val firstIo: (BluetoothStep) -> Unit,
) : Iap2LinkChannel, Closeable {
    private val socket = transport.socket
    private val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true, rfcommWriteFeedback = true,
        lincolnBootstrapAckDelay = lincolnBootstrap)
    private val lock = Any()
    private val openedAt = SystemClock.elapsedRealtime()
    private var socketReadBytes = 0L
    override val trackIngressBoundary get() = transport.trackIngressBoundary
    @Volatile override var oobIdentificationBoundary = Long.MAX_VALUE
        private set
    override var controlIngressOrder = 0L
        private set
    private var socketWriteBytes = 0L
    private val files = java.util.concurrent.ArrayBlockingQueue<Iap2LinkEngine.Event.FileTransfer>(64)
    val mediaOutput = RfcommMediaOutput(engine, lock, ::workerCanSendLocked,
        Iap2NowPlayingSource::liveTrack, Iap2NowPlayingSource::liveStatus)
    private val controls = LinkedBlockingQueue<Iap2LinkEngine.Event.Control>()
    private var readyLatch = CountDownLatch(1)
    @Volatile private var workerGeneration: Long? = null
    // Endpoint commits can hold the application inbox lock. Keep that lock order
    // independent of the RFCOMM engine lock used by Android socket I/O.
    private val endpointSource get() = transport.endpointSource

    @Volatile override var linkGeneration = 0L
        private set
    @Volatile override var peerDataFrames = 0L
        private set
    override val idlePeerDataFrames: Long? get() = synchronized(lock) {
        peerDataFrames.takeIf { controls.isEmpty() }
    }

    @Volatile
    private var terminated = false

    @Volatile
    private var terminationReason: String? = null


    override val closeReason: String? get() = transport.ioFailure ?: terminationReason
    override val isCancelled: Boolean get() = transport.isCancelled
    override val localStopRequested: Boolean get() = transport.localStopRequested
    override fun <T> commitMfi(action: () -> T): T = transport.commitMfi(action)

    /** 逐帧摘要日志预算（每方向每连接，防刷屏）。 */
    private var rxFrameLogs = 0
    private var txFrameLogs = 0

    override val isAlive: Boolean get() = !terminated && !transport.endedByIo

    init {
        engine.hudLog = log
        engine.mfiLog = log
        if (lincolnBootstrap) engine.rfcommBootstrapLog = { line -> log("$line link_generation=$linkGeneration") }
        engine.onLinkRestart = { trigger ->
            transport.restartEndpointSource()
            linkGeneration++
            oobIdentificationBoundary = Long.MAX_VALUE
            transport.discardPendingMfiFailure()
            log("LINK: $trigger restart; retain RFCOMM, clear old control queue and sequence/window state")
            readyLatch.countDown()
            readyLatch = CountDownLatch(1)
            files.clear()
            controls.clear()
            // Empty payload is an ordered CSM parser boundary, distinct from POISON by identity.
            controls.offer(RESTART)
        }
        engine.onLinkDiagnostic = { log("LINK: transport=bt $it") }
        engine.onPeerSynchronizationAdopted = { sync ->
            log(
                "LINK: 采纳对端会话表 maxOutgoing=${sync.maxOutgoing} maxLen=${sync.maxLength} " +
                    "sessions=" + sync.sessions.joinToString { "${it.id}/k${it.kind}/v${it.version}" },
            )
        }
        engine.onUnknownSessionData = { sessionId, payload ->
            // A session-table change can leave a pairing fragment without its message header.
            log("LINK: 会话 $sessionId 数据 ${payload.size}B 已 ACK 未处理（内容已省略）")
        }
        engine.onFrameReceived = { control, sequence, ack, sessionId, size ->
            if (sessionId != 0 && size > 0) peerDataFrames++
            if (rxFrameLogs < FRAME_LOG_LIMIT) {
                rxFrameLogs++
                log("LINK rx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack session=$sessionId len=$size")
            }
        }
        engine.onFrameSent = { control, sequence, ack, sessionId, size ->
            if (txFrameLogs < FRAME_LOG_LIMIT) {
                txFrameLogs++
                log("LINK tx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack session=$sessionId len=$size")
            }
        }
        Thread({ runReader() }, "iap2-link-reader").apply {
            isDaemon = true
            start()
        }
        Thread({ runPacer() }, "iap2-link-pacer").apply {
            isDaemon = true
            start()
        }
    }

    override fun awaitReady(timeoutMillis: Long): Boolean = awaitReadyGeneration(timeoutMillis) != null

    override fun endpointGeneration(expected: Long): Iap2EndpointGeneration = synchronized(lock) {
        if (linkGeneration == expected) endpointSource else Iap2EndpointGeneration().apply { retire() }
    }

    override fun awaitReadyGeneration(timeoutMillis: Long): Long? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (true) {
            val latch = synchronized(lock) {
                if (terminated) {
                    if (firstByte != null && !isCancelled) throw IOException(terminationReason ?: "RFCOMM 已断开")
                    return null
                }
                if (engine.state == Iap2LinkEngine.State.NORMAL) {
                    workerGeneration = linkGeneration
                    controls.remove(RESTART)
                    return linkGeneration
                }
                readyLatch
            }
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            try {
                if (!latch.await(remaining, TimeUnit.NANOSECONDS)) return null
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("iAP2 链路协商已取消").apply { initCause(error) }
            }
        }
    }

    override fun peerMaxControlPayload(): Int? =
        synchronized(lock) {
            engine.peerSynchronization?.maxLength?.minus(Iap2LinkEngine.HEADER_BYTES + 1)
        }

    override val peerControlVersion: Int? get() = synchronized(lock) {
        engine.peerSynchronization?.sessions?.firstOrNull { it.kind == 0 }?.version
    }

    override val fileTransferVersion: Int? get() = synchronized(lock) { engine.fileTransferVersion }
    override val canQueueMedia: Boolean get() = synchronized(lock) {
        workerCanSendLocked() && engine.queuedControlPackets < 4 && engine.outstandingPackets < 8
    }
    override fun recvFileTransfer(): Iap2LinkEngine.Event.FileTransfer? = synchronized(lock) {
        if (workerCanSendLocked()) files.poll() else null
    }

    override fun sendControl(
        bytes: ByteArray,
        awaitAck: Boolean,
    ): Boolean = sendHudControl(bytes, awaitAck, 0)

    override fun sendRequestAtBoundary(bytes: ByteArray, awaitAck: Boolean, mfi: Boolean): Long? = synchronized(lock) {
        // The session is the sole consumer. processEventsLocked cannot enqueue between snapshot and send.
        val pending = controls.sumOf { it.bytes.size.toLong() }
        if (mfi) return@synchronized super.sendRequestAtBoundary(bytes, awaitAck, true)?.let { pending }
        // Only the final 1D00 fragment uses the non-MFi boundary. The send window
        // may be full, so the diagnostic cutover is at sequence assignment.
        val generation = linkGeneration
        oobIdentificationBoundary = Long.MAX_VALUE
        val sent = sendControlLocked(bytes, awaitAck, 0) {
            if (generation == linkGeneration) oobIdentificationBoundary = maxOf(engine.ingressOrder, transport.readerIngressOrder)
        }
        if (sent) pending else null
    }

    override fun sendHudControl(bytes: ByteArray, awaitAck: Boolean, messageId: Int): Boolean =
        synchronized(lock) { sendControlLocked(bytes, awaitAck, messageId) }

    private fun sendControlLocked(bytes: ByteArray, awaitAck: Boolean, messageId: Int,
                                  onSequenceAssigned: ((Int) -> Unit)? = null): Boolean {
        if (!workerCanSendLocked()) return false
        val accepted = engine.sendControl(bytes, nowMillis(), awaitAck, hudMessageId = messageId,
            onSequenceAssigned = onSequenceAssigned)
        drainOutputLocked()
        return accepted
    }

    override val hasQueuedHudMessages: Boolean get() = synchronized(lock) { engine.hasHudControl }
    override val hasQueuedGuardedControl: Boolean get() = synchronized(lock) { engine.hasBulkControl }

    override fun queueGuardedControl(
        bytes: ByteArray, canStart: () -> Boolean, hudMessageId: Int, ordered: Boolean,
        commitStart: (() -> Boolean)?, onDiscarded: (() -> Unit)?, stopMessageId: Int, onWritten: (() -> Unit)?,
    ): Boolean = synchronized(lock) {
        workerCanSendLocked() && engine.queueBulkControl(bytes, awaitAck = false, hudMessageId, canStart, commitStart,
            onWritten = onWritten, onDiscarded = onDiscarded, ordered = ordered, rfcommStopMessageId = stopMessageId)
    }

    override fun flushGuardedControl(
        allowHudStart: Boolean, discardUnstartedHud: Boolean, isStatusStopPending: (Int) -> Boolean,
    ) = synchronized(lock) {
        if (!workerCanSendLocked()) return@synchronized
        engine.discardUnstartedBulkControl(discardHud = discardUnstartedHud)
        engine.flushBulkControl(nowMillis(), 8, allowBulkStart = controls.isEmpty(), allowHudStart = allowHudStart,
            isRfcommStopPending = { id -> isStatusStopPending(id) ||
                id == Iap2MessageIds.STOP_NOW_PLAYING_UPDATES && files.isNotEmpty() })
        drainOutputLocked()
    }

    override fun sendMfiControl(bytes: ByteArray, awaitAck: Boolean) = sendMfi(bytes, awaitAck, result = false)

    override fun sendMfiResult(bytes: ByteArray, awaitAck: Boolean) = sendMfi(bytes, awaitAck, result = true)

    override fun sendMfiFailure(bytes: ByteArray, timeoutMillis: Long): Boolean {
        val generation = workerGeneration ?: return false
        return transport.sendMfiFailure(bytes, timeoutMillis) {
            !terminated && linkGeneration == generation
        }
    }

    private fun sendMfi(bytes: ByteArray, awaitAck: Boolean, result: Boolean): Boolean = synchronized(lock) {
        if (!workerCanSendLocked()) {
            if (result) log("MFi RFCOMM ${if (localStopRequested) "cancelled" else "rejected"} id=0xaa05 before_enqueue")
            return@synchronized false
        }
        transport.sendMfiControl(engine, bytes, nowMillis(), awaitAck, result, ::drainOutputLocked)
    }

    private fun workerCanSendLocked(): Boolean = !terminated &&
        workerGeneration == linkGeneration && engine.state == Iap2LinkEngine.State.NORMAL && transport.firstPairTargetIsCurrent

    override fun recvControl(timeoutMillis: Long): ByteArray? {
        if (!transport.firstPairTargetIsCurrent) return null
        val polled =
            try {
                controls.poll(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        if (polled == null || polled === POISON || !transport.firstPairTargetIsCurrent) return null
        controlIngressOrder = polled.ingressOrder
        return polled.bytes
    }

    override fun close() {
        synchronized(lock) {
            finishLocked(null)
        }
    }

    // ---- 内部 ----

    private fun runReader() {
        try {
            synchronized(lock) {
                transport.requireFirstPairTarget()
                engine.start(nowMillis(), passive = true,
                    detectAfterSilenceMillis = ID6_FIRST_BYTE_WAIT_MILLIS.takeIf { initialDetectAllowed?.invoke() == true })
            }
            val buffer = ByteArray(4096)
            val input: InputStream = socket.inputStream
            while (true) {
                val count = input.read(buffer)
                if (count < 0) {
                    throw IOException("RFCOMM 对端关闭（EOF）")
                }
                if (count == 0) continue
                transport.noteRead(count)
                firstByte?.received()
                val ingressSynAck = transport.synchronizationAtRead()
                transport.setSocketReadPending(true)
                synchronized(lock) {
                    try {
                        if (terminated) return
                        transport.requireFirstPairTarget()
                        if (socketReadBytes == 0L) {
                            firstIo(BluetoothStep.FIRST_RX)
                            log("RFCOMM-IO: first-read bytes=$count elapsed=${SystemClock.elapsedRealtime() - openedAt}ms")
                        }
                        socketReadBytes += count
                        engine.feed(buffer.copyOf(count), nowMillis(),
                            writtenSynAck = transport.confirmedSynchronizationAtRead(ingressSynAck))
                        processEventsLocked()
                    } finally {
                        transport.setSocketReadPending(false)
                    }
                    drainOutputLocked()
                    signalReadyLocked()
                }
            }
        } catch (error: Throwable) {
            transport.readFailed(error) { finishLocked(it) }
        }
    }

    private fun runPacer() {
        while (!terminated) {
            val deadline: Long?
            synchronized(lock) {
                if (terminated) return
                if (firstByte != null && socketReadBytes == 0L &&
                    firstByte.expire(SystemClock.elapsedRealtime() - openedAt, socketWriteBytes)) {
                    finishLocked(IOException("T113 出站 RFCOMM ${T113Reconnect.SILENCE_MS}ms 无收发"), silentTimeout = true)
                    return
                }
                val now = nowMillis()
                val deferRetry = transport.deferRetryForPendingRead(engine.nextRetryDeadlineMillis(), now)
                if (!deferRetry) {
                    engine.advanceTime(now)
                    processEventsLocked()
                    transport.queuePendingMfiFailure(engine, now, workerCanSendLocked())
                    drainOutputLocked()
                    signalReadyLocked()
                }
                deadline = if (deferRetry) null else engine.nextDeadlineMillis()
            }
            val sleep =
                if (deadline == null) {
                    PACER_POLL_MILLIS
                } else {
                    (deadline - nowMillis()).coerceIn(1, PACER_POLL_MILLIS)
                }
            try {
                Thread.sleep(sleep)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** 持锁调用：抽取引擎事件并搬运输出。 */
    private fun processEventsLocked() {
        while (true) {
            val event = engine.pollEvent() ?: return
            when (event) {
                is Iap2LinkEngine.Event.Control -> {
                    if (!controls.offer(event)) {
                        engine.feedEof()
                        return
                    }
                }

                is Iap2LinkEngine.Event.FileTransfer -> {
                    // Optional artwork cannot occupy the control queue or block the reader.
                    files.offer(event)
                }
                is Iap2LinkEngine.Event.Dead -> {
                    finishLocked(IOException(event.reason ?: "link died"))
                    signalReadyLocked()
                    return
                }
            }
        }
    }

    private fun drainOutputLocked(): IOException? {
        val hud = engine.takeHudOutput()
        val silentDetectAllowed = initialDetectAllowed.takeIf { socketReadBytes == 0L && socketWriteBytes == 0L }
        try {
            val written = transport.writeOutputFrom(engine, silentDetectAllowed) { socket.outputStream }
            if (written == 0) return null
            hud.filter { it.offset < written }.forEach { log("HUD RFCOMM written CSeq=NA ${it.label}") }
            if (silentDetectAllowed != null) {
                engine.noteSilentDetectWritten(nowMillis())
                log("RFCOMM-IO: ID6 first-pair Detect written after ${ID6_FIRST_BYTE_WAIT_MILLIS}ms without peer data; awaiting receiver SYN")
            }
            if (socketWriteBytes == 0L) {
                firstIo(BluetoothStep.FIRST_TX)
                log("RFCOMM-IO: first-write-returned bytes=$written elapsed=${SystemClock.elapsedRealtime() - openedAt}ms; peer reception unconfirmed")
            }
            socketWriteBytes += written
        } catch (error: IOException) {
            hud.forEach { log("HUD RFCOMM write_failed CSeq=NA ${it.label}") }
            finishLocked(error)
            return error
        }
        signalReadyLocked()
        return null
    }

    private fun signalReadyLocked() {
        if (engine.state == Iap2LinkEngine.State.NORMAL) readyLatch.countDown()
    }

    /** 可重入（close 可能从任意线程调用）：置终止位、清队列、关 socket。 */
    private fun finishLocked(reason: Throwable?, silentTimeout: Boolean = false) {
        synchronized(lock) {
            if (terminated) return
            transport.finishIo(reason)
            terminationReason = if (isCancelled) "本地取消" else transport.ioFailure ?: reason?.message ?: "链路结束"
            terminated = true
            if (firstByte != null && !isCancelled && socketReadBytes == 0L && socketWriteBytes == 0L &&
                firstByte.round.silent(transport.registration, if (silentTimeout) SystemClock.elapsedRealtime() else null)) {
                val action = if (firstByte.round.waitingInbound) "等待入站、新 ACL 或手动重试"
                    else "入站优先，允许一次延迟重试 delayMs=${T113Reconnect.RETRY_DELAY_MS}"
                log("BT-PHASE1: T113 出站零收发 timeout=$silentTimeout registration=${transport.registration} $action")
            }
            engine.reportDiscardedMfi(if (isCancelled) "local_cancel" else "transport_ended")
            engine.endHudTrace("transport_ended")
            engine.endLinkDiagnostics("transport_ended")
            engine.endBootstrapTrace(if (isCancelled) "local_cancel" else "transport_ended")
            files.clear()
            controls.offer(POISON) // 哨兵：唤醒阻塞的接收方（LBQ 不接受 null）
            readyLatch.countDown()
            log("RFCOMM-IO: end read_bytes=$socketReadBytes socket_write_bytes=$socketWriteBytes elapsed=${SystemClock.elapsedRealtime() - openedAt}ms local_cancel=$isCancelled")
            log(if (reason == null) "LINK closed" else "LINK closed: ${reason.message}")
        }
    }

    private fun nowMillis(): Long = System.nanoTime() / 1_000_000L

    private companion object {
        const val PACER_POLL_MILLIS = 20L
        const val ID6_FIRST_BYTE_WAIT_MILLIS = 2_000L

        /** 逐帧摘要日志上限（每方向每连接）。 */
        const val FRAME_LOG_LIMIT = 128

        /** 链路终结哨兵；真实控制载荷至少包含一段 CSM 帧，不会为空。 */
        val POISON = Iap2LinkEngine.Event.Control(ByteArray(0))
        val RESTART = Iap2LinkEngine.Event.Control(ByteArray(0))
    }
}
