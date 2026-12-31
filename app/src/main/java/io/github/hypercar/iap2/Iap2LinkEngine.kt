package io.github.hypercar.iap2

import java.io.ByteArrayOutputStream

/** 手机端回显 SYN|ACK 时声明的发送窗口（真机 iPhone / AADisplay 同值 0x7F）。 */
private const val PHONE_DECLARED_MAX_OUTGOING = 0x7F

/**
 * iAP2 链路引擎（发送端/iPhone 角色；链路层协议对称）。
 *
 * 握手（无线模式，手机为同步发起方——DiPlay/xcertplay 的 openWireless 以
 * initiateNegotiation=false 等待手机先发同步包）：
 *  1. start() 发送 marker `FF 55 02 00 EE 10`，随即发送同步包（FF5A 帧，
 *     control=0x80，载荷 = SynchronizationPayload）
 *  2. 对端收到 marker 后进入协商并发送自己的同步包；收到纯 SYN 即回 SYN|ACK
 *  3. 协商状态下收到 ACK / 数据帧即进入 NORMAL（控制会话可用）
 *
 * 数据帧：control=0x40（捎带 ACK），seq=发送序号（u8 回绕，初始 99），
 * ack=已按序收到的最新序号。NORMAL 态再次收到检测标记时，在同一传输上重建链路协商。
 *
 * **BMW §9h 修复（2026-10-19 BMW 87866 实车定谳，必须保留）**：
 *  - 每条**纯 SYN**（SYN 位=1 且 ACK 位=0）都回一帧 SYN|ACK——BMW 每轮重试都用
 *    新序号重开协商，旧「只回第一条」实现让它 14 轮全部卡死（133 条 SYN / 0 条 ACK）；
 *  - SYN|ACK **消耗一个新发送序号**（对端按 `SYN.seq + 1` 校验回包，同号被判重复丢弃）；
 *  - 同一 SYN 的字节级重发保持幂等：原样重放上一帧、不推进序号
 *    （DiPlay 隧道模式每 500ms 重发同一 SYN，靠这条维持原行为）；
 *  - **纯 SYN 判据必须是 `control and ACK == 0`**：对所有带 SYN 位的帧都回 SYN|ACK
 *    会与对端形成无限乒乓（两个引擎互喂时挂死并空转 CPU）；
 *  - SYN|ACK 声明本方接收窗口，待确认发送数受对端声明限制。
 *
 * 接收端按连续序号累计确认。另加 NORMAL 态裸 ACK 保活（§9j：BMW 声明 ackTimeout=3s，
 * 等待窗口内 RFCOMM 完全静默 5s 会触发空闲拆链——按对端声明值发裸 ACK 即可）。
 */
