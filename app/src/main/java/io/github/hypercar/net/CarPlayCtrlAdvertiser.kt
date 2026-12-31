package io.github.hypercar.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机侧（iPhone 角色）的 `_carplay-ctrl._tcp` 控制服务：mDNS 广播 + HTTP 应答。
 *
 * **为什么必须有它**（2026-10-24 对照 cardeck `net/CarPlayCtrlAdvertiser` 定谳）：
 * 真车（Audi MIB3 / BMW）的「无线 CarPlay 窗口」不是等我们发 0x4300 才开的——车机是在
 * **WiFi 上发现手机的 `_carplay-ctrl._tcp`** 后，反连该端口发
 * `GET /ctrl-int/1/connect`（带 `AirPlay-Receiver-Device-ID`）来「邀请」手机，
 * **邀请成功后车机才下发 0x4301**（AirPlay 端口/地址/公钥）。没有这个广播，车机永远
 * 不邀请 → 0x4301 永不到达 → 上层只能干等（hypercar 旧实现正是如此：只有 0x4301 一条
 * 端点来源，而且从不在 WiFi 上露面）。
 *
 * 注册与身份约束：
 *  1. TXT `srcvers` 与 AirPlay SETUP / User-Agent 统一为盒子固件的 770.8.1。
 *     旧奥迪记录曾使用 950.7.1；该记录不构成当前版本已在奥迪验证的证据。
 *  2. **TXT `id` 必须是本机真实蓝牙 MAC**：车机按它匹配「待邀请的手机」，占位值
 *     （02:00:…）会导致永不邀请。
 *  3. Android 13+ 通过 NsdServiceInfo.network 限定本轮车机网络；较旧系统保留进程绑定。
 *
 * ID8.5 以本轮手机名称发布实例，其它档案保留 `sender`；TXT 与端口不随名称变化。
 */
