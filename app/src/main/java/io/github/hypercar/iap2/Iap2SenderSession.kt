package io.github.hypercar.iap2

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.net.BluetoothHotspot
import java.io.IOException
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.io.InterruptedIOException
import java.security.SecureRandom

/**
 * 会话层看到的链路通道（由 [Iap2Bluetooth] 用 RFCOMM + [Iap2LinkEngine] 实现；
 * 抽成接口便于单测注入 mock 时序）。
 */
interface Iap2LinkChannel {
    /** 等待链路层协商完成（NORMAL）。 */
    fun awaitReady(timeoutMillis: Long): Boolean

    val linkGeneration: Long get() = 0L
    /** Counts peer application payloads on all sessions, excluding pure ACKs. */
    val peerDataFrames: Long? get() = null
    /** Snapshot only after the worker has drained already received control bytes. */
    val idlePeerDataFrames: Long? get() = peerDataFrames
    fun awaitReadyGeneration(timeoutMillis: Long): Long? =
        if (awaitReady(timeoutMillis)) linkGeneration else null

    fun endpointGeneration(expected: Long): Iap2EndpointGeneration = Iap2EndpointGeneration { linkGeneration == expected }

    /** 对端协商的最大控制载荷（已扣除帧头与校验和）；协商前为 null。 */
    fun peerMaxControlPayload(): Int?

    val peerControlVersion: Int? get() = null

    /** 排入一个完整控制载荷；链路已死返回 false。[awaitAck]=false 为发后不管。 */
    fun sendControl(
        bytes: ByteArray,
        awaitAck: Boolean = true,
    ): Boolean

    /** Unread control bytes immediately before request admission, or null if rejected. */
    fun sendRequestAtBoundary(bytes: ByteArray, awaitAck: Boolean, mfi: Boolean): Long? {
        val sent = if (mfi) sendMfiControl(bytes, awaitAck) else sendControl(bytes, awaitAck)
        return if (sent) 0L else null
    }

    fun sendHudControl(bytes: ByteArray, awaitAck: Boolean, messageId: Int): Boolean =
        sendControl(bytes, awaitAck)

    val hasQueuedHudMessages: Boolean get() = false
    val hasQueuedGuardedControl: Boolean get() = hasQueuedHudMessages
    fun queueGuardedControl(
        bytes: ByteArray, canStart: () -> Boolean, hudMessageId: Int = 0, ordered: Boolean = false,
        commitStart: (() -> Boolean)? = null, onDiscarded: (() -> Unit)? = null, stopMessageId: Int = 0,
        onWritten: (() -> Unit)? = null,
    ): Boolean {
        if (!canStart() || commitStart?.invoke() == false) {
            onDiscarded?.invoke()
            return true
        }
        val limit = peerMaxControlPayload() ?: bytes.size
        if (limit <= 0) return false
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + limit, bytes.size)
            if (!sendHudControl(bytes.copyOfRange(offset, end), false, hudMessageId)) return false
            offset = end
        }
        onWritten?.invoke()
        return true
    }
    fun flushGuardedControl(
        allowHudStart: Boolean = true, discardUnstartedHud: Boolean = false, isStatusStopPending: (Int) -> Boolean = { false },
    ) {}

    /** 取下一个控制载荷；空数组表示同一传输上的链路重建边界，null 表示超时或结束。 */
    fun recvControl(timeoutMillis: Long): ByteArray?

    /** Zero means the channel has no physical ordering metadata. */
    val controlIngressOrder: Long get() = 0L
    val trackIngressBoundary: Long get() = 0L
    val oobIdentificationBoundary: Long get() = 0L

    val isAlive: Boolean

    /** 传输层保留的关闭原因；不包含认证报文或密钥。 */
    val closeReason: String? get() = null
    val isCancelled: Boolean get() = false
    val localStopRequested: Boolean get() = isCancelled

    fun <T> commitMfi(action: () -> T): T {
        if (localStopRequested || Thread.currentThread().isInterrupted) throw InterruptedIOException("MFi 已取消")
        return action()
    }

    fun sendMfiControl(bytes: ByteArray, awaitAck: Boolean): Boolean =
        commitMfi { sendControl(bytes, awaitAck) }

    fun sendMfiResult(bytes: ByteArray, awaitAck: Boolean): Boolean = sendMfiControl(bytes, awaitAck)

    fun sendMfiFailure(bytes: ByteArray, timeoutMillis: Long): Boolean = sendMfiControl(bytes, awaitAck = false)

    val fileTransferVersion: Int? get() = null
    val canQueueMedia: Boolean get() = true
    fun recvFileTransfer(): Iap2LinkEngine.Event.FileTransfer? = null
    fun sendFileTransfer(bytes: ByteArray): Boolean = false
    fun close()
}

/**
 * 车机本次为「档案 A」：0x1D01 里没有任何无线 CarPlay 能力（无 0x5703/0x4301，
 * EA 里也没有 `com.bmw.carplay`）。此时继续等、继续发请求都不会有结果——
 * 但**也不能一直握着这条会话**：车机下一次连入会被 [Iap2Bluetooth] 的
 * `sessionActive` 门闸挡掉，而车机的下一轮很可能就是档案 B（BMW 实测 A/B 交替）。
 */
class NoCarPlayWindowException(message: String) : IOException(message)

/**
 * iAP2 发送端（iPhone 角色）控制会话：走通无线 CarPlay 的 bring-up 序列，
 * 产出 [CarPlayEndpoint]（热点凭据 + AirPlay 端点）交给上层。
 *
 * 序列（BMW iD8.5/MGU-86 实测次序，见 §9j）：
 *   0x1D00 → 0x1D01 → 0x1D02（识别）
 *   0xAA00 → 0xAA01 → 0xAA02 → 0xAA03 → 0xAA05（已配对 BMW Apps v1 校验证书与签名）
 *   **0xAA05 之后立即突发设备状态问候**；ID8.5 对齐盒子为 0x4E0C/0x4E0D/0x4E0A/0x4E09/0x4E0B（§9j 核心修复：
 *   真 iPhone 就是这个次序；旧实现把问候排在 0x5703 等待之后，BMW 等问候、我们等
 *   0x5703，5.4s 后车机判 accessory 未就绪拆链）
 *   0xEA00（EA 会话：param1 为 u16 会话号；车机声明的
 *   每一条 EA 协议都要各开一次，BMW MGU-55 一次声明 7 条）
 *   0x5702 → 0x5703（按能力清单，拿热点 SSID/密码/信道）
 *   0x4300 → 0x4301（按能力清单，拿 AirPlay 端口/公钥/地址）
 *   进入保活泵：0x4301 是生命周期事件，重复到达都回调 onEndpoint；
 *   没下发凭据时继续保活。MGU-55 的早期蓝牙会话还可能通过 0x4C00/0x4C03 查询媒体库。
 */