class Iap2LinkEngine(
    private val maxOutgoing: Int = 4,
    retransmissionTimeoutMillis: Long = 4_000L,
    maxRetransmissions: Int = 4,
    private val reliableTransport: Boolean = false,
    private val declaredWindow: Int = PHONE_DECLARED_MAX_OUTGOING,
    private val socketWriteFeedback: Boolean = false,
    private val rfcommHudWriteFeedback: Boolean = false,
    private val rfcommWriteFeedback: Boolean = false,
    rfcommReceivePacketLimit: Int = MAX_PACKET_BYTES,
    private val acceptWifiSynAckConfirmation: Boolean = false,
    private val lincolnBootstrapAckDelay: Boolean = false,
    private val id9Wifi: Boolean = false,
) {
    private val receivePacketLimit = if (reliableTransport) MAX_PACKET_BYTES else rfcommReceivePacketLimit

    init {
        require(receivePacketLimit in MIN_SYNC_PACKET_BYTES..MAX_PACKET_BYTES)
    }

    enum class State { IDLE, NEGOTIATING, NORMAL, DEAD }

    data class SessionDescriptor(
        val id: Int,
        val kind: Int,
        val version: Int,
    )

    data class SynchronizationPayload(
        val maxOutgoing: Int,
        val maxLength: Int,
        val retransmissionTimeoutMillis: Int,
        val acknowledgementTimeoutMillis: Int,
        val maxRetransmissions: Int,
        val maxAcknowledgements: Int,
        val sessions: List<SessionDescriptor>,
    ) {
        fun encode(): ByteArray {
            val out = ByteArrayOutputStream(10 + sessions.size * 3)
            out.write(SYNCHRONIZATION_VERSION)
            out.write(maxOutgoing)
            writeU16(out, maxLength)
            writeU16(out, retransmissionTimeoutMillis)
            writeU16(out, acknowledgementTimeoutMillis)
            out.write(maxRetransmissions)
            out.write(maxAcknowledgements)
            sessions.forEach {
                out.write(it.id)
                out.write(it.kind)
                out.write(it.version)
            }
            return out.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SynchronizationPayload? {
                if (bytes.size < 10 || (bytes.size - 10) % 3 != 0 || u8(bytes[0]) != SYNCHRONIZATION_VERSION) return null
                val maxOutgoing = u8(bytes[1])
                val maxLength = readU16(bytes, 2)
                if (maxOutgoing !in 1..127 || maxLength < MIN_SYNC_PACKET_BYTES) return null
                val sessions = ArrayList<SessionDescriptor>()
                val seenIds = mutableSetOf<Int>()
                var hasControl = false
                var offset = 10
                while (offset < bytes.size) {
                    val session = SessionDescriptor(u8(bytes[offset]), u8(bytes[offset + 1]), u8(bytes[offset + 2]))
                    if (!seenIds.add(session.id)) return null
                    if (session.kind == CONTROL_KIND) {
                        if (hasControl || session.id == 0) return null
                        hasControl = true
                    }
                    // Ignore an optional alias for the reserved link session while keeping valid control.
                    if (session.id != 0) sessions += session
                    offset += 3
                }
                if (!hasControl) return null
                return SynchronizationPayload(
                    maxOutgoing = maxOutgoing,
                    maxLength = maxLength,
                    retransmissionTimeoutMillis = readU16(bytes, 4),
                    acknowledgementTimeoutMillis = readU16(bytes, 6),
                    maxRetransmissions = u8(bytes[8]),
                    maxAcknowledgements = u8(bytes[9]),
                    sessions = sessions,
                )
            }
        }
    }

    sealed class Event {
        class FileTransfer(val bytes: ByteArray, val receivedAtMillis: Long) : Event()
        class Control(
            val bytes: ByteArray,
            val precedingPeerAcknowledgement: Int? = null,
            val receivedAtMillis: Long = 0,
            val firstIngressAtMillis: Long = receivedAtMillis,
            /** First byte of this link packet, before reassembly and sequence reordering. */
            val ingressOrder: Long = 0L,
        ) : Event()

        class Dead(
            val reason: String?,
        ) : Event()
    }

    private enum class MfiControl(val resultId: String? = null) {
        OTHER, SUCCESS("0xaa05"), FAILURE("0xaa04")
    }

    private class BulkMessage(
        val canStart: () -> Boolean,
        val commitStart: (() -> Boolean)?,
        val onDiscarded: (() -> Unit)?,
        val authorizeFirstWrite: ((Long) -> Boolean)?,
        val isHud: Boolean,
        val ordered: Boolean,
        val firstWriteDeadline: Long,
        val rfcommStopMessageId: Int = 0,
    ) {
        var started = false
    }

    private class Packet(
        var sequence: Int,
        val payload: ByteArray,
        var retransmissions: Int = 0,
        var deadlineMillis: Long? = null,
        val awaitAck: Boolean = true,
        val sessionId: Int? = null,
        val optional: Boolean = false,
        val mfi: MfiControl? = null,
        val hudMessageId: Int = 0,
        var hudSerial: Long = 0,
        val onSequenceAssigned: ((Int) -> Unit)? = null,
        val bulk: BulkMessage? = null,
        val onWritten: (() -> Unit)? = null,
        val onWrittenAt: ((Long) -> Unit)? = null,
    ) {
        var writeTicket = 0L
        var retryDueAt: Long? = null
        var retriedForGap = false
    }

    private class PendingStart(val packet: Packet, val receiveWatermark: Int) {
        var acknowledged = false
        var cancelRequested = false
        var revoked = false
    }
    internal data class SocketWrite(val offset: Int, val ticket: Long, val cancellable: Boolean,
        val hudFirst: Boolean = false, val firstWriteDeadline: Long = 0, val rfcommControlFirst: Boolean = false)
    internal var withdrawSocketWrite: ((Long) -> Unit)? = null
    private var nextWriteTicket = 0L
    private var pendingStart: PendingStart? = null
    private val socketWrites = mutableListOf<SocketWrite>()
    private val writeCallbacks = mutableMapOf<Long, (Long) -> Unit>()

    internal fun takeSocketWrites(): List<SocketWrite> = socketWrites.toList().also { socketWrites.clear() }

    internal fun canStartRfcommGuardedWrite(ticket: Long): Boolean = pendingStart?.let {
        it.packet.writeTicket == ticket && !it.cancelRequested && !it.revoked && it.packet.bulk?.canStart() == true
    } == true

    internal fun socketWriteFinished(ticket: Long, writtenAt: Long?, sourceRevoked: Boolean = false) {
        if (state == State.DEAD || ticket <= 0L) return
        diagnostics?.completed(ticket, writtenAt != null)
        if (rfcommWriteFeedback && state == State.NEGOTIATING && synchronizationEcho?.writeTicket == ticket) {
            if (writtenAt != null && syncEchoDeadline == null) syncEchoDeadline = writtenAt + retryTimeoutMillis
            return
        }
        val onWritten = writeCallbacks.remove(ticket)
        val start = pendingStart
        if (start != null && start.packet.writeTicket == ticket) {
            pendingStart = null
            val packet = start.packet
            packet.writeTicket = 0L
            val group = checkNotNull(packet.bulk)
            if (writtenAt == null) {
                val tail = sendBacklog.filter { it.bulk === group }
                sendBacklog.removeAll { it.bulk === group }
                if (!sourceRevoked && !start.revoked && group.canStart()) {
                    val index = if (group.ordered) 0 else sendBacklog.indexOfFirst { it.bulk?.let { group ->
                        !group.started && !group.ordered
                    } == true }
                    sendBacklog.addAll(if (index < 0) sendBacklog.size else index, listOf(packet) + tail)
                } else group.onDiscarded?.invoke()
                if (reliableTransport && !zeroRetryAndAckMode) pendingReliableAck = true
                return
            }
            // No other data sequence was assigned while this first fragment was cancellable.
            if (rfcommHudWriteFeedback || rfcommWriteFeedback) {
                lastOutputMillis = writtenAt
                if (start.receiveWatermark == lastReceivedInOrder) lincolnAckDeadline = null
                onFrameSent?.invoke(CONTROL_ACKNOWLEDGEMENT, packet.sequence, start.receiveWatermark,
                    packet.sessionId ?: controlSessionId(), packet.payload.size)
            }
            sentSequence = packet.sequence
            if (!packet.awaitAck) lastFireAndForgetSequence = packet.sequence
            packet.onSequenceAssigned?.invoke(packet.sequence)
            group.started = true
            group.commitStart?.invoke()
            trackHudAcknowledgement(packet)
            if (packet.awaitAck && agreedRetryCount > 0 && retryTimeoutMillis > 0) {
                unacknowledged += packet
                packet.deadlineMillis = writtenAt + retryTimeoutMillis
                updateRetransmitDeadline()
            }
            if (start.acknowledged) handleAcknowledgement(packet.sequence, writtenAt)
            onWritten?.invoke(writtenAt)
            return
        }
        unacknowledged.firstOrNull { it.writeTicket == ticket }?.let {
            // The packet stays in the ACK window, but this write has settled. A duplicate
            // completion must not clear or reschedule its deadline before the peer ACKs.
            it.writeTicket = 0L
            val retryDue = it.retryDueAt
            it.retryDueAt = null
            if (retryDue != null && writtenAt != null) it.retransmissions++
            it.deadlineMillis = if (writtenAt != null) writtenAt + retryTimeoutMillis else retryDue
            updateRetransmitDeadline()
        }
        if (writtenAt != null) onWritten?.invoke(writtenAt)
    }

    internal data class HudFrame(val offset: Int, val messageId: Int, val sequence: Int, val serial: Long) {
        val label get() = "id=0x${messageId.toString(16)} seq=$sequence hud_serial=$serial"
    }

    private val hudOutput = mutableListOf<HudFrame>()
    private val hudAwaitingAck = linkedMapOf<Int, HudFrame>()
    private var nextHudSerial = 0L
    private var hudAckWatermark: Int? = null
    internal var hudLog: ((String) -> Unit)? = null
    internal var onPeerAcknowledgement: ((ack: Int, lastSent: Int) -> Unit)? = null

    internal data class BootstrapFrame(val messageId: Int, val sequence: Int, val bytes: Int) {
        val label get() = "id=0x${messageId.toString(16)} seq=$sequence csm_bytes=$bytes"
    }

    internal var rfcommBootstrapLog: ((String) -> Unit)? = null
    private val bootstrapOutput = mutableListOf<BootstrapFrame>()
    private val bootstrapAwaitingAck = linkedMapOf<Int, BootstrapFrame>()

    internal fun takeBootstrapOutput(): List<BootstrapFrame> =
        bootstrapOutput.toList().also { bootstrapOutput.clear() }

    internal fun reportBootstrapWrite(frames: List<BootstrapFrame>, status: String) {
        for (frame in frames) {
            if (status == "written") bootstrapAwaitingAck[frame.sequence] = frame
            rfcommBootstrapLog?.invoke("LINCOLN-IAP2 RFCOMM $status ${frame.label}")
        }
    }

    internal fun endBootstrapTrace(reason: String) {
        for (frame in bootstrapAwaitingAck.values) {
            rfcommBootstrapLog?.invoke("LINCOLN-IAP2 LINK ack_unconfirmed ${frame.label} reason=$reason")
        }
        bootstrapAwaitingAck.clear()
        bootstrapOutput.clear()
    }

    internal fun takeHudOutput(): List<HudFrame> = hudOutput.toList().also { hudOutput.clear() }

    internal fun endHudTrace(reason: String) {
        hudAwaitingAck.values.forEach { hudLog?.invoke("HUD LINK ${it.label} ack=unconfirmed reason=$reason") }
        hudAwaitingAck.clear()
        hudOutput.clear()
        hudAckWatermark = null
    }

    var state: State = State.IDLE
        private set

    /** 根据最近一次对端同步包采纳的链路参数和会话表。 */
    var peerSynchronization: SynchronizationPayload? = null
        private set

    private var sentSequence = INITIAL_SEQUENCE
    private var lastSentAcknowledged: Int? = null
    private var lastFireAndForgetSequence: Int? = null
    private var lastReceivedInOrder = 0
    private enum class InputLane { EVENT, CONTROL, STANDALONE_EVENT, STANDALONE_CONTROL }
    // A pending fragment can contain pairing data without an identifiable CSM header.
    private data class Received(val session: Int, val bytes: ByteArray, val acknowledgement: Int?,
        val receivedAtMillis: Long, val lane: InputLane?, val firstIngressAtMillis: Long, val ingressOrder: Long) {
        override fun toString() = "Received(session=$session, bytes=${bytes.size})"
    }
    private val outOfOrder = mutableMapOf<Int, Received>()
    val awaitingOrderedControl: Boolean get() = outOfOrder.values.any { it.session == controlSessionId() }
    private var zeroAckGapDeadline: Long? = null

    /**
     * 采纳的对端控制会话 ID（收到对端 sync 载荷时确定）。
     * Audi 真车字节级实测（cardeck 2026-10-09）：车机（MIB3）以发起方姿态发 SYN，声明
     * 会话表 {1:control, 2:EA}，手机回显其表后它以 **1 号会话**通信——
     * CSM 发在 10 号会被静默丢弃（链路层照常 ACK，极具迷惑性）。
     * BMW/DiPlay 声明 10，采纳后与默认一致，行为不变。
     */
    private var peerControlSession: SessionDescriptor? = null

    /**
     * 本方声明的接收窗口：限制对端向本端的未确认发送量。
     * Wi-Fi 出站按对端声明窗口计数，与 CatPlay 相同；蓝牙保留历史兼容行为，
     * 暂不改变已实车跑通的突发发送策略。
     */
    private var declaredMaxOutgoing = maxOutgoing

    /** Wi-Fi flow control follows the receiver's offer, independently of retransmission policy. */
    val peerReceiveWindow: Int? get() = peerSynchronization?.maxOutgoing
    internal val controlSessionVersion: Int? get() = peerControlSession?.version
    val queuedControlPackets: Int get() = sendBacklog.size
    internal val hasBulkControl: Boolean get() = pendingStart != null || sendBacklog.any { it.bulk != null }
    internal val hasHudControl: Boolean get() = pendingStart?.packet?.bulk?.isHud == true ||
        sendBacklog.any { it.bulk?.isHud == true }
    internal val canQueueOptionalControl: Boolean
        get() = (pendingStart?.packet?.bulk?.let { it.firstWriteDeadline > 0L } ?: true) &&
            sendBacklog.all { (it.bulk?.firstWriteDeadline ?: 0L) > 0L }
    internal val hasNonBulkControl: Boolean get() = pendingStart?.packet?.bulk?.ordered == true ||
        sendBacklog.any { it.bulk?.ordered == true || (it.bulk == null && !it.optional) }
    val outstandingPackets: Int get() = lastSentAcknowledged?.let { sequenceDistance(sentSequence,it) } ?: 0

    /** 诊断：首次采纳对端会话表时回调（打印对端提议的会话表，便于真车排查）。 */
    var onPeerSynchronizationAdopted: ((SynchronizationPayload) -> Unit)? = null

    /** 诊断：丢弃未知会话 ID 的数据帧时回调（(sessionId, payload)）。 */
    var onUnknownSessionData: ((Int, ByteArray) -> Unit)? = null

    /** 诊断：每个入向链路帧的摘要，真车排查用。 */
    var onFrameReceived: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null
    private var diagnostics: Iap2LinkDiagnostics? = null
    internal var onLinkDiagnostic: ((String) -> Unit)?
        get() = diagnostics?.log
        set(value) { diagnostics = value?.let(::Iap2LinkDiagnostics) }

    internal fun endLinkDiagnostics(reason: String) { diagnostics?.finish(reason) }

    internal var onId9SyncReply: ((String) -> Unit)? = null
    internal var onWifiSynAckConfirmation: ((String) -> Unit)? = null

    /** 诊断：每个出向链路帧的摘要（仅链路层帧，用于对照真车协商时序）。 */
    var onFrameSent: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null

    private var unknownSessionDropped = 0

    private val unacknowledged = ArrayList<Packet>()
    private val sendBacklog = ArrayDeque<Packet>()
    private val pendingEvents = ArrayDeque<Event>()
    private val output = ByteArrayOutputStream()
    private var outputPacketCount = 0
    private var flushOutputLimit: Int? = null
    private var newBulkOutputLimit = 0
    internal data class MfiResultFrame(val id: String, val sequence: Int, val retry: Int, val fragmentBytes: Int,
                                       val onWritten: (() -> Unit)?) {
        val label get() = "id=$id seq=$sequence retry=$retry fragment_bytes=$fragmentBytes"
    }
    internal var mfiLog: ((String) -> Unit)? = null
    private val mfiResults = mutableListOf<MfiResultFrame>()
    internal var outputContainsMfi = false
        private set
    internal fun pendingMfiResults(): List<MfiResultFrame> = mfiResults.toList()

    internal fun reportDiscardedMfi(reason: String) {
        val log = mfiLog ?: return
        sendBacklog.forEach { packet ->
            packet.mfi?.resultId?.let { id ->
                log("MFi RFCOMM discarded id=$id seq=unassigned fragment_bytes=${packet.payload.size} reason=$reason")
            }
        }
        mfiResults.forEach { log("MFi RFCOMM discarded ${it.label} reason=$reason") }
    }
    private val trackPacketWrites = socketWriteFeedback || rfcommWriteFeedback
    private val receive = ReceiveBuffer(trackWrittenSynAck = trackPacketWrites, trackFirstIngress = reliableTransport)
    private var controlReceive: ReceiveBuffer? = null
    // One byte counter across lanes and restarts. OOB diagnostics only, never an ACK or timer.
    internal var ingressOrder = 0L
        private set
    private var rfcommControlPrefixOffset: Long? = null
    private var rfcommControlPrefixDeadline = 0L
    private var rfcommFilePrefix = false

    private var markerDeadline: Long? = null
    private var silentDetectDeadline: Long? = null
    private var syncDeadline: Long? = null
    private var syncEchoDeadline: Long? = null
    private var syncEchoRetries = 0
    private var retransmitDeadline: Long? = null
    private var stalledWindowDeadline: Long? = null
    private val localRetryTimeoutMillis = retransmissionTimeoutMillis.coerceIn(0L, 0xFFFFL)
    private val localRetryCount = maxRetransmissions.coerceIn(0, 0xFF)
    // Passive links echo the peer's proposal. Active links have already advertised local limits.
    private val agreedRetryTimeoutMillis: Long
        get() = peerSynchronization?.retransmissionTimeoutMillis?.toLong()?.let {
            if (passiveNegotiation) it else minOf(it, localRetryTimeoutMillis)
        } ?: localRetryTimeoutMillis
    private val agreedRetryCount: Int
        get() = peerSynchronization?.maxRetransmissions?.let {
            if (passiveNegotiation) it else minOf(it, localRetryCount)
        } ?: localRetryCount
    // Preserve the local timeout fallback for peers that specify retries with a zero interval.
    private val retryTimeoutMillis: Long
        get() = agreedRetryTimeoutMillis.takeIf { it > 0 } ?: localRetryTimeoutMillis

    private data class SynchronizationEcho(
        val peerSequence: Int,
        val peerOffer: SynchronizationPayload,
        val ownSequence: Int,
        val writeTicket: Long,
        val reply: SynchronizationPayload,
    )
    private var synchronizationEcho: SynchronizationEcho? = null

    internal fun pendingSynchronizationWrite(): Long {
        val ticket = synchronizationEcho?.writeTicket ?: return 0
        return if (ticket != 0L && socketWrites.any { it.ticket == ticket }) ticket else 0
    }

    /** 最近一次出向帧时刻（NORMAL 态裸 ACK 保活的基准）。 */
    private var lastOutputMillis: Long = 0
    private var passiveNegotiation = false
    private var lastMarkerEchoMillis: Long? = null
    internal val hasEchoedDetect: Boolean get() = lastMarkerEchoMillis != null
    internal var deferInitialDetectEcho = false
    private var previouslyNegotiated = false
    internal val hasPartialInput: Boolean get() =
        receive.hasPartialInput || controlReceive?.hasPartialInput == true

    internal val partialControlInputOffsets: List<Long> get() =
        listOfNotNull(partialControlOffset(receive), controlReceive?.let(::partialControlOffset)?.let { -it - 1 })

    private fun partialControlOffset(receive: ReceiveBuffer, includeFiles: Boolean = false): Long? {
        if (!receive.hasPartialInput) return null
        if (receive.size >= 2 && u8(receive[1]) == 0x5a) {
            // File-session replies can pause or cancel RFCOMM artwork.
            if (receive.size >= 4 && ((u8(receive[2]) shl 8) or u8(receive[3])) <= HEADER_BYTES) return null
            if (receive.size >= 8 && u8(receive[7]) != controlSessionId() &&
                !(includeFiles && u8(receive[7]) == fileTransferSession)) return null
        }
        return receive.offset
    }

    /** Same-transport detection restart: consumers must discard partial CSMs from the old link. */
    internal var onLinkRetiring: (() -> Unit)? = null
    var onLinkRestart: ((String) -> Unit)? = null
    // Wi-Fi drains CSM responses before flushing a required standalone ACK.
    private var pendingReliableAck = false
    private var lincolnAckDeadline: Long? = null
    private var lincolnMfiComplete = false
    internal val zeroRetryAndAckMode: Boolean
        get() {
            val peer = peerSynchronization ?: return false
            return reliableTransport && state == State.NORMAL &&
                peer.retransmissionTimeoutMillis == 0 && peer.acknowledgementTimeoutMillis == 0 &&
                peer.maxRetransmissions == 0 && peer.maxAcknowledgements == 0
        }

    val isDead: Boolean get() = state == State.DEAD

    /** 进入协商：发 marker + 同步包（发送端=发起方）。 */
    fun start(nowMillis: Long, passive: Boolean = false, detectAfterSilenceMillis: Long? = null) {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
        if (passive) {
            passiveNegotiation = true
            silentDetectDeadline = detectAfterSilenceMillis?.let { nowMillis + it }
            lastOutputMillis = nowMillis
            return // 仍由车机提出 SYN，即使本轮允许在静默后补发 Detect。
        }
        appendOutput(MARKER)
        markerDeadline = nowMillis + MARKER_RESEND_MILLIS
        sendSynchronization()
        syncDeadline = nowMillis + SYNC_RESEND_MILLIS
        lastOutputMillis = nowMillis
    }

    private fun cancelSilentDetect() { silentDetectDeadline = null }

    internal fun noteSilentDetectWritten(nowMillis: Long) { lastMarkerEchoMillis = nowMillis }

    fun feed(
        bytes: ByteArray,
        nowMillis: Long,
        writtenSynAck: Long = 0L,
        receivedAtMillis: Long = nowMillis,
        eventChannel: Boolean? = null,
        standalone: Boolean = false,
    ) {
        if (state == State.DEAD) return
        if (bytes.isNotEmpty()) cancelSilentDetect()
        val ingressBase = ingressOrder
        ingressOrder += bytes.size
        // A complete reply may arrive between two request fragments on the same
        // socket. Only request streams keep partial link records across callbacks.
        val lane = when {
            !reliableTransport -> null
            standalone -> if (eventChannel == false) InputLane.STANDALONE_CONTROL else InputLane.STANDALONE_EVENT
            eventChannel == false -> InputLane.CONTROL
            eventChannel == true -> InputLane.EVENT
            else -> null
        }
        val input = when (lane) {
            InputLane.STANDALONE_CONTROL, InputLane.STANDALONE_EVENT ->
                ReceiveBuffer(trackWrittenSynAck = trackPacketWrites, trackFirstIngress = true, capacity = bytes.size)
            InputLane.CONTROL -> controlReceive ?: ReceiveBuffer(trackWrittenSynAck = trackPacketWrites, trackFirstIngress = true)
                .also { controlReceive = it }
            else -> receive
        }
        val gapRetries = if (rfcommWriteFeedback) mutableListOf<Packet>() else null
        if (bytes.firstOrNull() == 0xff.toByte()) input.noteCommandHeader()
        var offset = 0
        while (offset < bytes.size && state != State.DEAD) {
            val room = input.remainingCapacity()
            if (room == 0) {
                die("inbound frame exceeds limit")
                return
            }
            val count = minOf(room, bytes.size - offset)
            input.append(bytes, offset, count, writtenSynAck, receivedAtMillis, ingressBase)
            offset += count
            if (!input.consumeRetiredSuffix()) continue
            while (parseAvailable(input, nowMillis, gapRetries, receivedAtMillis, lane) && state != State.DEAD) {
                // 排空所有完整帧
            }
        }
        // RFCOMM writes after ingest. A later frame in this read may already cover the gap
        // or reset the link. Serialize only retries still outstanding in the current window.
        gapRetries?.forEach { packet ->
            if (state == State.NORMAL && packet in unacknowledged) retransmit(packet, nowMillis, fromEak = true)
        }
        if (rfcommHudWriteFeedback || rfcommWriteFeedback) {
            val offset = if (state == State.NORMAL && (receive.size < 2 || u8(receive[1]) == 0x5a)) {
                partialControlOffset(receive, includeFiles = true)
            } else null
            rfcommFilePrefix = offset != null && receive.size >= 8 && u8(receive[7]) == fileTransferSession
            if (offset != rfcommControlPrefixOffset) {
                rfcommControlPrefixOffset = offset
                rfcommControlPrefixDeadline = nowMillis + RFCOMM_CONTROL_FRAGMENT_GRACE_MILLIS
            }
        }
    }

    fun feedEof() = die(null)

    fun restartAfterTransportRejection(nowMillis: Long, tunnelReplaced: Boolean = false) {
        check(reliableTransport)
        if (state == State.DEAD) return
        // An RTSP rejection keeps the same framing stream. A new type 130
        // transport cannot finish any partial frame from the old link.
        if (tunnelReplaced) {
            receive.discard(receive.size)
            receive.retiredSuffix = 0
            controlReceive = null
        }
        restartLink(nowMillis, if (tunnelReplaced) "type 130 transport replacement" else "RTSP rejection")
    }

    fun takeOutput(): ByteArray {
        if (pendingReliableAck && pendingStart == null) writePacket(null, sentSequence, CONTROL_ACKNOWLEDGEMENT, 0)
        val bytes = output.toByteArray()
        resetOutput()
        return bytes
    }

    private fun resetOutput() {
        output.reset()
        bootstrapOutput.clear()
        outputPacketCount = 0
        outputContainsMfi = false
        mfiResults.clear()
    }

    fun pollEvent(): Event? = if (pendingEvents.isEmpty()) null else pendingEvents.removeFirst()

    fun nextDeadlineMillis(): Long? {
        val keepAlive = keepAliveDeadlineMillis()
        return listOfNotNull(markerDeadline, silentDetectDeadline, syncDeadline, nextRetryDeadlineMillis(), keepAlive, lincolnAckDeadline).minOrNull()
    }

    internal fun nextRetryDeadlineMillis(): Long? =
        listOfNotNull(syncEchoDeadline, retransmitDeadline, stalledWindowDeadline, zeroAckGapDeadline).minOrNull()

    internal fun retryDeadlineReached(nowMillis: Long) =
        nextRetryDeadlineMillis()?.let { it <= nowMillis } == true

    fun advanceTime(nowMillis: Long, allowRetryExpiry: Boolean = true) {
        if (state == State.DEAD) return
        if (allowRetryExpiry && zeroAckGapDeadline?.let { it <= nowMillis } == true) {
            die("sequence gap on reliable link without retransmissions")
            return
        }
        if (silentDetectDeadline?.let { nowMillis >= it } == true) {
            cancelSilentDetect()
            if (state == State.NEGOTIATING) appendOutput(MARKER)
        }
        if (markerDeadline != null && markerDeadline!! <= nowMillis) {
            markerDeadline = null
            if (state == State.NEGOTIATING && appendOutput(MARKER)) {
                markerDeadline = nowMillis + MARKER_RESEND_MILLIS
            }
        }
        if (syncDeadline != null && syncDeadline!! <= nowMillis) {
            syncDeadline = null
            if (state == State.NEGOTIATING) {
                // 已采纳对端表：只补裸 ACK（回显仅首次发一次，避免协商轮次膨胀）；
                // 未采纳：继续重发本表 SYN
                if (peerSynchronization != null) {
                    sendAcknowledgement()
                } else {
                    sendSynchronization()
                }
                syncDeadline = nowMillis + SYNC_RESEND_MILLIS
            }
        }
        val echo = synchronizationEcho
        if (allowRetryExpiry && echo != null && syncEchoDeadline?.let { it <= nowMillis } == true) {
            syncEchoDeadline = null
            if (syncEchoRetries >= agreedRetryCount) {
                die("SYN|ACK not acknowledged")
                return
            }
            syncEchoRetries++
            writeSynchronizationEcho(echo)
        }
        if (allowRetryExpiry && stalledWindowDeadline?.let { it <= nowMillis } == true) {
            die("send window stalled without a cumulative acknowledgement")
            return
        }
        if (allowRetryExpiry && retransmitDeadline?.let { it <= nowMillis } == true) {
            retransmitDeadline = null
            if (state == State.NORMAL) retransmitDue(nowMillis)
        }
        // NORMAL 态裸 ACK 保活（§9j 未定项②落地）：等待窗口内 RFCOMM 静默会触发
        // BMW 空闲拆链；按对端声明的 ackTimeout 发裸 ACK（无对端值时 1s 兜底）。
        if (state == State.NORMAL) {
            if (lincolnAckDeadline?.let { it <= nowMillis } == true) {
                rfcommBootstrapLog?.invoke("LINCOLN-IAP2 ACK standalone ack=$lastReceivedInOrder reason=deadline")
                sendAcknowledgement()
            }
            val keepAlive = keepAliveDeadlineMillis()
            if (keepAlive != null && keepAlive <= nowMillis) {
                sendAcknowledgement()
            }
        }
    }

    /**
     * 排入一个完整的控制会话载荷。窗口满时进入积压队列，由 ACK 或 pump 驱动重试。
     * 返回 false 仅代表链路已死。
     *
     * [awaitAck]=false：不重传，也不单独等待 ACK。对端窗口已满并阻塞后续消息时，
     * 没有可重传的数据才启用恢复期限。Audi 对 0x4E0E 可以不单独回 ACK。
     */
    fun sendControl(
        bytes: ByteArray,
        nowMillis: Long,
        awaitAck: Boolean = true,
        hudMessageId: Int = 0,
        onSequenceAssigned: ((Int) -> Unit)? = null,
        onWritten: (() -> Unit)? = null,
    ): Boolean = enqueueControl(bytes, nowMillis, awaitAck, hudMessageId, onSequenceAssigned, mfi = null, onWritten = onWritten)

    internal fun sendMfiControl(bytes: ByteArray, nowMillis: Long, awaitAck: Boolean, result: Boolean = false,
                                onWritten: (() -> Unit)? = null): Boolean =
        enqueueControl(bytes, nowMillis, awaitAck, 0, null, if (result) MfiControl.SUCCESS else MfiControl.OTHER, onWritten)

    internal fun sendMfiFailure(bytes: ByteArray, nowMillis: Long, onWritten: () -> Unit): Boolean =
        enqueueControl(bytes, nowMillis, false, 0, null, MfiControl.FAILURE, onWritten)

    private fun enqueueControl(
        bytes: ByteArray, nowMillis: Long, awaitAck: Boolean, hudMessageId: Int,
        onSequenceAssigned: ((Int) -> Unit)?, mfi: MfiControl?, onWritten: (() -> Unit)? = null,
    ): Boolean {
        if (state == State.DEAD) return false
        val limit = (peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
        if (limit <= 0 || bytes.size > limit) {
            die("control payload ${bytes.size} exceeds negotiated limit $limit")
            return false
        }
        val packet = Packet(0, bytes.copyOf(), awaitAck = awaitAck, hudMessageId = hudMessageId, mfi = mfi,
            onSequenceAssigned = onSequenceAssigned, onWritten = onWritten)
        // Once a CSM starts, keep its remaining fragments contiguous in the control session.
        val waitingGroup = pendingStart?.packet?.bulk
        val bulkStart = sendBacklog.indexOfFirst { it.bulk?.let { group ->
            !group.started && !group.ordered && group !== waitingGroup
        } == true }
        if (bulkStart < 0) sendBacklog.addLast(packet) else sendBacklog.add(bulkStart, packet)
        // The first optional sequence is provisional until the transport reports a write.
        pendingStart?.takeUnless { waitingGroup?.ordered == true }?.let { start ->
            if (!start.cancelRequested) {
                start.cancelRequested = true
                withdrawSocketWrite?.invoke(start.packet.writeTicket)
            }
        }
        mfi?.resultId?.let { id -> mfiLog?.invoke("MFi RFCOMM enqueued id=$id fragment_bytes=${bytes.size}") }
        drainSendWindow(nowMillis)
        return true
    }

    /** Optional complete CSM. Only the application worker may start it, after handling inbound messages. */
    internal fun queueBulkControl(
        bytes: ByteArray, awaitAck: Boolean, hudMessageId: Int, canStart: () -> Boolean,
        commitStart: (() -> Boolean)? = null,
        onWritten: (() -> Unit)? = null,
        onDiscarded: (() -> Unit)? = null,
        authorizeFirstWrite: ((Long) -> Boolean)? = null,
        ordered: Boolean = false,
        onFinalSequenceAssigned: ((Int) -> Unit)? = null,
        firstWriteDeadline: Long = 0,
        onWrittenAt: ((Long) -> Unit)? = null,
        rfcommStopMessageId: Int = 0,
    ): Boolean {
        val limit = (peerSynchronization?.maxLength ?: 0xffff) - HEADER_BYTES - 1
        if (state != State.NORMAL || limit <= 0) return false
        val group = BulkMessage(canStart, commitStart, onDiscarded, authorizeFirstWrite, hudMessageId != 0, ordered,
            firstWriteDeadline, rfcommStopMessageId)
        val waitingStart = pendingStart?.takeIf { it.packet.bulk?.ordered == false }
        val optionalStart = if (ordered) sendBacklog.indexOfFirst { it.bulk?.let { queued ->
            !queued.started && !queued.ordered && queued !== waitingStart?.packet?.bulk
        } == true } else -1
        var index = if (optionalStart < 0) sendBacklog.size else optionalStart
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + limit)
            sendBacklog.add(index++, Packet(0, bytes.copyOfRange(offset, end), awaitAck = awaitAck,
                hudMessageId = hudMessageId, bulk = group,
                onSequenceAssigned = onFinalSequenceAssigned.takeIf { end == bytes.size },
                onWritten = onWritten.takeIf { end == bytes.size },
                onWrittenAt = onWrittenAt.takeIf { end == bytes.size }))
            offset = end
        }
        if (ordered && waitingStart != null && !waitingStart.cancelRequested) {
            waitingStart.cancelRequested = true
            withdrawSocketWrite?.invoke(waitingStart.packet.writeTicket)
        }
        return true
    }

    internal fun discardUnstartedBulkControl(discardHud: Boolean = false) {
        val start = pendingStart
        val waitingGroup = start?.packet?.bulk
        val invalid = sendBacklog.mapNotNull { it.bulk }.toSet()
            .filterTo(mutableSetOf()) { it !== waitingGroup && !it.started && (discardHud && it.isHud || !it.canStart()) }
        sendBacklog.removeAll { it.bulk in invalid }
        if (sendBacklog.isEmpty()) stalledWindowDeadline = null
        invalid.forEach { it.onDiscarded?.invoke() }
        if (start != null && waitingGroup != null && (discardHud && waitingGroup.isHud || !waitingGroup.canStart())) {
            start.revoked = true
            if (!start.cancelRequested) {
                start.cancelRequested = true
                withdrawSocketWrite?.invoke(start.packet.writeTicket)
            }
        }
    }

    internal fun flushBulkControl(
        nowMillis: Long, capacity: Int, allowBulkStart: Boolean = true, reserveForNewBulk: Int = 0,
        allowHudStart: Boolean = true, isRfcommStopPending: (Int) -> Boolean = { false },
    ) {
        flushOutputLimit = minOf(capacity.coerceAtLeast(0), outputPacketCount + 8)
        newBulkOutputLimit = (capacity - reserveForNewBulk).coerceAtLeast(0)
        // A raw prefix might carry a STOP. Incomplete link bytes have no verified CSM ID,
        // so one fixed grace period applies even if that prefix keeps receiving bytes.
        val partial = rfcommControlPrefixOffset != null && nowMillis < rfcommControlPrefixDeadline
        val partialControl = partial && !rfcommFilePrefix
        try {
            drainSendWindow(nowMillis, allowBulkStart, allowHudStart && !partialControl) { stopId ->
                partialControl || (partial && stopId == Iap2MessageIds.STOP_NOW_PLAYING_UPDATES) ||
                    isRfcommStopPending(stopId)
            }
        } finally {
            flushOutputLimit = null
        }
    }

    /** Only a file-transfer session actually negotiated by this peer may carry artwork. */
    private val peerFileTransfer: SessionDescriptor? get() = peerSynchronization?.sessions?.let(::fileTransferDescriptor)
    val fileTransferSession: Int? get() = peerFileTransfer?.id
    internal val fileTransferVersion: Int? get() = peerFileTransfer?.version

    // Keep the first v2 offer when both versions are present, regardless of table order.
    private fun fileTransferDescriptor(sessions: List<SessionDescriptor>): SessionDescriptor? =
        sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND && it.version == FILE_TRANSFER_VERSION }
            ?: sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND && it.version == 1 }

    fun sendFileTransfer(bytes: ByteArray, nowMillis: Long, onWritten: ((Long) -> Unit)? = null): Boolean {
        val session = fileTransferSession ?: return false
        val limit = (peerSynchronization?.maxLength ?: 0) - HEADER_BYTES - 1
        if (state != State.NORMAL || bytes.size !in 2..limit || sendBacklog.size >= 8) return false
        sendBacklog += Packet(0, bytes.copyOf(), sessionId = session, optional = true, onWrittenAt = onWritten)
        drainSendWindow(nowMillis)
        return true
    }

    fun queueArtworkData(bytes: ByteArray, canStart: () -> Boolean, authorizeFirstWrite: (Long) -> Boolean,
        onDiscarded: () -> Unit, onWritten: ((Long) -> Unit)?): Boolean {
        val session = fileTransferSession ?: return false
        val limit = (peerSynchronization?.maxLength ?: 0) - HEADER_BYTES - 1
        if (state != State.NORMAL || bytes.size !in 2..limit || sendBacklog.size >= 8) return false
        val group = BulkMessage(canStart, null, onDiscarded, authorizeFirstWrite, false, false, 0,
            rfcommStopMessageId = Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)
        sendBacklog += Packet(0, bytes.copyOf(), sessionId = session, optional = true, bulk = group,
            onWrittenAt = onWritten)
        return true
    }

    /** Admit the reference and SETUP together, preserving their wire order. */
    fun queueArtworkSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
        authorizeFirstWrite: (Long) -> Boolean, onDiscarded: () -> Unit, onWritten: (Long) -> Unit,
        onReferenceWritten: ((Long) -> Unit)? = null): Boolean {
        val session = fileTransferSession ?: return false
        val limit = (peerSynchronization?.maxLength ?: 0) - HEADER_BYTES - 1
        if (state != State.NORMAL || setup.size !in 2..limit || sendBacklog.size >= 8) return false
        // On RFCOMM the peer may stop between the last CSM fragment and SETUP.
        // Complete any started CSM but recheck the file packet before its own first byte.
        var referenceDiscarded = false
        if (!queueBulkControl(metadata, !rfcommWriteFeedback, 0, canStart,
                onDiscarded = if (rfcommWriteFeedback) ({ referenceDiscarded = true }) else onDiscarded,
                onWrittenAt = onReferenceWritten,
                authorizeFirstWrite = authorizeFirstWrite,
                rfcommStopMessageId = Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)) return false
        val group = if (rfcommWriteFeedback) BulkMessage({ !referenceDiscarded && canStart() }, null, onDiscarded, authorizeFirstWrite,
            false, false, 0, Iap2MessageIds.STOP_NOW_PLAYING_UPDATES) else checkNotNull(sendBacklog.last().bulk)
        sendBacklog += Packet(0, setup.copyOf(), sessionId = session, optional = true, bulk = group,
            onWrittenAt = onWritten)
        return true
    }

    // ---- 接收解析 ----

    private fun parseAvailable(receive: ReceiveBuffer, nowMillis: Long, gapRetries: MutableList<Packet>?,
        receivedAtMillis: Long, lane: InputLane?): Boolean {
        // Detect is valid between frames, never inside a length-delimited frame payload.
        // Keep a partial marker until the next read; malformed prefixes still resynchronize.
        while (receive.size >= 2 &&
            !(receive[0] == 0xFF.toByte() && receive[1] == 0x5A.toByte())
        ) {
            if ((state == State.NORMAL || (passiveNegotiation && state == State.NEGOTIATING)) &&
                receive[0] == 0xFF.toByte() && receive[1] == 0x55.toByte()) {
                if (receive.size < MARKER.size) return false
                if (receive.peek(MARKER.size).contentEquals(MARKER)) {
                    receive.discard(MARKER.size)
                    if (deferInitialDetectEcho && !previouslyNegotiated) return true
                    if (state == State.NORMAL || synchronizationEcho != null) {
                        restartFromPeer(nowMillis, "DETECT", lane)
                    }
                    // A reflected echo must not create a tight DETECT ping-pong. Real peer
                    // retries (typically one second) still get a reply if the first is lost.
                    if (lastMarkerEchoMillis?.let { nowMillis - it >= 250L } != false) {
                        appendOutput(MARKER)
                        lastMarkerEchoMillis = nowMillis
                    }
                    return true
                }
            }
            receive.discard(1)
        }
        if (receive.size < HEADER_BYTES) return false
        val header = receive.peek(HEADER_BYTES)
        if (!checksumValid(header)) {
            receive.discard(1)
            return true
        }
        val length = readU16(header, 2)
        if (length < HEADER_BYTES) {
            receive.discard(1)
            return true
        }
        if (receive.size < length) return false
        if (length > receivePacketLimit || length == HEADER_BYTES + 1) {
            // Skip the whole frame. Its body can contain either Detect or frame markers.
            receive.discard(length)
            return true
        }
        val writtenSynAck = receive.headWrittenSynAck
        val firstIngressAtMillis = receive.headIngressAtMillis ?: receivedAtMillis
        val packetOrder = receive.headIngressOrder
        val frame = receive.take(length)
        val payloadWithChecksum = frame.copyOfRange(HEADER_BYTES, length)
        if (payloadWithChecksum.isNotEmpty() && !checksumValid(payloadWithChecksum)) {
            // The checked header already delimited the rejected frame.
            return true
        }
        val payload =
            if (payloadWithChecksum.isEmpty()) {
                null
            } else {
                payloadWithChecksum.copyOf(payloadWithChecksum.size - 1)
            }
        processFrame(
            control = u8(frame[4]),
            sequence = u8(frame[5]),
            ack = u8(frame[6]),
            sessionId = u8(frame[7]),
            payload = payload,
            nowMillis = nowMillis,
            receivedAtMillis = receivedAtMillis,
            firstIngressAtMillis = firstIngressAtMillis,
            packetOrder = packetOrder,
            lane = lane,
            writtenSynAck = writtenSynAck,
            gapRetries = gapRetries,
        )
        return true
    }

    private fun restartFromPeer(nowMillis: Long, trigger: String, lane: InputLane?) {
        // Preserve records after the restart in this input only. A standalone
        // restart retires pending request fragments on both persistent readers.
        if (lane != null && lane != InputLane.EVENT) receive.retirePartial()
        if (lane != InputLane.CONTROL) controlReceive?.retirePartial()
        restartLink(nowMillis, trigger)
    }

    private fun restartLink(nowMillis: Long, trigger: String) {
        onLinkRetiring?.invoke()
        endLinkDiagnostics("link_reset")
        reportDiscardedMfi("link_reset")
        state = State.NEGOTIATING
        passiveNegotiation = true
        peerSynchronization = null
        peerControlSession = null
        sentSequence = pendingStart?.packet?.sequence ?: sentSequence
        // The new echo must differ from the previous echo even across sequence wrap.
        if (nextSequence(sentSequence) == synchronizationEcho?.ownSequence) {
            sentSequence = nextSequence(sentSequence)
        }
        endHudTrace("link_reset")
        endBootstrapTrace("link_reset")
        lastSentAcknowledged = null
        lastFireAndForgetSequence = null
        lastReceivedInOrder = 0
        outOfOrder.clear()
        zeroAckGapDeadline = null
        synchronizationEcho = null
        declaredMaxOutgoing = maxOutgoing
        markerDeadline = null
        cancelSilentDetect()
        syncDeadline = null
        syncEchoDeadline = null
        syncEchoRetries = 0
        retransmitDeadline = null
        stalledWindowDeadline = null
        pendingStart = null
        socketWrites.clear()
        writeCallbacks.clear()
        pendingReliableAck = false
        lincolnAckDeadline = null
        lincolnMfiComplete = false
        lastMarkerEchoMillis = null
        lastOutputMillis = nowMillis
        unacknowledged.clear()
        sendBacklog.clear()
        pendingEvents.clear()
        resetOutput()
        // Keep unread bytes: the new SYN can share this read with DETECT.
        onLinkRestart?.invoke(trigger)
    }

    private fun processFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray?,
        nowMillis: Long,
        receivedAtMillis: Long,
        firstIngressAtMillis: Long,
        packetOrder: Long,
        lane: InputLane?,
        writtenSynAck: Long,
        gapRetries: MutableList<Packet>?,
    ) {
        onFrameReceived?.invoke(control, sequence, ack, sessionId, payload?.size ?: 0)
        if (control and CONTROL_RESET != 0) {
            if (reliableTransport) {
                if (control == CONTROL_RESET && sessionId == 0 && payload == null && peerSynchronization != null)
                    restartFromPeer(nowMillis, "RST", lane)
            } else {
                die("peer sent reset transport=RFCOMM state=$state control=0x${control.toString(16)} seq=$sequence ack=$ack " +
                    "session=$sessionId payload=${payload?.size ?: 0}")
            }
            return
        }
        if (control and CONTROL_SYNCHRONIZE != 0) {
            if (sessionId != 0) return
            if (reliableTransport && control != CONTROL_SYNCHRONIZE &&
                control != (CONTROL_SYNCHRONIZE or CONTROL_ACKNOWLEDGEMENT)) return
            val sync = payload?.let { SynchronizationPayload.decode(it) }
            if (sync == null) {
                diagnostics?.syn(payload, sequence, control, decoded = false)
                return
            }
            // **只有纯 SYN（不带 ACK 位）才回 SYN|ACK**：SYN|ACK 说明对端在回应我们的
            // 发起方 SYN，属于「它已应答」的信号，再回一条就会形成双方互回 SYN|ACK
            // 的无限乒乓（单测暴露：两个引擎互相喂帧时协商永不收敛、CPU 空转）。
            val isPureSyn = (control and CONTROL_ACKNOWLEDGEMENT) == 0
            if (!isPureSyn) diagnostics?.syn(payload, sequence, control, decoded = true)
            if (!isPureSyn && reliableTransport && passiveNegotiation && acceptWifiSynAckConfirmation) {
                if (state != State.NEGOTIATING) return
                val echo = synchronizationEcho ?: return
                val expectedSequence = nextSequence(echo.peerSequence)
                val result = when {
                    ack != echo.ownSequence -> "wrong_ack"
                    echo.writeTicket == 0L || writtenSynAck != echo.writeTicket -> "unconfirmed_write"
                    sequence != expectedSequence -> "wrong_sequence"
                    // The decoder omits reserved session aliases. Compare the wire length too.
                    payload.size != 10 + echo.reply.sessions.size * 3 ||
                        sync.sessions != echo.reply.sessions -> "wrong_sessions"
                    else -> "accepted"
                }
                onWifiSynAckConfirmation?.invoke(
                    "result=$result seq=$sequence expected_seq=$expectedSequence ack=$ack expected_ack=${echo.ownSequence} " +
                        "sessions=${sync.sessions.joinToString { "${it.id}/${it.kind}/${it.version}" }} " +
                        "expected_sessions=${echo.reply.sessions.joinToString { "${it.id}/${it.kind}/${it.version}" }}",
                )
                if (result == "accepted") {
                    // The peer consumes the next sequence for its final confirmation.
                    lastReceivedInOrder = sequence
                    writePacket(null, sentSequence, CONTROL_ACKNOWLEDGEMENT, 0)
                    handleAcknowledgement(ack, nowMillis)
                }
                return
            }
            if (control == CONTROL_SYNCHRONIZE) {
                val previous = synchronizationEcho
                val repeated = previous?.peerSequence == sequence && previous.peerOffer == sync
                if (state == State.NORMAL) {
                    if (repeated) return
                    restartFromPeer(nowMillis, "SYN", lane)
                } else if (id9Wifi && state == State.NEGOTIATING && previous != null) {
                    // A replacement offer retires both queued output and partial ACKs on the other
                    // reader. An identical retry keeps the original ticket, even across readers.
                    if (!repeated) restartFromPeer(nowMillis, SYN_REPLACEMENT, lane)
                    else if (output.size() > 0 && pendingSynchronizationWrite() != 0L) return
                }
            }
            if (isPureSyn && state == State.NEGOTIATING) {
                diagnostics?.syn(payload, sequence, control, decoded = true)
                val firstAdoption = adoptPeerSynchronization(sync)
                lastReceivedInOrder = sequence
                // **每次**纯 SYN 都只回一帧 SYN|ACK（不回裸 ACK）：SYN|ACK 自带确认位与
                // ack 字段，裸 ACK 本就冗余；且裸 ACK 用当前 sentSequence、SYN|ACK 会自增，
                // 交错发送会让下一条裸 ACK 复用 SYN|ACK 的序号——BMW 把同序号帧当重复丢弃。
                sendSynchronizationEcho(sync, sequence)
                if (firstAdoption) onPeerSynchronizationAdopted?.invoke(sync)
            } else if (!isPureSyn &&
                peerSynchronization == null &&
                state == State.NEGOTIATING &&
                !passiveNegotiation && ack == sentSequence
            ) {
                // 发起方收到 SYN|ACK（对端对我们 SYN 的应答，载荷=对端表）：
                // 只采纳、**不回显**（回显会形成互回 SYN|ACK 的乒乓）。
                adoptPeerSynchronization(sync)
                // 水位必须同时前移（纯 SYN 分支同样处理）：停在 0 时对端首条数据帧
                // 会被判成「过期帧」，只回 ack=0——对端发送窗口被这个假 ACK 毒死。
                lastReceivedInOrder = sequence
                completeNegotiationIfPending(nowMillis)
            }
        }
        val lastSentBeforeAck = sentSequence
        if (control and CONTROL_ACKNOWLEDGEMENT != 0 && peerSynchronization != null) {
            // A passive link opens only after its own echo was written and acknowledged.
            val echo = synchronizationEcho
            if (state == State.NEGOTIATING && (passiveNegotiation || echo != null)) {
                if (echo == null) return
                val echoWasWritten = !trackPacketWrites ||
                    (echo.writeTicket != 0L && writtenSynAck == echo.writeTicket)
                if (ack != echo.ownSequence || !echoWasWritten) return
                if (control != CONTROL_ACKNOWLEDGEMENT) return
                val linkAck = payload == null && sessionId == 0 && sequence == echo.peerSequence
                val negotiatedEa = reliableTransport && echo.reply.sessions.any {
                    it.id == sessionId && it.kind == EA_COMPATIBILITY_SESSION.kind && it.version == EA_COMPATIBILITY_SESSION.version
                }
                val firstSessionData = payload != null && (sessionId == controlSessionId() || negotiatedEa) &&
                    sequence == nextSequence(echo.peerSequence)
                if (!linkAck && !firstSessionData) return
            }
            handleAcknowledgement(ack, nowMillis)
        }
        if (control == (CONTROL_ACKNOWLEDGEMENT or CONTROL_EXTENDED_ACKNOWLEDGEMENT) &&
            sessionId == 0 && state == State.NORMAL && !zeroRetryAndAckMode &&
            payload != null && payload.isNotEmpty() && ack == lastSentAcknowledged) {
            // The peer can report sequences in arrival order. Interpret them in the
            // window before the cumulative ACK releases slots for newly queued output.
            val reportedWindow = minOf(127, sequenceDistance(lastSentBeforeAck, ack))
            val received = payload.map { sequenceDistance(u8(it), ack) }.toSet()
            if (received.all { it in 1..reportedWindow }) {
                val furthest = received.max()
                unacknowledged.removeAll { packet ->
                    val confirmed = sequenceDistance(packet.sequence, ack) in received
                    if (confirmed && packet.retryDueAt != null) withdrawSocketWrite?.invoke(packet.writeTicket)
                    confirmed
                }
                updateRetransmitDeadline()
                val gaps = unacknowledged.filter {
                    val distance = sequenceDistance(it.sequence, ack)
                    distance in 1 until furthest && distance !in received &&
                        !it.retriedForGap && it.deadlineMillis != null
                }
                diagnostics?.eakRx(ack, received.size, reportedWindow, gaps.size)
                for (missing in gaps) {
                    missing.retriedForGap = true
                    if (gapRetries != null) gapRetries += missing else retransmit(missing, nowMillis, fromEak = true)
                    if (isDead) return
                }
                drainSendWindow(nowMillis)
            } else {
                diagnostics?.ignored(ack, "outside_window")
            }
        } else if (control == (CONTROL_ACKNOWLEDGEMENT or CONTROL_EXTENDED_ACKNOWLEDGEMENT)) {
            diagnostics?.ignored(ack, when {
                sessionId != 0 -> "wrong_session"
                state != State.NORMAL -> "not_ready"
                zeroRetryAndAckMode -> "no_ack"
                payload == null || payload.isEmpty() -> "empty"
                else -> "stale_ack"
            })
        }
        val isDataFrame =
            payload != null &&
                (control and CONTROL_ACKNOWLEDGEMENT) != 0 &&
                (control and CONTROL_SYNCHRONIZE) == 0 &&
                (control and CONTROL_EXTENDED_ACKNOWLEDGEMENT) == 0
        if (isDataFrame) {
            // A trailing old ACK/data packet after DETECT cannot establish the new link.
            if (peerSynchronization == null) return
            // 序号属于整条链路；控制、EA、文件会话共同推进接收水位后再分派。
            // Early session data cannot bypass the ACK gate above.
            if (sessionId == controlSessionId()) completeNegotiationIfPending(nowMillis)
            handleData(sequence, payload!!, sessionId, receivedAtMillis, lane, firstIngressAtMillis, packetOrder)
        }
    }

    private fun adoptPeerSynchronization(sync: SynchronizationPayload): Boolean {
        val firstAdoption = peerSynchronization == null
        // The box normalizes classic timing fields before answering. TCP peers can negotiate all zeros.
        val accepted = if (reliableTransport) {
            val reply = sync.copy(sessions = wifiSessions(sync.sessions))
            // A 24–25 byte peer limit fits control alone. Do not use an unacknowledged file session.
            if (reply.fitsWifiReply()) reply else reply.copy(sessions = reply.sessions.filter { it.kind == CONTROL_KIND })
        } else sync.copy(
            retransmissionTimeoutMillis = sync.retransmissionTimeoutMillis.takeIf { it >= 20 } ?: 1_000,
            acknowledgementTimeoutMillis = sync.acknowledgementTimeoutMillis.coerceIn(10, 32_767),
            maxRetransmissions = sync.maxRetransmissions.takeIf { it > 0 }?.coerceAtMost(30)
                ?: localRetryCount.coerceIn(1, 30),
            maxAcknowledgements = sync.maxAcknowledgements.coerceAtMost(127),
        )
        peerSynchronization = accepted
        peerControlSession = accepted.sessions.firstOrNull { it.kind == CONTROL_KIND }
        return firstAdoption
    }

    private fun SynchronizationPayload.fitsWifiReply() = encode().size + HEADER_BYTES + 1 <= maxLength

    private fun wifiSessions(
        sessions: List<SessionDescriptor>,
        includeEaCompatibility: Boolean = false,
    ): List<SessionDescriptor> {
        val file = fileTransferDescriptor(sessions)
        // ID9 assigns all three IDs (e.g. AF/BF/EA). Dropping EA changes numSessionInfo
        // and leaves the accessory negotiating even after it sends a counter-offer.
        // Echo only the unambiguous v1 descriptor, without registering an EA service.
        val ea = if (id9Wifi) sessions.singleOrNull { it.kind == EA_COMPATIBILITY_SESSION.kind }
            ?.takeIf { it.version == EA_COMPATIBILITY_SESSION.version } else EA_COMPATIBILITY_SESSION
        return sessions.mapNotNull { session ->
            when {
                session.kind == CONTROL_KIND -> {
                    // Version 1 authenticates first. Versions 0, 2 and 3 use the tested
                    // identification-first path. Offer v2 on the peer's ID for other versions.
                    if (session.version in 0..3) session else session.copy(version = DEFAULT_CONTROL_VERSION)
                }
                session == file -> session
                includeEaCompatibility && session == ea -> session
                else -> null
            }
        }
    }

    private fun completeNegotiationIfPending(nowMillis: Long) {
        if (state == State.NEGOTIATING && peerSynchronization != null) {
            state = State.NORMAL
            previouslyNegotiated = true
            markerDeadline = null
            syncDeadline = null
            syncEchoDeadline = null
            lastOutputMillis = nowMillis
            // handleAcknowledgement installs the first peer watermark before draining queued controls.
        }
    }

    /**
     * 回显 SYN|ACK，使用采纳的会话表和协商后的链路参数。
     *
     * **必须消耗一个新发送序号**：对端按自己的序号账法校验回包（catplay
     * `NegotiationTx::SynAck` 用 `take_own_seq()` 自增）。旧实现复用 sentSequence
     * （发 SYN 后从未自增），于是 SYN 与 SYN|ACK 同为 seq=99，BMW 判为重复帧丢弃——
     * 14 轮协商全部超时、车机一条 ACK 都没回（§9h 实车日志定谳）。
     *
     * 对**同一个** SYN 的重发保持字节级幂等：重放上次那一帧，不推进序号。
     */
    private fun sendSynchronizationEcho(
        sync: SynchronizationPayload,
        peerSequence: Int,
    ) {
        val previous = synchronizationEcho
        val echo = if (previous != null && previous.peerSequence == peerSequence && previous.peerOffer == sync) {
            previous
        } else {
            sentSequence = nextSequence(sentSequence)
            syncEchoDeadline = null
            syncEchoRetries = 0
            val ticket = if (trackPacketWrites) ++nextWriteTicket else 0L
            val reply = ownSyncOf(checkNotNull(peerSynchronization))
            // Only advertise the compatibility session if the complete Wi-Fi frame fits the peer's limit.
            val wifiReply = if (reliableTransport) {
                reply.copy(sessions = wifiSessions(sync.sessions, includeEaCompatibility = true))
                    .takeIf { it.fitsWifiReply() }
            } else null
            SynchronizationEcho(peerSequence, sync, sentSequence, ticket, wifiReply ?: reply)
                .also { echo ->
                    synchronizationEcho = echo
                    if (id9Wifi) onId9SyncReply?.invoke(echo.reply.sessions.joinToString { "${it.id}/${it.kind}/${it.version}" })
                }
        }
        writeSynchronizationEcho(echo)
    }

    private fun writeSynchronizationEcho(echo: SynchronizationEcho) {
        if (echo.writeTicket != 0L) socketWrites += SocketWrite(output.size(), echo.writeTicket, cancellable = false)
        writePacket(echo.reply.encode(), echo.ownSequence, CONTROL_SYNCHRONIZE or CONTROL_ACKNOWLEDGEMENT, 0)
    }

    /**
     * 回显用的「我方参数」：会话表取已采纳的会话，重传参数按双方协商值，
     * 两个方向分别声明窗口。MIB3 的突发消息按对端 ACK 分批发出。
     */
    private fun ownSyncOf(peer: SynchronizationPayload): SynchronizationPayload =
        peer.copy(
            maxOutgoing = declaredWindow,
            maxLength = if (reliableTransport) peer.maxLength else receivePacketLimit,
            retransmissionTimeoutMillis = agreedRetryTimeoutMillis.toInt(),
            maxRetransmissions = agreedRetryCount,
        ).also {
            declaredMaxOutgoing = declaredWindow
        }

    private fun handleAcknowledgement(
        acknowledgement: Int,
        nowMillis: Long,
    ) {
        val start = pendingStart
        if (start != null && acknowledgement == start.packet.sequence) {
            // The peer can ACK before the native writer publishes its completion.
            start.acknowledged = true
            return
        }
        val previousAck = lastSentAcknowledged.takeUnless { zeroRetryAndAckMode }
        val confirmedCount = previousAck?.let { sequenceDistance(acknowledgement, it) }
        // A cumulative ACK can repeat the watermark or advance through packets
        // already sent. Half the sequence space separates old from new.
        if (confirmedCount != null && confirmedCount > minOf(127, outstandingPackets)) return
        if (previousAck != null && confirmedCount != null && confirmedCount > 0 && bootstrapAwaitingAck.isNotEmpty()) {
            bootstrapAwaitingAck.values.removeAll { frame ->
                val covered = sequenceDistance(frame.sequence, previousAck) in 1..confirmedCount
                if (covered) rfcommBootstrapLog?.invoke("LINCOLN-IAP2 LINK ack ${frame.label} peer_ack=$acknowledgement")
                covered
            }
        }
        onPeerAcknowledgement?.invoke(acknowledgement, sentSequence)
        completeNegotiationIfPending(nowMillis)
        if (hudAwaitingAck.isNotEmpty()) {
            val previous = hudAckWatermark
            if (previous != null) {
                val advance = sequenceDistance(acknowledgement, previous)
                if (advance in 1..127 && advance <= sequenceDistance(sentSequence, previous)) {
                    hudAwaitingAck.values.removeAll { frame ->
                        val covered = sequenceDistance(frame.sequence, previous) in 1..advance
                        if (covered) hudLog?.invoke("HUD LINK ${frame.label} peer_ack=$acknowledgement covered=true")
                        covered
                    }
                    hudAckWatermark = acknowledgement
                }
            }
        }
        if (lastSentAcknowledged != acknowledgement) stalledWindowDeadline = null
        val fireAndForget = lastFireAndForgetSequence
        if (fireAndForget != null && previousAck != null && confirmedCount != null &&
            sequenceDistance(fireAndForget, previousAck) in 1..confirmedCount) {
            lastFireAndForgetSequence = null
        }
        lastSentAcknowledged = acknowledgement
        val window = (peerSynchronization?.maxOutgoing ?: maxOutgoing) + ACK_SLACK
        unacknowledged.removeAll {
            val confirmed = if (previousAck != null && confirmedCount != null)
                sequenceDistance(it.sequence, previousAck) in 1..confirmedCount
            else sequenceDistance(it.sequence, acknowledgement) !in 1..window
            if (confirmed && it.retryDueAt != null) withdrawSocketWrite?.invoke(it.writeTicket)
            confirmed
        }
        updateRetransmitDeadline()
        drainSendWindow(nowMillis)
    }

    private fun handleData(
        sequence: Int,
        payload: ByteArray,
        sessionId: Int,
        receivedAtMillis: Long,
        lane: InputLane?,
        firstIngressAtMillis: Long,
        packetOrder: Long,
    ) {
        val distance = sequenceDistance(sequence, lastReceivedInOrder)
        if (distance !in 1..declaredMaxOutgoing) {
            sendAcknowledgement() // 重复或过期：重新确认当前序号
            return
        }
        if (zeroRetryAndAckMode && sequence in outOfOrder) {
            diagnostics?.reorder(sequence, lastReceivedInOrder, outOfOrder.keys, duplicate = true, noAck = true)
            return
        }
        val singleInOrderFrame = distance == 1 && outOfOrder.isEmpty()
        if (zeroRetryAndAckMode) {
            val deadline = zeroAckGapDeadline
            // A standalone reply can finish ahead of a split request. Reversals
            // within the same ordered input still indicate an invalid sequence.
            val sameLaneReversal = outOfOrder.any { (ahead, frame) ->
                frame.lane == lane && sequenceDistance(ahead, lastReceivedInOrder) > distance
            }
            if ((deadline != null && receivedAtMillis >= deadline) ||
                ((deadline != null || distance > 1) && lane == null) || sameLaneReversal) {
                die("sequence gap on reliable link without retransmissions")
                return
            }
        }
        val received = Received(sessionId, payload, lastSentAcknowledged, receivedAtMillis, lane, firstIngressAtMillis, packetOrder)
        if (distance > 1) {
            val duplicate = outOfOrder.putIfAbsent(sequence, received) != null
            diagnostics?.reorder(sequence, lastReceivedInOrder, outOfOrder.keys, duplicate, zeroRetryAndAckMode)
        } else {
            val bufferedCount = outOfOrder.size
            lastReceivedInOrder = sequence
            deliver(received)
            while (state == State.NORMAL) {
                val next = nextSequence(lastReceivedInOrder)
                val buffered = outOfOrder.remove(next) ?: break
                lastReceivedInOrder = next
                deliver(buffered)
            }
            if (bufferedCount > outOfOrder.size && state == State.NORMAL)
                diagnostics?.drain(lastReceivedInOrder, bufferedCount - outOfOrder.size, outOfOrder.size)
        }
        if (state != State.NORMAL) return
        if (outOfOrder.isEmpty()) {
            zeroAckGapDeadline = null
            if (!singleInOrderFrame || !deferLincolnBootstrapAck(sessionId, payload, receivedAtMillis)) {
                sendAcknowledgement()
            }
        } else if (zeroRetryAndAckMode) {
            // Removing an earlier gap must not charge its wait to a later one.
            // Duplicates never replace a buffered record or extend its deadline.
            zeroAckGapDeadline = outOfOrder.values.minOf { it.receivedAtMillis } + ZERO_ACK_REORDER_MILLIS
        } else {
            val payloadLimit = (peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
            val sequences = outOfOrder.keys.sortedBy { sequenceDistance(it, lastReceivedInOrder) }.take(payloadLimit)
            writePacket(ByteArray(sequences.size) { sequences[it].toByte() }, sentSequence,
                CONTROL_ACKNOWLEDGEMENT or CONTROL_EXTENDED_ACKNOWLEDGEMENT, 0)
            diagnostics?.eakTx(lastReceivedInOrder, sequences.size, outOfOrder.size)
        }
    }

    private fun deliver(frame: Received) {
        val (sessionId, payload, acknowledgement, receivedAtMillis) = frame
        if (sessionId == controlSessionId() || sessionId == fileTransferSession) {
            if (pendingEvents.size >= 256) {
                die("event queue overflow")
                return
            }
            pendingEvents += if (sessionId == controlSessionId()) {
                Event.Control(payload, acknowledgement, receivedAtMillis, frame.firstIngressAtMillis, frame.ingressOrder)
            } else Event.FileTransfer(payload, receivedAtMillis)
        } else {
            // 上层不消费该会话，仍须累计确认且对重复帧去重，不能让对端窗口被占满。
            unknownSessionDropped++
            if (unknownSessionDropped <= 5) onUnknownSessionData?.invoke(sessionId, payload)
        }
    }

    // ---- 发送 ----

    private fun drainSendWindow(
        nowMillis: Long, allowBulkStart: Boolean = true, allowHudStart: Boolean = true,
        isRfcommStopPending: (Int) -> Boolean = { false },
    ) {
        if (state != State.NORMAL || pendingStart != null) return
        val peer = peerSynchronization
        // Box firmware uses the same negotiated mode for the send window and standalone ACKs.
        val sendWindow = minOf(peer?.maxOutgoing ?: maxOutgoing, declaredWindow).coerceIn(1, 127)
        val retryCount = agreedRetryCount
        val retryTimeout = retryTimeoutMillis
        val retriesEnabled = retryCount > 0 && retryTimeout > 0
        while (sendBacklog.isNotEmpty()) {
            val flushLimit = flushOutputLimit
            if (flushLimit != null && outputPacketCount >= flushLimit) return
            if (!zeroRetryAndAckMode && lastSentAcknowledged != null && outstandingPackets >= sendWindow) {
                val needsStallDeadline = lastFireAndForgetSequence != null || (reliableTransport && !retriesEnabled)
                if (needsStallDeadline && unacknowledged.isEmpty() && stalledWindowDeadline == null) {
                    val timeout = (retryTimeout * (retryCount + 1L)).coerceIn(5_000L, 20_000L)
                    stalledWindowDeadline = nowMillis + timeout
                }
                return
            }
            stalledWindowDeadline = null
            val bulk = sendBacklog.first().bulk
            if (bulk != null) {
                if (flushLimit == null) return
                if (!bulk.started) {
                    // Expiring replies can be staged immediately. Native still fences their first
                    // byte against ingress and cancellation before committing the sequence.
                    if ((!allowBulkStart && bulk.firstWriteDeadline == 0L) || (bulk.isHud && !allowHudStart) ||
                        (!bulk.ordered && outputPacketCount >= newBulkOutputLimit)) return
                    if (bulk.rfcommStopMessageId != 0 && isRfcommStopPending(bulk.rfcommStopMessageId)) return
                    val hudFirst = bulk.isHud
                    val rfcommControlFirst = rfcommWriteFeedback && (bulk.ordered ||
                        bulk.rfcommStopMessageId == Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)
                    val waitForWrite = socketWriteFeedback || (rfcommHudWriteFeedback && hudFirst) || rfcommControlFirst
                    val mayStart = bulk.canStart() && if (waitForWrite) {
                        bulk.authorizeFirstWrite?.invoke(nextWriteTicket + 1) != false
                    } else bulk.commitStart?.invoke() != false
                    if (!mayStart) {
                        while (sendBacklog.firstOrNull()?.bulk === bulk) sendBacklog.removeFirst()
                        bulk.onDiscarded?.invoke()
                        continue
                    }
                    if (waitForWrite) {
                        val first = sendBacklog.removeFirst()
                        first.sequence = nextSequence(sentSequence)
                        assignHudSerial(first)
                        pendingStart = PendingStart(first, lastReceivedInOrder)
                        writeDataPacket(first, cancellable = true, needsCompletion = true, firstAttempt = true,
                            hudFirst = hudFirst, rfcommControlFirst = rfcommControlFirst)
                        return
                    }
                    bulk.started = true
                }
            }
            val packet = sendBacklog.removeFirst()
            sentSequence = nextSequence(sentSequence)
            packet.sequence = sentSequence
            packet.onSequenceAssigned?.invoke(packet.sequence)
            assignHudSerial(packet)
            trackHudAcknowledgement(packet)
            val trackForRetry = packet.awaitAck && retriesEnabled
            val needsCompletion = trackForRetry && trackPacketWrites ||
                (socketWriteFeedback || rfcommHudWriteFeedback && bulk?.isHud == true ||
                    rfcommWriteFeedback && bulk?.rfcommStopMessageId == Iap2MessageIds.STOP_NOW_PLAYING_UPDATES) &&
                    (packet.onWritten != null || packet.onWrittenAt != null)
            writeDataPacket(packet, needsCompletion = needsCompletion, firstAttempt = true)
            if (!socketWriteFeedback && !needsCompletion) packet.onWrittenAt?.invoke(nowMillis)
            if (!packet.awaitAck) {
                lastFireAndForgetSequence = packet.sequence
                continue
            }
            if (trackForRetry) {
                unacknowledged += packet
                if (!trackPacketWrites) {
                    packet.deadlineMillis = nowMillis + retryTimeout
                    updateRetransmitDeadline()
                }
            }
        }
        stalledWindowDeadline = null
    }

    private fun assignHudSerial(packet: Packet) {
        if (packet.hudMessageId != 0) packet.hudSerial = ++nextHudSerial
    }

    private fun trackHudAcknowledgement(packet: Packet) {
        hudAwaitingAck.values.removeAll { frame ->
            val expired = sequenceDistance(packet.sequence, frame.sequence) >= 127 || frame.sequence == packet.sequence
            if (expired) hudLog?.invoke("HUD LINK ${frame.label} ack=unconfirmed reason=sequence_window")
            expired
        }
        if (packet.hudMessageId != 0) {
            if (hudAwaitingAck.isEmpty()) hudAckWatermark = lastSentAcknowledged
            hudAwaitingAck[packet.sequence] = HudFrame(0, packet.hudMessageId, packet.sequence, packet.hudSerial)
        }
    }

    private fun updateRetransmitDeadline() {
        retransmitDeadline = unacknowledged.mapNotNull { it.deadlineMillis }.minOrNull()
    }

    /** 出向控制消息的会话 ID：采纳了对端表就用其 control ID（Audi=1），否则本表 10。 */
    private fun controlSessionId(): Int = peerControlSession?.id ?: SESSION_CONTROL

    private fun retransmitDue(nowMillis: Long) {
        val next = unacknowledged.minByOrNull { it.deadlineMillis ?: Long.MAX_VALUE } ?: return
        if (next.deadlineMillis == null) return
        // A successful Wi-Fi POST does not confirm receipt at the iAP2 layer.
        // Count timer expiry only, independently of EAK and actual write completion.
        if (reliableTransport && next.hudMessageId != 0) {
            diagnostics?.hudAckTimeout(next.hudMessageId, next.sequence, next.hudSerial,
                lastSentAcknowledged, outstandingPackets)
        }
        retransmit(next, nowMillis)
    }

    private fun retransmit(next: Packet, nowMillis: Long, fromEak: Boolean = false) {
        if (next.optional && next.retransmissions >= 1) {
            // Artwork has its own bounded business timeout. Its loss must not kill CarPlay.
            unacknowledged.remove(next)
            updateRetransmitDeadline()
            drainSendWindow(nowMillis)
            return
        }
        if (next.retransmissions >= agreedRetryCount) {
            die("packet ${next.sequence} not acknowledged")
            return
        }
        if (trackPacketWrites) {
            next.retryDueAt = next.deadlineMillis
            next.deadlineMillis = null
        } else {
            next.retransmissions++
            next.deadlineMillis = nowMillis + retryTimeoutMillis
        }
        writeDataPacket(next, needsCompletion = trackPacketWrites, cancellable = socketWriteFeedback)
        if (fromEak) diagnostics?.queued(next.sequence, if (trackPacketWrites) next.writeTicket else 0L)
        updateRetransmitDeadline()
    }

    private fun sendSynchronization() {
        val payload =
            SynchronizationPayload(
                maxOutgoing = maxOutgoing,
                maxLength = receivePacketLimit,
                retransmissionTimeoutMillis = localRetryTimeoutMillis.toInt(),
                acknowledgementTimeoutMillis = DEFAULT_ACK_TIMEOUT_MILLIS,
                maxRetransmissions = localRetryCount,
                maxAcknowledgements = 3,
                sessions = buildList {
                    add(SessionDescriptor(SESSION_CONTROL, CONTROL_KIND, DEFAULT_CONTROL_VERSION))
                    if (!reliableTransport) add(SessionDescriptor(SESSION_EA, 2, 1))
                    add(SessionDescriptor(SESSION_FILE_TRANSFER, FILE_TRANSFER_KIND, FILE_TRANSFER_VERSION))
                },
            ).encode()
        writePacket(payload, sentSequence, CONTROL_SYNCHRONIZE, 0)
    }

    private fun sendAcknowledgement() {
        // xiap2 a48f8/a5ee8 skip standalone ACKs and their timer in this mode.
        // Receive sequencing still advances, and business/file replies carry the current ACK.
        if (zeroRetryAndAckMode) return
        if (reliableTransport) {
            pendingReliableAck = true
            return
        }
        writePacket(null, sentSequence, CONTROL_ACKNOWLEDGEMENT, 0)
    }

    private fun deferLincolnBootstrapAck(sessionId: Int, payload: ByteArray, receivedAtMillis: Long): Boolean {
        if (!lincolnBootstrapAckDelay || reliableTransport || lincolnMfiComplete || lincolnAckDeadline != null ||
            sessionId != controlSessionId() || payload.size < Iap2Csm.HEADER_BYTES ||
            readU16(payload, 0) != 0x4040 || readU16(payload, 2) != payload.size) return false
        val messageId = readU16(payload, 4)
        when (messageId) {
            Iap2MessageIds.IDENTIFICATION_INFORMATION, Iap2MessageIds.ACCESSORY_AUTHENTICATION_SERIAL_NUMBER,
            Iap2MessageIds.MFI_CERTIFICATE, Iap2MessageIds.MFI_RESPONSE -> Unit
            else -> return false
        }
        val delay = minOf(LINCOLN_BOOTSTRAP_ACK_MILLIS,
            peerSynchronization?.acknowledgementTimeoutMillis ?: DEFAULT_ACK_TIMEOUT_MILLIS)
        lincolnAckDeadline = receivedAtMillis + delay
        rfcommBootstrapLog?.invoke("LINCOLN-IAP2 ACK deferred ack=$lastReceivedInOrder id=0x${messageId.toString(16)} fallbackMs=$delay")
        return true
    }

    /** NORMAL 态保活截止时刻：对端声明的 ackTimeout（无对端值/未进 NORMAL 时为 null）。 */
    private fun keepAliveDeadlineMillis(): Long? {
        if (reliableTransport || lincolnAckDeadline != null) return null
        if (state != State.NORMAL) return null
        val interval = (peerSynchronization?.acknowledgementTimeoutMillis ?: DEFAULT_ACK_TIMEOUT_MILLIS).coerceIn(100, 10_000)
        return lastOutputMillis + interval
    }

    private fun writePacket(
        payload: ByteArray?,
        sequence: Int,
        control: Int,
        sessionId: Int,
        recordOutput: Boolean = true,
    ) {
        if (state == State.DEAD) return
        // Every ACK-bearing packet confirms the current receive watermark, including CSM replies.
        if (control and CONTROL_ACKNOWLEDGEMENT != 0) {
            pendingReliableAck = false
            // Guarded writes settle only after the transport actually writes the frame.
            if (recordOutput) lincolnAckDeadline = null
        }
        if (recordOutput) onFrameSent?.invoke(control, sequence, lastReceivedInOrder, sessionId, payload?.size ?: 0)
        val length = payload?.size?.plus(HEADER_BYTES + 1) ?: HEADER_BYTES
        val frame = ByteArray(length)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[2] = (length ushr 8).toByte()
        frame[3] = length.toByte()
        frame[4] = control.toByte()
        frame[5] = sequence.toByte()
        frame[6] = lastReceivedInOrder.toByte()
        frame[7] = sessionId.toByte()
        var sum = 0
        for (index in 0 until HEADER_BYTES - 1) sum += u8(frame[index])
        frame[HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        if (payload != null) {
            payload.copyInto(frame, HEADER_BYTES)
            var payloadSum = 0
            payload.forEach { payloadSum += u8(it) }
            frame[frame.size - 1] = (-payloadSum and 0xFF).toByte()
        }
        if (recordOutput) lastOutputMillis = now()
        appendOutput(frame)
    }

    private fun writeDataPacket(
        packet: Packet, needsCompletion: Boolean = false, cancellable: Boolean = false, firstAttempt: Boolean = false,
        hudFirst: Boolean = false, rfcommControlFirst: Boolean = false,
    ) {
        if (lincolnBootstrapAckDelay && packet.mfi == MfiControl.SUCCESS) lincolnMfiComplete = true
        if (needsCompletion) {
            packet.writeTicket = ++nextWriteTicket
            val deadline = if (firstAttempt && cancellable) packet.bulk?.firstWriteDeadline ?: 0 else 0
            socketWrites += SocketWrite(output.size(), packet.writeTicket, cancellable, hudFirst, deadline, rfcommControlFirst)
            if (firstAttempt && packet.mfi != MfiControl.SUCCESS && (packet.onWritten != null || packet.onWrittenAt != null)) {
                writeCallbacks[packet.writeTicket] = { writtenAt ->
                    packet.onWritten?.invoke()
                    packet.onWrittenAt?.invoke(writtenAt)
                }
            }
        }
        if (packet.mfi != null && state != State.DEAD) {
            outputContainsMfi = true
            packet.mfi.resultId?.let { id ->
                mfiResults += MfiResultFrame(id, packet.sequence, packet.retransmissions, packet.payload.size,
                    packet.onWritten.takeIf { firstAttempt })
            }
        }
        if (state != State.DEAD && packet.hudMessageId != 0) {
            hudOutput += HudFrame(output.size(), packet.hudMessageId, packet.sequence, packet.hudSerial)
        }
        if (rfcommBootstrapLog != null && state != State.DEAD && packet.bulk == null &&
            packet.sessionId == null && packet.payload.size >= Iap2Csm.HEADER_BYTES &&
            packet.payload[0] == 0x40.toByte() && packet.payload[1] == 0x40.toByte()) {
            val messageId = (u8(packet.payload[4]) shl 8) or u8(packet.payload[5])
            if (messageId == Iap2MessageIds.IDENTIFICATION_ACCEPTED ||
                messageId == Iap2MessageIds.MFI_REQUEST_CERTIFICATE || messageId == Iap2MessageIds.MFI_REQUEST_CHALLENGE) {
                bootstrapOutput += BootstrapFrame(messageId, packet.sequence, packet.payload.size)
            }
        }
        writePacket(packet.payload, packet.sequence, CONTROL_ACKNOWLEDGEMENT, packet.sessionId ?: controlSessionId(),
            recordOutput = !(rfcommHudWriteFeedback && hudFirst || rfcommControlFirst))
        // Without socket tickets, MFi results complete via MfiResultFrame after the RFCOMM write.
        if (firstAttempt && !socketWriteFeedback && !needsCompletion && packet.mfi?.resultId == null)
            packet.onWritten?.invoke()
    }

    /** 单调时钟基准（与调用方喂进 feed/advanceTime 的 nowMillis 同源）。 */
    private fun now(): Long = System.nanoTime() / 1_000_000L

    private fun die(reason: String?) {
        if (state == State.DEAD) return
        reportDiscardedMfi("link_ended")
        state = State.DEAD
        endLinkDiagnostics("link_ended")
        outOfOrder.clear()
        zeroAckGapDeadline = null
        markerDeadline = null
        cancelSilentDetect()
        syncDeadline = null
        syncEchoDeadline = null
        retransmitDeadline = null
        stalledWindowDeadline = null
        pendingStart = null
        socketWrites.clear()
        writeCallbacks.clear()
        resetOutput()
        endHudTrace("link_ended")
        endBootstrapTrace("link_ended")
        pendingEvents.clear()
        sendBacklog.clear()
        pendingReliableAck = false
        lincolnAckDeadline = null
        pendingEvents += Event.Dead(reason)
    }

    private fun appendOutput(bytes: ByteArray): Boolean {
        if (state == State.DEAD) return false
        output.write(bytes)
        outputPacketCount++
        return true
    }

    private class ReceiveBuffer(private val trackWrittenSynAck: Boolean, private val trackFirstIngress: Boolean,
        capacity: Int = MAX_PACKET_BYTES + 8) {
        private class IngressSpan(var endsAt: Long, val writtenSynAck: Long, val receivedAtMillis: Long,
                                  val laneOffset: Long)
        private val bytes = ByteArray(capacity)
        private val ingress = ArrayDeque<IngressSpan>()
        private var head = 0
        private var tail = 0
        var offset = 0L
            private set

        val size: Int get() = tail - head
        val hasPartialInput: Boolean get() = size > 1 || (size == 1 && get(0) == 0xff.toByte())
        val headWrittenSynAck: Long get() = ingress.firstOrNull()?.writtenSynAck ?: 0L
        val headIngressAtMillis: Long? get() = if (trackFirstIngress) ingress.firstOrNull()?.receivedAtMillis else null
        // RFCOMM has one lane, so its local byte offset already is the global offset.
        val headIngressOrder: Long get() = offset + (ingress.firstOrNull()?.laneOffset ?: 0L) + 1L

        var retiredSuffix = 0
        private val candidateHeaders = ArrayDeque<Long>()
        fun noteCommandHeader() {
            if (retiredSuffix > 0) candidateHeaders.addLast(offset + size)
        }
        fun retirePartial() {
            candidateHeaders.clear()
            if (size >= HEADER_BYTES && u8(get(0)) == 0xff && u8(get(1)) == 0x5a) {
                val header = peek(HEADER_BYTES)
                if (checksumValid(header)) {
                    retiredSuffix = (readU16(header, 2) - size).coerceAtLeast(0)
                }
            }
            discard(size)
        }

        // A new RTSP command may start a fresh record or finish a retired, length-delimited one.
        fun consumeRetiredSuffix(): Boolean {
            if (retiredSuffix == 0) return true
            while (candidateHeaders.isNotEmpty()) {
                val skip = (candidateHeaders.first() - offset).toInt()
                if (skip >= retiredSuffix) break
                discard(skip)
                retiredSuffix -= skip
                if (size == 1 || u8(get(1)) == 0x5a) {
                    if (size < HEADER_BYTES) return false
                    val header = peek(HEADER_BYTES)
                    if (readU16(header, 2) >= HEADER_BYTES && checksumValid(header)) {
                        retiredSuffix = 0
                        break
                    }
                }
                candidateHeaders.removeFirst()
            }
            candidateHeaders.clear()
            val skip = minOf(retiredSuffix, size)
            discard(skip)
            retiredSuffix -= skip
            return size > 0
        }

        fun remainingCapacity(): Int {
            compact()
            return bytes.size - tail
        }

        operator fun get(index: Int): Byte = bytes[head + index]

        fun append(
            source: ByteArray,
            offset: Int,
            count: Int,
            writtenSynAck: Long,
            receivedAtMillis: Long,
            ingressBase: Long,
        ) {
            source.copyInto(bytes, tail, offset, offset + count)
            tail += count
            if (trackWrittenSynAck || trackFirstIngress) {
                // Keep the first byte's write snapshot and ingress time for a split packet.
                val synAck = if (trackWrittenSynAck) writtenSynAck else 0L
                val arrival = if (trackFirstIngress) receivedAtMillis else 0L
                val end = this.offset + size
                val laneOffset = ingressBase + offset + count - end
                val previous = ingress.lastOrNull()
                if (previous != null && previous.writtenSynAck == synAck && previous.receivedAtMillis == arrival &&
                    previous.laneOffset == laneOffset) {
                    previous.endsAt = end
                } else ingress.addLast(IngressSpan(end, synAck, arrival, laneOffset))
            }
        }

        fun discard(count: Int) {
            offset += count
            while (ingress.firstOrNull()?.let { it.endsAt <= offset } == true) ingress.removeFirst()
            head += count
            if (head == tail) {
                head = 0
                tail = 0
            }
        }

        fun peek(count: Int): ByteArray = bytes.copyOfRange(head, head + count)

        fun take(count: Int): ByteArray {
            val out = peek(count)
            discard(count)
            return out
        }

        private fun compact() {
            if (head == 0) return
            if (head < tail) bytes.copyInto(bytes, 0, head, tail)
            tail -= head
            head = 0
        }
    }

    companion object {
        internal const val RFCOMM_CONTROL_FRAGMENT_GRACE_MILLIS = 1_000L
        private const val ZERO_ACK_REORDER_MILLIS = 100L

        const val SESSION_CONTROL = 10
        const val SESSION_EA = 11
        const val SESSION_FILE_TRANSFER = 12

        /** 会话描述符里的类型字段：0 = 控制会话（xcertplay/extractor/catplay 一致）。 */
        private const val CONTROL_KIND = 0
        private const val FILE_TRANSFER_KIND = 1
        private val EA_COMPATIBILITY_SESSION = SessionDescriptor(3, 2, 1)
        private const val DEFAULT_CONTROL_VERSION = 2
        private const val FILE_TRANSFER_VERSION = 2

        internal const val SYN_REPLACEMENT = "SYN replacement"
        val MARKER = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
        const val HEADER_BYTES = 9
        private const val MIN_SYNC_PACKET_BYTES = 24
        private const val MAX_PACKET_BYTES = 0xFFFF
        private const val SYNCHRONIZATION_VERSION = 1
        private const val CONTROL_SYNCHRONIZE = 0x80
        private const val CONTROL_ACKNOWLEDGEMENT = 0x40
        private const val CONTROL_EXTENDED_ACKNOWLEDGEMENT = 0x20
        private const val CONTROL_RESET = 0x10
        private const val INITIAL_SEQUENCE = 99
        private const val MARKER_RESEND_MILLIS = 1_000L
        private const val SYNC_RESEND_MILLIS = 500L
        private const val ACK_SLACK = 10

        /** 无对端声明时的 ackTimeout 兜底（同时用作裸 ACK 保活间隔）。 */
        private const val DEFAULT_ACK_TIMEOUT_MILLIS = 1_000
        private const val LINCOLN_BOOTSTRAP_ACK_MILLIS = 100

        private fun sequenceDistance(
            sequence: Int,
            previous: Int,
        ): Int = (sequence - previous) and 0xFF

        private fun nextSequence(sequence: Int): Int = (sequence + 1) and 0xFF

        private fun checksumValid(bytes: ByteArray): Boolean {
            var sum = 0
            bytes.forEach { sum += u8(it) }
            return sum and 0xFF == 0
        }

        private fun readU16(
            bytes: ByteArray,
            offset: Int,
        ): Int = (u8(bytes[offset]) shl 8) or u8(bytes[offset + 1])

        private fun writeU16(
            out: ByteArrayOutputStream,
            value: Int,
        ) {
            out.write(value ushr 8)
            out.write(value)
        }

        private fun u8(byte: Byte): Int = byte.toInt() and 0xFF
    }
}