class CarPlayCtrlAdvertiser internal constructor(
    context: Context,
    /** 本机真实蓝牙 MAC（TXT id；解析失败时返回占位值，车机不会邀请）。 */
    private val bluetoothMacProvider: () -> String,
    private val log: (String) -> Unit,
    private val onDiagnostic: (Event, Int) -> Unit = { _, _ -> },
    private val serviceNameProvider: () -> String = { "sender" },
    private val onNetworkInvitation: (CarPlayCtrlAdvertiser, CtrlInvitation<Network>) -> Unit = { _, _ -> },
    internal val attemptId: Long = 0L,
    /** Diagnostic-only callback under the advertiser monitor; must not do I/O. */
    private val onCtrlEpochChanged: () -> Unit = {},
    requireNetworkProof: Boolean = false,
    expireUnconfirmed: Boolean = false,
    private val verifiedBluetoothMacProvider: ((String?) -> String)? = null,
    private val invitationNetworkCurrent: ((Network) -> Boolean)? = null,
    private val activeProjectionEngine: (() -> Long?)? = null,
    private val onLiveConnectHead: (engine: Long, atUptime: Long, network: Network, verifiedReceiver: String?) -> Unit = { _, _, _, _ -> },
) {
    private fun logCtrl(message: String) = log("$message attempt=$attemptId")
    enum class Event { REGISTERED, TCP_ACCEPTED, INVITE_HEAD, INVITE_ACK, INVITED }
    companion object {
        const val SERVICE_TYPE = "_carplay-ctrl._tcp"
        private const val SRCVERS = "770.8.1"
        private const val TAG = "CTRL"
        private const val PLACEHOLDER_MAC = "02:00:00:00:00:00"
        private const val REGISTRATION_TIMEOUT_MILLIS = 10_000L
        private const val ACK_WRITE_TIMEOUT_MILLIS = 1_500L
        private const val MSG_DONTWAIT = 0x40
        private const val MSG_NOSIGNAL = 0x4000
        private val ackTimer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "carplay-ctrl-ack-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val invitationEffects = ctrlWorker("carplay-ctrl-invitation")
        private val invitationDiagnostics = ctrlWorker("carplay-ctrl-diagnostics")

        private fun ctrlWorker(name: String) = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
            { task -> Thread(task, name).apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy(),
        )

        internal fun isConnectRequest(line: String): Boolean = CtrlHttpHead.isConnectRequestLine(line)
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    @Volatile private var serverSocket: ServerSocket? = null
    private var listenerProof: CtrlNetworkProof.Ticket<Network>? = null
    @Volatile private var listenerCredentials = 0L
    @Volatile private var listenerReceiverTicket = 0L
    private var previousPort = 0
    @Volatile private var acceptThread: Thread? = null
    // The accept loop can restart without replacing the mDNS registration.
    @Volatile internal var acceptGeneration = 0L
        private set
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val networkProof = if (requireNetworkProof) CtrlNetworkProof<Network> { ackTimer.execute(it) } else null
    private val ackGate = invitationNetworkCurrent?.let { CtrlAckGate() }
    private val receiverEpoch = CtrlReceiverEpoch()
    private var inboxReceiverTicket = 0L
    @Volatile private var registrationProof: CtrlNetworkProof.Ticket<Network>? = null

    internal fun networkProofRevision(): Long = networkProof?.revision() ?: 0
    internal fun revisionForBoundCredentials(network: Network, credentialRevision: Long): Long? =
        networkProof?.revisionForBoundCredentials(network, credentialRevision)
    internal fun hasNetworkProof(network: Network): Boolean = networkProof == null || networkProof.ticket(network) != null
    internal fun verifiedReceiverOn(network: Network): String? = networkProof?.ticket(network)?.receiver
    internal fun hasCtrlClient(network: Network): Boolean = networkProof?.hasClient(network) == true
    internal fun selectNetworkProof(network: Network?) {
        val gate = ackGate
        if (gate != null && invites.current?.network != network) gate.revoke { networkProof?.select(network) }
        else networkProof?.select(network)
    }

    internal fun revokeNetworkProof(network: Network? = null, recordLoss: () -> Boolean = { true }) {
        val proof = networkProof
        val gate = ackGate
        if (gate == null) {
            if (!recordLoss()) return
            proof?.revoke(network)
        } else {
            val accepted = gate.publishRevocation({ network == null || invites.current?.network == network }, recordLoss) {
                proof?.revoke(network)
            }
            if (!accepted) return
        }
        if (proof != null) withdrawRevokedRegistration()
    }

    /** Publishes a radio observation against the first ACK byte without waiting for mDNS. */
    internal fun observeNetworkProof(network: Network, invalidates: () -> Boolean) {
        val proof = networkProof ?: return
        val gate = ackGate ?: return
        val revoked = gate.revokeIf({ invites.current?.network == network && invalidates() }) {
            proof.revokeObservation(network)
        }
        if (revoked) withdrawRevokedRegistration()
    }

    internal fun changeProofReceiver(publish: () -> Unit) {
        val proof = networkProof
        receiverEpoch.change {
            ackGate?.revoke()
            try {
                if (proof == null) publish() else proof.changeReceiver(publish)
            } finally {
                ackGate?.revoke()
                withdrawRevokedRegistration()
            }
        }
    }

    private fun withdrawRevokedRegistration() =
        enqueueCtrlRegistrationWithdrawal(invitationEffects, this, registration, shouldWithdraw = {
            registrationListener != null && (!proofIsCurrent(registrationProof) || !listenerCredentialsCurrent())
        }, unregister = ::unregisterMdns)

    private fun proofIsCurrent(ticket: CtrlNetworkProof.Ticket<Network>?): Boolean =
        networkProof?.isCurrent(ticket) != false

    private fun commitWithProof(ticket: CtrlNetworkProof.Ticket<Network>?, connection: CtrlNetworkProof.Connection? = null): Boolean =
        networkProof?.commit(ticket, connection) != false

    private fun listenerCredentialsCurrent() = receiverEpoch.isCurrent(listenerReceiverTicket) &&
        ackGate?.generation()?.let { it == listenerCredentials } != false

    private val registration = ServiceRegistrationState()
    val isAdvertising: Boolean get() = registration.ready && proofIsCurrent(registrationProof) && listenerCredentialsCurrent()
    @Synchronized internal fun advertisedPhoneIdentity(): String? =
        registeredMac.takeIf { proofIsCurrent(registrationProof) && listenerCredentialsCurrent() }

    /** Local readiness only; this says nothing about whether the HU has invited us. */
    private fun listenerLive(network: Network): Boolean =
        registeredNetwork == network && invites.current?.network == network &&
            serverSocket?.isClosed == false && acceptThread?.isAlive == true && isAdvertising

    @Synchronized internal fun listeningOn(network: Network): Boolean = listenerLive(network)

    @Synchronized internal fun readyListenerGeneration(network: Network): Long? =
        registration.currentGeneration.takeIf { listeningOn(network) }

    // The Bluetooth worker may hold its admission lock. Do not acquire the advertiser monitor.
    internal fun listenerStillReady(network: Network, generation: Long, worker: Long): Boolean =
        listenerLive(network) && registration.currentGeneration == generation && acceptGeneration == worker

    private var registeredSsid: String? = null
    @Volatile private var registeredNetwork: Network? = null
    private var registeredAtMillis = 0L
    private var registeredMac: String? = null
    private var registeredName: String? = null
    private var mdnsLocalAddresses: Set<InetAddress>? = null
    private var mdnsObserver: CtrlMdnsObserver? = null
    private var observationGeneration = 0L
    private var observationAttempts = 0
    private val tcpAccepted = AtomicLong()
    private val httpHeads = AtomicLong()
    private val httpResponses = AtomicLong()
    @Volatile private var lastTcpAt = 0L

    /** Registration is local state; only MDNS-OBS describes datagrams actually delivered to us. */
    @Synchronized fun diagnosticSummary(): String {
        val network = invites.current?.network
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val link = network?.let { runCatching { cm?.getLinkProperties(it) }.getOrNull() }
        return "obs=$observationGeneration network=$network default=${cm?.activeNetwork} " +
            "if=${link?.interfaceName} addresses=${link?.linkAddresses} port=$port " +
            "listenerClosed=${serverSocket?.isClosed} acceptAlive=${acceptThread?.isAlive == true} " +
            "registration=${registration.currentGeneration} ready=${registration.ready} pending=${registration.pending} " +
            "registrationAgeMs=${SystemClock.uptimeMillis() - registeredAtMillis} " +
            "tcp=${tcpAccepted.get()} heads=${httpHeads.get()} responses=${httpResponses.get()} invites=$inviteCount " +
            "lastTcpAgeMs=${if (lastTcpAt == 0L) "none" else SystemClock.elapsedRealtime() - lastTcpAt}"
    }

    /** 车机 ctrl 邀请计数（每收到一次 `GET /ctrl-int/1/connect` 加一）。 */
    @Volatile
    var inviteCount: Int = 0
        private set

    /**
     * 最近一次邀请方的 IP —— **这就是车机在热点网段上的地址**。
     *
     * 为什么需要它：BMW（MGU-55 实测）在 0x1d01 清单里明确声明
     * 「CarPlayStartSession(0x4301)=不发」，所以永远等不到 0x4301 里的端点地址；
     * 但它会主动来 `GET /ctrl-int/1/connect` 邀请手机，TCP 对端地址就是车机自己。
     * 于是把「邀请方 IP + 7000」当 AirPlay 端点，是这条链路上唯一可靠的来源。
     */
    private val invites = CtrlInvitationInbox<Network, InetAddress, CtrlInvitation<Network>>(
        SystemClock::elapsedRealtime, valueIsCurrent = { it.isOn(it.network) },
        publishWhileCurrent = { invite, commit -> invite.receiverTicket?.let { receiverEpoch.runIfCurrent(it, commit) } },
        expireUnconfirmed = expireUnconfirmed,
    ) { epoch, invite ->
        val count = ++inviteCount
        val listenerPort = port
        invitationEffects.execute { if (invite.isOn(epoch.network)) runCatching { onNetworkInvitation(this, invite) } }
        invitationDiagnostics.execute {
            if (invite.isOn(epoch.network)) {
                runCatching { onDiagnostic(Event.INVITED, listenerPort) }
                logCtrl("$TAG: ✓ 车机 ctrl 邀请（第 $count 次，receiver=${invite.receiverId ?: "?"} network=#${epoch.network}）——AirPlay 窗口已开启")
            }
        }
    }
    private var addressEvidenceVersion = 0L
    internal val lastInvitation: CtrlInvitation<Network>? @Synchronized get() = observedInvitation()
    internal fun observedInvitation(): CtrlInvitation<Network>? = invites.latest.get()?.takeIf { it.isOn(it.network) }
    internal fun blocksAvailabilityOn(network: Network): Boolean =
        listenerCredentialsCurrent() && hasNetworkProof(network) && invites.blocksAvailabilityOn(network)
    @Synchronized internal fun pendingInvitationRoute(network: Network): CtrlInvitation<Network>? =
        invites.pendingRoute()?.takeIf { it.isOn(network) }
    @Synchronized internal fun awaitingPublicationOn(network: Network, receiver: String): Boolean =
        registeredNetwork == network && listenerCredentialsCurrent() && proofIsCurrent(registrationProof) &&
            verifiedReceiverOn(network).equals(receiver, true) && invitationNetworkCurrent?.invoke(network) != false &&
            invites.awaitingPublication(network)
    @Synchronized internal fun retireConnectRequests(deadline: Long): Boolean = invites.retireConnectRequests(deadline)
    @Synchronized internal fun keepConnectRequests() = invites.keepConnectRequests()
    // Read without taking the advertiser monitor: the Bluetooth probe may hold its own lock.
    internal val hasUnresolvedOrPublishedInvite: Boolean get() =
        listenerCredentialsCurrent() && (networkProof == null || registeredNetwork?.let(networkProof::ticket) != null) &&
            (invites.awaitingAcknowledgement || invites.awaitingConfirmation || observedInvitation() != null)
    val lastInvitePeerIp: String? get() = lastInvitation?.host
    internal fun discardInvitation(expected: CtrlInvitation<Network>): Boolean = invites.latest.discard(expected)
    @Synchronized internal fun acknowledgedForRedial(network: Network, host: String): List<CtrlInvitation<Network>> =
        invites.acknowledgedForCleanup(network) { it.network == network && EndpointScope.sameAddressOnNetwork(host, it.host) }

    @Synchronized internal fun acknowledgedForRedial(network: Network, matchesHost: (String) -> Boolean) =
        invites.acknowledgedForCleanup(network) { it.network == network && matchesHost(it.host) }

    @Synchronized internal fun redialBoundary(network: Network, matchesHost: (String) -> Boolean) =
        invites.redialBoundary(network) { matchesHost(it.host) }

    @Synchronized internal fun retireRedialBatch(batch: CtrlInvitationInbox.RedialBoundary<Network, CtrlInvitation<Network>>) =
        invites.retireBatch(batch)

    @Synchronized internal fun discardRedialAcks(used: List<CtrlInvitation<Network>>) =
        used.forEach(invites::discardUsedRoute)

    @Synchronized internal fun discardUsedRoute(expected: CtrlInvitation<Network>) = invites.discardUsedRoute(expected)

    /** A client accepted on A always carries A's listener epoch, even if B reuses both IPs. */
    @Synchronized internal fun selectNetwork(network: Network?) {
        if (invites.current?.network == network) return
        ackGate?.revoke()
        selectNetworkProof(network)
        logCtrl("CTRL-DIAG: network-change old=${invites.current?.network} new=$network oldPort=$port")
        mdnsObserver?.close()
        mdnsObserver = null
        observationAttempts = 0
        val receiverTicket = receiverEpoch.ticket()
        val receiverChanged = receiverTicket != null && receiverTicket != inboxReceiverTicket
        if (receiverChanged) inboxReceiverTicket = receiverTicket
        invites.select(network, replace = networkProof != null, receiverChanged = receiverChanged)
        mdnsLocalAddresses = null
        if (registrationListener != null) unregisterMdns()
        registeredNetwork = null
        closeListener()
        if (previousPort != 0 && network != null && networkProof == null) {
            receiverEpoch.ticket()?.let { openListener(null, it) }
        }
    }

    @Synchronized internal fun networkAddresses(network: Network, addresses: Set<InetAddress>) {
        val epoch = invites.current ?: return
        if (epoch.network == network) {
            addressEvidenceVersion++
            if (mdnsLocalAddresses != addresses) {
                mdnsLocalAddresses = addresses
                mdnsObserver?.invalidateLocalAddresses()
            }
            invites.addresses(epoch, addresses)
        }
    }

    private fun refreshAddresses(epoch: CtrlInvitationInbox.Epoch<Network>) {
        val evidence = synchronized(this) {
            if (invites.current !== epoch || !invites.awaitingConfirmation) return
            addressEvidenceVersion
        }
        val link = runCatching {
            appContext.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(epoch.network)
        }.getOrNull() ?: return
        val addresses = link.linkAddresses.map { it.address }.toSet()
        synchronized(this) {
            if (invites.current !== epoch || evidence != addressEvidenceVersion) return
            addressEvidenceVersion++
            invites.addresses(epoch, addresses)
        }
    }

    /** 已注册的端口（-1 = 未启动）。 */
    val port: Int get() = serverSocket?.localPort ?: -1
    /** Keep the same service alive across ACL edges and polling; replace only a changed identity or failed registration. */
    @Synchronized
    fun ensureForNetwork(ssid: String, network: Network? = null, verifiedRevision: Long? = null,
                         verifiedReceiver: String? = null, proofStillCurrent: (() -> Boolean)? = null): Boolean {
        val receiverTicket = receiverEpoch.ticket() ?: return false
        val effectiveNetwork = network ?: registeredNetwork
        var epoch = invites.current ?: return false
        if (epoch.network != effectiveNetwork) return false
        if (inboxReceiverTicket != receiverTicket) {
            closeListener()
            if (registrationListener != null) unregisterMdns()
            epoch = checkNotNull(invites.select(epoch.network, receiverChanged = true))
            inboxReceiverTicket = receiverTicket
        }
        val proof = networkProof?.let {
            if (proofStillCurrent?.invoke() == false) return false
            if (verifiedRevision != null) {
                val confirm = { it.confirm(epoch.network, verifiedRevision, verifiedReceiver) }
                val confirmed = ackGate?.let { gate -> synchronized(gate) { confirm() } } ?: confirm()
                if (!confirmed) return false
            }
            it.ticket(epoch.network) ?: return false
        }
        if (serverSocket != null && (listenerProof !== proof || !listenerCredentialsCurrent())) {
            // The previous accept queue must never be consumed under a new proof, even on the same Network and port.
            closeListener()
            epoch = checkNotNull(invites.select(epoch.network, replace = true))
        }
        if (invites.awaitingConfirmation) refreshAddresses(epoch)
        val currentMac = if (proof != null && verifiedBluetoothMacProvider != null)
            verifiedBluetoothMacProvider.invoke(proof.receiver) else bluetoothMacProvider()
        val currentName = serviceNameProvider()
        if (!receiverEpoch.isCurrent(receiverTicket) || !proofIsCurrent(proof)) return false
        val same = registeredSsid == ssid && registeredNetwork == effectiveNetwork && registrationProof === proof &&
            registeredMac.equals(currentMac, ignoreCase = true) && registeredName == currentName
        val age = SystemClock.uptimeMillis() - registeredAtMillis
        val socket = serverSocket?.takeUnless { it.isClosed }
        if (socket != null && registration.canReuse(same, age, REGISTRATION_TIMEOUT_MILLIS)) {
            ensureAcceptThread(socket, epoch, proof)
            ensureObserver(epoch)
            if (!receiverEpoch.isCurrent(receiverTicket) || !proofIsCurrent(proof) || !listenerCredentialsCurrent()) return false
            invites.advertise(epoch)
            return true
        }
        if (registrationListener != null) {
            logCtrl("$TAG: 更新 mDNS 注册 reason=${if (!same) "network/identity changed" else "registration/listener unavailable"} network=$effectiveNetwork port=$port")
            unregisterMdns()
        }
        registeredSsid = ssid
        registeredNetwork = effectiveNetwork
        // A rejected request is retried by the existing wait loop, without blocking or withdrawing a healthy service.
        if (!start(proof, currentMac, currentName, receiverTicket) || !proofIsCurrent(proof) || !listenerCredentialsCurrent()) return false
        invites.advertise(epoch)
        return true
    }

    /** Bluetooth is an independent transport: its edges must not withdraw a healthy Wi-Fi service. */
    @Synchronized
    fun nudgeWhileWaiting(reason: String, ssid: String?, network: Network?): Boolean {
        if (ssid.isNullOrBlank() || network == null || lastInvitePeerIp != null) return false
        val token = registration.currentGeneration
        val ensured = ensureForNetwork(ssid, network)
        if (ensured) {
            logCtrl("$TAG: 车机状态变化（$reason）——${if (token == registration.currentGeneration) "保留现有 mDNS 注册，无注销重播" else "修复/建立 mDNS 注册"} network=$network port=$port")
        }
        return ensured
    }

    private fun ensureAcceptThread(socket: ServerSocket, epoch: CtrlInvitationInbox.Epoch<Network>,
                                   proof: CtrlNetworkProof.Ticket<Network>?) {
        if (acceptThread?.isAlive != true) {
            val credentials = listenerCredentials
            val receiverTicket = listenerReceiverTicket
            acceptGeneration++
            acceptThread = Thread({ acceptLoop(socket, epoch, proof, credentials, receiverTicket) }, "carplay-ctrl-accept").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun ensureObserver(epoch: CtrlInvitationInbox.Epoch<Network>) {
        if (mdnsObserver?.retryDue() == true && observationAttempts < 3) {
            mdnsObserver?.close()
            mdnsObserver = null
        }
        if (mdnsObserver == null && observationAttempts < 3) {
            observationAttempts++
            val generation = ++observationGeneration
            mdnsObserver = CtrlMdnsObserver(appContext, epoch.network, generation, log, attemptId).also { it.start() }
        }
    }

    private fun closeListener() {
        serverSocket?.let {
            previousPort = it.localPort
            runCatching { it.close() }
        }
        serverSocket = null
        listenerProof = null
        acceptThread = null
    }

    private fun openListener(proof: CtrlNetworkProof.Ticket<Network>?, receiverTicket: Long): ServerSocket? {
        val epoch = invites.current ?: return null
        if (!receiverEpoch.isCurrent(receiverTicket) || !proofIsCurrent(proof)) return null
        val credentials = ackGate?.generation() ?: 0
        val socket = try {
            serverSocket?.takeUnless { it.isClosed } ?: run {
                val prefs = appContext.getSharedPreferences("carplay_ctrl_listener", Context.MODE_PRIVATE)
                val preferred = previousPort.takeIf { it > 0 } ?: prefs.getInt("last_port", 0)
                val listener = bindCtrlPort(preferred) { reason ->
                    logCtrl("CTRL-PORT: preferred=$preferred fallback=dynamic reason=$reason")
                }
                val actual = listener.localPort
                prefs.edit().putInt("last_port", actual).apply()
                logCtrl("CTRL-PORT: preferred=$preferred actual=$actual reused=${preferred == actual} network=${epoch.network}")
                listener
            }
        } catch (error: IOException) {
            logCtrl("$TAG: 监听端口创建失败 - ${error.message}")
            return null
        }
        if (serverSocket !== socket) {
            mdnsObserver?.close()
            mdnsObserver = null
            observationAttempts = 0
            acceptThread = null
            serverSocket = socket
            listenerProof = proof
            listenerCredentials = credentials
            listenerReceiverTicket = receiverTicket
            // Keep the last evidence while disconnected; reset before a new listener can publish.
            runCatching(onCtrlEpochChanged)
        }
        ensureAcceptThread(socket, epoch, proof)
        return socket
    }

    private fun start(proof: CtrlNetworkProof.Ticket<Network>?, mac: String, name: String, receiverTicket: Long): Boolean {
        val socket = openListener(proof, receiverTicket) ?: return false
        if (!listenerCredentialsCurrent()) return false
        val epoch = invites.current ?: return false
        ensureObserver(epoch)
        if (registration.ready || registration.pending) return true
        val token = registration.begin()
        return try {
            val info =
                NsdServiceInfo().apply {
                    serviceName = name
                    serviceType = SERVICE_TYPE
                    setPort(socket.localPort)
                    // These are the control service's TXT fields. Device info has its own DNS owner.
                    setAttribute("id", mac)
                    setAttribute("srcvers", SRCVERS)
                    if (Build.VERSION.SDK_INT >= 33) setNetwork(registeredNetwork)
                }
            // 每次注册用全新 listener：unregisterService 是异步的，复用同一实例会
            // 撞 "listener already in use"
            val listener =
                object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                        synchronized(this@CarPlayCtrlAdvertiser) {
                            if (serverSocket !== socket || !listenerCredentialsCurrent() || !commitWithProof(proof)) {
                                if (registrationListener === this) unregisterMdns(token)
                                else runCatching { nsdManager.unregisterService(this) }
                                return
                            }
                            if (!registration.registered(token)) {
                                // 注销可能与系统注册完成交错；只清理过期 listener，不能撤销当前注册。
                                if (registrationListener !== this) runCatching { nsdManager.unregisterService(this) }
                                return
                            }
                            registeredAtMillis = SystemClock.uptimeMillis()
                            // Android may return only the registered service name in this callback.
                            runCatching { onDiagnostic(Event.REGISTERED, socket.localPort) }
                            logCtrl("$TAG: mDNS 注册成功 ${serviceInfo.serviceName} network=$registeredNetwork port=$port")
                            logCtrl("CTRL-DIAG: NSD registered token=$token requested=$name actual=${serviceInfo.serviceName} " +
                                "type=${serviceInfo.serviceType} callbackPort=${serviceInfo.port} ${diagnosticSummary()}")
                        }
                    }

                    override fun onRegistrationFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        synchronized(this@CarPlayCtrlAdvertiser) {
                            if (!registration.failed(token)) return
                            logCtrl("$TAG: mDNS 注册失败 code=$errorCode network=$registeredNetwork（等待期间重试）")
                        }
                    }

                    override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                        synchronized(this@CarPlayCtrlAdvertiser) {
                            if (registration.failed(token)) logCtrl("$TAG: 当前广播已注销，等待期间重试")
                        }
                    }

                    override fun onUnregistrationFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) { logCtrl("CTRL-DIAG: NSD unregister-failed token=$token error=$errorCode current=${registration.currentGeneration}") }
                }
            if (!proofIsCurrent(proof)) {
                registration.failed(token)
                return false
            }
            registrationListener = listener
            registrationProof = proof
            registeredMac = mac
            registeredName = name
            if (!listenerCredentialsCurrent() || !commitWithProof(proof)) {
                unregisterMdns()
                return false
            }
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            if (!proofIsCurrent(proof) || !listenerCredentialsCurrent()) {
                unregisterMdns()
                return false
            }
            registeredAtMillis = SystemClock.uptimeMillis()
            log(
                "$TAG: 已监听 :${socket.localPort}，提交广播 $SERVICE_TYPE network=$registeredNetwork " +
                    "name=$name id=$mac srcvers=$SRCVERS" +
                    if (mac == PLACEHOLDER_MAC) "（⚠ 占位 MAC：车机不会邀请）" else "",
            )
            true
        } catch (error: Exception) {
            registration.failed(token)
            logCtrl("$TAG: 启动失败 - ${error.message}")
            false
        }
    }

    /** 只注销 mDNS 注册（保留 socket 与 accept 线程，端口不变）。 */
    @Synchronized
    private fun unregisterMdns(token: Long = registration.currentGeneration) {
        if (!registration.invalidateIfCurrent(token)) return
        logCtrl("CTRL-DIAG: NSD unregister token=$token network=$registeredNetwork port=$port")
        val previous = registrationListener
        registrationListener = null
        registrationProof = null
        registeredMac = null
        registeredName = null
        previous?.let { runCatching { nsdManager.unregisterService(it) } }
    }

    private fun acceptLoop(socket: ServerSocket, epoch: CtrlInvitationInbox.Epoch<Network>,
                           proof: CtrlNetworkProof.Ticket<Network>?, acceptedCredentials: Long, receiverTicket: Long) {
        // 循环条件不能绑 `registered`：重注册期间 registered 会短暂为 false，
        // 旧实现会让 accept 线程退出、之后再也没人接车机的 ctrl 邀请
        while (!socket.isClosed) {
            val client =
                try {
                    socket.accept()
                } catch (error: Exception) {
                    logCtrl("CTRL-TCP: accept-end network=${epoch.network} current=${epoch.isCurrent} closed=${socket.isClosed} error=${error.javaClass.simpleName}:${error.message}")
                    break
                }
            if (!EndpointScope.isRemoteCtrlPeer(client.inetAddress)) {
                runCatching { client.close() }
                continue
            }
            if (!receiverEpoch.isCurrent(receiverTicket) || ackGate != null && ackGate.generation() != acceptedCredentials) {
                runCatching { client.close() }
                break
            }
            val attachment = networkProof?.let { admission ->
                CtrlNetworkProof.Connection { runCatching { client.close() } }.takeIf { admission.attach(proof, it) }
            }
            if (networkProof != null && attachment == null) {
                runCatching { client.close() }
                continue
            }
            val connection = tcpAccepted.incrementAndGet()
            lastTcpAt = SystemClock.elapsedRealtime()
            logCtrl("CTRL-TCP: accept connection=$connection network=${epoch.network} current=${epoch.isCurrent} " +
                "peer=${client.remoteSocketAddress} local=${client.localSocketAddress}")
            val receipt = synchronized(this) {
                if (serverSocket !== socket || !proofIsCurrent(proof) ||
                    !receiverEpoch.isCurrent(receiverTicket) || (ackGate?.generation() ?: 0) != acceptedCredentials) null
                else invites.accept(epoch)?.also { runCatching { onDiagnostic(Event.TCP_ACCEPTED, port) } }
            }
            if (receipt == null) {
                logCtrl("CTRL-TCP: reject connection=$connection reason=stale-network")
                attachment?.let { networkProof?.detach(it) }
                runCatching { client.close() }
                continue
            }
            Thread({ handleClient(client, socket, receipt, connection, proof, attachment, acceptedCredentials, receiverTicket) },
                "carplay-ctrl-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Acknowledge only a complete connect; hand it off after the ACK and network/address checks. */
    private fun handleClient(client: Socket, listener: ServerSocket, receipt: CtrlInvitationInbox.Receipt<Network, CtrlInvitation<Network>>,
                             connection: Long, proof: CtrlNetworkProof.Ticket<Network>?, attachment: CtrlNetworkProof.Connection?,
                             acceptedCredentials: Long, receiverTicket: Long) {
        val peer = runCatching { client.inetAddress?.hostAddress }.getOrNull() ?: "?"
        val started = SystemClock.elapsedRealtime()
        fun invitationCurrent() = receipt.epoch.isCurrent && receiverEpoch.isCurrent(receiverTicket) &&
            (ackGate?.generation() ?: 0) == acceptedCredentials && proofIsCurrent(proof) &&
            invitationNetworkCurrent?.invoke(receipt.epoch.network) != false
        var acknowledgingInvite = false
        try {
            val headDeadline = started + 10_000L
            var readDeadline = headDeadline
            val input = BufferedInputStream(object : FilterInputStream(client.getInputStream()) {
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    val remaining = readDeadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0) throw SocketTimeoutException()
                    // Only on buffer refill: each blocking read uses the remaining budget.
                    client.soTimeout = remaining.toInt()
                    return super.read(bytes, offset, count)
                }
            })
            val read = CtrlHttpHead.read(input) { SystemClock.elapsedRealtime() < headDeadline }
            val headAtUptime = SystemClock.uptimeMillis()
            val engineAtHead = activeProjectionEngine?.invoke()?.takeIf { invitationCurrent() }
            val decision = read.decide()
            if (engineAtHead != null && decision.reply == CtrlHttpHead.Reply.OK) {
                runCatching { onLiveConnectHead(engineAtHead, headAtUptime, receipt.epoch.network, proof?.receiver) }
            }
            val head = read.text
            logCtrl("CTRL-TCP: read connection=$connection termination=${read.termination} bytes=${head.length} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - started}")
            if (head.isEmpty()) {
                logCtrl("$TAG: $peer 连入但无请求（${read.termination}）")
                logCtrl("CTRL-TCP: head-empty connection=$connection elapsedMs=${SystemClock.elapsedRealtime() - started}")
                return
            }
            httpHeads.incrementAndGet()
            decision.request?.let { request ->
                val headers = request.diagnosticHeaders.joinToString("; ") { (name, value) -> "$name: $value" }
                val safeRequest = request.line.substringBefore('?').take(256)
                logCtrl("$TAG: $peer -> [$safeRequest] $headers")
            }
            logCtrl("CTRL-TCP: head connection=$connection bytes=${head.length} complete=${read.termination == "COMPLETE"} " +
                "connect=${decision.reply == CtrlHttpHead.Reply.OK} elapsedMs=${SystemClock.elapsedRealtime() - started}")
            var reply = decision.reply
            var invite: CtrlInvitation<Network>? = null
            if (reply == CtrlHttpHead.Reply.OK) {
                val host = EndpointScope.invitationHost(peer)
                synchronized(this) {
                    when {
                        invites.current !== receipt.epoch || serverSocket !== listener || !invitationCurrent() ->
                            reply = CtrlHttpHead.Reply.STALE_NETWORK
                        host == null -> reply = CtrlHttpHead.Reply.BAD_REQUEST
                        else -> {
                            val candidate = CtrlInvitation(host, SystemClock.elapsedRealtime(), receipt.epoch,
                                decision.request?.receiverId, proof?.receiver, receiverTicket, ::invitationCurrent)
                            if (!invites.beginAcknowledgement(receipt)) {
                                reply = CtrlHttpHead.Reply.STALE_NETWORK
                            } else {
                                invite = candidate
                                acknowledgingInvite = true
                                invitationDiagnostics.execute {
                                    if (invitationCurrent()) runCatching { onDiagnostic(Event.INVITE_HEAD, listener.localPort) }
                                }
                            }
                        }
                    }
                }
            }
            // Never hold the advertiser monitor across socket I/O. Recheck the epoch after flushing.
            val output = client.getOutputStream()
            if (invite != null && !synchronized(this) { invites.canAcknowledge(receipt) && serverSocket === listener && invitationCurrent() }) {
                reply = CtrlHttpHead.Reply.STALE_NETWORK
                invite = null
            }
            val deadline = if (invite != null) ackTimer.schedule({
                if (receipt.finishWrite(null)) runCatching { client.close() }
            }, ACK_WRITE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) else null
            try {
                var response = reply.encode()
                var written = 0
                if (invite != null) {
                    val canCommit = { invitationCurrent() && commitWithProof(proof, attachment) }
                    val accepted = if (ackGate == null) canCommit() else {
                        // Revocation and byte one share the gate. Only one non-blocking
                        // write runs under it; the existing deadline covers continuation.
                        ParcelFileDescriptor.fromSocket(client).use { fd ->
                            val count = ackGate.write(acceptedCredentials, canCommit) {
                                try {
                                    Os.sendto(fd.fileDescriptor, response, 0, response.size, MSG_DONTWAIT or MSG_NOSIGNAL, null, 0)
                                } catch (error: ErrnoException) {
                                    throw IOException("ctrl ACK first write failed", error)
                                }
                            }
                            if (count == 0) throw IOException("ctrl ACK wrote no bytes")
                            written = count ?: 0
                            count != null
                        }
                    }
                    if (!accepted) {
                        reply = CtrlHttpHead.Reply.STALE_NETWORK
                        invite = null
                        response = reply.encode()
                    }
                }
                if (written < response.size) output.write(response, written, response.size - written)
                output.flush()
                if (invite != null && !receipt.finishWrite(invite)) invite = null
            } finally {
                receipt.finishWrite(null)
                deadline?.cancel(false)
            }
            val candidate = invite
            val accepted = synchronized(this) {
                val current = candidate != null && invites.canAcknowledge(receipt) && serverSocket === listener && invitationCurrent()
                if (current) {
                    invitationDiagnostics.execute {
                        if (invitationCurrent()) runCatching { onDiagnostic(Event.INVITE_ACK, listener.localPort) }
                    }
                    // Keep the ACK and its pending address proof in the same transition.
                    invites.acknowledge(receipt, client.localAddress, candidate)
                }
                if (acknowledgingInvite) {
                    invites.finishAcknowledgement(receipt)
                    acknowledgingInvite = false
                }
                current
            }
            httpResponses.incrementAndGet()
            if (accepted) refreshAddresses(receipt.epoch)
            logCtrl("CTRL-TCP: response connection=$connection status=${reply.status} elapsedMs=${SystemClock.elapsedRealtime() - started}")
            if (candidate == null) return
            if (!accepted) {
                logCtrl("CTRL-TCP: invitation-rejected connection=$connection reason=stale-network")
                return
            }
            logCtrl("CTRL-TCP: invitation connection=$connection network=${receipt.epoch.network} " +
                "local=${client.localAddress.hostAddress} published=${invites.latest.get() === candidate} " +
                "awaitingAddress=${invites.awaitingConfirmation}")
            // Count bounded trailing data for diagnostics only; never parse it as a second request.
            readDeadline = SystemClock.elapsedRealtime() + 3_000L
            var trailingBytes = 0
            val buffer = ByteArray(4096)
            try {
                while (trailingBytes < 64 * 1024 && SystemClock.elapsedRealtime() < readDeadline) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 64 * 1024 - trailingBytes))
                    if (count <= 0) break
                    trailingBytes += count
                }
            } catch (_: IOException) {
                // 读超时即停止
            }
            if (trailingBytes > 0) logCtrl("$TAG: 应答后收到 $trailingBytes 字节（仅统计，不转储内容）")
        } catch (error: IOException) {
            if (acknowledgingInvite) {
                synchronized(this) { invites.finishAcknowledgement(receipt) }
                acknowledgingInvite = false
            }
            logCtrl("$TAG: $peer 连接异常 - ${error.message}")
            logCtrl("CTRL-TCP: error connection=$connection kind=${error.javaClass.simpleName} elapsedMs=${SystemClock.elapsedRealtime() - started}")
        } finally {
            if (acknowledgingInvite) {
                synchronized(this) { invites.finishAcknowledgement(receipt) }
            }
            runCatching { client.close() }
            attachment?.let { networkProof?.detach(it) }
            logCtrl("CTRL-TCP: closed connection=$connection elapsedMs=${SystemClock.elapsedRealtime() - started}")
        }
    }

    @Synchronized
    fun stop() {
        ackGate?.revoke()
        networkProof?.select(null)
        logCtrl("CTRL-DIAG: stop ${diagnosticSummary()}")
        mdnsObserver?.close()
        mdnsObserver = null
        invites.select(null)
        mdnsLocalAddresses = null
        unregisterMdns()
        registeredSsid = null
        registeredNetwork = null
        acceptThread?.interrupt()
        closeListener()
        previousPort = 0
        logCtrl("$TAG: 已停止")
    }
}