class Iap2SenderSession internal constructor(
    private val channel: Iap2LinkChannel,
    private val log: (String) -> Unit,
    /** 本机真实蓝牙 MAC（0x4300/0x4E0E 的传输标识；真车会校验）。 */
    private val bluetoothMac: String = "02:00:00:00:00:00",
    /** 本机蓝牙名（0x4E09 设备信息）。 */
    private val deviceName: String = "HyperCar",
    /** 每次拿到/更新端点即回调（0x5703 与 0x4301 各触发一次，保活期 0x4301 重发也触发）。 */
    private val onEndpoint: (CarPlayEndpoint) -> Unit = {},
    /** 用于 MFi 挑战长度与真实证书的按车机持久化记忆；null = 只用进程内内存表（纯 JVM 单测）。 */
    private val context: android.content.Context? = null,
    /** 车机档案：品牌特有的行为差异都从这里读（见 `headunit/HeadUnitProfile.kt`）。 */
    private val profile: io.github.hypercar.headunit.HeadUnitProfile =
        io.github.hypercar.headunit.HeadUnitProfiles.BMW_ID85,
    /** 单调时钟，可在时序回归测试中控制超时。 */
    private val nanoTime: () -> Long = System::nanoTime,
    private val onIdentification: (Iap2Messages.Identification) -> Unit = {},
    /** Actual RFCOMM peer, rather than a mutable UI selection or phone MAC. */
    private val receiverAddress: String? = null,
    private val navigationEnabled: () -> Boolean = { false },
    private val navigationCue: () -> io.github.hypercar.navigation.NavigationCue? = { null },
    private val onMediaKey: (Int) -> Unit = {},
    private val onGuardedMediaKey: ((Int, Long, () -> Boolean) -> Unit)? = null,
    private val nowPlayingProvider: () -> Iap2NowPlaying = { Iap2NowPlaying() },
    instrumentEvent: (io.github.hypercar.session.InstrumentEvent) -> Unit = {},
    private val nowPlayingArtworkProvider: () -> Iap2NowPlaying = nowPlayingProvider,
    private val onSeek: (Long, Iap2NowPlayingTrack, () -> Boolean) -> Unit = { _, _, _ -> },
    private val pairedReceiver: Boolean = false,
    private val bondedBmwInbound: Boolean = false,
    private val verifyHardwareCertificate: (ByteArray) -> PublicKey = Mfi3AccessoryVerifier::verifyHardwareCertificate,
    private val wifiHistory: Iap2WifiCredentialHistory.Receiver = Iap2WifiCredentialHistory.Receiver(),
    private val publishEndpoint: (Iap2EndpointProposal) -> Boolean = { propose ->
        propose()?.let { update ->
            update.endpoint.whileSourceCurrent { update.commit() }.also {
                if (it && update.endpoint.sourceIsCurrent) onEndpoint(update.endpoint)
            }
        } == true
    },
    private val receiverBluetoothName: String? = null,
    private val activationObserved: () -> Boolean = { false },
    private val verifyAccessory: (ByteArray) -> MfiAccessoryProof = Mfi3AccessoryVerifier::proof,
    private val wifiSecuritySupported: (Int, String) -> Boolean = { security, password ->
        if (context == null) io.github.hypercar.net.CarWifiJoinPolicy.security(security, password) != null
        else io.github.hypercar.net.WifiJoiner.supportedSecurity(context, security, password) != null
    },
    private val rawWifiRequestSupported: (Iap2Messages.WifiConfiguration) -> Boolean = { ap ->
        io.github.hypercar.net.WifiJoiner.canRequestHotspot(
            ap.ssid, ap.passphrase, ap.securityType, ap.bssid)
    },
    private val mediaOutput: Iap2NowPlayingSession.QueuedOutput? = null,
    private val onMfiResult: (Boolean) -> Unit = {},
) {
    internal val deviceUuidLink = Iap2DeviceUuid.link()
    private var parser = Iap2Csm.Parser()
    private var pendingOobOrder = 0L
    // Count both parsed and queued bytes before the final fragment of StartIdentification.
    private var identificationStart = Long.MAX_VALUE
    private inner class VisteonV1Replies {
        // Before a request is sent no frame can be its reply. Offsets count from this link's first byte.
        private var challengeStart = Long.MAX_VALUE

        fun sendRequest(part: ByteArray, awaitAck: Boolean, challenge: Boolean): Boolean {
            // Include unread RFCOMM payloads but never a reply queued by the send itself.
            val pending = channel.sendRequestAtBoundary(part, awaitAck, challenge) ?: return false
            val boundary = parser.receivedBytes + pending
            if (challenge) challengeStart = boundary else identificationStart = boundary
            return true
        }

        fun arrivedEarly(id: Int, offset: Long) = when (id) {
            Iap2MessageIds.MFI_RESPONSE -> offset < challengeStart
            Iap2MessageIds.IDENTIFICATION_INFORMATION -> offset < identificationStart
            else -> false
        }
    }
    private var visteonReplies: VisteonV1Replies? = null
    // Retain only the last submitted challenge on this RFCOMM socket, solely to discard late proofs.
    private class VisteonChallenge(private val key: PublicKey, private val challenge: ByteArray) {
        fun matches(body: ByteArray): Boolean = try {
            Mfi3AccessoryVerifier.verifyResponse(key, challenge, body)
            true
        } catch (_: IOException) {
            false
        }
    }
    private var lastVisteonChallenge: VisteonChallenge? = null
    private var pendingHudStopOffset: Long? = null
    private var pendingHudStopDeadline = 0L
    private var pendingStatusStopOffset: Long? = null
    private var pendingStatusStopDeadline = 0L
    private val media = Iap2MediaSession(log, { usage, receivedNanos, current ->
        val generation = linkGeneration
        val valid = { usage == ConsumerReport.VOICE_UP ||
            (channel.isAlive && channel.linkGeneration == generation && current()) }
        onGuardedMediaKey?.invoke(usage, receivedNanos, valid) ?: if (valid()) onMediaKey(usage) else Unit
    }).also {
        if (profile.id == HeadUnitProfiles.BMW_ID85.id) it.observeTrackKeys { channel.trackIngressBoundary }
    }
    internal fun trackKeys(source: Iap2EndpointGeneration = endpointGeneration): Iap2TrackKeys? {
        val generation = linkGeneration
        return media.trackKeys?.takeIf {
            endpointGeneration === source && channel.linkGeneration == generation && channel.isAlive
        }
    }
    private val nowPlaying = Iap2NowPlayingSession(nowPlayingProvider, log, requestSeek = { position, track, current ->
        val generation = linkGeneration
        onSeek(position, track) { channel.isAlive && channel.linkGeneration == generation && current() }
    }, artworkSnapshot = nowPlayingArtworkProvider,
        displayCurrent = Iap2NowPlayingSource::displayCurrent,
        onStart = { instrumentEvent(io.github.hypercar.session.InstrumentEvent.BtStart) },
        onWrittenUpdate = { instrumentEvent(io.github.hypercar.session.InstrumentEvent.BtWritten) })
    // null keeps RFCOMM's legacy Start behavior until the peer explicitly advertises 0x5001.
    private var nowPlayingAdvertised: Boolean? = null
    private fun newNavigationSession() = RouteGuidanceSession(log = log,
        hft1 = profile.id == HeadUnitProfiles.HONDA_HFT1_ID,
        ccnc = profile.protocolProfileId == HeadUnitProfiles.HYUNDAI_CCNC_ID,
        receiverTripCache = if (profile.protocolProfileId.startsWith("bmw_"))
            RouteGuidanceSession.ReceiverTripCache() else null)
    private var navigation = newNavigationSession()
    private val callStateSource = context?.let { Iap2CallStateSource() }
    private val subscriptions = Iap2StatusSubscriptions(log = log, deviceName = deviceName,
        traceBmwHandoff = profile.id == HeadUnitProfiles.BMW_ID85.id,
        callState = { callStateSource?.snapshot() ?: Iap2CallSample.Unavailable },
        observeCalls = { callStateSource?.setSubscribed(it) },
        phoneLists = Iap2AndroidPhoneLists.session(context, ::canSendPhoneLists))
    @Volatile private var phaseName = "IDLE"
    private val oob = OobPairingDiagnostics("bt", log)
    private val confirmsCredentialIdentification: Boolean
        get() = profile.id == HeadUnitProfiles.BMW_ID6.id || profile.id == HeadUnitProfiles.BMW_ID9.id
    private var phaseStarted = nanoTime()
    private var tracedReceivedFrames = 0

    private fun enterPhase(name: String) {
        val now = nanoTime()
        log("PHASE $phaseName -> $name previousElapsed=${(now - phaseStarted) / 1_000_000L}ms")
        phaseName = name
        phaseStarted = now
    }

    /** 刚解析、尚未分类的帧（到达顺序）。 */
    private val receivedFrames = ArrayDeque<Iap2Csm.Frame>()

    /**
     * [expectOrNull] 等待期间取到的「非预期」帧暂存区；[recvFrame] 优先从这里取。
     *
     * **必须与 [receivedFrames] 分开**：两者若混用，expectOrNull 把非目标帧塞回
     * 它自己下一轮优先读取的队列，就会同一帧反复取出—记录—塞回形成活锁
     * （cardeck 2026-10-18 实测：车机 bring-up 期间发 0x5000，日志 ~1000 行/秒刷屏
     * 直到等待超时）。
     */
    private val pendingFrames = ArrayDeque<Iap2Csm.Frame>()
    private val deferredBmwIdentifications = ArrayDeque<Iap2Csm.Frame>()
    private val bmwCredentialReprobes = mutableSetOf<Int>()
    private var bmwCredentialRecovery: Int? = null
    private var id85AvailabilitySentWhileWaitingForWifi = false
    private var boxLegacyWifiSuperseded = false

    /** 是否已经打过「开始回应电源更新」的日志（车机周期发 0xAE00，日志只留第一条）。 */

    /** 暂存区上限：车机订阅类消息可能在长等待期间持续到达，无上限会吃内存。 */
    private val maxPendingFrames = 256
    private var pendingOverflowLogged = false

    private val random = SecureRandom()

    /** 0x5703 解析结果（保活期车机重发 0x5703 时需重新应答/回调）。 */
    @Volatile
    private var wifi: Iap2Messages.WifiConfiguration? = null
    private var live5703: Iap2Messages.WifiConfiguration? = null
    private var densoOutback = false

    /** 0x4301 是否已产出过端点（区分「首达」与「重发」日志）。 */
    private var endpointEmitted = false

    private var startSessionFieldsLogged = false

    /** 最近一次晚到 0x4301 的端点指纹（车机周期重发相同内容时不重复打详情）。 */
    private var lastLateStartSessionSignature: Int? = null

    /** 设备状态问候是否已发过（一轮一次；force=true 才重发，§9j 救急重发用）。 */
    private var greetingsSent = false
    private var greetingReceiveIds: Set<Int>? = null
    // Scoped to one iAP2 link, including identification updates received during authentication.
    private enum class EaWirelessUpdate { STANDARD, WAITING, READY, SENT }
    private var eaWirelessUpdate = EaWirelessUpdate.STANDARD

    /** 本轮识别出的 EA 协议（保活期重新识别/重开 EA 会话时要用，故留档）。 */
    private var eaProtocols: List<Iap2Messages.EaProtocol> = emptyList()

    /** 车机是否回过 0xEA03（EA 会话确认）；没回过才有必要重发 0xEA00。 */
    private var eaSessions = Iap2EaSessions()

    /** 保活期「等不到热点凭据」时的重探节奏（见 [pokeWhileWaiting]）。 */
    private var lastPokeNanos = 0L
    private var availabilityProbe: AvailabilityProbe? = null
    private enum class AvailabilityFormat { FLAT, DUAL, ORIGINAL }
    private class AvailabilityProbe(val frames: Long, var due: Long) {
        var next = AvailabilityFormat.FLAT
        var queued = false
    }
    private var pokeCount = 0

    private val loggedFrameSizes = HashSet<Int>()

    /** 车机最近一次识别结果（保活期重探按能力清单决定发哪条，不能硬塞）。 */
    @Volatile private var peerIdentification: Iap2Messages.Identification? = null
    private var authenticatedAppsV1Early = false
    // Keep the MFi policy across DETECT on this physical socket.
    private var verifiedAppsV1Required = false
    @Volatile private var linkGeneration = 0L
    @Volatile private var endpointGeneration = channel.endpointGeneration(linkGeneration)
    private var latestId9Frame: Iap2Csm.Frame? = null
    private var bringUpTimeoutMillis = 60_000L

    private class LinkRestart : IOException()

    private companion object {
        /** 等 0x4301 的短窗口（声明会发的车机毫秒级应答；没声明的直接跳过）。 */
        const val START_SESSION_WAIT_NANOS = 3_000_000_000L

        /**
         * 没有 0x5703（新协议车机：AP 信息只在 0x4301 里）时的等待窗口。
         * 这类车机必须先把热点信息给手机，手机才可能入网——窗口太短等于直接判死。
         */
        const val START_SESSION_WAIT_NEW_PROTOCOL_NANOS = 8_000_000_000L

        /** 0x5703 分段等待：1.5s 未到先重发问候，再 1.3s 未到重发一次 0x5702（§9j 处置 3/4）。 */
        const val WIFI_RESCUE_GREETING_MILLIS = 1_500L
        const val WIFI_RESCUE_RETRY_MILLIS = 1_300L
        const val WIFI_EXCHANGE_BUDGET_MILLIS = 5_000L

        /** 保活期空闲轮询间隔：必须短于重探周期，否则「一个包都不来」时轮不到重探。 */
        const val IDLE_POLL_MILLIS = 1_000L
        const val STOP_ROUTE_GUIDANCE = 0x5203

        /** 等不到热点凭据时的重探节奏：前 12 次 5s（覆盖上车点屏幕那一分钟），之后 30s。 */
        val POKE_INTERVAL_NANOS = 5_000_000_000L
        val POKE_INTERVAL_SLOW_NANOS = 30_000_000_000L

        /** 0xEA00 没被 0xEA03 确认时最多补开几轮（再多会变成骚扰车机）。 */
        const val EA_REOPEN_ATTEMPTS = 6

        /** 初次等待 0x6800 StartHID 的窗口；媒体组件在完整会话期持续处理。 */
        const val HID_WAIT_NANOS = 1_500_000_000L
        const val BOX_LEGACY_WIFI_DELAY_MILLIS = 100L
    }

    /**
     * 跑完整个 bring-up，返回（可能不完整的）端点。
     *
     * **拿不到热点凭据/端点不是错误**：车机（如 BMW MGU-55）可能只在用户点了车机上的
     * Apple CarPlay 之后才下发 0x5703/0x4301，所以这里返回空端点、由
     * [pumpIncomingForever] 继续守着链路等——不能再 throw 把 RFCOMM 关掉
     * （关掉 → 车机断 ACL → 上层拆会话 → 3s 后重连，形成连-断死循环）。
     *
     * @throws IOException 识别/链路超时（链路本身不可用）
     */
    fun run(timeoutMillis: Long = 60_000L): CarPlayEndpoint {
        bringUpTimeoutMillis = timeoutMillis
        try {
            return bringUp(restarting = false)
        } catch (error: Exception) {
            subscriptions.reset()
            throw error
        }
    }

    private fun bringUp(restarting: Boolean): CarPlayEndpoint {
        val timeoutMillis = bringUpTimeoutMillis
        val deadline = nanoTime() + timeoutMillis * 1_000_000L
        var freshLink = restarting
        while (true) {
            if (freshLink) resetBusinessLink()
            enterPhase("LINK_NEGOTIATION")
            linkGeneration = channel.awaitReadyGeneration(remainingMillis(deadline))
                ?: negotiationExpired("链路协商")
            deviceUuidLink.connect()
            endpointGeneration = channel.endpointGeneration(linkGeneration)
            try {
                return runBusiness(deadline, freshLink || linkGeneration > 0)
            } catch (_: LinkRestart) {
                freshLink = true
                if (remainingMillis(deadline) == 0L) negotiationExpired("链路重协商")
            }
        }
    }

    private fun runBusiness(deadline: Long, restarting: Boolean): CarPlayEndpoint {
        log("iap2 link ready peerMaxControl=${channel.peerMaxControlPayload()}")

        // xiap2 0xa6814/0x4db24 runs the role callback again after a new SYN/ACK.
        // xiap2 0x4db24 starts MGU control v1 with AA00 on both first pairing and reconnect.
        val verifyEarly = profile.id == HeadUnitProfiles.BMW_ID85.id || verifiedAppsV1Required ||
            bondedBmwInbound && pairedReceiver && profile.protocolProfileId.startsWith("bmw_")
        // Keep the previous fallback for profiles that only borrow the MGU protocol.
        val needsIdentification = pairedReceiver && profile.protocolProfileId == "bmw_id85"
        // #332 Crony v1 waits for verified MFi before it will answer StartIdentification.
        val visteon = profile.id == HeadUnitProfiles.CITROEN_VISTEON_ID
        val authFirst = channel.peerControlVersion == 1 && (visteon || verifyEarly || restarting && !needsIdentification)
        if (!restarting || !visteon || !authFirst) lastVisteonChallenge = null
        if (authFirst) {
            enterPhase("MFI_EXCHANGE")
            when {
                visteon -> {
                    log("VISTEON-AUTH: control v1 order=authentication-first")
                    visteonReplies = VisteonV1Replies()
                    try {
                        authenticateVerifiedAccessory(null, deadline, "VISTEON-AUTH")
                    } catch (error: IOException) {
                        // A peer rejection belongs to the link that supplied it, even if DETECT raced it.
                        if (error !is InterruptedIOException) ensureCurrentLink()
                        throw error
                    }
                }
                verifyEarly -> authenticateBmwV1(null, deadline)
                else -> authenticateCompatibility(null, receiverAddress.orEmpty(), deadline)
            }
            if (confirmsCredentialIdentification || profile.id == HeadUnitProfiles.BMW_ID85.id) {
                drainReadBmwFrames(::deferBmwIdentification)
                // These updates arrived before START_IDENTIFICATION. Acknowledge them after
                // MFi without using any of them as the response to the new request.
                while (deferredBmwIdentifications.removeFirstOrNull() != null) {
                    send(Iap2MessageIds.IDENTIFICATION_ACCEPTED)
                }
            }
        }

        // ---- 识别 ----
        enterPhase("IDENTIFICATION")
        send(Iap2MessageIds.START_IDENTIFICATION)
        val id85Identification = profile.id == HeadUnitProfiles.BMW_ID85.id
        val requireWellFormedIdentification = id85Identification || confirmsCredentialIdentification || (visteon && authFirst)
        var identFrame: Iap2Csm.Frame
        var initialIdentity: Iap2Messages.Identification
        while (true) {
            identFrame = expect(Iap2MessageIds.IDENTIFICATION_INFORMATION, deadline)
            initialIdentity = Iap2Messages.parseIdentification(identFrame.body)
            if (!requireWellFormedIdentification || identFrame.body.isNotEmpty() && initialIdentity.validMessageLists) break
            val label = if (id85Identification) "MGU-REENTRY:" else "iap2 ${profile.id}:"
            log("$label ignored invalid initial identification bytes=${identFrame.body.size}")
        }
        if (visteonReplies != null) {
            ensureCurrentLink()
            visteonReplies = null
        }
        rememberAppsAuthenticationPolicy(initialIdentity)
        authenticatedAppsV1Early = authFirst && !visteon
        if (authenticatedAppsV1Early) log("MGU-AUTH: v1 identification ordinaryApps=${isBmwAppsOnly(initialIdentity)} wirelessCarPlay=${isCarPlayProfileB(initialIdentity)}")
        applyIdentification(initialIdentity, identFrame)
        observeNowPlayingSupport(initialIdentity)
        observeGreetingSupport(initialIdentity)
        logIdentification(initialIdentity, identFrame)
        logWirelessCarPlayProfile(initialIdentity)
        send(Iap2MessageIds.IDENTIFICATION_ACCEPTED)
        log("iap2 tx=0x1d02 identification-accepted")

        val identityText = listOfNotNull(initialIdentity.name, initialIdentity.model, initialIdentity.manufacturer).joinToString(" ").lowercase()
        if (!authFirst) {
            enterPhase("MFI_EXCHANGE")
            when {
                channel.peerControlVersion == 1 && verifiedAppsV1Required ->
                    authenticateBmwV1(initialIdentity, deadline)
                usesVerifiedBmwClassicV2(initialIdentity) -> {
                    log("MGU-AUTH: BMW Classic CarPlay v2 order=identification-first")
                    authenticateVerifiedAccessory(initialIdentity, deadline)
                }
                else -> authenticateCompatibility(initialIdentity, identityText, deadline)
            }
        }
        if (confirmsCredentialIdentification) {
            while (deferredBmwIdentifications.isNotEmpty()) {
                handleReidentification(deferredBmwIdentifications.removeFirst())
            }
            drainReadBmwFrames(::handleReidentification)
        }
        // IDC23 capture: AA05 -> 4300, before greetings, EA, HID or queued subscriptions.
        val earlyAvailability = usesId9MinimalBootstrap() && profile.sendCarPlayAvailability
        if (earlyAvailability) {
            sendCarPlayAvailability()
            log("iap2 ID9 minimal bootstrap: CarPlay availability enqueued")
        }
        media.authenticated()
        nowPlaying.authenticated()
        subscriptions.authenticated()

        // #344: xiap2 0x5bf0c checks Identification parameter 7 before 0x5c154.
        // An EA protocol alone is not a wireless transport. Keep the existing transport-specific sequences.
        val ident = checkNotNull(peerIdentification)
        val initialWifiGen = ReceiverProfile.classifyWifiGen(ident.sendIds, ident.receiveIds)
        val initialLegacyExchange = initialWifiGen != ReceiverProfile.WifiGen.NEW
        val boxOrderedGreetings = profile.protocolProfileId == "bmw_id85"
        val lincolnLegacyBootstrap = profile.id == HeadUnitProfiles.LINCOLN_ID && initialLegacyExchange
        if (usesId9MinimalBootstrap()) eaWirelessUpdate = EaWirelessUpdate.STANDARD
        val eaOnlyBootstrap = eaWirelessUpdate != EaWirelessUpdate.STANDARD
        if (eaWirelessUpdate == EaWirelessUpdate.WAITING) log("iap2 EA 未声明 0x4e0d，跳过无线可用性通知，保留 Wi-Fi 探测")
        val id85 = profile.id == HeadUnitProfiles.BMW_ID85.id

        // ---- MGU／旧路径设备问候；IDC23新式路径已直接发送4300并跳过问候 ----
        // 设备问候必须在 0xAA05 后、订阅/凭据请求前；ID8.5 的完整次序另按盒子抓包校准。
        // 早期MGU样本在 0xAA05 之后发设备问候，然后才轮到
        // 订阅/请求。旧实现排在 0x5703 等待之后：BMW 等问候、我们等 0x5703，
        // 两轮实测稳定 5.37~5.45s 后车机拆 RFCOMM（另一台 MGU-86 五轮全败同签名）。
        sendDeviceStateGreetings(
            wireless = when {
                eaWirelessUpdate == EaWirelessUpdate.READY -> WirelessGreeting.AFTER_UUID
                eaOnlyBootstrap -> WirelessGreeting.OMIT
                !initialLegacyExchange -> WirelessGreeting.FIRST
                else -> WirelessGreeting.OMIT
            },
            lincolnLegacyBootstrap = lincolnLegacyBootstrap,
        )
        enterPhase("EA_AND_HID")
        val declaresReceiveWifi = ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
        val declaresSendWifi = ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION)
        val returningMgu = usesMguReentry(ident)
        if (isBmwAppsOnly(ident) && (authenticatedAppsV1Early || returningMgu) && !profile.abortWhenCarPlayWindowClosed) {
            enterPhase("WAIT_CARPLAY_WINDOW")
            log("MGU-REENTRY: BMW Apps window; keep RFCOMM for subscriptions, new identification or invitation")
            return endpointOf(null, null)
        }
        // The box schedules legacy 5702 independently 100 ms after authentication.
        // EA and HID still process on the same link during and after the credential exchange.
        val boxLegacyWifi = usesBoxLegacyWifiBootstrap(ident)
        val optionalDeadline = if (boxLegacyWifi || returningMgu && initialLegacyExchange)
            rescueDeadline(deadline, BOX_LEGACY_WIFI_DELAY_MILLIS) else deadline

        // ---- EA 会话（MFi 完成后发；认证前发会噎死 DiPlay）----
        // BMW iD8.5 档案 B 声明 com.bmw.carplay protocol=8；档案 A 声明 de.bmw.a4a.bt。
        // EA sessions use local u16 identifiers, independent of protocol names.
        eaProtocols = if (returningMgu || boxLegacyWifi) emptyList() else ident.eaProtocols
        if (returningMgu) log("MGU-REENTRY: model=${ident.model} Wi-Fi request supported=$declaresReceiveWifi; skip unsolicited EA opens")
        if (eaProtocols.isNotEmpty()) {
            log("iap2 车机声明 EA 协议(${eaProtocols.size})=" + eaProtocols.joinToString { "${it.protocolId}:${it.name}" })
        }
        val openEa = profile.openEaSessions && !boxLegacyWifi
        if (!openEa) {
            // 2026-10-24 iPhone HCI 对照：真 iPhone **一个 0xEA00 都不发**，车机也从不回 0xEA03。
            // 我们发 8 条、全无应答，只会让车机的状态机多走一遍不确定分支。
            // CarPlay 的媒体面走 AirPlay（Wi-Fi），不依赖 EA 隧道，故默认关闭；
            // 若哪天需要 EA 隧道（例如 iD9 的 ap 信息走 EA），把常量改 true 即恢复。
            if (ident.eaProtocols.isNotEmpty()) log("iap2 跳过主动 0xea00 EA 会话（boxLegacyWifi=$boxLegacyWifi）")
        } else {
            for (protocol in eaProtocols) {
                sendFireAndForget(Iap2MessageIds.EA_OPEN_SESSION, eaSessions.open(protocol.protocolId, protocol.name))
                log("iap2 tx=0xea00 startEASession protocol=${protocol.protocolId} name=${protocol.name}")
            }
        }
        if (openEa && eaProtocols.isNotEmpty() && ident.declaresSend(Iap2MessageIds.EA_SESSION_STATUS) != false) {
            // 探 800ms 的 0xEA03 并记日志——回没回一眼可见（§9j 处置 1）
            val status = expectOrNull(Iap2MessageIds.EA_SESSION_STATUS, minOf(optionalDeadline, nanoTime() + 800_000_000L))
            if (status != null) {
                handleEaSessionStatus(status, phase1 = true)
            } else {
                log("iap2 0xea03 未到（EA 会话未确认）——继续 WiFi 交换")
            }
        }

        // ---- 档案 A（BMW 常见）：车机本次没开无线 CarPlay 窗口 ----
        // 车机单方面决定 A/B（cardeck 2026-10-21 日志：同一台车每轮 A/B 交替）。
        // **默认不结束会话**（档案字段 abortWhenCarPlayWindowClosed，宝马/奥迪都为 false）：
        // 2026-10-25 现场 A/B 证明「档案 A 立即拆链」会让车机把本机降级成普通蓝牙设备、
        // CarPlay 图标消失，之后连 iAP2 都不再发起——图标比「换一轮」值钱得多。
        // 只保留一个开关：确有车机需要「快点换轮」时才在档案里打开。
        val looksLikeBmw =
            identityText.contains("bmw") ||
                ident.eaProtocols.any { it.name.startsWith("de.bmw.", ignoreCase = true) }
        if (profile.abortWhenCarPlayWindowClosed && looksLikeBmw && !isCarPlayProfileB(ident)) {
            throw NoCarPlayWindowException("车机本次为档案 A（无 0x5703/0x4301、EA 无 com.bmw.carplay）")
        }
        if (looksLikeBmw && !isCarPlayProfileB(ident)) {
            log(
                "iap2 档案 A：车机本次没开无线 CarPlay 窗口（无 0x5703/0x4301）——" +
                    "保持链路不拆（拆了车机会收起 CarPlay 图标），保活期等车机重发 0x1D01/0x5703",
            )
        }

        // ---- Optional HID registration; CSM receive continuously consumes declared media components. ----
        // SYNC4 sends the Wi-Fi request immediately after the UUID. Optional HID is still
        // dispatched while reading credentials and during the keepalive loop.
        if (boxLegacyWifi) {
            // Pump incoming frames until the credential timer fires, regardless of HID registration.
            expectAnyOrNull(emptySet(), optionalDeadline)
        } else if (!lincolnLegacyBootstrap) awaitOptionalHid(optionalDeadline)
        if (confirmsCredentialIdentification) drainReadBmwFrames(::handleReidentification)

        val wifiIdentity = checkNotNull(peerIdentification)
        fun waitsForCarPlayWindow() = peerIdentification?.let {
            isBmwAppsOnly(it) && (authenticatedAppsV1Early || usesMguReentry(it)) && !profile.abortWhenCarPlayWindowClosed
        } == true
        if (wifiIdentity !== ident && waitsForCarPlayWindow()) {
            enterPhase("WAIT_CARPLAY_WINDOW")
            return endpointOf(null, null)
        }
        val wifiGen = ReceiverProfile.classifyWifiGen(wifiIdentity.sendIds, wifiIdentity.receiveIds)
        val legacyWifiExchange = wifiGen != ReceiverProfile.WifiGen.NEW
        // ---- WiFi 配置交换（按「车机画像 wifiGen」分派，不按清单硬拦）----
        // 旧协议（0x5702 → 0x5703）：手机请求，车机回 AP 明文。
        // 新协议（0x4300 → 0x4301）：AP 信息由 0x4301 自带（BMW iD9 走这条）。
        //
        // **不要用「清单里有没有 0x5702」当硬门禁**（cardeck 0.1.14 奥迪 3315 定谳）：
        // 清单只能证明「有」，不能证明「没有」。奥迪 3315 的可收清单只有 5 项、不含
        // 0x5702，但它完整支持 0x5702→0x5703，而且**要靠收到 0x5702 才把 AirPlay 服务
        // 拉起来**——按清单跳过的那一版：0 次 0x5702 → 端口 7000 全程 ECONNREFUSED。
        // 明确声明 0x4301 且未声明 0x57xx 才优先新路径，不按清单数量推断完整性。
        enterPhase("WIFI_CREDENTIALS")
        log("iap2 车机画像 wifiGen=${ReceiverProfile.describe(wifiGen)}")
        val receivesWifi = wifiIdentity.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
        val sendsWifi = wifiIdentity.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION)
        if (legacyWifiExchange && (receivesWifi == false || sendsWifi == false)) {
            log(
                "iap2 清单未声明 0x5702/0x5703（收=${receivesWifi ?: "未知"} " +
                    "发=${sendsWifi ?: "未知"}）但画像判 ${wifiGen}——仍发 0x5702" +
                    "（清单不完整不能反证「不支持」；车机对未声明消息通常照常处理）",
            )
        }
        // 0x4301 may arrive in either wait and still fail validation.
        var receivedStartSession = false
        val wifiFromExchange: Iap2Messages.WifiConfiguration? =
            if (!legacyWifiExchange) {
                null
            } else {
                send(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                if (!boxOrderedGreetings && !eaOnlyBootstrap && allowsGreeting(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)) {
                    sendWirelessCarPlayUpdate()
                }
                // 只占用本阶段预算，为 0x4300/0x4301 留出时间。
                val wifiDeadline = rescueDeadline(deadline, WIFI_EXCHANGE_BUDGET_MILLIS)
                val credentialMessages = setOf(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION, Iap2MessageIds.CARPLAY_START_SESSION)
                var wifiConfiguration: Iap2Messages.WifiConfiguration? = null
                var earlyRouteWithAddress: Iap2Csm.Frame? = null
                var earlyPortOnlyRoute: Iap2Csm.Frame? = null
                fun awaitCredentials(until: Long) = expectAnyOrNull(credentialMessages, until) { frame ->
                    if (id85 && peerIdentification !== wifiIdentity && waitsForCarPlayWindow()) {
                        // Let the caller leave the closed window before publishing any of its queued replies.
                        return@expectAnyOrNull true
                    }
                    if (frame.messageId == Iap2MessageIds.CARPLAY_START_SESSION) {
                        receivedStartSession = true
                        val reported = Iap2Messages.parseStartSession(frame.body)
                        val start = resolveStartSessionWhileWaiting(frame, reported) ?: return@expectAnyOrNull false
                        if (!id85 || start.wirelessAp != null) return@expectAnyOrNull true
                        // Prefer addresses carried by the report itself over a replay's cached route.
                        if (reported?.ipAddresses?.isNotEmpty() == true) earlyRouteWithAddress = frame
                        else earlyPortOnlyRoute = frame
                        return@expectAnyOrNull false
                    }
                    val configuration = decodeWifiConfiguration(frame) ?: return@expectAnyOrNull false
                    if (id85 && !publishWifiConfiguration(configuration, null)) return@expectAnyOrNull false
                    wifiConfiguration = configuration
                    true
                }
                fun stillExpectsLegacyWifi(): Boolean {
                    val latest = checkNotNull(peerIdentification)
                    return latest === wifiIdentity || (!waitsForCarPlayWindow() &&
                        ReceiverProfile.classifyWifiGen(latest.sendIds, latest.receiveIds) != ReceiverProfile.WifiGen.NEW)
                }
                var parsed = awaitCredentials(rescueDeadline(wifiDeadline, WIFI_RESCUE_GREETING_MILLIS))
                if (parsed == null && stillExpectsLegacyWifi()) {
                    sendDeviceStateGreetings(
                        force = true,
                        wireless = if (eaOnlyBootstrap) WirelessGreeting.OMIT else WirelessGreeting.FIRST,
                        lincolnLegacyBootstrap = lincolnLegacyBootstrap,
                    )
                    log("iap2 1.5s 内未取得可用的 0x5703——强制重发设备状态问候，继续等待")
                    parsed = awaitCredentials(rescueDeadline(wifiDeadline, WIFI_RESCUE_RETRY_MILLIS))
                }
                if (parsed == null && stillExpectsLegacyWifi()) {
                    send(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                    log("iap2 0x5702 重发一次（仍无可用热点参数）")
                    parsed = awaitCredentials(wifiDeadline)
                }
                if (peerIdentification !== wifiIdentity && waitsForCarPlayWindow()) {
                    enterPhase("WAIT_CARPLAY_WINDOW")
                    return endpointOf(null, null)
                }
                if (parsed?.messageId != Iap2MessageIds.CARPLAY_START_SESSION) {
                    (earlyRouteWithAddress ?: earlyPortOnlyRoute)?.let(pendingFrames::addFirst)
                }
                if (parsed == null) {
                    if (!stillExpectsLegacyWifi()) {
                        log("iap2 新声明切换到 0x4300/0x4301")
                    } else if (peerIdentification?.let(::usesBoxLegacyWifiBootstrap) == true) {
                        log("iap2 尚无可用的旧式 0x5703，继续保活探测")
                    } else {
                        log("iap2 窗口内未取得可用的 0x5703——改走 0x4300/0x4301（新版协议自带 AP 信息）")
                    }
                    null
                } else if (parsed.messageId == Iap2MessageIds.CARPLAY_START_SESSION) {
                    pendingFrames.addFirst(parsed)
                    log("iap2 0x4301 先到——立即转入端点处理，不再等待 0x5703")
                    null
                } else {
                    val acceptedConfiguration = checkNotNull(wifiConfiguration)
                    log(
                        "iap2 rx=0x5703 ssid=${acceptedConfiguration.ssid} channel=${acceptedConfiguration.channel} " +
                            "security=${acceptedConfiguration.securityType} " +
                            "psk=${if (acceptedConfiguration.passphrase.isEmpty()) "(空)" else "***"}",
                    )
                    // 凭据即刻回调：上层据此绑车机网络 + mDNS，0x4301 到达前就能入网
                    acceptedConfiguration.takeIf { id85 || publishWifiConfiguration(it, null) }
                }
            }

        // ---- CarPlay 会话启动 ----
        enterPhase("CARPLAY_START_SESSION")
        // 0x4300 发后不管：Audi 实测车机曾对它停止 ACK（其余包毫秒级 ACK），
        // 计入重传清单会让看门狗在 +20s 杀掉整条蓝牙链路。
        //
        // **改由车机档案决定**（2026-10-25 现场 A/B，本文件最重要的一条回归结论）：
        //   - 0.27（发 0x4300）：车机显示 CarPlay 图标，手机被识别成 CarPlay 设备；
        //   - 0.29 起（按「真 iPhone 不发 0x4300」的 HCI 对照改成不发）：**图标消失**，
        //     车机把手机降级成「只有电话/语音的普通蓝牙设备」，之后连 iAP2 都不再发起。
        // 所以宝马车机档案恢复 0.27 行为（sendCarPlayAvailability=true），并且
        // 单凭未声明不跳过；明确声明旧式交换且本轮已拿到 0x5703 时，按盒子直接入网。
        // 0x4300 里带的是本机蓝牙传输标识：车机靠它把 CarPlay 设备与已配对手机对上，
        // 这也是必须用真实 MAC 的原因（伪 MAC 会对不上任何已配对设备）。
        if (id85AvailabilitySentWhileWaitingForWifi) {
            log("iap2 0x4300 already sent for this Wi-Fi capability change")
        } else if (peerIdentification?.let(::usesBoxLegacyWifiBootstrap) == true) {
            log("iap2 车机本轮声明旧式 0x5702/0x5703，跳过 0x4300")
        } else if (profile.sendCarPlayAvailability && !earlyAvailability) {
            if (peerIdentification?.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) == false) {
                log("iap2 车机清单未声明可收 0x4300，但档案 ${profile.id} 要求发——照发（清单可能不完整）")
            }
            val baseline = channel.peerDataFrames
            sendCarPlayAvailability()
            val peer = peerIdentification
            if (baseline != null && profile.allowAvailabilityFallback && !usesDualAvailability &&
                peer?.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) == true &&
                ReceiverProfile.classifyWifiGen(peer.sendIds, peer.receiveIds) == ReceiverProfile.WifiGen.NEW &&
                wifiFromExchange == null && wifi == null && lastStartSession == null) {
                availabilityProbe = AvailabilityProbe(baseline, nanoTime() + START_SESSION_WAIT_NEW_PROTOCOL_NANOS)
            }
            log("iap2 tx=0x4300 CarPlayAvailability（档案 ${profile.id}；mac=$bluetoothMac）")
            if (profile.id == HeadUnitProfiles.LINCOLN_ID && profile.sendTransportIdentifier &&
                peerIdentification?.requestsTransportIdentifier == true) {
                sendFireAndForget(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
                    Iap2Messages.deviceTransportIdentifier(bluetoothMac))
                log("iap2 tx=0x4e0e 林肯双参数传输标识，在等待 0x4301 前发送")
            }
        } else if (!earlyAvailability) {
            log("iap2 跳过 0x4300（CarPlayAvailability）——档案 ${profile.id} 不要求")
        }
        val declaresStartSession = peerIdentification?.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION)
        // 没拿到 0x5703（新协议车机）时 0x4301 是**唯一** AP 来源——窗口给足；
        // 已有 0x5703 的旧协议车机保持 3 秒短窗口（应答都在毫秒级）。
        val startSessionWindow =
            if (wifiFromExchange == null) START_SESSION_WAIT_NEW_PROTOCOL_NANOS else START_SESSION_WAIT_NANOS
        val startSession =
            if (declaresStartSession == false && pendingFrames.none { it.messageId == Iap2MessageIds.CARPLAY_START_SESSION }) {
                log("iap2 车机未声明会发 0x4301——跳过等待（上层可用 mDNS/网关兜底）")
                null
            } else {
                expectAnyOrNull(setOf(Iap2MessageIds.CARPLAY_START_SESSION), minOf(deadline, nanoTime() + startSessionWindow)) {
                    receivedStartSession = true
                    resolveStartSessionWhileWaiting(it) != null
                }
            }

        val endpoint =
            if (startSession != null) {
                emitStartSession(startSession, phase1 = true) ?: (wifi ?: wifiFromExchange).let { credentials ->
                    endpointOf(null, credentials).copy(legacyWifiConfiguration = wifiFromExchange != null && credentials == wifiFromExchange)
                }
            } else {
                // 不能断言「该车机不发」：Audi MMI 9310 声明会发、也确实发，只是晚到
                // 2 分 35 秒（cardeck 2026-10-18 日志）。措辞保留「稍后可能补发」的预期。
                val latestDeclaresStartSession = peerIdentification?.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION)
                log(
                    if (receivedStartSession) {
                        "iap2 已收到 0x4301，未取得可用端点，继续等待有效报文"
                    } else if (latestDeclaresStartSession == true) {
                        "iap2 0x4301 在 ${startSessionWindow / 1_000_000_000}s 窗口内未到" +
                            "（车机声明会发——可能稍后补发，保活期间收到会重新回调端点）"
                    } else if (latestDeclaresStartSession == false) {
                        "iap2 0x4301 未到（车机未声明会发）"
                    } else {
                        "iap2 0x4301 在本轮等待窗口内未到（车机发送清单未知）"
                    },
                )
                val wifiOnly = this.wifi ?: wifiFromExchange
                if (wifiOnly == null) {
                    // 既没有 0x5703、也没有 0x4301：**不要拆链**。
                    //
                    // 真车现场（BMW MGU-55，2026-10-24）：车机 0x1D01 清单里根本没有
                    // 0x5702/0x5703/0x4300/0x4301（只声明 iPod/BMW Apps 那一套：
                    // 0x4C00..0x4C07 / 0x5000 / 0x6800 / 0xAE00 / 0xEA03）。旧实现在这里
                    // throw，runSession 随即关 RFCOMM → 车机见到 iAP2 链路消失就断 ACL →
                    // 系统广播 ACL 断开 → HyperCarRepo.disconnect() 拆掉整个会话 →
                    // 3s 后重新连、重新识别、再拆，周而复始（日志里 10:55~11:01 的
                    // 连上/断开刷屏就是这个环）。
                    //
                    // 真 iPhone 在这种车机上的做法是**把链路留着等**：用户在 iDrive 里
                    // 点一次「Apple CarPlay/手机」后，车机才打开无线 CarPlay 窗口并下发
                    // 热点凭据（0x5703 或 0x4301）。所以这里只记日志、返回空端点，
                    // 由 [pumpIncomingForever] 继续守着这条链路等凭据。
                    log(
                        "iap2 本轮尚无热点凭据或会话端点，保持链路等待车机下发" +
                            "（车机声明：发送 0x4301=${declaresStartSession ?: "未知"}，发送 0x5703=${declaresSendWifi ?: "未知"}）",
                    )
                    log("iap2 提示：请在车机上进入「移动设备 → 选择本机 → Apple CarPlay」点一次；链路会一直保持")
                }
                endpointOf(null, wifiOnly).copy(legacyWifiConfiguration = wifiFromExchange != null && wifiOnly == wifiFromExchange)
            }
        // ID8.5 reports both transport identifiers during the declared greetings.
        if (!id85 && profile.id != HeadUnitProfiles.LINCOLN_ID && profile.sendTransportIdentifier &&
            allowsGreeting(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER)) {
            sendFireAndForget(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Csm.string(0, bluetoothMac))
            log("iap2 tx=0x4e0e 设备传输标识（mac=$bluetoothMac）")
        }
        log(
            if (endpoint.ssid.isNullOrEmpty() && endpoint.ipAddresses.isEmpty()) {
                "iap2 Phase 1 完成：尚无热点凭据/AirPlay 端点——进入保活等待车机下发"
            } else {
                "iap2 Phase 1 完成：拿到热点凭据与（可能的）AirPlay 端点"
            },
        )
        return endpoint
    }

    private fun Iap2Messages.Identification.hasEaWithoutWirelessTransport(): Boolean =
        validMessageLists && sendIds != null && receiveIds != null && eaProtocols.isNotEmpty() &&
            Iap2MessageIds.EA_OPEN_SESSION in receiveIds && !hasWirelessCarPlayComponent &&
            Iap2MessageIds.CARPLAY_AVAILABILITY !in receiveIds &&
            ReceiverProfile.classifyWifiGen(sendIds, receiveIds) == ReceiverProfile.WifiGen.UNKNOWN

    // Observe each declaration in wire order, not when a generic wait later replays its pending frames.
    // A new Wi-Fi dialect may arrive with the grant. It must not re-enable the legacy 4E0D retry.
    private fun observeGreetingSupport(ident: Iap2Messages.Identification) {
        if (!ident.validMessageLists) return
        greetingReceiveIds = ReceiverProfile.greetingReceiveIds(ident, profile.protocolProfileId)
        if (eaWirelessUpdate == EaWirelessUpdate.SENT) return
        if (eaWirelessUpdate == EaWirelessUpdate.STANDARD &&
            (greetingsSent || profile.protocolProfileId == "bmw_id85" || profile.id == HeadUnitProfiles.LINCOLN_ID ||
                !ident.hasEaWithoutWirelessTransport())) return
        eaWirelessUpdate = if (ident.declaresReceive(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE) == true)
            EaWirelessUpdate.READY else EaWirelessUpdate.WAITING
        if (greetingsSent && eaWirelessUpdate == EaWirelessUpdate.READY) sendWirelessCarPlayUpdate()
    }

    /**
     * 车机「无线 CarPlay 档案」判定（BMW iD8.5 的 A/B 两套清单，见 docs/NEGOTIATION-GAPS §8.5
     * 与 cardeck PROTOCOL-NOTES §9j）：
     *  - **B**：发送清单含 0x5703（或 0x4301）、EA 里有 `com.bmw.carplay` = 车机已把
     *    「无线 CarPlay」这一档能力打开；
     *  - **A**：以上都没有，只有 iPod/BMW Apps 那一套（0x4Cxx/0x5000/0x6800/0xAE00/EA
     *    `de.bmw.a4a.*`）= 车机没开 CarPlay 窗口。
     *
     * **A/B 是车机单方面给的，手机发什么都改不了它**（cardeck 2026-10-21 日志：同一台
     * BMW 31726 在 20:22:39=A、20:23:07=B、20:23:20=A、20:23:43=B 来回切）。
     * 已配对 MGU 的普通 Apps 会话仍可订阅状态。车机可在同一链路更新识别，
     * 也可另开一条带无线 CarPlay 能力的新链路。
     */
    private fun isCarPlayProfileB(ident: Iap2Messages.Identification): Boolean {
        val declaresWifi = ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true
        val declaresStart = ident.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) == true
        val bmwCarplay = ident.eaProtocols.any { it.name.contains("com.bmw.carplay", ignoreCase = true) }
        return declaresWifi || declaresStart || bmwCarplay || ident.hasWirelessCarPlayComponent
    }

    private fun usesMguReentry(ident: Iap2Messages.Identification): Boolean =
        pairedReceiver && profile.protocolProfileId == "bmw_id85" && ident.model?.startsWith("MGU-", ignoreCase = true) == true &&
            ident.manufacturer.equals("BMW Group", ignoreCase = true) &&
            (isBmwAppsOnly(ident) ||
                (ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true &&
                    ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true))

    private fun usesBoxLegacyWifiBootstrap(ident: Iap2Messages.Identification): Boolean =
        profile.id == HeadUnitProfiles.BMW_ID85.id && ident.manufacturer.equals("BMW Group", ignoreCase = true) &&
            ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true &&
            ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true &&
            ident.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) == false

    private fun waitingForBoxLegacyWifi(): Boolean =
        phaseName == "WIFI_CREDENTIALS" && peerIdentification?.let(::usesBoxLegacyWifiBootstrap) == true

    private fun isBmwAppsOnly(ident: Iap2Messages.Identification): Boolean =
        !isCarPlayProfileB(ident) && ident.sendIds != null &&
            ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == false &&
            ident.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) == false &&
            ident.eaProtocols.isNotEmpty() && ident.eaProtocols.all { it.name.startsWith("de.bmw.a4a.", ignoreCase = true) }

    private fun rememberAppsAuthenticationPolicy(ident: Iap2Messages.Identification) {
        if (usesMguReentry(ident) && isBmwAppsOnly(ident)) verifiedAppsV1Required = true
    }

    private fun logWirelessCarPlayProfile(ident: Iap2Messages.Identification) {
        val declaresWifi = ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true
        val declaresStart = ident.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) == true
        val eaNames = ident.eaProtocols.map { it.name }
        val bmwCarplay = eaNames.any { it.contains("com.bmw.carplay", ignoreCase = true) }
        if (ident.hasEaWithoutWirelessTransport()) {
            log("iap2 已声明 EA 协议，未确认无线 CarPlay 窗口（com.bmw.carplay=$bmwCarplay 0x4e0d=${ident.declaresReceive(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)}）")
        } else if (isCarPlayProfileB(ident)) {
            log(
                "iap2 无线 CarPlay 档案=B（车机已开放 CarPlay 窗口：0x5703=$declaresWifi " +
                    "0x4301=$declaresStart com.bmw.carplay=$bmwCarplay " +
                    "WirelessCarPlay组件=${ident.hasWirelessCarPlayComponent}）",
            )
        } else {
            log(
                "iap2 无线 CarPlay 档案=A（车机没开 CarPlay 窗口：无 0x5703/0x4301、无 WirelessCarPlay 组件，" +
                    "EA=${eaNames.joinToString("/").ifEmpty { "-" }}）",
            )
        }
    }

    /**
     * Phase 2 过渡：bring-up 完成后保持链路打开，持续处理配件发来的控制消息，
     * 直到链路断开。真实无线 CarPlay 中这条控制通道与 AirPlay 会话并存于整个连接生命周期。
     *
     * 心跳（裸 ACK 保活）由链路层 [Iap2LinkEngine] 在 NORMAL 态按对端 ackTimeout 自动发。
     *
     * 除收发之外这里还负责三件「等车机」的事（BMW MGU-55 实车定谳，2026-10-24）：
     *  - **不拆链**：没拿到凭据就一直守在这条链路上——链路一关，车机就断 ACL，
     *    上层再把整个会话拆掉，形成 3s 一轮的连-断循环；
     *  - **重探**：车机迟迟不下发凭据时，按 [POKE_INTERVAL_NANOS] 重发 0x5702/0x4300
     *    （仅当车机声明可收），EA 会话没确认时补发 0xEA00；
     *  - 媒体库请求在取帧时处理，未知消息按 ID 限流记录。
     */
    fun pumpIncomingForever() {
        try {
            while (true) {
                try {
                    pumpCurrentLink()
                    return
                } catch (_: LinkRestart) {
                    bringUp(restarting = true)
                }
            }
        } finally {
            subscriptions.reset()
        }
    }

    private fun pumpCurrentLink() {
        enterPhase("MAINTAIN_LINK")
        log("SESSION 保活中（链路保持打开，持续处理配件消息）")
        log("HUD: transport=Bluetooth peer_start_route=${peerIdentification?.declaresSend(0x5200)} peer_route_update=${peerIdentification?.declaresReceive(0x5201)}; absent declaration is not a subscription")
        // 同一消息 ID 连续到达时限流：车机进入媒体播放后会周期性发 NowPlaying 更新，
        // 逐条打日志会把文件日志撑爆（文件超限被删 = 丢掉真正有用的上下文）。
        var lastLoggedId = -1
        var repeatCount = 0
        while (true) {
            // 空闲轮询间隔要短于重探周期：否则「保活期一个包都不来」时永远轮不到重探
            val frame = recvFrame(IDLE_POLL_MILLIS)
            if (frame == null) {
                if (!channel.isAlive) break
                pokeWhileWaiting()
                continue
            }
            // 生命周期消息必须先于日志限流处理：0x4301 可能作为「车机刚打开 CarPlay
            // 窗口」的晚信号在 Phase 1 之后才到（Audi MMI 9310 晚 2 分 35 秒）。若跟着
            // 限流逻辑走，它要么被当成 keep-alive 只记长度，要么因与上一条同 ID 被
            // continue 掉——两种都等于丢弃（车机等 15 秒无人连入 AirPlay 就拆 RFCOMM）。
            when (frame.messageId) {
                0x5200, STOP_ROUTE_GUIDANCE -> navigation.handle(frame)
                Iap2MessageIds.CARPLAY_START_SESSION -> handleLateStartSession(frame)
                Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION -> handleLateWifiConfiguration(frame)
                Iap2MessageIds.EA_SESSION_STATUS -> handleEaSessionStatus(frame, phase1 = false)
                Iap2MessageIds.IDENTIFICATION_INFORMATION -> handleReidentification(frame)
                else -> Unit
            }
            if (bmwCredentialRecovery != null && pendingFrames.isEmpty() && receivedFrames.isEmpty()) {
                pokeWhileWaiting()
            }
            logFrameSizeOnce(frame)
            if (frame.messageId == lastLoggedId) {
                repeatCount++
                if (repeatCount % 100 != 0) continue
            } else {
                if (repeatCount >= 99) {
                    log("iap2 上一条 0x${lastLoggedId.toString(16)} 重复 ${repeatCount + 1} 次（同类已限流）")
                }
                lastLoggedId = frame.messageId
                repeatCount = 0
            }
            log(
                "iap2 rx=0x${frame.messageId.toString(16).padStart(4, '0')} " +
                    "(${Iap2MessageIds.nameOf(frame.messageId)}) keep-alive bytes=${frame.body.size}",
            )
        }
        log("SESSION 保活结束（链路断开）")
    }

    // After a reset an orphaned fragment can look like another CSM header. Never dump its bytes.
    private fun logFrameSizeOnce(frame: Iap2Csm.Frame) {
        if (Iap2MessageIds.sensitiveBody(frame.messageId)) return
        if (frame.body.isEmpty() || !loggedFrameSizes.add(frame.messageId)) return
        log("iap2 0x${frame.messageId.toString(16).padStart(4, '0')} bytes=${frame.body.size}")
    }

    /**
     * 等不到热点凭据时的重探（保活期空闲时调用）：
     *  - 0x5702（旧协议：让车机回 0x5703）——仅当车机声明可收；
     *  - 0x4300（新协议：让车机回 0x4301）——仅当车机声明可收；
     *  - 0xEA00（EA 会话未确认时补开）——最多 [EA_REOPEN_ATTEMPTS] 轮。
     *
     * 为什么可以重发：真 iPhone 在车机重新打开 CarPlay 窗口后，车机会主动重发
     * 0x5703/0x4301；但我们的「设备」对车机来说是新的，窗口开关的时机不可控，
     * 只被动等会整场空转。重发是廉价、可解释的探询（声明可收才发，不硬塞）。
     */
    private fun pokeWhileWaiting() {
        val recovery = bmwCredentialRecovery
        if (recovery == null && hasAccessoryEndpoint()) return
        if (bmwWifiSwitchAwaitingDeclaration()) return
        val now = nanoTime()
        val probe = availabilityProbe.takeIf { recovery == null && phaseName == "MAINTAIN_LINK" }
        if (probe != null && (probe.queued || now < probe.due ||
                parser.pendingMayBe(Iap2MessageIds.CARPLAY_START_SESSION) ||
                parser.pendingMayBe(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) || activationObserved())) return
        // 前 12 次每 5s（覆盖上车点屏幕的一分钟），之后退到 30s（长等不刷屏）
        val interval = if (pokeCount < 12) POKE_INTERVAL_NANOS else POKE_INTERVAL_SLOW_NANOS
        if (lastPokeNanos != 0L && now - lastPokeNanos < interval) return
        lastPokeNanos = now
        pokeCount++
        val peer = peerIdentification
        // 链路正在断开时 sendControl 会返回 false / 抛 IOException——重探不是关键路径，
        // 吞掉异常交给下一轮 recvFrame 判定链路已死（否则日志会出现莫须有的「会话异常」）
        runCatching {
            if (recovery == Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION ||
                recovery == null && peer?.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true) {
                sendFireAndForget(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION, ByteArray(0))
            }
            val availabilityAlreadySent = phaseName == "WIFI_CREDENTIALS" && id85AvailabilitySentWhileWaitingForWifi
            if (!availabilityAlreadySent && (recovery == Iap2MessageIds.CARPLAY_AVAILABILITY ||
                recovery == null && peer?.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) == true)) {
                if (probe != null) {
                    retryAvailability(probe)
                } else {
                    sendCarPlayAvailability()
                }
            }
            if (profile.openEaSessions && eaProtocols.isNotEmpty() && !eaSessions.allConfirmed && pokeCount <= EA_REOPEN_ATTEMPTS) {
                for (protocol in eaProtocols) {
                    sendFireAndForget(Iap2MessageIds.EA_OPEN_SESSION, eaSessions.open(protocol.protocolId, protocol.name))
                }
                log("iap2 重发 0xea00（EA 会话未确认，第 $pokeCount 次，共 $EA_REOPEN_ATTEMPTS 次）")
            }
        }
        if (pokeCount % 6 == 1) {
            log("iap2 仍在等车机下发无线 CarPlay 凭据（第 $pokeCount 次重探）——请在车机上点一次手机/Apple CarPlay")
        }
    }

    /** 是否已经拿到能用的车机端点（有热点 SSID 或 AirPlay 地址）。 */
    private fun hasAccessoryEndpoint(): Boolean =
        !wifi?.ssid.isNullOrEmpty() || lastStartSession?.ipAddresses?.isNotEmpty() == true

    /** EA03 confirms only an actually requested u16 session with status OK. */
    private fun handleEaSessionStatus(frame: Iap2Csm.Frame, phase1: Boolean) {
        val accepted = eaSessions.status(frame.body)
        log("iap2 rx=0xea03 accepted=$accepted allConfirmed=${eaSessions.allConfirmed} bytes=${frame.body.size}")
    }

    /**
     * 车机重新下发 0x1D01（重新识别）：能力清单可能已经变了——
     * 典型是用户刚在 iDrive 里点了「Apple CarPlay」，车机这才把 0x4300/0x4301 加进清单。
     * 这里更新清单并立刻重探一次，不重跑整轮 MFi（iAP2 允许重新识别，但重跑 MFi
     * 会打断正在等待的车机窗口，得不偿失）。
     */
    private fun handleReidentification(frame: Iap2Csm.Frame) {
        val id85 = profile.id == HeadUnitProfiles.BMW_ID85.id
        val acknowledgeBeforeApply = id85 || confirmsCredentialIdentification
        val ident = Iap2Messages.parseIdentification(frame.body)
        if (id85 && (frame.body.isEmpty() || !ident.validMessageLists)) {
            log("MGU-REENTRY: ignored invalid identification update bytes=${frame.body.size}")
            return
        }
        if (confirmsCredentialIdentification && (frame.body.isEmpty() || !ident.validMessageLists)) {
            log("iap2 ignored malformed 0x1d01 phase=$phaseName bytes=${frame.body.size}")
            return
        }
        val previous = peerIdentification
        val returningMgu = usesMguReentry(ident)
        // Generic waits already observed this frame in wire order before stashing it.
        if (acknowledgeBeforeApply) observeNowPlayingSupport(ident)
        if (acknowledgeBeforeApply) send(Iap2MessageIds.IDENTIFICATION_ACCEPTED)
        rememberAppsAuthenticationPolicy(ident)
        applyIdentification(ident, frame)
        if (confirmsCredentialIdentification) observeGreetingSupport(ident)
        if (greetingsSent && previous?.requestsTransportIdentifier != true && bmwTransportIdentifierRequested()) {
            sendBmwTransportIdentifier()
        }
        log(
            "iap2 rx=0x1d01（重新识别）name=${ident.name} 发送清单=${ident.sendIds?.sorted()?.joinToString { "0x%04x".format(it) }} " +
                "可收清单=${ident.receiveIds?.sorted()?.joinToString { "0x%04x".format(it) }}",
        )
        if (returningMgu || usesBoxLegacyWifiBootstrap(ident)) {
            eaProtocols = emptyList()
        } else ident.eaProtocols.takeIf { it.isNotEmpty() }?.let { eaProtocols = it }
        if (!acknowledgeBeforeApply && (returningMgu || authenticatedAppsV1Early)) {
            send(Iap2MessageIds.IDENTIFICATION_ACCEPTED)
        }
        if (confirmsCredentialIdentification) {
            log("iap2 tx=0x1d02 accepted updated identification phase=$phaseName")
            return
        }
        if (id85 || returningMgu || authenticatedAppsV1Early) {
            log("MGU-REENTRY: accepted updated identification; CarPlay window=${isCarPlayProfileB(ident)}")
        }
        // The initial exchange reads the updated identity before deciding which credentials to request.
        val mayReprobe = when (phaseName) {
            "MAINTAIN_LINK" -> true
            "WIFI_CREDENTIALS", "CARPLAY_START_SESSION" ->
                previous?.sendIds != ident.sendIds || previous?.receiveIds != ident.receiveIds
            else -> false
        }
        if (id85) {
            val wifiGen = ReceiverProfile.classifyWifiGen(ident.sendIds, ident.receiveIds)
            val newWifi = wifiGen == ReceiverProfile.WifiGen.NEW
            val switchedFromBoxLegacy = newWifi && previous?.let(::usesBoxLegacyWifiBootstrap) == true
            if (switchedFromBoxLegacy) {
                boxLegacyWifiSuperseded = true
                if (profile.sendCarPlayAvailability) {
                    bmwCredentialRecovery = Iap2MessageIds.CARPLAY_AVAILABILITY
                    log("MGU-REENTRY: legacy Wi-Fi superseded by new identification")
                    if (mayReprobe) sendCarPlayAvailability()
                }
                return
            }
            // A Wi-Fi-less list can be published between the two CarPlay capability lists.
            // Preserve the pending exchange until the peer declares a dialect again.
            if (bmwWifiSwitchAwaitingDeclaration()) return
            if (boxLegacyWifiSuperseded) {
                if (newWifi) return // Retain the pending probe and its retry timer across repeated declarations.
                boxLegacyWifiSuperseded = false
                if (bmwCredentialRecovery == Iap2MessageIds.CARPLAY_AVAILABILITY) bmwCredentialRecovery = null
                if (usesBoxLegacyWifiBootstrap(ident)) {
                    id85AvailabilitySentWhileWaitingForWifi = false
                    bmwCredentialRecovery = Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION
                    // Earlier 0x4301 reports belong to the retired dialect. Reopen that input
                    // only after the restored legacy exchange publishes valid credentials.
                    pendingFrames.removeAll { it.messageId == Iap2MessageIds.CARPLAY_START_SESSION }
                    if (mayReprobe) send(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                    return
                }
            }
            if (bmwCredentialRecovery == Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION &&
                !usesBoxLegacyWifiBootstrap(ident)) bmwCredentialRecovery = null
        }
        if (id85AvailabilitySentWhileWaitingForWifi && phaseName == "WIFI_CREDENTIALS" &&
            (ReceiverProfile.classifyWifiGen(previous?.sendIds, previous?.receiveIds) !=
                ReceiverProfile.classifyWifiGen(ident.sendIds, ident.receiveIds) ||
                ident.declaresReceive(Iap2MessageIds.CARPLAY_AVAILABILITY) != true ||
                previous?.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) !=
                ident.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION))) {
            id85AvailabilitySentWhileWaitingForWifi = false
        }
        val declaresWifi = ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) != false
        val declaresStart = ident.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) != false
        if (mayReprobe && (declaresWifi || declaresStart)) {
            log("iap2 车机重新识别后声明了无线 CarPlay——立刻重探 0x5702/0x4300")
            lastPokeNanos = 0L
            pokeWhileWaiting()
        }
    }

    private fun applyBufferedBmwIdentifications() {
        while (receivedFrames.firstOrNull()?.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION) {
            handleReidentification(receivedFrames.removeFirst())
        }
    }

    /** Process the frames already read with the MFi result, without reading ahead on RFCOMM. */
    private fun drainReadBmwFrames(onIdentification: (Iap2Csm.Frame) -> Unit) {
        while (receivedFrames.isNotEmpty()) {
            ensureCurrentLink()
            val frame = receivedFrames.removeFirst()
            when {
                frame.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED -> throw IOException("车机拒绝 iAP2 设备识别")
                frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION -> onIdentification(frame)
                !handleBusinessFrame(frame) -> stashPendingFrame(frame)
            }
        }
    }

    private fun deferBmwIdentification(frame: Iap2Csm.Frame) {
        if (frame.body.isEmpty() || !Iap2Messages.parseIdentification(frame.body).validMessageLists) return
        if (deferredBmwIdentifications.size == maxPendingFrames) deferredBmwIdentifications.removeFirst()
        deferredBmwIdentifications.addLast(frame)
    }

    private fun reprobeBmwCredentials(previous: Iap2Messages.Identification?, latest: Iap2Messages.Identification) {
        // handleReidentification already schedules explicit dialect changes. The generic
        // fallback must not cancel their recovery or revive a probe from an intermediate list.
        if (boxLegacyWifiSuperseded || waitingForRestoredLegacyCredentials()) return
        val previousWifiGen = ReceiverProfile.classifyWifiGen(previous?.sendIds, previous?.receiveIds)
        val wifiGen = ReceiverProfile.classifyWifiGen(latest.sendIds, latest.receiveIds)
        when (bmwCredentialRecovery) {
            Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION ->
                if (wifiGen != ReceiverProfile.WifiGen.LEGACY) bmwCredentialRecovery = null
            Iap2MessageIds.CARPLAY_AVAILABILITY ->
                if (latest.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) != true) bmwCredentialRecovery = null
        }
        if (lastStartSession != null && hasAccessoryEndpoint()) return
        val request = when {
            wifiGen == ReceiverProfile.WifiGen.LEGACY && previousWifiGen != wifiGen ->
                Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION
            latest.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) == true &&
                (previous?.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) != true ||
                    wifiGen == ReceiverProfile.WifiGen.NEW && previousWifiGen != wifiGen) &&
                profile.sendCarPlayAvailability -> Iap2MessageIds.CARPLAY_AVAILABILITY
            else -> return
        }
        // One immediate correction per dialect on this link. Idle recovery keeps its original backoff.
        bmwCredentialRecovery = request
        if (!bmwCredentialReprobes.add(request)) return
        if (request == Iap2MessageIds.CARPLAY_AVAILABILITY) {
            sendCarPlayAvailability()
        } else send(request)
    }

    private fun applyIdentification(ident: Iap2Messages.Identification, frame: Iap2Csm.Frame) {
        peerIdentification = ident
        if (profile.id == HeadUnitProfiles.BMW_ID9.id) {
            val current = latestId9Frame === frame
            if (current) {
                endpointGeneration.identifyId9(receiverAddress, ident)
                latestId9Frame = null
            }
            log("ID9: BT 0x1D01 link=$linkGeneration U12_26_11=${current && ident.id9U12} current=$current")
        }
        if (profile.id == io.github.hypercar.headunit.HeadUnitProfiles.TOYOTA_WILDLANDER_ID &&
            receiverAddress != null && ToyotaLibraryIdentity.confirms(ident, receiverBluetoothName)) {
            endpointGeneration.confirmWildlander(receiverAddress)
        }
        navigation.declareReceiveSupport(ident)
        subscriptions.declareCallStateUpdateSupport(ident.declaredReceiveIds.takeIf { ident.validMessageLists })
        subscriptions.identify(ident.model, ident.manufacturer)
        media.identify(ident.hidComponents)
        onIdentification(ident)
    }

    /** Bounded initial wait only. StartHID registers parameter-4 descriptors continuously;
     * DeviceHIDReport (6801) is an OUTPUT report, not a generic registration ACK. */
    private fun awaitOptionalHid(deadline: Long) {
        if (peerIdentification?.declaresSend(Iap2MessageIds.START_HID) == false) {
            log("iap2 车机未声明会发 0x6800 StartHID——跳过等待")
            return
        }
        val window = minOf(deadline, nanoTime() + HID_WAIT_NANOS)
        while (true) {
            if (media.registeredCount > 0) return
            val remaining = (window - nanoTime()) / 1_000_000L
            if (remaining <= 0) {
                log("iap2 未收到 0x6800（可选，继续）")
                return
            }
            val frame = recvNewFrame(remaining)
            if (frame == null) {
                if (!channel.isAlive) return
                continue
            }
            if (frame.messageId == Iap2MessageIds.START_HID) {
                log("iap2 rx=0x6800 non-media/undeclared HID bytes=${frame.body.size}; no fabricated component-zero output report")
                return
            }
            log(
                "iap2 rx=0x${frame.messageId.toString(16).padStart(4, '0')} " +
                    "(${Iap2MessageIds.nameOf(frame.messageId)})，非预期，暂存待后续消费",
            )
            logFrameSizeOnce(frame)
            pendingFrames += frame
            if (pendingFrames.size > maxPendingFrames) pendingFrames.removeFirst()
        }
    }

    /** 保活期收到 0x4301：解析成端点回调（重复到达也回调，上层自行忽略冗余）。 */
    private fun handleLateStartSession(frame: Iap2Csm.Frame) {
        val endpoint = emitStartSession(frame, phase1 = false) ?: return
        if (endpoint.ssid.isNullOrEmpty()) {
            log("iap2 rx=0x4301（晚到）——无线组与缓存里都没有 SSID，仍回调端点交上层处理")
        }
    }

    /** 保活期车机重发 0x5703：更新缓存并回调（入网状态可能已变化）。 */
    private fun handleLateWifiConfiguration(frame: Iap2Csm.Frame) {
        val parsed = decodeWifiConfiguration(frame) ?: return
        log(
            "iap2 rx=0x5703 phase=$phaseName ssid=${parsed.ssid} channel=${parsed.channel} " +
                "psk=${if (parsed.passphrase.isEmpty()) "(空)" else "***"}",
        )
        publishWifiConfiguration(parsed, lastStartSession)
    }

    private fun decodeWifiConfiguration(frame: Iap2Csm.Frame): Iap2Messages.WifiConfiguration? {
        if (boxLegacyWifiSuperseded) {
            log("iap2 rx=0x5703 ignored: peer switched from legacy Wi-Fi to 0x4300/0x4301")
            return null
        }
        val reported = Iap2Messages.parseWifiConfiguration(frame.body)
        if (reported == null) {
            log("iap2 rx=0x5703 ignored: malformed or conflicting credentials bytes=${frame.body.size}")
            return null
        }
        val resolved = wifiHistory.resolveLegacy(reported, wifi)
        if (resolved == null) {
            log("iap2 rx=0x5703 ignored: superseded hotspot credentials")
            return null
        }
        return reported.takeIf { canUseConfiguration(resolved, frame.messageId) }
    }

    private fun canUseConfiguration(configuration: Iap2Messages.WifiConfiguration?, messageId: Int): Boolean {
        if (configuration == null) return true
        // Do not retire working credentials for a key this ROM cannot actually submit.
        val reason = when {
            !wifiSecuritySupported(configuration.securityType, configuration.passphrase) ->
                io.github.hypercar.net.CarWifiJoinPolicy.rejectionReason(configuration.securityType, configuration.passphrase)
            io.github.hypercar.net.RawWpaKey.matches(configuration.passphrase) &&
                !rawWifiRequestSupported(configuration) -> "raw_wpa_key_unsupported"
            else -> return true
        }
        log("iap2 rx=0x${messageId.toString(16)} Wi-Fi credentials ignored: reason=$reason security=${configuration.securityType}")
        return false
    }

    private fun publishWifiConfiguration(reported: Iap2Messages.WifiConfiguration, start: Iap2Messages.StartSession?): Boolean =
        publishEndpoint {
            if (channel.linkGeneration != linkGeneration) return@publishEndpoint null
            val configuration = wifiHistory.resolveLegacy(reported, wifi) ?: return@publishEndpoint null
            if (!canUseConfiguration(configuration, Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION)) return@publishEndpoint null
            val sameHotspot = wifi?.let {
                it.matchesCredentials(configuration) &&
                    configuration.bssid == it.bssid &&
                    !wifiHistory.isRetiredRecoveryCredential(it.ssid, it.passphrase, it.securityType, it.bssid)
            } == true
            // The 0x4301 route can precede this 0x5703. Build both from the same
            // proposed update; mutate live5703 only after publication succeeds.
            val endpoint = endpointOf(start.takeIf { sameHotspot }, configuration,
                proof = configuration.takeIf { sameHotspot && start != null }).copy(
                densoOutbackWifi = densoOutback, legacyWifiConfiguration = true,
            )
            val remember = { wifiHistory.remember(configuration) }
            Iap2EndpointUpdate(endpoint, { remember() }) {
                remember()
                wifi = configuration
                live5703 = configuration
                if (!configuration.ssid.isNullOrEmpty() &&
                    bmwCredentialRecovery == Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) {
                    bmwCredentialRecovery = null
                }
                if (!sameHotspot) lastStartSession = null
            }
        }

    /** 解析 0x4301 → [CarPlayEndpoint] → 回调；返回解析结果。 */
    private var lastStartSession: Iap2Messages.StartSession? = null

    private fun Iap2Messages.StartSession.hasTransportData(): Boolean =
        wirelessAp != null || airPlayPort > 0 || ipAddresses.isNotEmpty()

    private fun resolveStartSessionWhileWaiting(
        frame: Iap2Csm.Frame,
        reported: Iap2Messages.StartSession? = Iap2Messages.parseStartSession(frame.body),
    ): Iap2Messages.StartSession? {
        if (waitingForRestoredLegacyCredentials() || bmwWifiSwitchAwaitingDeclaration()) return null
        val start = reported?.let { wifiHistory.resolve(it, wifi) }
            ?.takeIf { canUseConfiguration(it.credential, frame.messageId) }?.start
        if (start?.hasTransportData() == true) return start
        logStartSessionFields(frame)
        log("iap2 rx=0x4301 ignored while waiting: invalid, empty or retired endpoint")
        return null
    }

    private fun emitStartSession(
        frame: Iap2Csm.Frame,
        phase1: Boolean,
    ): CarPlayEndpoint? {
        if (waitingForRestoredLegacyCredentials() || bmwWifiSwitchAwaitingDeclaration()) return null
        logStartSessionFields(frame)
        val parsed = Iap2Messages.parseStartSession(frame.body)
        if (parsed == null) {
            log("iap2 rx=0x4301 ignored: incomplete TLVs or conflicting endpoint fields")
            return null
        }
        val previous = lastStartSession
        val previousWifi = wifi
        var replayedPassword = false
        val accepted = publishEndpoint {
            if (channel.linkGeneration != linkGeneration) return@publishEndpoint null
            val resolved = wifiHistory.resolve(parsed, previousWifi) ?: return@publishEndpoint null
            if (!resolved.start.hasTransportData() || !canUseConfiguration(resolved.credential, frame.messageId)) return@publishEndpoint null
            if (profile.id == HeadUnitProfiles.BMW_ID85.id && previous?.ipAddresses?.isNotEmpty() == true &&
                parsed.ipAddresses.isEmpty() && parsed.airPlayPort > 0) {
                val credentials = resolved.credential
                val sameHotspot = if (previousWifi == null) credentials == null
                    else credentials != null && previousWifi.matchesCredentials(credentials) &&
                        credentials.bssid == previousWifi.bssid
                // Repeated credentials do not associate the new port with the existing address.
                if (sameHotspot) return@publishEndpoint null
            }
            replayedPassword = resolved.replayedPassword
            val remember = { wifiHistory.commitStart(resolved) }
            val endpoint = endpointOf(resolved.start, resolved.credential).copy(
                addressOnlyAirplayReport = parsed.wirelessAp == null,
                partialWirelessApReport = parsed.partialWirelessAp != null,
                declaresTransition = parsed.wirelessAp?.let { it.securityTypeDeclared && it.securityType == 3 } == true,
            )
            Iap2EndpointUpdate(endpoint, { released ->
                wifiHistory.commitStart(resolved.copy(start = resolved.start.copy(
                    ipAddresses = released.ipAddresses, airPlayPort = released.airPlayPort,
                    airplayRouteBinding = released.airplayRouteBinding,
                )))
            }) {
                remember()
                wifi = resolved.credential
                if (!endpoint.matchesLive5703) live5703 = null
                lastStartSession = resolved.start
                // A fresh session report with usable transport data satisfies the re-probe.
                val hasHotspot = !parsed.wirelessAp?.ssid.isNullOrEmpty()
                if (hasHotspot || bmwCredentialRecovery == Iap2MessageIds.CARPLAY_AVAILABILITY &&
                    (parsed.ipAddresses.isNotEmpty() || parsed.airPlayPort > 0 && !wifi?.ssid.isNullOrEmpty())) {
                    bmwCredentialRecovery = null
                }
            }
        }
        // A rejected late report did not publish a new endpoint. Preserve phase one's existing fallback.
        if (!accepted && !phase1) return null
        val endpoint = endpointOf(lastStartSession, wifi)
        if (accepted) {
            val current = checkNotNull(lastStartSession)
            if (replayedPassword) {
                log("iap2 0x4301 重发旧热点凭据，仅更新连接端点")
            } else if (wifi != previousWifi) {
                log("iap2 0x4301 自带 AP 已更新（不记录热点名称/密码）")
            }
            if (previous == null || current.sdkVersion != previous.sdkVersion || current.mutualAuth != previous.mutualAuth) {
                log("iap2 START_SESSION sdk=${current.sdkVersion ?: "not-declared"} mutualAuth=${current.mutualAuth?.toString() ?: "not-declared"}; observation only, not authentication success")
            }
            // Repeated 0x4301 reports still reach the inbox, with endpoint details logged only on change.
            val signature = endpoint.hashCode()
            if (endpointEmitted && signature == lastLateStartSessionSignature) return endpoint
            endpointEmitted = true
            lastLateStartSessionSignature = signature
            log(
                "iap2 rx=0x4301${if (phase1) "" else "（晚到）"} airPlayPort=${endpoint.airPlayPort} " +
                    "device=${endpoint.deviceIdentifier} publicKey=${endpoint.publicKeyHex?.take(16)}… " +
                    "srcvers=${endpoint.sourceVersion} ips=${endpoint.ipAddresses}",
            )
        }
        return endpoint
    }

    private fun waitingForRestoredLegacyCredentials(): Boolean =
        profile.id == HeadUnitProfiles.BMW_ID85.id &&
            bmwCredentialRecovery == Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION

    private fun bmwWifiSwitchAwaitingDeclaration(): Boolean =
        (boxLegacyWifiSuperseded || waitingForRestoredLegacyCredentials()) && peerIdentification?.let {
            ReceiverProfile.classifyWifiGen(it.sendIds, it.receiveIds) == ReceiverProfile.WifiGen.UNKNOWN
        } == true

    /** The wireless group can contain a hotspot password, including in malformed reports. */
    private fun logStartSessionFields(frame: Iap2Csm.Frame) {
        if (startSessionFieldsLogged) return
        startSessionFieldsLogged = true
        val fields = Iap2Csm.parseParams(frame.body).joinToString(limit = 16) { "${it.id}/${it.value.size}B" }
        log("iap2 0x4301 bodyBytes=${frame.body.size} fields=[$fields]")
    }

    /** 由 0x4301（可为 null）+ 0x5703 缓存合成对外端点。 */
    private fun endpointOf(
        startSession: Iap2Messages.StartSession?,
        wifi: Iap2Messages.WifiConfiguration?,
        proof: Iap2Messages.WifiConfiguration? = live5703,
    ): CarPlayEndpoint {
        val credentials = wifi ?: startSession?.wirelessAp
        return CarPlayEndpoint(
            ssid = credentials?.ssid,
            passphrase = credentials?.passphrase,
            airPlayPort = startSession?.airPlayPort ?: 0,
            deviceIdentifier = startSession?.deviceIdentifier,
            publicKeyHex = startSession?.publicKeyHex,
            sourceVersion = startSession?.sourceVersion,
            ipAddresses = startSession?.ipAddresses ?: emptyList(),
            // 网关不在 iAP2 消息里；上层入网后从 DHCP/链路信息取
            gateway = null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(receiverAddress, credentials?.ssid, credentials?.bssid),
            requiresBoundAirplayRoute = startSession != null && startSession.wirelessAp == null,
            airplayRouteBinding = startSession?.airplayRouteBinding,
            replayedWifiConfiguration = startSession?.replayedWifiConfiguration,
            sourceGeneration = endpointGeneration,
            wifiSecurityType = credentials?.securityType,
            wifiChannel = credentials?.channel,
            matchesLive5703 = proof != null && credentials != null &&
                startSession?.replayedWifiConfiguration == null && proof.matchesCredentials(credentials) &&
                (proof.bssid == null || proof.bssid == credentials.bssid),
        )
    }

    // ---- MFi 挑战 ----

    private fun usesVerifiedBmwClassicV2(ident: Iap2Messages.Identification): Boolean =
        profile.id == HeadUnitProfiles.BMW_ID85.id && channel.peerControlVersion == 2 &&
            ident.manufacturer.equals("BMW Group", ignoreCase = true) &&
            ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true &&
            ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true

    private fun rejectMfi(error: IOException): Nothing {
        ensureNotCancelled("MFi 校验失败")
        log("MGU-AUTH: failed: ${error.message}")
        ensureActive("MFi 校验失败")
        onMfiResult(false)
        val written = channel.sendMfiFailure(Iap2Csm.encode(Iap2MessageIds.MFI_AUTHENTICATION_FAILED), 750L)
        log("MGU-AUTH: AA04 write confirmed=$written")
        ensureNotCancelled("MFi 失败通知")
        ensureCurrentLink()
        throw error
    }

    private fun authenticateBmwV1(ident: Iap2Messages.Identification?, deadline: Long) {
        log("MGU-AUTH: BMW control v1 order=${if (ident == null) "authentication-first" else "identification-first"}")
        authenticateVerifiedAccessory(ident, deadline)
    }

    private fun authenticateVerifiedAccessory(ident: Iap2Messages.Identification?, deadline: Long, tag: String = "MGU-AUTH") {
        val certificate = requestCertificate(ident, deadline)
        val certificateFields = certificateDiagnostic(certificate)
        val key = try {
            verifyHardwareCertificate(certificate.frame.body)
        } catch (error: IOException) {
            log("$tag: AA01 ${Mfi3AccessoryVerifier.failureFields(error, "certificate_parameter")} result=rejected $certificateFields")
            rejectMfi(error)
        }
        val challenge = ByteArray(Mfi3AccessoryVerifier.challengeSize(key)).also(random::nextBytes)
        val algorithm = Mfi3AccessoryVerifier.signatureAlgorithm(key)
        log("$tag: certificate-chain=verified key=${key.algorithm} algorithm=$algorithm challengeBytes=${challenge.size} $certificateFields")
        val started = System.nanoTime()
        send(Iap2MessageIds.MFI_REQUEST_CHALLENGE, Iap2Csm.param(0, challenge))
        val previous = lastVisteonChallenge
        if (visteonReplies != null) lastVisteonChallenge = VisteonChallenge(key, challenge)
        val replyDeadline = rescueDeadline(deadline, if (key is RSAPublicKey) 6_000L else 3_000L)
        val replyIds = setOf(Iap2MessageIds.MFI_RESPONSE, Iap2MessageIds.MFI_AUTHENTICATION_FAILED)
        var deferredRejection = false
        while (true) {
            val response = expectAnyOrNull(replyIds, replyDeadline)
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            if (response == null && !deferredRejection) {
                log("$tag: AA03 result=timeout elapsedSinceSubmitMs=$elapsed")
                rejectMfi(IOException("MFi 挑战应答超时"))
            }
            if (response == null || response.messageId == Iap2MessageIds.MFI_AUTHENTICATION_FAILED) {
                // An empty AA04 cannot identify its challenge. Only a fresh proof may supersede it.
                if (previous != null && response != null && response.body.isEmpty()) {
                    if (!deferredRejection) log("$tag: AA04 after restart, waiting for current proof")
                    deferredRejection = true
                    continue
                }
                log("$tag: AA04 peer_rejected elapsedSinceSubmitMs=$elapsed")
                onMfiResult(false)
                throw IOException("$tag: 对端报告认证失败")
            }
            val signatureFields = Mfi3AccessoryVerifier.responseFields(response.body, Mfi3AccessoryVerifier.signatureSize(key))
            try {
                Mfi3AccessoryVerifier.verifyResponse(key, challenge, response.body)
            } catch (error: IOException) {
                if (previous?.matches(response.body) == true) {
                    log("$tag: ignored AA03 verified against the previous challenge")
                    continue
                }
                log("$tag: AA03 ${Mfi3AccessoryVerifier.failureFields(error, "challenge_signature")} result=rejected $signatureFields elapsedSinceSubmitMs=$elapsed")
                rejectMfi(error)
            }
            ensureCurrentLink()
            onMfiResult(true)
            endpointGeneration.confirmMfi(key)
            log("$tag: AA03 signature=verified $signatureFields elapsedSinceSubmitMs=$elapsed")
            send(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED)
            return
        }
    }

    private fun authenticateCompatibility(ident: Iap2Messages.Identification?, identityText: String, deadline: Long) {
        val certificate = requestCertificate(ident, deadline)
        val certificateFields = certificateDiagnostic(certificate)
        val receiverKey = MfiLengthMemory.receiverKey(identityText, receiverAddress)
        try {
            val verifier = try {
                verifyAccessory(certificate.frame.body)
            } catch (error: IOException) {
                log("iap2 rx=0xaa01 ${Mfi3AccessoryVerifier.failureFields(error, "certificate_parameter")} result=rejected $certificateFields")
                rejectMfi(error)
            }
            val challenge = ByteArray(verifier.challengeSize).also(random::nextBytes)
            val started = System.nanoTime()
            send(Iap2MessageIds.MFI_REQUEST_CHALLENGE, Iap2Csm.param(0, challenge))
            log("iap2 tx=0xaa02 challenge=${challenge.size}B certificate-chain=verified algorithm=${verifier.algorithm ?: "unknown"} $certificateFields")
            val history = MfiLengthMemory.load(context, receiverKey)
            val windowMillis = when {
                challenge.size in history.silent && challenge.size != history.succeeded -> 1_500L
                challenge.size == 20 -> 6_000L
                else -> 3_000L
            }
            val response = expectAnyOrNull(setOf(Iap2MessageIds.MFI_RESPONSE, Iap2MessageIds.MFI_AUTHENTICATION_FAILED),
                rescueDeadline(deadline, windowMillis))
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            if (response == null) {
                log("iap2 MFi 挑战全部无应答 result=timeout elapsedSinceSubmitMs=$elapsed")
                ensureActive("MFi 挑战超时")
                channel.commitMfi { MfiLengthMemory.recordSilent(context, receiverKey, challenge.size) }
                rejectMfi(IOException("MFi 挑战应答超时"))
            }
            if (response.messageId == Iap2MessageIds.MFI_AUTHENTICATION_FAILED) {
                log("iap2 rx=0xaa04 peer_rejected elapsedSinceSubmitMs=$elapsed")
                onMfiResult(false)
                throw IOException("对端报告 MFi 认证失败")
            }
            val signatureFields = Mfi3AccessoryVerifier.responseFields(response.body, verifier.signatureSize)
            try {
                // BMW Apps can identify itself during the exchange. Retain its strict parameter parsing.
                if (profile.id == HeadUnitProfiles.BMW_ID85.id && channel.peerControlVersion == 1 && verifiedAppsV1Required)
                    Mfi3AccessoryVerifier.verifyResponse(verifyHardwareCertificate(certificate.frame.body),
                        challenge, response.body)
                else verifier.verify(challenge, response.body)
            } catch (error: IOException) {
                log("iap2 rx=0xaa03 ${Mfi3AccessoryVerifier.failureFields(error, "challenge_signature")} result=rejected $signatureFields elapsedSinceSubmitMs=$elapsed")
                rejectMfi(error)
            }
            onMfiResult(true)
            verifier.publicKey?.let(endpointGeneration::confirmMfi)
            log("iap2 rx=0xaa03 signature=verified $signatureFields elapsedSinceSubmitMs=$elapsed")
            ensureActive("MFi 响应接收后")
            channel.commitMfi { MfiLengthMemory.recordSuccess(context, receiverKey, challenge.size) }
            if (usesId9MinimalBootstrap() && !certificate.cached) certificate.serial?.let { serial ->
                channel.commitMfi { MfiCertificateCache.remember(context, receiverAddress, serial, certificate.frame.body) }
            }
            send(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED)
        } catch (error: IOException) {
            ensureNotCancelled("MFi 挑战结束")
            if (usesId9MinimalBootstrap() && error !is InterruptedIOException && error !is LinkRestart)
                channel.commitMfi { MfiCertificateCache.forget(context, receiverAddress) }
            throw error
        }
    }

    private fun usesId9MinimalBootstrap(): Boolean = profile.id=="bmw_id9" && peerIdentification?.let {
        ReceiverProfile.classifyWifiGen(it.sendIds,it.receiveIds)==ReceiverProfile.WifiGen.NEW
    }==true

    private data class CertificateExchange(
        val frame: Iap2Csm.Frame,
        val serial: ByteArray?,
        val cached: Boolean = false,
    )

    private fun certificateDiagnostic(certificate: CertificateExchange): String {
        val source = if (certificate.cached) "cache" else "aa01"
        val bytes = Iap2Csm.nonEmptyParameter(certificate.frame.body, 0)?.value
        return "certificateSource=$source ${Mfi3AccessoryVerifier.certificateFields(bytes)}"
    }

    /** A serial cache hit reuses a real certificate; a miss still fetches AA01 within the original deadline. */
    private fun requestCertificate(ident: Iap2Messages.Identification?, deadline: Long): CertificateExchange {
        if (ident?.declaresSend(Iap2MessageIds.ACCESSORY_AUTHENTICATION_SERIAL_NUMBER) == true)
            send(Iap2MessageIds.MFI_REQUEST_CERTIFICATE, Iap2Csm.param(0, byteArrayOf()))
        else send(Iap2MessageIds.MFI_REQUEST_CERTIFICATE)
        var followedSerial = false
        var serial: ByteArray? = null
        var deferredRejection = false
        while (true) {
            val frame = expectAnyOrNull(setOf(Iap2MessageIds.MFI_CERTIFICATE,
                Iap2MessageIds.ACCESSORY_AUTHENTICATION_SERIAL_NUMBER,
                Iap2MessageIds.MFI_AUTHENTICATION_FAILED, Iap2MessageIds.IDENTIFICATION_REJECTED), deadline)
                ?: run {
                    if (deferredRejection) onMfiResult(false)
                    throw IOException(if (deferredRejection) "MFi 证书阶段被拒 id=0xaa04" else "等待 MFi 证书超时")
                }
            when (frame.messageId) {
                Iap2MessageIds.MFI_CERTIFICATE -> return CertificateExchange(frame, serial)
                Iap2MessageIds.MFI_AUTHENTICATION_FAILED -> {
                    // A reset can deliver the previous challenge's empty AA04 before AA01.
                    // Keep the original deadline and still require a new certificate and proof.
                    if (visteonReplies == null || lastVisteonChallenge == null || frame.body.isNotEmpty()) {
                        onMfiResult(false)
                        throw IOException("MFi 证书阶段被拒 id=0xaa04")
                    }
                    if (!deferredRejection) log("VISTEON-AUTH: AA04 after restart, waiting for current certificate")
                    deferredRejection = true
                }
                Iap2MessageIds.ACCESSORY_AUTHENTICATION_SERIAL_NUMBER -> {
                    val received=MfiCertificateCache.serial(frame.body) ?: throw IOException("MFi 序列号缺少完整参数")
                    if (serial!=null && !serial.contentEquals(received)) throw IOException("MFi 证书交换期间序列号改变")
                    serial=received
                    if (!followedSerial) {
                        followedSerial=true
                        val cached = if (usesId9MinimalBootstrap()) channel.commitMfi {
                            MfiCertificateCache.load(context, receiverAddress, received)
                        } else null
                        if (cached!=null) {
                            log("iap2 rx=0xaa06 certificate-cache hit -> revalidate chain and issue fresh challenge")
                            return CertificateExchange(Iap2Csm.Frame(Iap2MessageIds.MFI_CERTIFICATE,cached),received,true)
                        }
                        send(Iap2MessageIds.MFI_REQUEST_CERTIFICATE)
                        log("iap2 rx=0xaa06 -> request full certificate; cache miss/disabled, original deadline unchanged")
                    }
                }
                else -> throw IOException("MFi 证书阶段被拒 id=0x${frame.messageId.toString(16)}")
            }
        }
    }

    private val usesDualAvailability: Boolean get() =
        profile.id == HeadUnitProfiles.BMW_ID9.id || profile.id == HeadUnitProfiles.LINCOLN_ID

    /** Count a format only after its first write. A full peer window can delay it past the next tick. */
    private fun retryAvailability(probe: AvailabilityProbe) {
        if (receivedFrames.isNotEmpty() || pendingFrames.isNotEmpty()) return
        val frames = channel.idlePeerDataFrames ?: return
        val generation = linkGeneration
        // A port alone proves the dialect but doesn't supply a usable endpoint.
        if (frames != probe.frames || lastStartSession != null) probe.next = AvailabilityFormat.ORIGINAL
        val alternate = when (probe.next) {
            AvailabilityFormat.ORIGINAL -> null
            else -> Iap2Messages.alternateAvailability(bluetoothMac, probe.next == AvailabilityFormat.DUAL)
        }
        if (alternate == null) probe.next = AvailabilityFormat.ORIGINAL
        val format = probe.next
        val body = alternate ?: carPlayAvailabilityBody()
        val frame = Iap2Csm.encode(Iap2MessageIds.CARPLAY_AVAILABILITY, body)
        ensureActive("0x4300 retry")
        probe.queued = true
        // The RFCOMM writer checks canStart once more after preparing the socket stream.
        // Cancelling here also releases the provisional sequence without a gap.
        val accepted = channel.queueGuardedControl(frame, ordered = true, canStart = {
            channel.linkGeneration == generation && channel.peerDataFrames == frames &&
                !hasAccessoryEndpoint() && (lastStartSession == null || format == AvailabilityFormat.ORIGINAL) &&
                !activationObserved()
        }, onDiscarded = { probe.queued = false }, onWritten = {
            probe.queued = false
            probe.due = nanoTime() + POKE_INTERVAL_NANOS
            probe.next = if (format == AvailabilityFormat.FLAT) AvailabilityFormat.DUAL else AvailabilityFormat.ORIGINAL
            if (format != AvailabilityFormat.ORIGINAL) {
                log("iap2 tx=0x4300 fallback=${format.name.lowercase()} bytes=${frame.size} profile=${profile.id}")
            }
        })
        if (!accepted) {
            probe.queued = false
            ensureCurrentLink()
        }
    }

    private fun carPlayAvailabilityBody(): ByteArray {
        val id9 = profile.id == HeadUnitProfiles.BMW_ID9.id
        val body = Iap2Messages.carPlayAvailability(bluetoothMac, includeWiredGroup = usesDualAvailability)
        if (id9) log("ID9-4300: groups=0,1 csmBytes=${body.size + Iap2Csm.HEADER_BYTES} " +
            "group0Available=true identifierChars=24 identifierSource=local-bt-sha256; " +
            "single-variable experiment, not confirmed SETUP-400 fix")
        if (profile.id == HeadUnitProfiles.LINCOLN_ID) log("LINCOLN-4300: groups=0,1")
        return body
    }

    private fun sendCarPlayAvailability() {
        val body = carPlayAvailabilityBody()
        // ID9 relies on 4300 for its endpoint. Retry this data at the link's original sequence.
        if (profile.id == HeadUnitProfiles.BMW_ID9.id) send(Iap2MessageIds.CARPLAY_AVAILABILITY, body)
        else sendFireAndForget(Iap2MessageIds.CARPLAY_AVAILABILITY, body)
    }

    private fun sendWirelessCarPlayUpdate() {
        send(
            Iap2MessageIds.WIRELESS_CARPLAY_UPDATE,
            Iap2Csm.u8(0, 1),
        )
        if (eaWirelessUpdate == EaWirelessUpdate.READY) eaWirelessUpdate = EaWirelessUpdate.SENT
    }

    private fun bmwTransportIdentifierRequested() = profile.id == HeadUnitProfiles.BMW_ID85.id &&
        profile.sendTransportIdentifier && peerIdentification?.requestsTransportIdentifier == true

    private fun sendBmwTransportIdentifier() =
        sendFireAndForget(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Messages.deviceTransportIdentifier(bluetoothMac))

    // ---- 设备状态问候 ----

    private enum class WirelessGreeting { OMIT, FIRST, AFTER_UUID }

    private fun allowsGreeting(messageId: Int): Boolean = greetingReceiveIds?.contains(messageId) != false

    /**
     * 设备状态问候：无线可用性、无线会话标识、语言、设备时间、设备名。
     * 一轮一次（[force]=true 才重发，§9j 处置 3）；仅 ID8.5 按盒子次序发送。
     *
     * **MGU 的 0x4E0D（WirelessCarPlayUpdate，u8=1）不能省**（2026-10-24 对照 cardeck 定谳）：
     * 真 iPhone 在 0xAA05 之后会发这条「本机支持无线 CarPlay」的可用性通知；
     * Apple《CarPlay Accessory Interface Specification》§23.2.5.1 明确「配件可用
     * WirelessCarPlayUpdate 得知设备是否具备无线 CarPlay」。hypercar 旧实现漏了这条，
     * 而 BMW MGU-55 的 iAP2 可收清单里恰恰有 0x4E0D——车机可能就是靠它判断
     * 「这台设备是不是 CarPlay 设备」，没有就只给 iPod/BMW Apps 档案（不放 0x5703）。
     */
    private fun sendDeviceStateGreetings(
        force: Boolean = false,
        wireless: WirelessGreeting,
        lincolnLegacyBootstrap: Boolean = false,
    ) {
        if (usesId9MinimalBootstrap()) return
        if (greetingsSent && !force) return
        greetingsSent = true
        // 盒子 MGU-55 抓包：AA05 -> 4E0C/4E0D/4E0A/4E09/4E0B -> 5702。
        // ID9 最小引导仍在上面直接返回。通用新协议只筛选已有问候，保持各档案的顺序。
        val ids = when {
            // SYNC4 iPhone pairing and reconnect both send AA05, 4E0C and 5702 in that order.
            lincolnLegacyBootstrap -> listOf(Iap2MessageIds.DEVICE_UUID_UPDATE)
            profile.protocolProfileId == "bmw_id85" -> buildList {
                add(Iap2MessageIds.DEVICE_UUID_UPDATE)
                add(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)
                add(Iap2MessageIds.DEVICE_LANGUAGE_UPDATE)
                add(Iap2MessageIds.DEVICE_INFORMATION_UPDATE)
                if (!force && bmwTransportIdentifierRequested()) add(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER)
                add(Iap2MessageIds.DEVICE_TIME_UPDATE)
            }
            else -> buildList {
                if (wireless == WirelessGreeting.FIRST) add(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)
                add(Iap2MessageIds.DEVICE_UUID_UPDATE)
                if (wireless == WirelessGreeting.AFTER_UUID) add(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)
                add(Iap2MessageIds.DEVICE_LANGUAGE_UPDATE)
                add(Iap2MessageIds.DEVICE_TIME_UPDATE)
                add(Iap2MessageIds.DEVICE_INFORMATION_UPDATE)
            }
        }.filter { id ->
            // A wireless grant during EA authentication still follows the UUID (#344).
            allowsGreeting(id) || (wireless == WirelessGreeting.AFTER_UUID && id == Iap2MessageIds.DEVICE_UUID_UPDATE)
        }
        if (ids.isEmpty()) {
            log("iap2 车机未声明可接收本轮设备状态问候，跳过")
            return
        }
        for (id in ids) when (id) {
            Iap2MessageIds.WIRELESS_CARPLAY_UPDATE -> sendWirelessCarPlayUpdate()
            Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER -> sendBmwTransportIdentifier()
            Iap2MessageIds.DEVICE_UUID_UPDATE -> send(id, Iap2DeviceUuid.greetingParameters(deviceUuidLink, "bluetooth", log))
            Iap2MessageIds.DEVICE_LANGUAGE_UPDATE -> send(id, Iap2Messages.deviceLanguage())
            Iap2MessageIds.DEVICE_INFORMATION_UPDATE -> send(id, Iap2Csm.string(0, deviceName))
            Iap2MessageIds.DEVICE_TIME_UPDATE -> send(id,
                Iap2Messages.deviceTime())
        }
        log(
            "iap2 tx=${ids.joinToString("/") { "0x${it.toString(16)}" }} " +
                "设备状态问候（name=$deviceName mac=$bluetoothMac）",
        )
    }

    // ---- 帧收发 ----

    /** 分段等待用的截止时刻：取「整体 deadline」与「再等 millis 毫秒」的较小值。 */
    private fun rescueDeadline(
        deadlineNanos: Long,
        millis: Long,
    ): Long = minOf(deadlineNanos, nanoTime() + millis * 1_000_000L)

    private fun send(
        messageId: Int,
        vararg body: ByteArray,
    ) {
        val joined =
            when (body.size) {
                0 -> ByteArray(0)
                1 -> body[0]
                else -> body.reduce { acc, bytes -> acc + bytes }
            }
        sendOrThrow(Iap2Csm.encode(messageId, joined), messageId, awaitAck = true)
    }

    /** [send] 的发后不管变体，用于保留兼容档案及可选消息的发送策略。 */
    private fun sendFireAndForget(
        messageId: Int,
        body: ByteArray,
    ) {
        sendOrThrow(Iap2Csm.encode(messageId, body), messageId, awaitAck = false)
    }

    /** 按对端协商的 maxLength 分片发送；链路关闭时抛 IOException（会话层据此收尾）。 */
    private fun sendOrThrow(
        frame: ByteArray,
        messageId: Int,
        awaitAck: Boolean,
    ) {
        ensureActive("发送 0x${messageId.toString(16)} 前")
        val limit = channel.peerMaxControlPayload() ?: (frame.size - 1).coerceAtLeast(1)
        val stage = if (messageId == Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED) " stage=before_enqueue" else ""
        log("TX phase=$phaseName id=0x${messageId.toString(16)} bytes=${frame.size} maxPayload=$limit awaitAck=$awaitAck$stage")
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(offset + limit, frame.size)
            val part = frame.copyOfRange(offset, end)
            val replies = if (end == frame.size) visteonReplies else null
            val sent = when (messageId) {
                Iap2MessageIds.MFI_REQUEST_CHALLENGE ->
                    replies?.sendRequest(part, awaitAck, challenge = true) ?: channel.sendMfiControl(part, awaitAck)
                Iap2MessageIds.START_IDENTIFICATION -> when {
                    replies != null -> replies.sendRequest(part, awaitAck, challenge = false)
                    end < frame.size -> channel.sendControl(part, awaitAck)
                    else -> {
                        val pending = channel.sendRequestAtBoundary(part, awaitAck, false)
                        if (pending != null) identificationStart = parser.receivedBytes + pending
                        pending != null
                    }
                }
                Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED -> channel.sendMfiResult(part, awaitAck)
                0x5201, 0x5202, 0x5204 -> channel.sendHudControl(part, awaitAck, messageId)
                else -> channel.sendControl(part, awaitAck)
            }
            if (!sent) {
                ensureCurrentLink()
                throw IOException("iAP2 链路在发送 0x${messageId.toString(16)} 时关闭")
            }
            offset = end
        }
        if (messageId == Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED) return // RFCOMM reports each fragment's actual write.
        if (messageId == Iap2MessageIds.CARPLAY_AVAILABILITY && phaseName == "WIFI_CREDENTIALS" &&
            profile.id == HeadUnitProfiles.BMW_ID85.id) id85AvailabilitySentWhileWaitingForWifi = true
        if ((confirmsCredentialIdentification || boxLegacyWifiSuperseded || messageId == bmwCredentialRecovery) &&
            (messageId == Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION ||
                messageId == Iap2MessageIds.CARPLAY_AVAILABILITY)) {
            lastPokeNanos = nanoTime()
        }
        log(
            "iap2 tx=0x${messageId.toString(16).padStart(4, '0')}" +
                if (awaitAck) "" else "（发后不管）",
        )
    }

    private fun expect(
        messageId: Int,
        deadline: Long,
    ): Iap2Csm.Frame =
        expectOrNull(messageId, deadline)
            ?: throw IOException("等待 0x${messageId.toString(16)} 超时")

    /**
     * 同 [expect]，但超时返回 null（用于可选消息）。非预期帧进暂存区供后续消费。
     *
     * 只从 [receivedFrames] 读新帧，**不重读自己刚暂存的帧**：旧实现两者共用一个
     * 队列，非预期帧被塞回后立刻又被本函数取出，形成活锁（见 pendingFrames 注释）。
     * 目标帧若已在暂存区（早到），先从这里取，保证不漏。
     */
    private fun expectOrNull(
        messageId: Int,
        deadlineNanos: Long,
    ): Iap2Csm.Frame? = expectAnyOrNull(setOf(messageId), deadlineNanos)

    private fun expectAnyOrNull(
        messageIds: Set<Int>,
        deadlineNanos: Long,
        acceptFrame: (Iap2Csm.Frame) -> Boolean = { true },
    ): Iap2Csm.Frame? {
        ensureActive("等待控制消息")
        val waitStarted = nanoTime()
        val expected = messageIds.joinToString("/") { "0x${it.toString(16)}" }
        log("WAIT phase=$phaseName ids=$expected budget=${((deadlineNanos - waitStarted) / 1_000_000L).coerceAtLeast(0)}ms pending=${pendingFrames.size}")
        // Publish a fresh password before the next 0x4301, in the same order as it arrived.
        // Otherwise a cached Wi-Fi invitation can dial while the update waits for the keepalive pump.
        val wifiUpdateId = Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION.takeIf {
            Iap2MessageIds.CARPLAY_START_SESSION in messageIds && it !in messageIds
        }
        val waitingForBmwCredentials = waitingForBoxLegacyWifi() || confirmsCredentialIdentification &&
            (phaseName == "WIFI_CREDENTIALS" || phaseName == "CARPLAY_START_SESSION")
        var updatedIdentity = false
        fun wifiSatisfiesUpdatedIdentity() = updatedIdentity && bmwCredentialRecovery == null && !wifi?.ssid.isNullOrEmpty() &&
            peerIdentification?.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION) == false
        while (true) {
            val pending = pendingFrames.firstOrNull { it.messageId in messageIds || it.messageId == wifiUpdateId } ?: break
            pendingFrames.remove(pending)
            if (pending.messageId == wifiUpdateId) {
                handleLateWifiConfiguration(pending)
                continue
            }
            if (!acceptFrame(pending)) continue
            log("MATCH phase=$phaseName id=0x${pending.messageId.toString(16)} source=pending")
            return pending
        }
        while (true) {
            val remaining = (deadlineNanos - nanoTime()) / 1_000_000L
            if (remaining <= 0) {
                ensureNotCancelled("等待控制消息")
                ensureActive("等待控制消息")
                log("TIMEOUT phase=$phaseName ids=$expected elapsed=${(nanoTime() - waitStarted) / 1_000_000L}ms alive=${channel.isAlive}")
                return null
            }
            val frame = recvNewFrame(remaining)
            if (frame == null) {
                ensureActive("等待控制消息")
                continue
            }
            if (waitingForBmwCredentials && frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION) {
                val previous = peerIdentification
                handleReidentification(frame)
                applyBufferedBmwIdentifications()
                val latest = checkNotNull(peerIdentification)
                if (latest === previous) continue
                updatedIdentity = true
                val wifiGen = ReceiverProfile.classifyWifiGen(latest.sendIds, latest.receiveIds)
                if (phaseName == "WIFI_CREDENTIALS" && wifiGen == ReceiverProfile.WifiGen.NEW) return null
                if (phaseName == "CARPLAY_START_SESSION") {
                    reprobeBmwCredentials(previous, latest)
                    if (wifiSatisfiesUpdatedIdentity()) return null
                }
                continue
            }
            if (frame.messageId in messageIds) {
                if (!acceptFrame(frame)) continue
                log("MATCH phase=$phaseName id=0x${frame.messageId.toString(16)} elapsed=${(nanoTime() - waitStarted) / 1_000_000L}ms")
                return frame
            }
            if (frame.messageId == wifiUpdateId) {
                handleLateWifiConfiguration(frame)
                if (wifiSatisfiesUpdatedIdentity()) return null
                continue
            }
            log(
                "iap2 rx=0x${frame.messageId.toString(16).padStart(4, '0')} " +
                    "(${Iap2MessageIds.nameOf(frame.messageId)})，非预期，暂存待后续消费",
            )
            logFrameSizeOnce(frame)
            stashPendingFrame(frame)
        }
    }

    private fun stashPendingFrame(frame: Iap2Csm.Frame) {
        pendingFrames += frame
        if (pendingFrames.size <= maxPendingFrames) return
        pendingFrames.removeFirst()
        if (!pendingOverflowLogged) {
            pendingOverflowLogged = true
            log("iap2 非预期帧暂存区超过 $maxPendingFrames 条——丢弃最旧的（车机订阅类消息过多）")
        }
    }

    private fun observeNowPlayingSupport(ident: Iap2Messages.Identification) {
        if (!ident.validMessageLists) return
        val ids = ident.declaredReceiveIds ?: return
        if (Iap2MessageIds.NOW_PLAYING_UPDATE in ids) {
            nowPlayingAdvertised = true
        } else if (nowPlayingAdvertised == true) {
            nowPlayingAdvertised = false
            nowPlaying.stopUpdates()
        }
    }

    private fun handleBusinessFrame(frame: Iap2Csm.Frame): Boolean {
        if (nowPlayingAdvertised == false && frame.messageId == Iap2MessageIds.START_NOW_PLAYING_UPDATES) return true
        return media.handle(frame) || nowPlaying.handle(frame) || subscriptions.handle(frame) || navigation.handle(frame)
    }

    /**
     * 通用取帧（MFi 挑战 / 保活泵）：优先消费暂存的非预期帧
     * （保持到达顺序：暂存 > 新解析），再读新帧。
     */
    private fun recvFrame(timeoutMillis: Long): Iap2Csm.Frame? {
        ensureCurrentLink()
        while (pendingFrames.isNotEmpty()) {
            val frame = pendingFrames.removeFirst()
            if (frame.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED) throw IOException("车机拒绝 iAP2 设备识别")
            if (handleBusinessFrame(frame)) continue
            return frame
        }
        return recvNewFrame(timeoutMillis)
    }

    /** 只取新帧（先已解析队列、再读 socket）；绝不返回暂存区的帧。 */
    private fun recvNewFrame(timeoutMillis: Long): Iap2Csm.Frame? {
        val deadline = nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000L
        while (true) {
            ensureCurrentLink()
            media.diagnosticsTick()
            if (Thread.currentThread().isInterrupted || channel.isCancelled) throw InterruptedIOException("iAP2 接收已取消")
            if (receivedFrames.isNotEmpty()) {
                val frame = receivedFrames.removeFirst()
                if (frame.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED) throw IOException("车机拒绝 iAP2 设备识别")
                if (frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION && phaseName == "MFI_EXCHANGE" &&
                    (confirmsCredentialIdentification || profile.id == HeadUnitProfiles.BMW_ID85.id && peerIdentification == null)) {
                    deferBmwIdentification(frame)
                    continue
                }
                if (frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION && peerIdentification != null) {
                    // Let the credential waiter act on this identity before consuming any following legacy reply.
                    if (waitingForBoxLegacyWifi()) return frame
                    if (profile.id == HeadUnitProfiles.BMW_ID85.id) {
                        handleReidentification(frame)
                        continue
                    }
                    if (confirmsCredentialIdentification) {
                        when (phaseName) {
                            "WIFI_CREDENTIALS", "CARPLAY_START_SESSION" -> return frame
                        }
                        val previous = peerIdentification
                        handleReidentification(frame)
                        applyBufferedBmwIdentifications()
                        if (phaseName == "MAINTAIN_LINK") {
                            reprobeBmwCredentials(previous, checkNotNull(peerIdentification))
                        }
                        continue
                    }
                    // Late identity can be queued by a Wi-Fi/credential wait. Its capability
                    // boundary must precede the following StartHID, not wait for the keepalive pump.
                    val ident = Iap2Messages.parseIdentification(frame.body)
                    observeNowPlayingSupport(ident)
                    observeGreetingSupport(ident)
                    navigation.declareReceiveSupport(ident)
                    subscriptions.declareCallStateUpdateSupport(ident.declaredReceiveIds.takeIf { ident.validMessageLists })
                    subscriptions.identify(ident.model, ident.manufacturer)
                    media.identify(ident.hidComponents)
                }
                // Consume in wire order: Identification must configure the component before
                // the following StartHID in the SAME read is registered.
                if (handleBusinessFrame(frame)) continue
                return frame
            }
            val remaining = (deadline - nanoTime()) / 1_000_000L
            if (remaining <= 0) return null
            serviceControlUpdates()
            val pollMillis = when {
                channel.hasQueuedGuardedControl -> 50L
                subscriptions.awaitingFirstCommunicationsSample -> Iap2CommunicationsSampler.CACHE_POLL_MILLIS
                nowPlaying.hasFileWork || nowPlaying.metadataUpdatesActive -> Iap2NowPlayingSession.POLL_INTERVAL_MS
                else -> IDLE_POLL_MILLIS
            }
            val bytes = channel.recvControl(minOf(remaining, pollMillis))
            ensureCurrentLink()
            if (bytes == null) {
                if (!channel.isAlive || nanoTime() >= deadline) return null
                continue
            }
            if (bytes.isEmpty()) throw LinkRestart()
            // A reassembled CSM may span link frames delivered out of physical
            // arrival order. A tail received early must not adopt a later identity.
            val previous = parser.pendingFrameOffset
            val ingress = channel.controlIngressOrder
            fun orderOf(offset: Long): Long {
                val current = if (ingress > 0L) ingress else offset + 1L
                return if (offset == previous) minOf(pendingOobOrder, current) else current
            }
            parser.offerWithOffsets(bytes) { frame, offset ->
                // A DETECT can retire this read while an earlier frame is being handled.
                ensureCurrentLink()
                // MFi can defer a valid update and discard a later malformed one.
                // Revoke in wire order, before either frame reaches those queues.
                if (frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION &&
                    profile.id == HeadUnitProfiles.BMW_ID9.id) {
                    endpointGeneration.invalidateId9Model()
                    latestId9Frame = frame.takeIf { offset >= identificationStart }
                }
                if (visteonReplies?.arrivedEarly(frame.messageId, offset) == true) {
                    log("VISTEON-AUTH: ignored 0x${frame.messageId.toString(16)} started before request")
                    return@offerWithOffsets
                }
                // MFi may defer identification. Observe in wire order so a following OOB
                // frame uses this declaration, without queuing its payload or replying.
                if (frame.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION) {
                    // A v1 declaration can straddle 1D00. Preserve its existing ACK policy
                    // without adopting OOB flags that predate the current request.
                    val order = orderOf(offset)
                    if (offset >= identificationStart && order > channel.oobIdentificationBoundary) {
                        oob.identify(Iap2Messages.parseIdentification(frame.body), order)
                    }
                } else if (oob.observe(frame, phaseName, orderOf(offset))) return@offerWithOffsets
                if (tracedReceivedFrames++ < 192) {
                    log("RX phase=$phaseName id=0x${frame.messageId.toString(16)} bytes=${frame.body.size}（不记录凭据/签名内容）")
                } else if (tracedReceivedFrames == 193) {
                    log("RX: 逐帧摘要达到 192 条，后续保留阶段/错误日志")
                }
                if (frame.messageId == 0x6802 && media.trackKeys != null && ingress > 0L) {
                    frame.trackIngressOrder = orderOf(offset)
                }
                receivedFrames += frame
            }
            pendingOobOrder = parser.pendingFrameOffset?.let(::orderOf) ?: 0L
        }
    }

    private fun resetBusinessLink() {
        oob.reset()
        pendingOobOrder = 0L
        latestId9Frame = null
        identificationStart = Long.MAX_VALUE
        parser = Iap2Csm.Parser()
        visteonReplies = null
        pendingHudStopOffset = null
        pendingHudStopDeadline = 0L
        pendingStatusStopOffset = null
        pendingStatusStopDeadline = 0L
        receivedFrames.clear()
        pendingFrames.clear()
        deferredBmwIdentifications.clear()
        bmwCredentialReprobes.clear()
        bmwCredentialRecovery = null
        id85AvailabilitySentWhileWaitingForWifi = false
        boxLegacyWifiSuperseded = false
        pendingOverflowLogged = false
        peerIdentification = null
        availabilityProbe = null
        authenticatedAppsV1Early = false
        wifi = null
        live5703 = null
        lastStartSession = null
        densoOutback = false
        endpointEmitted = false
        startSessionFieldsLogged = false
        lastLateStartSessionSignature = null
        greetingsSent = false
        greetingReceiveIds = null
        eaWirelessUpdate = EaWirelessUpdate.STANDARD
        eaProtocols = emptyList()
        eaSessions = Iap2EaSessions()
        lastPokeNanos = 0
        pokeCount = 0
        media.reset()
        nowPlaying.reset()
        nowPlayingAdvertised = null
        subscriptions.reset()
        navigation = newNavigationSession()
        log("iap2 LINK DETECT restart: 清除旧控制会话及订阅，等待同一 RFCOMM 上重新协商")
    }

    private fun serviceControlUpdates() {
        val now = nanoTime() / 1_000_000
        subscriptions.drain(now).forEach { frame ->
            val phoneList = subscriptions.guardPhoneListReply(frame)
            val communications = subscriptions.guardCommunicationsReply(frame)
            if (frame.messageId == Iap2MessageIds.CALL_STATE_UPDATE || frame.messageId == Iap2MessageIds.POWER_UPDATE) {
                val power = frame.messageId == Iap2MessageIds.POWER_UPDATE
                val id = frame.messageId.toString(16)
                ensureActive("发送 0x$id 前")
                // An ACK on STOP itself can open the window before the worker dispatches STOP.
                if (!channel.queueGuardedControl(Iap2Csm.encode(frame.messageId, frame.body),
                        canStart = if (power) subscriptions.powerWriteGuard() else subscriptions.rfcommCallWriteGuard(),
                        ordered = true, stopMessageId = if (power) 0xae02 else Iap2MessageIds.STOP_CALL_STATE_UPDATES)) {
                    ensureCurrentLink()
                    throw IOException("iAP2 链路在排队 0x$id 时关闭")
                }
            } else if (communications != null) {
                ensureActive("发送 0x4158 前")
                if (!channel.queueGuardedControl(Iap2Csm.encode(frame.messageId, frame.body),
                        canStart = communications.canStart, ordered = true,
                        stopMessageId = Iap2MessageIds.STOP_COMMUNICATIONS_UPDATES,
                        onWritten = communications.onWritten, onDiscarded = communications.onDiscarded)) {
                    ensureCurrentLink()
                    throw IOException("iAP2 链路在排队 0x4158 时关闭")
                }
            } else if (phoneList != null) {
                ensureActive("发送 0x4171 前")
                if (!channel.queueGuardedControl(Iap2Csm.encode(frame.messageId, frame.body),
                        canStart = { nanoTime() / 1_000_000 < phoneList.firstWriteDeadline && phoneList.canStart() },
                        ordered = true, stopMessageId = 0x4172,
                        commitStart = {
                            phoneList.onWritten?.invoke()
                            true
                        }, onDiscarded = phoneList.onDiscarded)) {
                    ensureCurrentLink()
                    throw IOException("iAP2 链路在排队 0x4171 时关闭")
                }
            } else {
                sendFireAndForget(frame.messageId, frame.body)
            }
        }
        if (subscriptions.isAuthenticated) {
            val enabled = navigationEnabled()
            val cue = navigationCue()
            navigation.refreshLaneSource(enabled, cue)
            val stopPrefix = parser.pendingFrameOffset?.takeIf { parser.pendingMayBe(STOP_ROUTE_GUIDANCE) }
            if (pendingHudStopOffset != stopPrefix) {
                pendingHudStopOffset = stopPrefix
                pendingHudStopDeadline = now + Iap2LinkEngine.RFCOMM_CONTROL_FRAGMENT_GRACE_MILLIS
            }
            val stopIdentified = parser.pendingMessageId == STOP_ROUTE_GUIDANCE
            val fragmentExpired = now >= pendingHudStopDeadline
            // An ambiguous prefix gets a fixed grace period. An identified STOP must be
            // parsed in order before any unstarted HUD message can use the subscription.
            val allowHudStart = stopPrefix == null || (!stopIdentified && fragmentExpired)
            if (allowHudStart && !channel.hasQueuedHudMessages) navigation.queuedUpdates(now, enabled, cue, liveCue = {
                val current = navigationEnabled()
                current to if (current) navigationCue() else null
            }).forEach {
                val frame = it.frame
                if (!channel.queueGuardedControl(Iap2Csm.encode(frame.messageId, frame.body), it.canStart,
                        hudMessageId = frame.messageId, commitStart = it.commitStart, onDiscarded = it.onDiscarded,
                        onWritten = it.onWritten)) {
                    ensureCurrentLink()
                    throw IOException("iAP2 链路在排队 0x${frame.messageId.toString(16)} 时关闭")
                }
            }
            val statusPrefixOffset = parser.pendingFrameOffset
            if (pendingStatusStopOffset != statusPrefixOffset) {
                pendingStatusStopOffset = statusPrefixOffset
                pendingStatusStopDeadline = now + Iap2LinkEngine.RFCOMM_CONTROL_FRAGMENT_GRACE_MILLIS
            }
            // A file reply can also acknowledge the preceding packet. Dispatch the
            // CANCEL/PAUSE before spending that newly available send window.
            serviceNowPlaying(now)
            channel.flushGuardedControl(allowHudStart, discardUnstartedHud = stopIdentified && fragmentExpired) { stopId ->
                statusPrefixOffset != null && now < pendingStatusStopDeadline &&
                    if (stopId == Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)
                        parser.pendingMayBe(stopId) || parser.pendingMayBe(Iap2MessageIds.START_NOW_PLAYING_UPDATES) ||
                            nowPlayingAdvertised == true && parser.pendingMayBe(Iap2MessageIds.IDENTIFICATION_INFORMATION)
                    else parser.pendingMayBeEmpty(stopId)
            }
        }
    }

    private fun serviceNowPlaying(now: Long) {
        for (index in 0 until 64) {
            val event = channel.recvFileTransfer() ?: break
            nowPlaying.fileResponse(event.bytes, now, event.receivedAtMillis)
        }
        if (!channel.canQueueMedia) return
        nowPlaying.poll(now, channel.peerMaxControlPayload() ?: 0, channel.fileTransferVersion, mediaOutput).forEach {
            when (it) {
                is Iap2NowPlayingSession.Output.Control -> sendFireAndForget(Iap2MessageIds.NOW_PLAYING_UPDATE, it.body)
                is Iap2NowPlayingSession.Output.File -> if (!channel.sendFileTransfer(it.bytes))
                    log("IAP2-NOWPLAYING: file packet not queued; optional artwork will expire")
            }
        }
    }

    private fun canSendPhoneLists(): Boolean =
        phaseName == "MAINTAIN_LINK" && peerIdentification?.let(::isCarPlayProfileB) == true &&
            receiverAddress?.let(io.github.hypercar.settings.SettingsStore::isCarPaired) == true &&
            channel.isAlive && !channel.localStopRequested && channel.linkGeneration == linkGeneration &&
            endpointGeneration.canPublish

    // ---- 日志 ----

    private fun logIdentification(
        ident: Iap2Messages.Identification,
        frame: Iap2Csm.Frame,
    ) {
        densoOutback = io.github.hypercar.net.DensoOutbackProbe.matches(ident.model, ident.manufacturer)
        log("iap2 rx=0x1d01 车机身份 name=${ident.name} model=${ident.model} manufacturer=${ident.manufacturer}")
        ident.sendIds?.let { sends ->
            log("iap2 0x1d01 车机发送清单(${sends.size})=" + sends.sorted().joinToString(" ") { "0x%04x".format(it) })
            log(
                "iap2 0x1d01 可选消息声明：StartHID(0x6800)=" +
                    (ident.declaresSend(Iap2MessageIds.START_HID)?.let { if (it) "会发" else "不发" } ?: "未知") +
                    " CarPlayStartSession(0x4301)=" +
                    (ident.declaresSend(Iap2MessageIds.CARPLAY_START_SESSION)?.let { if (it) "会发" else "不发" } ?: "未知"),
            )
        }
        ident.receiveIds?.let { receives ->
            log("iap2 0x1d01 车机可收清单(${receives.size})=" + receives.sorted().joinToString(" ") { "0x%04x".format(it) })
            log(
                "iap2 0x1d01 协议代际：请求 WiFi 配置(0x5702)=" +
                    (ident.declaresReceive(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)?.let { if (it) "可收" else "不收" } ?: "未知") +
                    " 回 WiFi 配置(0x5703)=" +
                    (ident.declaresSend(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION)?.let { if (it) "会发" else "不发" } ?: "未知"),
            )
        }
        log("iap2 0x1d01 bytes=${frame.body.size} complete=${ident.completeIdentification} " +
            "bluetoothComponents=${ident.bluetoothComponents.size}")
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remaining = (deadlineNanos - nanoTime()) / 1_000_000L
        return remaining.coerceIn(0, 60_000L)
    }

    private fun negotiationExpired(stage: String): Nothing {
        // A restart may already have advanced linkGeneration, so only check the transport here.
        ensureNotCancelled(stage)
        if (!channel.isAlive) throw IOException("iAP2 ${stage}期间已断开（${channel.closeReason ?: "未知原因"}）")
        throw IOException("iAP2 ${stage}超时")
    }

    private fun ensureNotCancelled(stage: String) {
        if (Thread.currentThread().isInterrupted || channel.localStopRequested) throw InterruptedIOException("iAP2 已取消（$stage）")
    }

    private fun ensureActive(stage: String) {
        if (Thread.currentThread().isInterrupted || channel.isCancelled) throw InterruptedIOException("iAP2 已取消（$stage）")
        if (!channel.isAlive) throw IOException("iAP2 链路已关闭（$stage）：${channel.closeReason ?: "未知原因"}")
        ensureCurrentLink()
    }

    private fun ensureCurrentLink() {
        if (channel.linkGeneration != linkGeneration) throw LinkRestart()
    }
}

