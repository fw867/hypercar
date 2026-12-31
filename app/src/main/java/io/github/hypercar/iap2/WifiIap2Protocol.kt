package io.github.hypercar.iap2

import io.github.hypercar.core.HudGuidanceStatus
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.NavigationDestinationTarget
import java.io.IOException
import java.security.SecureRandom

private const val MFI_FAILURE_WRITE_TIMEOUT_MILLIS = 750L
private const val PROGRESS_WRITE_MAX_AGE_MS = 250L

/** One Wi-Fi link per AirPlay generation. Only the worker mutates the protocol engine.
 * The UI and late ingress read published diagnostics without entering the engine. */
internal class WifiIap2Protocol(
    private val deviceId: String,
    private val log: (String) -> Unit,
    private val nonce: (Int) -> ByteArray = { size -> ByteArray(size).also(SecureRandom()::nextBytes) },
    private val navigationEnabled: () -> Boolean = { false },
    private val navigationCue: () -> NavigationCue? = { null },
    private val deviceName: String = "HyperCar",
    private val onMediaKey: (Int, Long, () -> Boolean) -> Unit = { _, _, _ -> },
    private val nowPlayingProvider: () -> Iap2NowPlaying = { Iap2NowPlaying() },
    instrumentEvent: (io.github.hypercar.session.InstrumentEvent) -> Unit = {},
    private val nowPlayingArtworkProvider: () -> Iap2NowPlaying = nowPlayingProvider,
    private val onSeek: (Long, Iap2NowPlayingTrack, () -> Boolean) -> Unit = { _, _, _ -> },
    private val nowPlayingTrack: () -> Iap2NowPlayingTrack = { nowPlayingProvider().track() },
    private val nowPlayingStatus: () -> Int = { nowPlayingProvider().status },
    onVehicleStatus: (Iap2VehicleStatus) -> Unit = {},
    private val profileId: String = "",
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
    private val hudReplayWritten: ((Long, Int, Int, Int) -> Boolean)? = null,
    private val navigationGrant: ((Long, Long) -> Long?)? = null,
    private val hudWriteStarted: (Long, Long) -> Boolean = { _, _ -> false },
    private val callControlEnabled: Boolean = profileId == "bmw_id85",
    private val onCallCommand: (Iap2CallCommand, Long, () -> Boolean) -> Unit = { _, _, _ -> },
    onCallStateWritten: (Iap2CallState) -> Unit = {},
    confirmedToyotaRoute: Boolean = false,
    deviceUuidProfileId: String = "",
    private val sendTransportIdentifier: Boolean = deviceUuidProfileId == "bmw_id85" && profileId == "bmw_id85",
    private val transportBarrierReached: (Long) -> Boolean = { false },
    bluetoothReceiver: String? = null,
    bluetoothProfiles: (Long) -> Iap2BluetoothProfiles? = { null },
    phoneLists: Iap2PhoneListSubscription = Iap2PhoneListSubscription(),
    private val verifyAccessory: (ByteArray) -> MfiAccessoryProof = Mfi3AccessoryVerifier::proof,
    communicationsSampler: Iap2CommunicationsSampler? = null,
    private val bluetoothProofTime: () -> Long? = { null },
    private val trackTransportCurrent: (Long) -> Boolean = destinationTransportCurrent,
    bmwTracks: Boolean = false,
) {
    private class ControlPrefixDeadlines {
        private data class Prefix(val offset: Long, val controlMessage: Boolean)
        private val deadlines = mutableMapOf<Prefix, Long>()
        val isEmpty get() = deadlines.isEmpty()

        fun update(linkOffsets: List<Long>, messageOffset: Long?, now: Long): Boolean {
            if (linkOffsets.isEmpty() && messageOffset == null) {
                clear()
                return false
            }
            val current = linkOffsets.mapTo(mutableSetOf()) { Prefix(it, false) }
            messageOffset?.let { current += Prefix(it, true) }
            deadlines.keys.retainAll(current)
            val newPrefixes = current.filterNot(deadlines::containsKey)
            newPrefixes.forEach { deadlines[it] = now + 1_000 }
            return newPrefixes.isNotEmpty()
        }

        fun hasActive(now: Long) = deadlines.values.any { now < it }
        fun hasExpired(now: Long) = deadlines.values.any { now >= it }
        fun clear() = deadlines.clear()
    }
    private data class HudWrite(val generation: Long, val ticket: Long, val sourceCurrent: () -> Boolean,
        val replay: HudReplayFrame? = null, val retainFields: (() -> Unit)? = null,
        val laneAuthority: HudLaneAuthority? = null)
    @Volatile private var hudWrite: HudWrite? = null
    @Volatile private var liveWrite: HudWrite? = null
    @Volatile private var holdHudFirstWrite = false
    private val hudStopFragments = ControlPrefixDeadlines()

    private val deviceUuidLink = Iap2DeviceUuid.link()
    private val audiMib3 = profileId == "audi_mib3"
    private val hft1 = deviceUuidProfileId.ifEmpty { profileId } == HeadUnitProfiles.HONDA_HFT1_ID
    private var hft1Trace: Hft1AuthTrace? = null
    @Volatile private var expiredTrace: Hft1AuthTrace? = null
    @Volatile var hudStatus: HudGuidanceStatus? = null
        private set
    private val bmwId85 = profileId == "bmw_id85"
    // Disabling the handoff report must not weaken queued key validation.
    private val guardBmwTrackKeys = bmwId85 && deviceUuidProfileId == "bmw_id85"
    private val requireBmwChallengeProof = bmwId85 && deviceUuidProfileId.ifEmpty { profileId } == "bmw_id85"
    private val synAckConfirmationLabel = when (deviceUuidProfileId.ifEmpty { profileId }) {
        HeadUnitProfiles.HONDA_HFT1_ID -> "HFT1"
        HeadUnitProfiles.BMW_ID9.id -> "ID9"
        else -> null
    }
    private val engine = Iap2LinkEngine(reliableTransport = true, declaredWindow = 32, socketWriteFeedback = socketWriteFeedback,
        acceptWifiSynAckConfirmation = synAckConfirmationLabel != null,
        id9Wifi = deviceUuidProfileId.ifEmpty { profileId } == HeadUnitProfiles.BMW_ID9.id)
    private var parser = Iap2Csm.Parser()
    private val media = Iap2MediaSession(log, keyWithRegistration = ::forwardMediaKey).also {
        if (bmwTracks && guardBmwTrackKeys) it.observeTrackKeys()
    }
    val trackKeys get() = media.trackKeys?.takeIf { it.generation == outputGeneration }
    private val nowPlaying = Iap2NowPlayingSession(nowPlayingProvider, log, initializeArtworkWithEmptyFile = true,
        requestSeek = { position, track, current ->
            val generation = outputGeneration
            onSeek(position, track) { phase == "READY" && outputGeneration == generation &&
                destinationTransportCurrent(generation) && current() }
        }, artworkSnapshot = nowPlayingArtworkProvider,
        displayCurrent = Iap2NowPlayingSource::displayCurrent,
        onStart = { instrumentEvent(io.github.hypercar.session.InstrumentEvent.WifiStart) },
        onWrittenUpdate = { instrumentEvent(io.github.hypercar.session.InstrumentEvent.WifiWritten) })
    @Volatile private var mediaControlPending = false
    private val artworkOutput = object : Iap2NowPlayingSession.QueuedOutput {
        override fun queueMetadata(metadata: ByteArray, progressOnly: Boolean, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean {
            if (!readyReported || mediaControlPending) return false
            val generation = outputGeneration
            val deadline = now + if (progressOnly) PROGRESS_WRITE_MAX_AGE_MS else 5_000L
            val current = {
                !mediaControlPending && canStart() && (!progressOnly || now < deadline && nowPlayingStatus() == 1)
            }
            val accepted = engine.queueBulkControl(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
                true, 0, current, onWrittenAt = onWritten, onDiscarded = onDiscarded,
                authorizeFirstWrite = { ticket -> authorizeLiveWrite(generation, ticket, current) },
                // Metadata keeps priority over optional work. A sampled clock value expires
                // quickly in both the local and native write queues so it cannot arrive stale.
                ordered = !progressOnly, firstWriteDeadline = deadline)
            if (accepted) queuedNowPlayingUpdates++
            return accepted
        }

        override fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit, onReferenceWritten: (Long) -> Unit): Boolean {
            if (!readyReported || mediaControlPending) return false
            val generation = outputGeneration
            val current = { !mediaControlPending && canStart() }
            return engine.queueArtworkSetup(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
                setup, current, { ticket -> authorizeLiveWrite(generation, ticket, current) }, onDiscarded, onWritten)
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
    private var oobRequestBoundary = Long.MAX_VALUE
    private var pendingControlIngressOrder = 0L
    private var pendingControlAcknowledgement: Int? = null
    private var pendingControlStart = 0L
    private var pendingControlArrival = 0L
    private var pendingCallCommandIngressStart = 0L
    private var destinationReceiveEnabled = true // Preserve peers that never declare a receive list.
    private val destinationFragments = ControlPrefixDeadlines()
    @Volatile var verifiedMfiKey: java.security.PublicKey? = null
        private set
    private var authenticated = false
    private val hudReplayHistory = HudReplayHistory()
    private val receiverTripCache = if (profileId in setOf("bmw_id85", "bmw_id6", "bmw_id9"))
        RouteGuidanceSession.ReceiverTripCache() else null
    private val includeJunctionGeometry = profileId == "audi_mib3"
    private fun newNavigationSession() = RouteGuidanceSession(hudReplayHistory, receiverTripCache, includeJunctionGeometry,
        ccnc = profileId == HeadUnitProfiles.HYUNDAI_CCNC_ID, hft1 = hft1, log = log)
    private var navigation = newNavigationSession()
    private val destination = Iap2DestinationSession(log) { destinationTransportCurrent(outputGeneration) }
    private val subscriptions = Iap2StatusSubscriptions(log = log, deviceName = deviceName,
        callState = callSample, observeCalls = { callStateSource?.setSubscribed(it) }, wifi = true, clock = callClock,
        detailedCalls = callControlEnabled, onWifiCallWritten = onCallStateWritten,
        communicationsSampler = communicationsSampler,
        toyotaWildlander = profileId == io.github.hypercar.headunit.HeadUnitProfiles.TOYOTA_WILDLANDER_ID,
        confirmedToyotaRoute = confirmedToyotaRoute,
        bluetoothReceiver = bluetoothReceiver,
        bluetoothProfiles = { generation ->
            bluetoothProfiles(generation)?.let { sample ->
                if (requireBmwChallengeProof) sample else sample.copy(hfp = false, a2dp = false)
            }
        },
        phoneLists = phoneLists,
        requireConfirmedBluetoothProfiles = requireBmwChallengeProof || bluetoothReceiver != null)
    val bluetoothProfileSamplingGeneration get() = subscriptions.bluetoothProfileSamplingGeneration
    private var started = false
    private var awaitingFreshSyn = false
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
    private data class PendingProof(val verifier: MfiAccessoryProof, val challenge: ByteArray, val submittedAt: Long)
    private var pendingProof: PendingProof? = null
    private data class AuthenticationFailure(val reason: String, val deadline: Long, var written: Boolean = false)
    private var authenticationFailure: AuthenticationFailure? = null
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
    @Volatile private var now = 0L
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
    private val oob = OobPairingDiagnostics("wifi", log)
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
            location.onPeerAcknowledgement(ack, lastSent)
            val sequence = challengeSequence
            if (sequence != null && phase == "CHALLENGE") {
                // Accept only cumulative ACKs that cover AA02 without acknowledging unsent bytes.
                val distanceToLastSent = (lastSent - sequence) and 255
                val distanceToAck = (ack - sequence) and 255
                val previous = challengeAckWatermark
                if (distanceToLastSent < 128 && distanceToAck <= distanceToLastSent &&
                    (previous == null || distanceToAck > ((previous - sequence) and 255))) {
                    challengeAckWatermark = ack
                    if (previous == null) {
                        hft1Trace?.acknowledged(now)
                        log("AUTH AA02 cumulative ACK seq=$sequence peer_ack=$ack")
                    }
                }
            }
        }
        engine.onLinkRetiring = {
            callCommandGeneration = null
            // Invalidate the retired registration before the native barrier is
            // withdrawn. The successor is visible only after onLinkRestart.
            media.reset(trackGeneration = outputGeneration + 1L)
            // Native DETECT admission already fences first writes. Carry over optional
            // fields if the status started before DETECT retired its completion ticket.
            hudWrite?.let { pending ->
                pending.retainFields?.let { retain ->
                    if (hudWriteStarted(pending.generation, pending.ticket)) retain()
                }
            }
            onTransportReady(false, outputGeneration)
        }
        engine.onLinkRestart = { trigger ->
            mediaControlPending = false
            outputGeneration++
            deviceUuidLink.close()
            hudWrite = null
            liveWrite = null
            readyReported = false
            nativeBarrierObserved = false
            destinationTarget = null
            destination.reset()
            if (challengeSequence != null) log("AUTH LINK reset $challengeDiagnostic")
            hft1Trace = null
            expiredTrace = null
            hudStatus = null
            challengeSequence = null
            challengeAckWatermark = null
            challengeWritten = false
            challengeResponsePendingWrite = null
            pendingProof = null
            authenticationFailure = null
            challengeResponseReceived = false
            log("LINK $trigger restart phase=$phase; reset old CSM/auth/subscriptions, retain AirPlay transport")
            parser = Iap2Csm.Parser()
            nowPlaying.reset()
            vehicle.reset()
            location.reset()
            locationFrames = 0L
            identification = null
            deferredIdentifications.clear()
            awaitingPostAuthIdentification = false
            identificationRequestSequence = null
            oobRequestBoundary = Long.MAX_VALUE
            pendingControlIngressOrder = 0L
            pendingControlAcknowledgement = null
            pendingControlStart = 0L
            pendingControlArrival = 0L
            pendingCallCommandIngressStart = 0L
            destinationReceiveEnabled = true
            destinationFragments.clear()
            hudStopFragments.clear()
            holdHudFirstWrite = false
            verifiedMfiKey = null
            authenticated = false
            subscriptions.reset()
            navigation = newNavigationSession()
            phase = "LINK"
            // Replacing an unconfirmed offer must not extend the initial handshake indefinitely.
            awaitingFreshSyn = trigger != Iap2LinkEngine.SYN_REPLACEMENT
            nextWaitLog = 0
            retriedCertificate = false
            seen.clear()
            unknown.clear()
            oob.reset()
        }
        // Metadata only: never log CSM certificate/challenge/signature payloads.
        engine.onLinkDiagnostic = { log("LINK transport=wifi $it") }
        engine.onFrameReceived = { ctl, seq, ack, session, size -> trace("RX", ctl, seq, ack, session, size) }
        engine.onId9SyncReply = { sessions ->
            if (tracedFrames <= 128) log("LINK ID9 SYN|ACK reply_sessions=$sessions")
        }
        engine.onWifiSynAckConfirmation = { detail ->
            if (tracedFrames <= 128) log("LINK $synAckConfirmationLabel final SYN|ACK $detail")
        }
        engine.onFrameSent = { ctl, seq, ack, session, size -> trace("TX", ctl, seq, ack, session, size) }
        engine.onPeerSynchronizationAdopted = { sync ->
            if (awaitingFreshSyn) {
                awaitingFreshSyn = false
                deadline = now + 15_000
            }
            deviceUuidLink.connect()
            peerSynSeen = true
            if (audiMib3) {
                // Ignore a reflected startup DETECT until the first SYN/ACK is confirmed.
                engine.deferInitialDetectEcho = true
                onPeerSynAccepted()
            }
            log("LINK sessions=${sync.sessions.joinToString { "${it.id}/${it.kind}/${it.version}" }} peerWindow=${sync.maxOutgoing} localWindow=32 maxLength=${sync.maxLength} retry=${sync.retransmissionTimeoutMillis} maxRetries=${sync.maxRetransmissions} ack=${sync.acknowledgementTimeoutMillis} maxCumAck=${sync.maxAcknowledgements}")
        }
    }

    fun screenSetupAccepted() {
        if (!audiMib3 || screenSetupSeen) return
        screenSetupSeen = true
        // Once screen SETUP is accepted, peer DETECT is no longer an early probe:
        // echo it so MIB3 proceeds to its SYN. Keeping the defer forever leaves the
        // Wi-Fi iAP2 link at phase=LINK and prevents 0x5000/0x5001 NowPlaying.
        engine.deferInitialDetectEcho = peerSynSeen
        if (peerSynSeen) log("LINK startup DETECT skipped: peer SYN already accepted")
    }

    fun tryQueueStartupDetect(enqueue: () -> Boolean): Boolean {
        if (!screenSetupSeen || startupDetectTaken || peerSynSeen || engine.hasEchoedDetect || engine.hasPartialInput || failed) return false
        startupDetectTaken = enqueue()
        return startupDetectTaken
    }

    fun takeHudOutput() = engine.takeHudOutput()
    fun takeSocketWrites() = engine.takeSocketWrites()
    val awaitingTrackedWrite get() = authenticationFailure != null ||
        (requireBmwChallengeProof && phase == "CHALLENGE" && !challengeWritten) ||
        vehicle.awaitingStartWrite || location.awaitingStartWrite || nowPlaying.awaitingFileWrite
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
        media.reset(trackGeneration = outputGeneration + 1L)
        if (!failed) hudStatus = null
        deviceUuidLink.close()
        challengeResponsePendingWrite = null
        pendingProof = null
        authenticationFailure = null
        callCommandGeneration = null
        revokeDestinationTransport()
        deferredIdentifications.clear()
        oob.reset()
        subscriptions.reset()
        location.reset()
        engine.endHudTrace("transport_ended")
        engine.endLinkDiagnostics("transport_ended")
    }

    fun revokeDestinationTransport() {
        destination.retireTransport()
        destinationTarget = null
    }

    private fun forwardMediaKey(usage: Int, receivedNanos: Long, registrationCurrent: () -> Boolean) {
        val generation = outputGeneration
        val guardedTrack = guardBmwTrackKeys && (usage == 0xb5 || usage == 0xb6)
        onMediaKey(usage, receivedNanos) {
            when {
                usage == ConsumerReport.VOICE_UP -> true
                outputGeneration != generation || !registrationCurrent() -> false
                // A StopHID or descriptor replacement can arrive during the
                // native check without changing the Wi-Fi transport generation.
                guardedTrack -> trackTransportCurrent(generation) && outputGeneration == generation && registrationCurrent()
                else -> destinationTransportCurrent(generation)
            }
        }
    }

    fun feed(bytes: ByteArray, nowMillis: Long, writtenSynAck: Long = 0, eventChannel: Boolean? = null,
        standalone: Boolean = false, replyGeneration: Long = -1L): ByteArray {
        ingest(bytes, nowMillis, writtenSynAck, eventChannel = eventChannel, standalone = standalone,
            replyGeneration = replyGeneration)
        return advance(nowMillis)
    }

    fun observeClosedIngress(bytes: ByteArray, arrival: Long, eventChannel: Boolean, replyGeneration: Long) {
        if (replyGeneration != -1L && replyGeneration != outputGeneration) return
        expiredTrace?.afterTimeout(bytes, arrival, eventChannel)
    }

    val tracingExpiredChallenge get() = expiredTrace != null

    fun ingest(bytes: ByteArray, nowMillis: Long, writtenSynAck: Long = 0, receivedAtMillis: Long = nowMillis,
        eventChannel: Boolean? = null, standalone: Boolean = false, replyGeneration: Long = -1L) {
        // The worker may have applied a rejection or peer reset after this RTSP
        // reply was queued. Ordinary requests and type 130 packets carry no generation.
        if (replyGeneration != -1L && replyGeneration != outputGeneration) return
        if (failed || bytes.isEmpty()) return
        now = nowMillis
        hft1Trace?.received(eventChannel == true, replyGeneration != -1L, receivedAtMillis, now)
        if (!started) {
            started = true
            deadline = now + 15_000
            engine.start(now, passive = true)
            log("LINK peer bytes=${bytes.size}; " +
                if (audiMib3) "parse immediately; startup DETECT gated on screen SETUP" else "reply DETECT, await peer SYN")
        }
        engine.feed(bytes, now, writtenSynAck, receivedAtMillis, eventChannel, standalone)
        if (engine.awaitingOrderedControl && !mediaControlPending) {
            mediaControlPending = true
            nowPlaying.holdQueuedFileData()
            cancelStaleOutput()
        }
        processInbound(receivedAtMillis)
        mediaControlPending = engine.awaitingOrderedControl
    }

    fun transportRejected(nowMillis: Long, tunnelReplaced: Boolean = false) {
        if (failed) return
        now = nowMillis
        started = true
        engine.restartAfterTransportRejection(now, tunnelReplaced)
    }

    fun retryDeadlineReached(nowMillis: Long) = engine.retryDeadlineReached(nowMillis)
    fun handshakeDeadlineReached(nowMillis: Long): Boolean =
        started && !awaitingFreshSyn && authenticationFailure == null && phase != "READY" && nowMillis > deadline
    val hasWrittenDestinationOffer get() = destination.hasWrittenOffer
    fun artworkResponseDeadlineReached(nowMillis: Long) = nowPlaying.responseDeadlineReached(nowMillis)

    fun advance(
        nowMillis: Long, allowRetryExpiry: Boolean = true, allowDestinationConfirmation: Boolean = true,
        allowHandshakeExpiry: Boolean = true, allowArtworkResponseExpiry: Boolean = true,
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
        if (phase == "CHALLENGE" && challengeWritten)
            challengeResponsePendingWrite?.let(::acceptChallengeResponse)
        authenticationFailure?.let { failure ->
            if (failure.written || now >= failure.deadline) {
                fail("${failure.reason}; AA04 write confirmed=${failure.written}")
            }
            return engine.takeOutput()
        }
        if (phase == "POST_AUTH" && !failed) finishAuthentication()
        val enabled = phase == "READY" && navigationEnabled()
        val cue = if (enabled) navigationCue() else null
        refreshDestination(cue, enabled)
        if (phase in listOf("CERTIFICATE", "CHALLENGE") && !failed && now >= nextWaitLog) {
            log("WAIT phase=$phase remaining=${(deadline-now).coerceAtLeast(0)}ms pending=${engine.queuedControlPackets} outstanding=${engine.outstandingPackets}; RTSP write/200 does not prove peer link acceptance")
            nextWaitLog = now + 2_000
        }
        if (allowHandshakeExpiry && handshakeDeadlineReached(now)) fail("phase=$phase timeout", timedOut = true)
        // Release queued greetings before deciding whether an early subscription can reply.
        if (phase == "READY" && !readyReported && !failed && engine.hasNonBulkControl) {
            engine.flushBulkControl(now, transportCapacity(outputGeneration), allowBulkStart(), reserveForNewBulk = 2)
        }
        if (phase == "READY" && !failed && !engine.hasNonBulkControl &&
            (engine.zeroRetryAndAckMode || engine.outstandingPackets < 8)) {
            subscriptions.drain(now, bluetoothReady = readyReported).forEach {
                val guarded = subscriptions.guardWifiReply(it)
                if (guarded != null) queueBulkControl(guarded,
                    ordered = it.messageId != Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE && it.messageId != 0x4171)
                else send(it.messageId, it.body)
            }
            val limit = (engine.peerSynchronization?.maxLength ?: 0xffff) - Iap2LinkEngine.HEADER_BYTES - 1
            nowPlaying.poll(now, limit, engine.fileTransferVersion, output = artworkOutput,
                allowResponseExpiry = allowArtworkResponseExpiry, allowFileData = !mediaControlPending)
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
                    if (hft1 && hudStatus != navigation.hudStatus) hudStatus = navigation.hudStatus
                }
                destination.offer { destinationFragments.isEmpty }?.let(::queueBulkControl)
            }
        }
        // A100 is part of the greeting FIFO, ahead of language/name/time, even before READY is published.
        if (phase == "READY" && !failed) {
            engine.flushBulkControl(now, transportCapacity(outputGeneration), allowBulkStart(), reserveForNewBulk = 2,
                allowHudStart = !holdHudFirstWrite)
        }
        if (!failed && allowDestinationConfirmation && destinationFragments.isEmpty) destination.confirmWrittenOffer()
        return engine.takeOutput()
    }

    private fun processInbound(receivedAtMillis: Long = now) {
        if (phase == "LINK" && engine.state == Iap2LinkEngine.State.NORMAL) {
            if (handshakeDeadlineReached(receivedAtMillis)) {
                fail("phase=LINK acknowledgement arrived after deadline")
                return
            }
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
                is Iap2LinkEngine.Event.FileTransfer -> {
                    if (nowPlaying.fileResponse(event.bytes, now, event.receivedAtMillis)) cancelStaleOutput()
                }
                is Iap2LinkEngine.Event.Dead -> fail(event.reason ?: "link closed")
            }
            event = engine.pollEvent()
        }
        val linkOffsets = engine.partialControlInputOffsets
        updateDestinationFragments(linkOffsets)
        updateHudStopFragments(linkOffsets)
    }

    private fun handleControl(event: Iap2LinkEngine.Event.Control) {
        val previousOffset = parser.pendingFrameOffset
        val previousAcknowledgement = pendingControlAcknowledgement
        val previousStart = pendingControlStart
        val previousArrival = pendingControlArrival
        val previousIngressStart = pendingCallCommandIngressStart
        val previousOrder = pendingControlIngressOrder
        // Arrival order spans both RTSP readers. An earlier tail may have waited in
        // the sequence gap buffer, even when all arrivals have the same timestamp.
        fun ingressOrder(offset: Long): Long = if (offset == previousOffset) {
            minOf(previousOrder, event.ingressOrder)
        } else event.ingressOrder
        fun start(offset: Long): Long = if (offset == previousOffset) previousStart else event.receivedAtMillis
        fun ingressStart(offset: Long): Long = if (offset == previousOffset) {
            minOf(previousIngressStart, event.firstIngressAtMillis)
        } else event.firstIngressAtMillis
        fun completion(offset: Long): Long =
            if (offset == previousOffset) maxOf(previousArrival, event.receivedAtMillis) else event.receivedAtMillis
        parser.offerWithOffsets(event.bytes) { frame, offset ->
            // Correlate a split frame with the ACK that accompanied its first fragment.
            val acknowledgement = if (offset == previousOffset) previousAcknowledgement else event.precedingPeerAcknowledgement
            handle(frame, acknowledgement, completion(offset), start(offset), ingressStart(offset), ingressOrder(offset))
        }
        pendingControlAcknowledgement = parser.pendingFrameOffset?.let { offset ->
            if (offset == previousOffset) previousAcknowledgement else event.precedingPeerAcknowledgement
        }
        pendingControlStart = parser.pendingFrameOffset?.let(::start) ?: 0L
        pendingControlArrival = parser.pendingFrameOffset?.let(::completion) ?: 0L
        pendingCallCommandIngressStart = parser.pendingFrameOffset?.let(::ingressStart) ?: 0L
        pendingControlIngressOrder = parser.pendingFrameOffset?.let(::ingressOrder) ?: 0L
    }

    private fun updateDestinationFragments(linkOffsets: List<Long>) {
        if (!readyReported || !destination.isSubscribed) {
            destinationFragments.clear()
            return
        }
        val controlOffset = parser.pendingFrameOffset?.takeIf {
            parser.pendingMayBe(0x10da) || parser.pendingMayBe(0x10dc) || parser.pendingMayBe(0x1d01)
        }
        val added = destinationFragments.update(linkOffsets, controlOffset, now)
        if (destinationFragments.hasExpired(now)) {
            // A stalled withdrawal must never release the old subscription on timeout.
            destination.unsubscribe(::cancelStaleOutput)
            destinationFragments.clear()
            log("DESTINATION: incomplete control message timed out; waiting for a new subscription")
        } else if (added) {
            // Revoke an unwritten 10DB before the bridge releases this ingress ticket.
            cancelStaleOutput()
        }
    }

    private fun updateHudStopFragments(linkOffsets: List<Long>) {
        if (readyReported) {
            val csm = parser.pendingFrameOffset?.takeIf { parser.pendingMayBe(0x5203) }
            hudStopFragments.update(linkOffsets, csm, now)
        } else {
            hudStopFragments.clear()
        }
        val hold = hudStopFragments.hasActive(now)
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
                message.onFinalSequenceAssigned, firstWriteDeadline = message.firstWriteDeadline,
                onWrittenAt = message.onWrittenAt)) {
            fail("link refused optional CSM id=0x${frame.messageId.toString(16)}")
        }
    }

    private fun cancelStaleOutput() {
        engine.discardUnstartedBulkControl()
    }

    private fun handle(frame: Iap2Csm.Frame, acknowledgement: Int?, completedAtMillis: Long, startedAtMillis: Long,
        firstIngressAtMillis: Long, ingressOrder: Long) {
        if (failed || authenticationFailure != null) return
        val id = frame.messageId
        val handshakeResponse = when (phase) {
            "IDENTIFICATION" -> id == 0x1d01
            "CERTIFICATE" -> id == 0xaa01 || id == 0xaa06
            "CHALLENGE" -> id == 0xaa03
            else -> false
        }
        if (handshakeResponse && completedAtMillis > deadline) {
            if (hft1 && id == 0xaa03) log("HFT1 AUTH AA03 late_ms=${completedAtMillis - deadline} ignored")
            fail("phase=$phase response arrived after deadline", timedOut = true)
            return
        }
        lastReceivedMessage = id
        if (oob.observe(frame, phase, ingressOrder)) return
        if (id == 0x415a && !callControlEnabled) log("CALL-DIAL: id=0x415a result=control_disabled")
        if (callControlEnabled && Iap2CallCommand.handles(id)) {
            val generation = callCommandGeneration
            val command = if (generation != null) Iap2CallCommand.parse(id, frame.body) else null
            if (id == 0x415a) {
                val result = when {
                    generation == null -> "not_ready"
                    command == null -> "invalid_fields_or_destination"
                    else -> "parsed"
                }
                log("CALL-DIAL: id=0x415a result=$result")
            }
            if (command != null && generation != null) {
                onCallCommand(command, firstIngressAtMillis) {
                    callCommandGeneration == generation && destinationTransportCurrent(generation)
                }
            }
            if (id != 0x415a && seen.add(id)) log("CALL-CONTROL: id=0x${id.toString(16)} dispatch=${command != null}")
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
                location.receive(frame.body, startedAtMillis, completedAtMillis, now)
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
            if (id == 0xae00 || id == 0xae02 || id == Iap2MessageIds.START_COMMUNICATIONS_UPDATES ||
                id == Iap2MessageIds.STOP_COMMUNICATIONS_UPDATES || id == Iap2MessageIds.START_CALL_STATE_UPDATES ||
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
                "IDENTIFICATION", "READY" -> acceptIdentification(frame.body, acknowledgement, ingressOrder)
                "CERTIFICATE", "CHALLENGE", "POST_AUTH" -> deferIdentification(frame.body, ingressOrder)
            }
            0xaa06 -> if (phase == "CERTIFICATE" && !retriedCertificate) {
                retriedCertificate = true
                send(0xaa00)
            }
            0xaa01 -> if (phase == "CERTIFICATE") {
                val certificate = Iap2Csm.nonEmptyParameter(frame.body, 0)
                if (certificate == null) {
                    log("AUTH AA01 stage=certificate_parameter result=rejected bodyBytes=${frame.body.size}")
                    fail("empty certificate")
                    return
                }
                val certificateParamBytes = certificate.value.size + Iap2Csm.PARAM_HEADER_BYTES
                val certificateFields = Mfi3AccessoryVerifier.certificateFields(certificate.value)
                val verifier = try {
                    verifyAccessory(frame.body)
                } catch (error: IOException) {
                    log("AUTH AA01 ${Mfi3AccessoryVerifier.failureFields(error, "certificate_parameter")} result=rejected $certificateFields")
                    return rejectAuthentication("MFi certificate rejected: ${error.message}")
                }
                val challengeSize = verifier.challengeSize
                phase = "CHALLENGE"
                deadline = now + 10_000
                nextWaitLog = now + 2_000
                val challenge = nonce(challengeSize)
                require(challenge.size == challengeSize)
                pendingProof = PendingProof(verifier, challenge, now)
                if (hft1) {
                    val control = engine.peerSynchronization?.sessions?.firstOrNull { it.kind == 0 }?.id
                    hft1Trace = Hft1AuthTrace(now, deadline, control, log)
                    val age = bluetoothProofTime()?.let { now - it }?.takeIf { it >= 0 }
                    log("HFT1 AUTH wifi_challenge bt_verified_age_ms=${age ?: "unknown"} " +
                        "hud_receive=${identification?.acceptsRouteGuidance ?: "unknown"} generation=$outputGeneration")
                }
                log("AUTH AA02 selected certificateParamBytes=$certificateParamBytes challengeBytes=$challengeSize " +
                    "certificate-chain=verified algorithm=${verifier.algorithm ?: "unknown"} $certificateFields")
                send(0xaa02, Iap2Csm.param(0, challenge))
            }
            0xaa03 -> if (phase == "CHALLENGE") {
                challengeResponseReceived = true
                val signatureFields = Mfi3AccessoryVerifier.responseFields(frame.body, pendingProof?.verifier?.signatureSize)
                val elapsed = pendingProof?.let { now - it.submittedAt } ?: "unknown"
                log("AUTH AA03 received $challengeDiagnostic $signatureFields elapsedSinceSubmitMs=$elapsed")
                if (requireBmwChallengeProof && !responseAcknowledgesChallenge(acknowledgement)) {
                    log("AUTH AA03 ignored without AA02 acknowledgement on its first fragment")
                    return
                }
                if (!Iap2Csm.hasNonEmptyParameter(frame.body, 0)) {
                    fail("invalid challenge response parameter")
                    return
                }
                if (requireBmwChallengeProof && !challengeWritten) {
                    challengeResponsePendingWrite = frame.body
                    log("AUTH AA03 deferred reason=await_aa02_write $challengeDiagnostic")
                } else acceptChallengeResponse(frame.body)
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
        val proof = pendingProof ?: return fail("missing MFi challenge")
        pendingProof = null
        try {
            proof.verifier.verify(proof.challenge, body)
        } catch (error: IOException) {
            log("AUTH AA03 ${Mfi3AccessoryVerifier.failureFields(error, "challenge_signature")} result=rejected elapsedSinceSubmitMs=${now - proof.submittedAt}")
            return rejectAuthentication("MFi signature rejected: ${error.message}")
        }
        log("AUTH AA03 signature=verified elapsedSinceSubmitMs=${now - proof.submittedAt}")
        hft1Trace?.finish("verified", now, challengeDiagnostic, false)
        hft1Trace = null
        send(0xaa05)
        if (failed) return
        verifiedMfiKey = proof.verifier.publicKey
        authenticated = true
        // A 1D01 already in this ingress batch cannot answer a 1D00 we have yet to send.
        phase = "POST_AUTH"
    }

    private fun requestIdentification(postAuth: Boolean = false) {
        awaitingPostAuthIdentification = postAuth
        identificationRequestSequence = null
        oobRequestBoundary = Long.MAX_VALUE
        phase = "IDENTIFICATION"
        deadline = now + 15_000
        send(0x1d00)
    }

    private fun observeOobDeclaration(peer: Iap2Messages.Identification, ingressOrder: Long) {
        // A cumulative ACK can advance on the other reader while a link packet is
        // incomplete. Only restrict diagnostics here, not the peer's normal 1D02.
        if (ingressOrder > oobRequestBoundary) oob.identify(peer, ingressOrder)
    }

    private fun deferIdentification(body: ByteArray, ingressOrder: Long) {
        val peer = Iap2Messages.parseIdentification(body)
        // OOB diagnostics follow CSM order even when MFi defers the 1D02 reply.
        // In control v1 the solicited identity still has to arrive after 1D00.
        if (identification != null) observeOobDeclaration(peer, ingressOrder)
        if (body.isEmpty() || !peer.validMessageLists) return
        if (deferredIdentifications.size >= 64) {
            fail("too many identification updates during authentication")
            return
        }
        deferredIdentifications.addLast(peer)
        // Save subscription policy in wire order, including V1 updates preceding the
        // solicited identification. No media output is possible before READY.
        nowPlaying.declareReceiveSupport(peer.declaredReceiveIds)
        // With the initial identification in place, admit subscriptions in ingress order.
        // Their replies still wait for authentication and the READY barrier.
        if (identification != null) declareBluetoothUpdateSupport(peer)
        // A withdrawal blocks early requests immediately. A declaration can restore support after its ACK.
        if (peer.declaredReceiveIds?.contains(0x10db) == false) declareDestinationReceiveSupport(peer)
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

    private fun acceptIdentification(body: ByteArray, acknowledgement: Int?, ingressOrder: Long) {
        val peer = Iap2Messages.parseIdentification(body)
        val requestAcknowledged = identificationRequestSequence?.let { request ->
            acknowledgement != null && ((acknowledgement - request) and 255) < 128
        } == true
        if (awaitingPostAuthIdentification && !requestAcknowledged) {
            // A late, unsolicited update still deserves a reply, without finishing the requested exchange.
            if (body.isNotEmpty() && peer.validMessageLists) {
                nowPlaying.declareReceiveSupport(peer.declaredReceiveIds)
                if (peer.declaredReceiveIds?.contains(0x10db) == false) declareDestinationReceiveSupport(peer)
                send(0x1d02)
            }
            return
        }
        if (!peer.validMessageLists) {
            observeOobDeclaration(peer, ingressOrder)
            if (phase != "READY" && !bmwId85 && engine.controlSessionVersion == 1 && !peer.completeIdentification) {
                fail("invalid identification parameters")
            } else if (unknown.add(Iap2MessageIds.IDENTIFICATION_INFORMATION)) {
                log("RX ignored invalid identification parameters in $phase")
            }
            return
        }
        send(0x1d02)
        if (failed) return
        observeOobDeclaration(peer, ingressOrder)
        awaitingPostAuthIdentification = false
        identificationRequestSequence = null
        declareBluetoothUpdateSupport(peer)
        nowPlaying.declareReceiveSupport(peer.declaredReceiveIds)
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
        subscriptions.declareCallStateUpdateSupport(peer.declaredReceiveIds.takeIf { peer.validMessageLists })
        subscriptions.identify(peer.model, peer.manufacturer)
        cancelStaleOutput()
        updateDestinationTarget()
        media.identify(peer.hidComponents)
    }

    private fun declareBluetoothUpdateSupport(peer: Iap2Messages.Identification) {
        subscriptions.declareBluetoothUpdateSupport(
            peer.validMessageLists && peer.declaresReceive(Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE) == true,
            peer.bluetoothComponents.takeIf { peer.consistentIdentityFields }.orEmpty(),
        )
    }

    private fun declareDestinationReceiveSupport(peer: Iap2Messages.Identification) {
        val supported = peer.declaredReceiveIds?.contains(0x10db) ?: return
        if (destinationReceiveEnabled && !supported) destination.reset()
        destinationReceiveEnabled = supported
    }

    private fun enterReady() {
        phase = "READY"
        log("READY MFi challenge response verified and identification accepted; waiting for outbound transport barrier")
        greetings()
        media.authenticated()
        nowPlaying.authenticated()
        subscriptions.authenticated()
        identification?.let(::subscribeLocation)
    }

    private fun greetings() {
        val peer = checkNotNull(identification)
        val receives = ReceiverProfile.greetingReceiveIds(peer, profileId)
        fun greeting(id: Int, parameters: () -> ByteArray) {
            if (receives == null || id in receives) send(id, parameters())
        }
        greeting(Iap2MessageIds.DEVICE_UUID_UPDATE) { Iap2DeviceUuid.greetingParameters(deviceUuidLink, "wifi", log) }
        // The hotspot is already connected when Wi-Fi iAP2 starts. Credential requests use Bluetooth.
        subscribeVehicle(peer)
        greeting(Iap2MessageIds.DEVICE_LANGUAGE_UPDATE) { Iap2Messages.deviceLanguage() }
        sendDeclaredTransportIdentifier(peer)
        greeting(Iap2MessageIds.DEVICE_INFORMATION_UPDATE) {
            log("device name=$deviceName")
            Iap2Csm.string(0, deviceName)
        }
        greeting(Iap2MessageIds.DEVICE_TIME_UPDATE) { Iap2Messages.deviceTime() }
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
        if (failed) return
        val change = location.subscribe(peer) ?: return
        cancelStaleOutput()
        if (change.stopPrevious) send(Iap2MessageIds.STOP_LOCATION_INFORMATION)
        change.start?.let { queueBulkControl(it, ordered = true) }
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
                id == 0x1d00 -> { sequence ->
                    oobRequestBoundary = engine.ingressOrder
                    if (awaitingPostAuthIdentification) identificationRequestSequence = sequence
                }
                else -> null
            }
            val onWritten: (() -> Unit)? = if (requireBmwChallengeProof && id == 0xaa02 && end == frame.size) {
                {
                    challengeWritten = true
                    log("AUTH AA02 write confirmed $challengeDiagnostic")
                }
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

    private fun rejectAuthentication(reason: String) {
        challengeResponsePendingWrite = null
        pendingProof = null
        val failure = AuthenticationFailure(reason, now + MFI_FAILURE_WRITE_TIMEOUT_MILLIS)
        authenticationFailure = failure
        val reply = Iap2Csm.encode(Iap2MessageIds.MFI_AUTHENTICATION_FAILED)
        // Keep the generation alive for the normal link window and native writer to drain AA04.
        if (!engine.sendMfiFailure(reply, now) { failure.written = true }) fail(reason)
    }

    private fun fail(reason: String, timedOut: Boolean = false) {
        // Withdraw registration before failure logging or other teardown callbacks.
        // Only an actual link restart advances the native writer generation.
        media.reset(trackGeneration = outputGeneration + 1L)
        if (!failed && hft1) {
            hft1Trace?.finish(if (timedOut) "timeout" else "failed", now, challengeDiagnostic,
                engine.hasPartialInput || parser.pendingFrameOffset != null || engine.awaitingOrderedControl)
            if (timedOut) expiredTrace = hft1Trace
            hft1Trace = null
            hudStatus = when {
                !navigationEnabled() || phase == "READY" -> null
                identification?.acceptsRouteGuidance == false -> HudGuidanceStatus.NOT_DECLARED
                phase != "CHALLENGE" && phase != "CERTIFICATE" -> null
                timedOut -> HudGuidanceStatus.AUTH_TIMEOUT
                else -> HudGuidanceStatus.AUTH_FAILED
            }
            hudStatus?.let { log("HUD: HFT1 status=$it phase=$phase $challengeDiagnostic") }
        }
        challengeResponsePendingWrite = null
        pendingProof = null
        authenticationFailure = null
        if (!failed) log("FAILED $reason")
        failed = true
        callCommandGeneration = null
        deferredIdentifications.clear()
        oob.reset()
        destinationTarget = null
        destination.reset()
        location.reset()
        engine.feedEof()
    }
}