/** Read the invalid registration's token while holding the listener monitor, at cleanup time. */
internal fun enqueueCtrlRegistrationWithdrawal(
    tasks: Executor, monitor: Any, registration: ServiceRegistrationState,
    shouldWithdraw: () -> Boolean, unregister: (Long) -> Unit,
) {
    tasks.execute {
        synchronized(monitor) {
            if (shouldWithdraw()) unregister(registration.currentGeneration)
        }
    }
}

/** Also fences invitations on profiles that use the current network without a credential proof. */
internal class CtrlReceiverEpoch {
    @Volatile private var generation = 0L

    fun ticket(): Long? = generation.takeIf { it % 2L == 0L }
    fun isCurrent(ticket: Long): Boolean = this.ticket() == ticket

    @Synchronized fun runIfCurrent(ticket: Long, action: () -> Unit) {
        if (isCurrent(ticket)) action()
    }

    @Synchronized fun change(publish: () -> Unit) {
        generation++
        try {
            publish()
        } finally {
            generation++
        }
    }
}

internal class CtrlAckGate {
    @Volatile private var generation = 0L
    fun generation(): Long = generation
    @Synchronized fun revoke(updateProof: () -> Unit = {}) {
        generation++
        updateProof()
    }
    @Synchronized fun publishRevocation(revokesListener: () -> Boolean, recordLoss: () -> Boolean = { true },
                                         publish: () -> Unit): Boolean {
        // A specifier can redeliver the same handle while this callback waits
        // for the first ACK byte. A stale loss must not invalidate either proof.
        if (!recordLoss()) return false
        if (revokesListener()) generation++
        publish()
        return true
    }
    @Synchronized fun revokeIf(condition: () -> Boolean, updateProof: () -> Unit): Boolean {
        if (!condition()) return false
        generation++
        updateProof()
        return true
    }
    @Synchronized fun write(generation: Long, current: () -> Boolean, firstWrite: () -> Int): Int? =
        if (this.generation == generation && current()) firstWrite() else null
}

internal fun bindCtrlPort(preferred: Int, onFallback: (String) -> Unit): ServerSocket {
    fun listen(port: Int): ServerSocket = ServerSocket().apply {
        try {
            reuseAddress = true
            bind(InetSocketAddress(port))
        } catch (error: IOException) {
            close()
            throw error
        }
    }
    if (preferred !in 1..65535) return listen(0)
    return try {
        listen(preferred)
    } catch (error: java.net.BindException) {
        onFallback("BindException:${error.message}")
        listen(0)
    }
}
