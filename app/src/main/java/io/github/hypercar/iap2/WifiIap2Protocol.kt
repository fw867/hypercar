package io.github.hypercar.iap2

import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.NavigationDestinationTarget
import java.io.IOException
import java.security.SecureRandom
import java.util.TimeZone

/** One Wi-Fi link per AirPlay generation. All methods run on the bridge's single worker. */
internal class WifiIap2Protocol(
    private val deviceId: String,
    private val log: (String) -> Unit,
    private val nonce: (Int) -> ByteArray = { size -> ByteArray(size).also(SecureRandom()::nextBytes) },
    private val navigationEnabled: () -> Boolean = { false },
    private val navigationCue: () -> NavigationCue? = { null },
    private val deviceName: String = "HyperCar",
    private val onMediaKey: (Int) -> Unit = {},
    private val nowPlayingProvider: () -> Iap2NowPlaying = { Iap2NowPlaying() },
    private val nowPlayingTrack: () -> Iap2NowPlayingTrack = { nowPlayingProvider().track() },
    onVehicleStatus: (Iap2VehicleStatus) -> Unit = {},
    profileId: String = "",
    private val onPeerSynAccepted: () -> Unit = {},
    onVehicleLocation: (Iap2VehicleLocation?) -> Unit = {},
    onWheelSpeed: (Iap2WheelSpeed?) -> Unit = {},
    private val callStateSource: Iap2CallStateSource? = null,
    callSample: () -> Iap2CallSample = { callStateSource?.snapshot() ?: Iap2CallSample.Unavailable },
    callClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onTransportReady: (Boolean, Long) -> Boolean = { _, _ -> true },
    private val transportCapacity: (Long) -> Int = { 64 },
    private val allowBulkStart: () -> Boolean = { true },
    private val cancelPendingWrite: (Long, Long) -> Unit = { _, _ -> },
    socketWriteFeedback: Boolean = false,
    private val destinationTransportCurrent: (Long) -> Boolean = { true },
    private val navigationConfirmed: ((Long, Long) -> Boolean)? = null,
    private val hudReplayWritten: ((Long, Int, Int) -> Boolean)? = null,
    private val navigationGrant: ((Long, Long) -> Long?)? = null,
    private val hudWriteStarted: (Long, Long) -> Boolean = { _, _ -> false },
    private val callControlEnabled: Boolean = profileId == "bmw_id85",
    private val onCallCommand: (Iap2CallCommand, () -> Boolean) -> Unit = { _, _ -> },
    onCallStateWritten: (Iap2CallState) -> Unit = {},
    confirmedToyotaRoute: Boolean = false,
    deviceUuidProfileId: String = "",
    private val sendTransportIdentifier: Boolean = deviceUuidProfileId == "bmw_id85" && profileId == "bmw_id85",
    private val transportBarrierReached: (Long) -> Boolean = { false },
    bluetoothReceiver: String? = null,
    bluetoothProfiles: (Long) -> Iap2BluetoothProfiles? = { null },
) {
    private data class DestinationFragment(val offset: Long, val controlMessage: Boolean, val deadline: Long)
    private data class HudStopFragment(val offset: Long, val controlMessage: Boolean, val deadline: Long)
    private data class HudWrite(val generation: Long, val ticket: Long, val sourceCurrent: () -> Boolean,
        val replay: HudReplayFrame? = null, val retainFields: (() -> Unit)? = null,
        val laneAuthority: HudLaneAuthority? = null)
    @Volatile private var hudWrite: HudWrite? = null
    @Volatile private var liveWrite: HudWrite? = null
    @Volatile private var holdHudFirstWrite = false
    private var hudStopFragment: HudStopFragment? = null

    private val deviceUuidLink = Iap2DeviceUuid.link(deviceUuidProfileId)
    private val audiMib3 = profileId == "audi_mib3"
    private val bmwId85 = profileId == "bmw_id85"
    private val requireBmwChallengeProof = bmwId85 && deviceUuidProfileId.ifEmpty { profileId } == "bmw_id85"
    private val engine = Iap2LinkEngine(reliableTransport = true, declaredWindow = 32, socketWriteFeedback = socketWriteFeedback)
    private var parser = Iap2Csm.Parser()
    private val media = Iap2MediaSession(log, onMediaKey)
    private val nowPlaying = Iap2NowPlayingSession(nowPlayingProvider, log, initializeArtworkWithEmptyFile = true)
    private val artworkOutput = object : Iap2NowPlayingSession.WifiFiles {
        override fun queueMetadata(metadata: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: () -> Unit): Boolean {
            if (!readyReported) return false
            val generation = outputGeneration
            val accepted = engine.queueBulkControl(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
                true, 0, canStart, onWritten = onWritten, onDiscarded = onDiscarded,
                authorizeFirstWrite = { ticket -> authorizeLiveWrite(generation, ticket, canStart) },
                // Keep text ahead of optional image/navigation work, with the native ingress fence
                // still applied before the first byte reaches the socket.
                ordered = true, firstWriteDeadline = now + 5_000)
            if (accepted) queuedNowPlayingUpdates++
            return accepted
        }

        override fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean {
            if (!readyReported) return false
            val generation = outputGeneration
            return engine.queueArtworkSetup(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
                setup, canStart, { ticket -> authorizeLiveWrite(generation, ticket, canStart) }, onDiscarded, onWritten)
                .also { if (it) queuedNowPlayingUpdates++ }
        }

        override fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)?): Boolean =
            engine.sendFileTransfer(bytes, now, onWritten)

        override fun queueData(bytes: ByteArray, canStart: () -> Boolean, onDiscarded: () -> Unit,
            onWritten: ((Long) -> Unit)?): Boolean {
            val generation = outputGeneration
            return engine.queueArtworkData(bytes, canStart, { ticket -> authorizeLiveWrite(generation, ticket, canStart) },
                onDiscarded, onWritten)
        }

        override fun isCurrentTrack(track: Iap2NowPlayingTrack): Boolean = nowPlayingTrack() == track
    }
    private val vehicle = Iap2VehicleStatusSession(onVehicleStatus, log)
    private val location = Iap2VehicleLocationSession(onVehicleLocation, onWheelSpeed)
    private var identification: Iap2Messages.Identification? = null
    private val deferredIdentifications = ArrayDeque<Iap2Messages.Identification>()
    private var awaitingPostAuthIdentification = false
    private var identificationRequestSequence: Int? = null
    private var pendingControlAcknowledgement: Int? = null
    private var destinationReceiveEnabled = true // Preserve peers that never declare a receive list.
    private var destinationFragment: DestinationFragment? = null
    private var authenticated = false
    private val hudReplayHistory = HudReplayHistory()
    private val receiverTripCache = if (profileId in setOf("bmw_id85", "bmw_id6", "bmw_id9"))
        RouteGuidanceSession.ReceiverTripCache() else null
    private var navigation = RouteGuidanceSession(hudReplayHistory, receiverTripCache, requiresTripMetadata = bmwId85, log = log)
    private val destination = Iap2DestinationSession(log) { destinationTransportCurrent(outputGeneration) }
    private val subscriptions = Iap2StatusSubscriptions(log = log, deviceName = deviceName,
        callState = callSample, observeCalls = { callStateSource?.setSubscribed(it) }, wifi = true, clock = callClock,
        detailedCalls = callControlEnabled, onWifiCallWritten = onCallStateWritten,
        toyotaWildlander = profileId == io.github.hypercar.headunit.HeadUnitProfiles.TOYOTA_WILDLANDER_ID,
        confirmedToyotaRoute = confirmedToyotaRoute,
        bluetoothReceiver = bluetoothReceiver.takeIf { requireBmwChallengeProof },
        bluetoothProfiles = bluetoothProfiles,
        requireConfirmedBluetoothProfiles = requireBmwChallengeProof)
    val bluetoothProfileSamplingGeneration get() = subscriptions.bluetoothProfileSamplingGeneration
    private var started = false
    private var phase = "LINK"
    private var deadline = 0L
    private var nextWaitLog = 0L
    private var retriedCertificate = false
    private var tracedFrames = 0
    private var receivedFrames = 0L
    private var sentFrames = 0L
    private var lastRx = "none"
    private var lastTx = "none"
    private var lastReceivedMessage: Int? = null
    private var lastQueuedMessage: Int? = null
    private var receivedNowPlayingStarts = 0L
    private var queuedNowPlayingUpdates = 0L
    private var locationFrames = 0L
    private var challengeSequence: Int? = null
    private var challengeAckWatermark: Int? = null
    private var challengeWritten = false
    private var challengeResponsePendingWrite: ByteArray? = null
    private data class Mfi3Observation(val certificateBody: ByteArray, val challenge: ByteArray)
    private var mfi3Observation: Mfi3Observation? = null
    private var challengeResponseReceived = false
    private var screenSetupSeen = false
    private var startupDetectTaken = false
    private var peerSynSeen = false
    private val challengeDiagnostic: String get() =
        "aa02_seq=${challengeSequence ?: "none"} aa02_ack=${challengeAckWatermark != null} aa03_rx=$challengeResponseReceived"
    val diagnosticSummary: String get() = "phase=$diagnosticPhase pending=${engine.queuedControlPackets} outstanding=${engine.outstandingPackets} " +
        "rx_frames=$receivedFrames tx_frames=$sentFrames $lastRx $lastTx " +
        "${media.diagnosticSummary} rx_5000=$receivedNowPlayingStarts queued_5001=$queuedNowPlayingUpdates " +
        "last_rx_csm=${lastReceivedMessage?.let { "0x${it.toString(16)}" } ?: "none"} " +
        "last_queued_csm=${lastQueuedMessage?.let { "0x${it.toString(16)}" } ?: "none"} " +
        "$challengeDiagnostic; link output/queue only, RTSP acceptance separate"
    private var now = 0L
    private var peerWaitSince: Long? = null
    private var nextPeerWaitLog = 0L
    val diagnosticPhase: String get() = when {
        failed -> "FAILED"
        !started && peerWaitSince?.let { now - it >= 15_000 } == true -> "WAIT_PEER_LONG"
        !started -> "WAIT_PEER"
        phase == "READY" && nativeBarrierObserved -> "READY_TRANSPORT"
        phase == "READY" && readyReported -> "READY_BARRIER_QUEUED"
        phase == "READY" -> "READY_PENDING"
        else -> phase
    }
    private val seen = mutableSetOf<Int>()
    private val unknown = mutableSetOf<Int>()
    val ready: Boolean get() = phase == "READY" && !failed && (readyReported || engine.queuedControlPackets == 0)
    private var readyReported = false
    private var nativeBarrierObserved = false
    @Volatile private var callCommandGeneration: Long? = null
    @Volatile var outputGeneration = 0L
        private set
    @Volatile var destinationTarget: NavigationDestinationTarget? = null
        private set
    var failed = false
        private set

    init {
        engine.withdrawSocketWrite = { cancelPendingWrite(outputGeneration, it) }
        engine.hudLog = log
        engine.deferInitialDetectEcho = audiMib3
        engine.onPeerAcknowledgement = { ack, lastSent ->
            val sequence = challengeSequence
            if (sequence != null && phase == "CHALLENGE") {
                // Accept only cumulative ACKs that cover AA02 without acknowledging unsent bytes.
                val distanceToLastSent = (lastSent - sequence) and 255
                val distanceToAck = (ack - sequence) and 255
                val previous = challengeAckWatermark
                if (distanceToLastSent < 128 && distanceToAck <= distanceToLastSent &&
                    (previous == null || distanceToAck > ((previous - sequence) and 255))) {
                    challengeAckWatermark = ack
                    if (previous == null) log("AUTH AA02 cumulative ACK seq=$sequence peer_ack=$ack")
                }
            }
        }
        engine.onDetectionRetiring = {
            callCommandGeneration = null
            // Native DETECT admission already fences first writes. Carry over optional
            // fields if the status started before DETECT retired its completion ticket.
            hudWrite?.let { pending ->
                pending.retainFields?.let { retain ->
                    if (hudWriteStarted(pending.generation, pending.ticket)) retain()
                }
            }
            onTransportReady(false, outputGeneration)
        }
        engine.onDetectionRestart = {
            outputGeneration++
            hudWrite = null
            liveWrite = null
            readyReported = false
            nativeBarrierObserved = false
            destinationTarget = null
            destination.reset()
            if (challengeSequence != null) log("AUTH LINK reset $challengeDiagnostic")
            challengeSequence = null
            challengeAckWatermark = null
            challengeWritten = false
            challengeResponsePendingWrite = null
            mfi3Observation = null
            challengeResponseReceived = false
            log("LINK DETECT restart phase=$phase; reset old CSM/auth/subscriptions, retain AirPlay transport")
            parser = Iap2Csm.Parser()
            media.reset()
            nowPlaying.reset()
            vehicle.reset()
            location.reset()
            locationFrames = 0L
            identification = null
            deferredIdentifications.clear()
            awaitingPostAuthIdentification = false
            identificationRequestSequence = null
            pendingControlAcknowledgement = null
            destinationReceiveEnabled = true
            destinationFragment = null
            hudStopFragment = null
            holdHudFirstWrite = false
            authenticated = false
            subscriptions.reset()
            navigation = RouteGuidanceSession(hudReplayHistory, receiverTripCache, requiresTripMetadata = bmwId85, log = log)
            phase = "LINK"
            deadline = now + 15_000
            nextWaitLog = 0
            retriedCertificate = false
            seen.clear()
            unknown.clear()
        }
        // Metadata only: never log CSM certificate/challenge/signature payloads.
        engine.onFrameReceived = { ctl, seq, ack, session, size -> trace("RX", ctl, seq, ack, session, size) }
        engine.onFrameSent = { ctl, seq, ack, session, size -> trace("TX", ctl, seq, ack, session, size) }
        engine.onPeerSynchronizationAdopted = { sync ->
            deviceUuidLink?.connect()
            peerSynSeen = true
            if (audiMib3) onPeerSynAccepted()
            log("LINK sessions=${sync.sessions.joinToString { "${it.id}/${it.kind}/${it.version}" }} peerWindow=${sync.maxOutgoing} localWindow=32 maxLength=${sync.maxLength} retry=${sync.retransmissionTimeoutMillis} maxRetries=${sync.maxRetransmissions} ack=${sync.acknowledgementTimeoutMillis} maxCumAck=${sync.maxAcknowledgements}")
        }
    }

    fun screenSetupAccepted() {
        if (!audiMib3 || screenSetupSeen) return
        screenSetupSeen = true
        if (peerSynSeen) log("LINK startup DETECT skipped: peer SYN already accepted")
    }

    fun takeStartupDetect(): Boolean {
        if (!screenSetupSeen || startupDetectTaken || peerSynSeen || engine.hasPartialInput || failed) return false
        startupDetectTaken = true
        return true
    }

    fun takeHudOutput() = engine.takeHudOutput()
    fun takeSocketWrites() = engine.takeSocketWrites()
    val awaitingTrackedWrite get() = (requireBmwChallengeProof && phase == "CHALLENGE" && !challengeWritten) ||
        vehicle.awaitingStartWrite || nowPlaying.awaitingFileWrite
    fun socketWriteFinished(ticket: Long, writtenAt: Long?, sourceRevoked: Boolean = false) {
        if (hudWrite?.ticket == ticket) hudWrite = null
        if (liveWrite?.ticket == ticket) liveWrite = null
        engine.socketWriteFinished(ticket, writtenAt, sourceRevoked)
    }

    fun canStartHudWrite(generation: Long, ticket: Long): Boolean =
        !holdHudFirstWrite && hudWrite?.takeIf { it.generation == generation && it.ticket == ticket && generation == outputGeneration }
            ?.sourceCurrent?.invoke() == true && !holdHudFirstWrite

    fun hudReplay(generation: Long, ticket: Long): HudReplayFrame? =
        hudWrite?.takeIf { it.generation == generation && it.ticket == ticket }?.replay

    fun hudLaneAuthority(generation: Long, ticket: Long): HudLaneAuthority? =
        hudWrite?.takeIf { it.generation == generation && it.ticket == ticket }?.laneAuthority

    fun needsLiveWrite(generation: Long, ticket: Long): Boolean =
        liveWrite?.let { it.generation == generation && it.ticket == ticket } == true

    fun canStartLiveWrite(generation: Long, ticket: Long): Boolean =
        liveWrite?.takeIf { it.generation == generation && it.ticket == ticket && generation == outputGeneration }
            ?.sourceCurrent?.invoke() == true

    private fun authorizeLiveWrite(generation: Long, ticket: Long, current: () -> Boolean): Boolean =
        current().also { if (it) liveWrite = HudWrite(generation, ticket, current) }

    /** The native writer adds its FIFO readiness barrier after these authentication frames. */
    fun outputEnqueued() {
        if (ready && !readyReported) {
            // The just-enqueued authentication frames may have filled the native queue.
            readyReported = onTransportReady(true, outputGeneration)
            if (readyReported) {
                if (callControlEnabled) callCommandGeneration = outputGeneration
                updateDestinationTarget()
            }
        }
        observeTransportBarrier()
    }

    // Keep the last observed completion for the final diagnostic after Rust retires the writer.
    fun observeTransportBarrier() {
        if (readyReported && !nativeBarrierObserved) nativeBarrierObserved = transportBarrierReached(outputGeneration)
    }

    fun end() {
        deviceUuidLink?.close()
        challengeResponsePendingWrite = null
        mfi3Observation = null
        callCommandGeneration = null
        revokeDestinationTransport()
        deferredIdentifications.clear()
        subscriptions.reset()
        location.reset()
        engine.endHudTrace("transport_ended")
    }

    fun revokeDestinationTransport() {
        destination.retireTransport()
        destinationTarget = null
    }

    fun feed(bytes: ByteArray, nowMillis: Long, writtenSynAck: Long = 0): ByteArray {
        ingest(bytes, nowMillis, writtenSynAck)
        return advance(nowMillis)
    }

    fun ingest(bytes: ByteArray, nowMillis: Long, writtenSynAck: Long = 0) {
        if (failed || bytes.isEmpty()) return
        now = nowMillis
        if (!started) {
            started = true
            deadline = now + 15_000
            engine.start(now, passive = true)
            log("LINK peer bytes=${bytes.size}; " +
                if (audiMib3) "parse immediately; startup DETECT gated on screen SETUP" else "reply DETECT, await peer SYN")
        }
        engine.feed(bytes, now, writtenSynAck)
        processInbound()
    }

    fun retryDeadlineReached(nowMillis: Long) = engine.retryDeadlineReached(nowMillis)
    val hasWrittenDestinationOffer get() = destination.hasWrittenOffer

    fun advance(
        nowMillis: Long, allowRetryExpiry: Boolean = true, allowDestinationConfirmation: Boolean = true,
    ): ByteArray {
        if (failed) return ByteArray(0)
        now = nowMillis
        media.diagnosticsTick()
        location.expire(now)
        if (!started) {
            if (peerWaitSince == null) peerWaitSince = now
            if (now >= nextPeerWaitLog) {
                log("WAIT_PEER elapsed=${now - peerWaitSince!!}ms; no Wi-Fi iAP2 peer bytes; media session remains independent")
                nextPeerWaitLog = now + 10_000
            }
            return ByteArray(0)
        }
        engine.advanceTime(now, allowRetryExpiry)
        processInbound()
        if (phase == "CHALLENGE" && challengeWritten && now <= deadline)
            challengeResponsePendingWrite?.let(::acceptChallengeResponse)
        if (phase == "POST_AUTH" && !failed) finishAuthentication()
        val enabled = phase == "READY" && navigationEnabled()
        val cue = if (enabled) navigationCue() else null
        refreshDestination(cue, enabled)
        if (phase in listOf("CERTIFICATE", "CHALLENGE") && !failed && now >= nextWaitLog) {
            log("WAIT phase=$phase remaining=${(deadline-now).coerceAtLeast(0)}ms pending=${engine.queuedControlPackets} outstanding=${engine.outstandingPackets}; RTSP write/200 does not prove peer link acceptance")
            nextWaitLog = now + 2_000
        }
        if (started && phase != "READY" && now > deadline) fail("phase=$phase timeout")
        // Release queued greetings before deciding whether an early subscription can reply.
        if (phase == "READY" && !readyReported && !failed && engine.hasNonBulkControl) {
            engine.flushBulkControl(now, transportCapacity(outputGeneration), allowBulkStart(), reserveForNewBulk = 2)
        }
        if (phase == "READY" && !failed && !engine.hasNonBulkControl &&
            (engine.zeroRetryAndAckMode || engine.outstandingPackets < 8)) {
            subscriptions.drain(now, bluetoothReady = readyReported).forEach {
                val guarded = subscriptions.guardWifiReply(it)
                if (guarded != null) queueBulkControl(guarded, ordered = it.messageId != Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE)
                else send(it.messageId, it.body)
            }
            val limit = (engine.peerSynchronization?.maxLength ?: 0xffff) - Iap2LinkEngine.HEADER_BYTES - 1
            nowPlaying.poll(now, limit, engine.fileTransferSession != null, wifi = artworkOutput)
        }
        if (readyReported && !failed) {
            refreshDestination(cue, enabled)
            navigation.refreshLaneSource(enabled, cue)
            cancelStaleOutput()
            vehicle.offerStop()?.let(::queueBulkControl)
            if (engine.canQueueOptionalControl) {
                if (!holdHudFirstWrite) {
                    val generation = outputGeneration
                    navigation.queuedUpdates(now, enabled, cue, liveCue = {
                        val current = navigationEnabled()
                        current to if (current) navigationCue() else null
                    }, receiverConfirmed = navigationConfirmed?.let { confirmed ->
                        { route -> outputGeneration == generation && confirmed(generation, route) }
                    }, replayWritten = hudReplayWritten, laneGrant = navigationGrant?.let { grant ->
                        { route -> if (outputGeneration == generation) grant(generation, route) else null }
                    }).forEach(::queueBulkControl)
                }
                destination.offer { destinationFragment == null }?.let(::queueBulkControl)
            }
        }
        // A100 is part of the greeting FIFO, ahead of language/name/time, even before READY is published.
        if (phase == "READY" && !failed) {
            engine.flushBulkControl(now, transportCapacity(outputGeneration), allowBulkStart(), reserveForNewBulk = 2,
                allowHudStart = !holdHudFirstWrite)
        }
        if (!failed && allowDestinationConfirmation && destinationFragment == null) destination.confirmWrittenOffer()
        return engine.takeOutput()
    }

    private fun processInbound() {
        if (phase == "LINK" && engine.state == Iap2LinkEngine.State.NORMAL) {
            // xiap2 0x6b530 selects the opening CSM from the accepted control session version.
            if (engine.controlSessionVersion == 1) requestCertificate() else requestIdentification()
        }
        var event = engine.pollEvent()
        if (event != null) {
            val enabled = phase == "READY" && navigationEnabled()
            refreshDestination(if (enabled) navigationCue() else null, enabled)
        }
        while (event != null) {
            when (event) {
                is Iap2LinkEngine.Event.Control -> handleControl(event)
                is Iap2LinkEngine.Event.FileTransfer -> nowPlaying.fileResponse(event.bytes, now)
                is Iap2LinkEngine.Event.Dead -> fail(event.reason ?: "link closed")
            }
            event = engine.pollEvent()
        }
        updateDestinationFragment()
        updateHudStopFragment()
    }

    private fun handleControl(event: Iap2LinkEngine.Event.Control) {
        val previousOffset = parser.pendingFrameOffset
        val previousAcknowledgement = pendingControlAcknowledgement
        parser.offerWithOffsets(event.bytes) { frame, offset ->
            // Correlate a split frame with the ACK that accompanied its first fragment.
            val acknowledgement = if (offset == previousOffset) previousAcknowledgement else event.precedingPeerAcknowledgement
            handle(frame, acknowledgement)
        }
        pendingControlAcknowledgement = parser.pendingFrameOffset?.let { offset ->
            if (offset == previousOffset) previousAcknowledgement else event.precedingPeerAcknowledgement
        }
    }

    private fun updateDestinationFragment() {
        if (!readyReported || !destination.isSubscribed) {
            destinationFragment = null
            return
        }
        val controlOffset = parser.pendingFrameOffset?.takeIf {
            parser.pendingMayBe(0x10da) || parser.pendingMayBe(0x10dc) || parser.pendingMayBe(0x1d01)
        }
        val offset = controlOffset ?: engine.partialControlInputOffset
        val controlMessage = controlOffset != null
        val previous = destinationFragment
        if (offset == null) {
            destinationFragment = null
        } else if (previous == null || previous.offset != offset || previous.controlMessage != controlMessage) {
            // Revoke an unwritten 10DB before the bridge releases this ingress ticket.
            destinationFragment = DestinationFragment(offset, controlMessage, now + 1_000)
            cancelStaleOutput()
        } else if (now >= previous.deadline) {
            // A stalled withdrawal must never release the old subscription on timeout.
            destination.unsubscribe(::cancelStaleOutput)
            destinationFragment = null
            log("DESTINATION: incomplete control message timed out; waiting for a new subscription")
        }
    }

    private fun updateHudStopFragment() {
        val csm = parser.pendingFrameOffset?.takeIf { parser.pendingMayBe(0x5203) }
        val offset = if (readyReported) csm ?: engine.partialControlInputOffset else null
        val previous = hudStopFragment
        hudStopFragment = when {
            offset == null -> null
            previous?.offset == offset && previous.controlMessage == (csm != null) -> previous
            else -> HudStopFragment(offset, csm != null, now + 1_000)
        }
        val hold = hudStopFragment?.let { now < it.deadline } == true
        if (hold && !holdHudFirstWrite) {
            holdHudFirstWrite = true
            // Withdraw unstarted HUD so it cannot sit ahead of necessary control replies.
            engine.discardUnstartedBulkControl(discardHud = true)
        } else {
            holdHudFirstWrite = hold
        }
    }

    private fun refreshDestination(cue: NavigationCue?, enabled: Boolean) {
        destination.refreshSource(cue?.destinationToShare.takeIf { enabled && destinationReceiveEnabled })
    }

    private fun updateDestinationTarget() {
        destinationTarget = destination.target.takeIf { readyReported && !failed && destinationReceiveEnabled }
    }

    private fun queueBulkControl(message: Iap2QueuedControl, ordered: Boolean = false) {
        val frame = message.frame
        val hud = frame.messageId.takeIf { it in 0x5201..0x5204 } ?: 0
        val generation = outputGeneration
        val authorizeWrite = message.liveSourceAllowsFirstWrite?.let { sourceCurrent ->
            { ticket: Long ->
                sourceCurrent().also { current ->
                    if (current) {
                        if (hud != 0) hudWrite = HudWrite(generation, ticket, sourceCurrent, message.hudReplay,
                            message.retainHudFieldsOnRetirement, message.hudLaneAuthority)
                        else liveWrite = HudWrite(generation, ticket, sourceCurrent)
                    }
                }
            }
        } ?: message.authorizeFirstWrite?.let { authorize ->
            { ticket: Long -> authorize { cancelPendingWrite(generation, ticket) } }
        }
        if (!engine.queueBulkControl(Iap2Csm.encode(frame.messageId, frame.body), true, hud,
                message.canStart, message.commitStart, message.onWritten, message.onDiscarded, authorizeWrite, ordered,
                message.onFinalSequenceAssigned, firstWriteDeadline = message.firstWriteDeadline)) {
            fail("link refused optional CSM id=0x${frame.messageId.toString(16)}")
        }
    }

    private fun cancelStaleOutput() {
        engine.discardUnstartedBulkControl()
    }

    private fun handle(frame: Iap2Csm.Frame, acknowledgement: Int?) {
        if (failed) return
        val id = frame.messageId
        lastReceivedMessage = id
        if (callControlEnabled && Iap2CallCommand.handles(id)) {
            val generation = callCommandGeneration
            val command = if (generation != null) Iap2CallCommand.parse(id, frame.body) else null
            if (command != null && generation != null) {
                onCallCommand(command) {
                    callCommandGeneration == generation && destinationTransportCurrent(generation)
                }
            }
            if (seen.add(id)) log("CALL-CONTROL: id=0x${id.toString(16)} dispatch=${command != null}")
            return
        }
        if (id == Iap2MessageIds.START_NOW_PLAYING_UPDATES) receivedNowPlayingStarts++
        if (id == Iap2MessageIds.VEHICLE_STATUS_UPDATE) {
            if (phase == "READY") vehicle.receive(frame.body, acknowledgement)
            return
        }
        if (id == Iap2MessageIds.LOCATION_INFORMATION) {
            if (phase == "READY") {
                val wasFixed = location.hasFix
                val hadWheelSpeed = location.wheelSpeed != null
                location.receive(frame.body, now)
                locationFrames++
                val wheelSpeed = location.wheelSpeed
                if (locationFrames <= 3 || locationFrames % 60 == 0L || location.hasFix != wasFixed ||
                    (wheelSpeed != null) != hadWheelSpeed) {
                    log("GPS: RX id=0xfffb count=$locationFrames bytes=${frame.body.size} fixValid=${location.hasFix} wheelSpeedValid=${wheelSpeed != null} wheelSpeedMps=${wheelSpeed?.metersPerSecond ?: "unknown"}")
                }
            }
            return
        }
        if (media.handle(frame)) return
        if (nowPlaying.handle(frame)) {
            cancelStaleOutput()
            return
        }
        if (subscriptions.handle(frame)) {
            if (id == 0xae00 || id == 0xae02 || id == 0x4157 || id == 0x4159 || id == Iap2MessageIds.START_CALL_STATE_UPDATES ||
                id == Iap2MessageIds.STOP_CALL_STATE_UPDATES || id == Iap2MessageIds.STOP_BLUETOOTH_CONNECTION_UPDATES) {
                cancelStaleOutput()
            }
            if (phase != "READY") log("DEFER phase=$phase id=0x${id.toString(16)} until identification and authentication complete")
            return
        }
        if (id == 0x10da && !destinationReceiveEnabled) return
        // Record subscription changes and revoke a pending first write before logging the input.
        val handled = navigation.handle(frame, ::cancelStaleOutput) || destination.handle(frame, ::cancelStaleOutput)
        if (phase != "READY" || seen.add(id)) log("RX phase=$phase id=0x${id.toString(16)} body=${frame.body.size}B")
        if (handled) return
        when (id) {
            0x1d01 -> when (phase) {
                "IDENTIFICATION", "READY" -> acceptIdentification(frame.body, acknowledgement)
                "CERTIFICATE", "CHALLENGE", "POST_AUTH" -> deferIdentification(frame.body)
            }
            0xaa06 -> if (phase == "CERTIFICATE" && !retriedCertificate) {
                retriedCertificate = true
                send(0xaa00)
            }
            0xaa01 -> if (phase == "CERTIFICATE") {
                val certificate = Iap2Csm.nonEmptyParameter(frame.body, 0)
                if (certificate == null) {
                    fail("empty certificate")
                    return
                }
                val certificateParamBytes = certificate.value.size + Iap2Csm.PARAM_HEADER_BYTES
                val challengeSize = mfiChallengeLengthForCertificateParam(certificateParamBytes)
                phase = "CHALLENGE"
                deadline = now + 10_000
                nextWaitLog = now + 2_000
                val challenge = nonce(challengeSize)
                require(challenge.size == challengeSize)
                if (requireBmwChallengeProof && challengeSize == 32)
                    mfi3Observation = Mfi3Observation(frame.body, challenge)
                log("AUTH AA02 selected certificateParamBytes=$certificateParamBytes challengeBytes=$challengeSize")
                send(0xaa02, Iap2Csm.param(0, challenge))
            }
            0xaa03 -> if (phase == "CHALLENGE") {
                challengeResponseReceived = true
                log("AUTH AA03 received $challengeDiagnostic")
                if (requireBmwChallengeProof && !responseAcknowledgesChallenge(acknowledgement)) {
                    log("AUTH AA03 ignored without AA02 acknowledgement on its first fragment")
                    return
                }
                if (!Iap2Csm.hasNonEmptyParameter(frame.body, 0)) {
                    fail("invalid challenge response parameter")
                    return
                }
                if (requireBmwChallengeProof && !challengeWritten) challengeResponsePendingWrite = frame.body
                else acceptChallengeResponse(frame.body)
            }
            0xaa04, 0x1d03 -> fail("peer rejected id=0x${id.toString(16)}")
            // Unknown payloads still receive the link ACK.
            else -> if (unknown.add(id)) log("ACK-only id=0x${id.toString(16)} body=${frame.body.size}B")
        }
    }

    private fun responseAcknowledgesChallenge(acknowledgement: Int?): Boolean {
        val sequence = challengeSequence ?: return false
        val watermark = challengeAckWatermark ?: return false
        return acknowledgement != null && ((acknowledgement - sequence) and 255) <= ((watermark - sequence) and 255)
    }

    private fun acceptChallengeResponse(body: ByteArray) {
        challengeResponsePendingWrite = null
        mfi3Observation?.let { observeMfi3(it, body) }
        mfi3Observation = null
        send(0xaa05)
        if (failed) return
        authenticated = true
        // A 1D01 already in this ingress batch cannot answer a 1D00 we have yet to send.
        phase = "POST_AUTH"
    }

    private fun observeMfi3(observation: Mfi3Observation, body: ByteArray) {
        // Collect only the verification outcome until the WLAN certificate and signature are confirmed in-car.
        val key = try {
            Mfi3AccessoryVerifier.verifyCertificate(observation.certificateBody)
        } catch (_: IOException) {
            log("AUTH MFi3 observation=certificate_rejected")
            return
        }
        val result = try {
            Mfi3AccessoryVerifier.verifyResponse(key, observation.challenge, body)
            "verified"
        } catch (_: IOException) {
            "signature_rejected"
        }
        log("AUTH MFi3 observation=$result")
    }

    private fun requestIdentification(postAuth: Boolean = false) {
        awaitingPostAuthIdentification = postAuth
        identificationRequestSequence = null
        phase = "IDENTIFICATION"
        deadline = now + 15_000
        send(0x1d00)
    }

    private fun deferIdentification(body: ByteArray) {
        val peer = Iap2Messages.parseIdentification(body)
        if (body.isEmpty() || !peer.validMessageLists) return
        if (deferredIdentifications.size >= 64) {
            fail("too many identification updates during authentication")
            return
        }
        deferredIdentifications.addLast(peer)
        // With the initial identification in place, admit subscriptions in ingress order.
        // Their replies still wait for authentication and the READY barrier.
        if (identification != null) declareBluetoothUpdateSupport(peer)
        // A withdrawal blocks early requests immediately. A declaration can restore support after its ACK.
        if (peer.navigationReceiveIds?.contains(0x10db) == false) declareDestinationReceiveSupport(peer)
    }

    private fun finishAuthentication() {
        val needsIdentification = identification == null
        while (deferredIdentifications.isNotEmpty() && !failed) {
            val peer = deferredIdentifications.removeFirst()
            send(0x1d02)
            if (!failed && !needsIdentification) applyIdentification(peer)
        }
        if (failed) return
        if (needsIdentification) requestIdentification(postAuth = true) else enterReady()
    }

    private fun requestCertificate(serialSupported: Boolean = false) {
        phase = "CERTIFICATE"
        deadline = now + 10_000
        nextWaitLog = now + 2_000
        // Box firmware 0x60a74/0x634b8 checks AA06 support before adding an empty parameter 0.
        val request = when {
            serialSupported -> "serial-first (peer declares AA06)"
            identification == null -> "direct (control version 1)"
            else -> "direct (AA06 not declared)"
        }
        log("AUTH certificate request=$request")
        if (serialSupported) send(0xaa00, Iap2Csm.param(0, ByteArray(0))) else send(0xaa00)
    }

    private fun acceptIdentification(body: ByteArray, acknowledgement: Int?) {
        val peer = Iap2Messages.parseIdentification(body)
        val requestAcknowledged = identificationRequestSequence?.let { request ->
            acknowledgement != null && ((acknowledgement - request) and 255) < 128
        } == true
        if (awaitingPostAuthIdentification && !requestAcknowledged) {
            // A late, unsolicited update still deserves a reply, without finishing the requested exchange.
            if (body.isNotEmpty() && peer.validMessageLists) {
                if (peer.navigationReceiveIds?.contains(0x10db) == false) declareDestinationReceiveSupport(peer)
                send(0x1d02)
            }
            return
        }
        if (phase == "READY" && !peer.completeIdentification) {
            if (unknown.add(Iap2MessageIds.IDENTIFICATION_INFORMATION)) {
                log("RX ignored truncated identification update in READY")
            }
            return
        }
        if (bmwId85 && !peer.validMessageLists) {
            log("RX ignored invalid BMW identification lists in $phase")
            return
        }
        if (engine.controlSessionVersion == 1 && !peer.completeIdentification) {
            fail("invalid identification parameters")
            return
        }
        send(0x1d02)
        if (failed) return
        awaitingPostAuthIdentification = false
        identificationRequestSequence = null
        declareBluetoothUpdateSupport(peer)
        val previouslyRequestedIdentifier = identification?.requestsTransportIdentifier == true
        applyIdentification(peer)
        when {
            phase == "READY" -> {
                if (!previouslyRequestedIdentifier) sendDeclaredTransportIdentifier(peer)
                subscribeVehicle(peer)
                subscribeLocation(peer)
            }
            authenticated -> enterReady()
            else -> requestCertificate(peer.declaresSend(0xaa06) == true)
        }
    }

    private fun applyIdentification(peer: Iap2Messages.Identification) {
        identification = peer
        navigation.declareReceiveSupport(peer)
        declareDestinationReceiveSupport(peer)
        subscriptions.identifyLibraryPeer(peer)
        cancelStaleOutput()
        updateDestinationTarget()
        subscriptions.identify(peer.model, peer.manufacturer)
        media.identify(peer.hidComponents)
    }

    private fun declareBluetoothUpdateSupport(peer: Iap2Messages.Identification) {
        subscriptions.declareBluetoothUpdateSupport(
            peer.validMessageLists && peer.declaresReceive(Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE) == true,
            peer.bluetoothComponents.takeIf { peer.consistentIdentityFields }.orEmpty(),
        )
    }

    private fun declareDestinationReceiveSupport(peer: Iap2Messages.Identification) {
        val supported = peer.navigationReceiveIds?.contains(0x10db) ?: return
        if (destinationReceiveEnabled && !supported) destination.reset()
        destinationReceiveEnabled = supported
    }

    private fun enterReady() {
        phase = "READY"
        log("READY challenge response received and identification accepted; compatibility result only, certificate/signature not verified")
        greetings()
        media.authenticated()
        nowPlaying.authenticated()
        subscriptions.authenticated()
        identification?.let(::subscribeLocation)
    }

    private fun greetings() {
        val zone = TimeZone.getDefault()
        send(Iap2MessageIds.DEVICE_UUID_UPDATE, Iap2DeviceUuid.greetingParameters(deviceUuidLink, "wifi", log))
        // The hotspot is already connected when Wi-Fi iAP2 starts. Credential requests use Bluetooth.
        identification?.let(::subscribeVehicle)
        send(0x4e0a, Iap2Csm.string(0, "zh"))
        identification?.let(::sendDeclaredTransportIdentifier)
        send(0x4e09, Iap2Csm.string(0, deviceName))
        log("device name=$deviceName")
        send(0x4e0b, Iap2Messages.deviceTime(System.currentTimeMillis() / 1000, zone.getOffset(System.currentTimeMillis()) / 60_000, 0))
    }

    private fun sendDeclaredTransportIdentifier(peer: Iap2Messages.Identification) {
        if (sendTransportIdentifier && peer.requestsTransportIdentifier) {
            send(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Messages.deviceTransportIdentifier(deviceId))
        }
    }

    private fun subscribeVehicle(peer: Iap2Messages.Identification) {
        if (failed) return
        val start = vehicle.subscribe(peer)
        cancelStaleOutput()
        if (start != null) queueBulkControl(start, ordered = true)
    }

    private fun subscribeLocation(peer: Iap2Messages.Identification) {
        if (!failed) location.subscribe(peer).forEach { send(it.messageId, it.body) }
    }

    private fun send(id: Int, vararg parts: ByteArray) {
        if (failed) return
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        val frame = Iap2Csm.encode(id, body)
        val limit = (engine.peerSynchronization?.maxLength ?: 0xffff) - Iap2LinkEngine.HEADER_BYTES - 1
        if (limit <= 0) { fail("invalid negotiated payload limit"); return }
        var offset = 0
        while (offset < frame.size && !failed) {
            val end = minOf(frame.size, offset + limit)
            val hudMessageId = if (id == 0x5201 || id == 0x5202 || id == 0x5204) id else 0
            val onSequenceAssigned: ((Int) -> Unit)? = when {
                end != frame.size -> null
                id == 0xaa02 -> { sequence ->
                    challengeSequence = sequence
                    log("AUTH AA02 final_seq=$sequence")
                }
                id == 0x1d00 && awaitingPostAuthIdentification -> { sequence -> identificationRequestSequence = sequence }
                else -> null
            }
            val onWritten: (() -> Unit)? = if (requireBmwChallengeProof && id == 0xaa02 && end == frame.size) {
                { challengeWritten = true }
            } else null
            if (!engine.sendControl(frame.copyOfRange(offset, end), now, hudMessageId = hudMessageId,
                    onSequenceAssigned = onSequenceAssigned, onWritten = onWritten)) {
                fail("link refused id=0x${id.toString(16)}")
            }
            offset = end
        }
        if (!failed) {
            lastQueuedMessage = id
            log("QUEUED phase=$phase id=0x${id.toString(16)} body=${body.size}B pending=${engine.queuedControlPackets} outstanding=${engine.outstandingPackets}")
        }
    }

    private fun trace(direction: String, ctl: Int, seq: Int, ack: Int, session: Int, size: Int) {
        if (direction == "RX") {
            receivedFrames++
            lastRx = "rx_seq=$seq rx_ack=$ack rx_session=$session rx_bytes=$size"
        } else {
            sentFrames++
            lastTx = "tx_seq=$seq tx_ack=$ack tx_session=$session tx_bytes=$size"
        }
        if (tracedFrames++ < 128) log("LINK $direction ctl=0x${ctl.toString(16)} seq=$seq ack=$ack session=$session bytes=$size")
        else if (tracedFrames == 129) log("LINK trace limit reached; terminal summary continues counting all frames")
    }

    private fun fail(reason: String) {
        challengeResponsePendingWrite = null
        mfi3Observation = null
        if (!failed) log("FAILED $reason")
        failed = true
        callCommandGeneration = null
        deferredIdentifications.clear()
        destinationTarget = null
        destination.reset()
        location.reset()
        engine.feedEof()
    }
}
