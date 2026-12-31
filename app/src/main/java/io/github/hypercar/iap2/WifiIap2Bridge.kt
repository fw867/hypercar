package io.github.hypercar.iap2

import android.content.Context
import io.github.hypercar.bluetooth.BtProfiles
import io.github.hypercar.bluetooth.CarPbapStatus
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** JNI callbacks never block the RTSP reader; a bounded worker owns each protocol engine. */
object WifiIap2Bridge {
    private data class VoiceHold(val workerId: Long, val engineToken: Long)

    @Volatile private var active: Worker? = null
    internal fun hudStatus(owner: Long) = active?.takeIf { it.projectionOwner == owner }?.hudStatus
    internal fun trackKeys(owner: Long, id: Long): Iap2TrackKeys? {
        val worker = active?.takeIf { it.projectionOwner == owner && it.id == id } ?: return null
        return worker.trackKeys?.takeIf { active === worker && !worker.closed }
    }
    private val voiceLock = Any()
    private var heldVoice: VoiceHold? = null
    @Volatile private var callContext: Context? = null
    internal fun init(context: Context) { callContext = context.applicationContext }
    private val liveVehicleStatus = MutableStateFlow(Iap2VehicleStatus())
    val vehicleStatus = liveVehicleStatus.asStateFlow()
    private val liveVehicleLocation = MutableStateFlow<Iap2VehicleLocation?>(null)
    val vehicleLocation = liveVehicleLocation.asStateFlow()
    private val liveWheelSpeed = MutableStateFlow<Iap2WheelSpeed?>(null)
    val wheelSpeed = liveWheelSpeed.asStateFlow()

    @Synchronized internal fun verifiedMfiKey(id: Long) =
        active?.takeIf { it.id == id && !it.closed }?.verifiedMfiKey

    @Synchronized fun destinationTarget() = active?.takeUnless { it.closed }?.destinationTarget

    @Synchronized fun start(id: Long, deviceId: String, deviceName: String, profileId: String,
        confirmedToyotaRoute: Boolean = false, deviceUuidProfileId: String = "",
        sendTransportIdentifier: Boolean = false,
        bluetoothReceiver: String? = null, bluetoothReceiverCurrent: () -> Boolean = { true },
        projectionOwner: Long? = null, bluetoothProofTime: () -> Long? = { null }, bmwTracks: Boolean = false) {
        active?.close()
        active = Worker(id, deviceId, deviceName, profileId, confirmedToyotaRoute, deviceUuidProfileId,
            sendTransportIdentifier, bluetoothReceiver, bluetoothReceiverCurrent, projectionOwner, bluetoothProofTime,
            bmwTracks).also { it.thread.start() }
    }

    @Synchronized fun receive(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
        receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean = false, replyGeneration: Long = -1L): Boolean {
        val worker = active?.takeIf { it.id == id } ?: return false
        if (worker.closed || worker.tracingExpiredChallenge) {
            worker.observeClosedIngress(bytes, receivedAtMillis, eventChannel, replyGeneration)
            return false
        }
        if (bytes.size > 65535 || worker.input.remainingCapacity() <= 1 ||
            !worker.input.offer(Input.Bytes(ticket, bytes, writtenSynAck, receivedAtMillis,
                eventChannel, standalone, replyGeneration))) {
            HyperCarRepo.log("WIFI-IAP#$id: inbound queue overflow; stopping this link")
            worker.close()
            return false
        }
        return true
    }

    @Synchronized fun screenSetupAccepted(id: Long) {
        active?.takeIf { it.id == id && !it.closed }?.let {
            if (!it.input.offer(Input.ScreenSetupAccepted)) {
                HyperCarRepo.log("WIFI-IAP#$id: screen SETUP signal skipped: inbound queue full")
            }
        }
    }

    @Synchronized fun stop(id: Long) {
        if (active?.id == id) { active?.close(); active = null }
    }

    internal fun canStartHudWrite(id: Long, generation: Long, ticket: Long): Boolean {
        val worker = synchronized(this) { active?.takeIf { it.id == id && !it.closed } } ?: return false
        return worker.canStartHudWrite(generation, ticket)
    }

    internal fun canStartLiveWrite(id: Long, generation: Long, ticket: Long): Boolean {
        val worker = active?.takeIf { it.id == id && !it.closed } ?: return false
        return worker.canStartLiveWrite(generation, ticket)
    }

    @Synchronized private fun isCurrent(id: Long): Boolean = active?.let { it.id == id && !it.closed } == true

    private fun forwardVoiceKey(worker: Worker, usage: Int, current: () -> Boolean): Unit = synchronized(voiceLock) {
        val previous = heldVoice
        if (usage == ConsumerReport.VOICE_UP) {
            if (previous?.workerId == worker.id) releaseVoice(previous)
        } else if (!worker.closed && current()) {
            // A new worker can become ready before the previous worker's finally block runs.
            if (previous != null && previous.workerId != worker.id) releaseVoice(previous)
            HyperCarRepo.onIap2MediaKey(usage, wifiIap2 = true) { !worker.closed && current() }?.let { token ->
                heldVoice = VoiceHold(worker.id, token)
            }
        }
    }

    private fun releaseVoice(hold: VoiceHold) {
        heldVoice = null
        RustCoreBridge.nativeSendVoiceKey(hold.engineToken, 3, true)
    }

    @Synchronized private fun publishVehicle(worker: Worker, status: Iap2VehicleStatus) {
        if (active === worker && !worker.closed) {
            liveVehicleStatus.value = status
        }
    }

    @Synchronized internal fun ownsLocation(owner: Long, fix: Iap2VehicleLocation): Boolean {
        val worker = active ?: return false
        return !worker.closed && worker.projectionOwner == owner && liveVehicleLocation.value === fix
    }

    @Synchronized private fun publishVehicleLocation(worker: Worker, location: Iap2VehicleLocation?) {
        if (active !== worker || worker.closed) return
        liveVehicleLocation.value = location
        if (location == null || System.nanoTime() / 1_000_000 - location.receivedAtMillis < 2_000) {
            RustCoreBridge.nativePublishCarWithGps(worker.id, location?.carLifeGpsFields(System.currentTimeMillis()))
        }
    }

    @Synchronized internal fun ownsWheelSpeed(owner: Long, speed: Iap2WheelSpeed): Boolean {
        val worker = active ?: return false
        return !worker.closed && worker.projectionOwner == owner && liveWheelSpeed.value === speed
    }

    @Synchronized private fun publishWheelSpeed(worker: Worker, speed: Iap2WheelSpeed?) {
        if (active !== worker || worker.closed) return
        liveWheelSpeed.value = speed
        worker.publishCcncWheel(speed)
    }

    @Synchronized private fun clearVehicle(worker: Worker) {
        if (active !== worker) return
        liveVehicleStatus.value = Iap2VehicleStatus()
        liveVehicleLocation.value = null
        RustCoreBridge.nativePublishCarWithGps(worker.id, null)
        liveWheelSpeed.value = null
        worker.publishCcncWheel(null)
    }

    private sealed interface Input {
        class Bytes(val ticket: Long, val data: ByteArray, val writtenSynAck: Long, val receivedAtMillis: Long,
            val eventChannel: Boolean, val standalone: Boolean, val replyGeneration: Long) : Input
        data object ScreenSetupAccepted : Input
    }

    private class Worker(val id: Long, deviceId: String, deviceName: String, profileId: String,
        confirmedToyotaRoute: Boolean, deviceUuidProfileId: String, sendTransportIdentifier: Boolean, private val bluetoothReceiver: String?,
        private val bluetoothReceiverCurrent: () -> Boolean, val projectionOwner: Long?, bluetoothProofTime: () -> Long?,
        bmwTracks: Boolean) {
        private val ccnc = profileId == HeadUnitProfiles.HYUNDAI_CCNC_ID

        fun publishCcncWheel(speed: Iap2WheelSpeed?) {
            if (ccnc) RustCoreBridge.nativeCcncWheel(id, protocol.outputGeneration, speed?.gear?.code ?: 0,
                speed?.metersPerSecond ?: 0.0, speed?.receivedAtMillis ?: 0L)
        }

        private class Output(val bytes: ByteArray, val trace: Iap2LinkEngine.HudFrame?, val ticket: Long,
            val hudFirst: Boolean, val firstWriteDeadline: Long, val liveFirst: Boolean, val hudReplay: HudReplayFrame?,
            val laneAuthority: HudLaneAuthority?)
        @Volatile private var bluetoothSample: Iap2BluetoothProfileSample? = null
        @Volatile private var pbapSample: Iap2PbapProfileSample? = null
        private val pending = ArrayDeque<Output>()
        // Reserve one slot for the ordered screen SETUP signal.
        val input = ArrayBlockingQueue<Input>(65)
        @Volatile var closed = false
        private val callControlEnabled = profileId == "bmw_id85" && HyperCarRepo.isBmwId85CallSession()
        private val sampleClassicProfiles = profileId == "bmw_id85" && deviceUuidProfileId == "bmw_id85"
        private val bmwNavigationReplay = callControlEnabled || profileId == "bmw_id6" || profileId == "bmw_id9"
        val verifiedMfiKey get() = protocol.verifiedMfiKey
        val hudStatus get() = protocol.hudStatus
        val trackKeys get() = protocol.trackKeys
        val tracingExpiredChallenge get() = protocol.tracingExpiredChallenge
        fun observeClosedIngress(bytes: ByteArray, arrival: Long, event: Boolean, generation: Long) =
            protocol.observeClosedIngress(bytes, arrival, event, generation)
        private val protocol = WifiIap2Protocol(deviceId, { HyperCarRepo.log("WIFI-IAP#$id: $it") },
            navigationEnabled = { HyperCarRepo.hudNavigationAllowed },
            navigationCue = { io.github.hypercar.navigation.NavigationSources.snapshot() },
            deviceName = deviceName,
            instrumentEvent = { HyperCarRepo.noteInstrument(projectionOwner, it) },
            nowPlayingProvider = Iap2NowPlayingSource::metadataSnapshot,
            nowPlayingArtworkProvider = Iap2NowPlayingSource::snapshot,
            onSeek = { position, track, current ->
                HyperCarRepo.onCarMediaSeek(position, track) { isCurrent(id) && current() }
            },
            nowPlayingTrack = Iap2NowPlayingSource::liveTrack,
            nowPlayingStatus = Iap2NowPlayingSource::liveStatus,
            onVehicleStatus = { publishVehicle(this, it) },
            onMediaKey = { usage, receivedNanos, current ->
                if (usage == ConsumerReport.VOICE_DOWN || usage == ConsumerReport.VOICE_UP) {
                    forwardVoiceKey(this, usage, current)
                } else HyperCarRepo.onIap2MediaKey(usage, wifiIap2 = true, receivedNanos = receivedNanos) {
                    active === this && !closed && current()
                }
            },
            profileId = profileId, onPeerSynAccepted = { RustCoreBridge.nativeWifiIap2PeerSyn(id) },
            deviceUuidProfileId = deviceUuidProfileId,
            bmwTracks = bmwTracks,
            bluetoothProofTime = bluetoothProofTime,
            sendTransportIdentifier = sendTransportIdentifier,
            confirmedToyotaRoute = confirmedToyotaRoute,
            bluetoothReceiver = bluetoothReceiver,
            bluetoothProfiles = { generation ->
                val now = System.nanoTime()
                if (closed || !bluetoothReceiverCurrent()) null
                else {
                    val classic = if (sampleClassicProfiles) bluetoothSample?.forGeneration(generation, now)
                        else Iap2BluetoothProfiles(hfp = false, a2dp = false)
                    classic?.withConfirmedPbap(pbapSample?.forGeneration(generation, now))
                }
            },
            onVehicleLocation = { publishVehicleLocation(this, it) }, onWheelSpeed = { publishWheelSpeed(this, it) },
            callStateSource = Iap2CallStateSource(fastInitialSample = true,
                companionContext = callContext.takeIf { callControlEnabled }, contactReceiverCurrent = ::pairedReceiverCurrent),
            phoneLists = Iap2AndroidPhoneLists.session(callContext.takeIf { callControlEnabled }, ::pairedReceiverCurrent),
            onTransportReady = { ready, generation -> RustCoreBridge.nativeMarkWifiIap2Ready(id, generation, ready) },
            transportBarrierReached = { generation -> RustCoreBridge.nativeWifiIap2BarrierReached(id, generation) },
            transportCapacity = { generation -> RustCoreBridge.nativeWifiIap2SendCapacity(id, generation) - pending.size },
            allowBulkStart = { input.isEmpty() && RustCoreBridge.nativeWifiIap2IngressFence(id, 0) == 0L },
            cancelPendingWrite = { generation, ticket -> RustCoreBridge.nativeCancelWifiIap2Write(id, generation, ticket) },
            socketWriteFeedback = true,
            destinationTransportCurrent = { generation -> RustCoreBridge.nativeWifiIap2DestinationCurrent(id, generation) },
            trackTransportCurrent = { generation -> RustCoreBridge.nativeWifiIap2TrackCurrent(id, generation) },
            navigationConfirmed = if (bmwNavigationReplay) ({ generation, route ->
                RustCoreBridge.nativeWifiIap2NavigationConfirmed(id, generation, route)
            }) else null,
            hudReplayWritten = if (bmwNavigationReplay) ({ route, component, message, maneuverIndex ->
                RustCoreBridge.nativeWifiIap2HudReplayWritten(id, route, component, message, maneuverIndex)
            }) else null,
            navigationGrant = if (profileId in setOf("bmw_id85", "bmw_id6", "bmw_id9")) ({ generation, route ->
                RustCoreBridge.nativeWifiIap2NavigationGrant(id, generation, route).takeIf { it > 0 }
            }) else null,
            hudWriteStarted = { generation, ticket -> RustCoreBridge.nativeWifiIap2HudWriteStarted(id, generation, ticket) },
            callControlEnabled = callControlEnabled,
            onCallStateWritten = { state -> if (callControlEnabled) HyperCarRepo.noteHfpIap2CallState(id, state.name) },
            onCallCommand = { command, startedAtMillis, current ->
                if (command is Iap2CallCommand.Dial) {
                    val context = callContext
                    fun trace(event: String) = HyperCarRepo.log("WIFI-IAP#$id: CALL-DIAL: $event")
                    if (context == null) trace("result=no_context")
                    else Iap2InCallService.enqueueDial(context, command.number, startedAtMillis,
                        { !closed && isCurrent(id) && current() }, ::trace)
                } else callContext?.let { context ->
                    val liveSession = { !closed && current() }
                    if (command is Iap2CallCommand.Dtmf) {
                        Iap2InCallService.dispatchDtmf(context, command, startedAtMillis, liveSession)
                    } else {
                        val claimed = HyperCarRepo.handleBmwCallCommand(command, startedAtMillis) {
                            isCurrent(id) && liveSession()
                        }
                        if (!claimed && !Iap2InCallService.dispatch(context, command, liveSession)) {
                            HyperCarRepo.onIap2CallCommandFallback(context, command, liveSession)
                        }
                    }
                }
            })
        val destinationTarget get() = protocol.destinationTarget
        private fun pairedReceiverCurrent(): Boolean = !closed && bluetoothReceiverCurrent() &&
            bluetoothReceiver?.let(io.github.hypercar.settings.SettingsStore::isCarPaired) == true

        fun canStartHudWrite(generation: Long, ticket: Long) = !closed && protocol.canStartHudWrite(generation, ticket)
        fun canStartLiveWrite(generation: Long, ticket: Long) = !closed && protocol.canStartLiveWrite(generation, ticket)

        private fun collectSocketWrites(generation: Long) {
            RustCoreBridge.nativeTakeWifiIap2Writes(id, generation)?.let { completed ->
                for (index in completed.indices step 2) {
                    val result = completed[index + 1]
                    protocol.socketWriteFinished(completed[index], result.takeIf { it >= 0 }, sourceRevoked = result == -2L)
                }
            }
        }

        private fun sampleBluetoothProfiles() = bluetoothReceiver?.let { receiver ->
            val context = callContext ?: return null
            CoroutineScope(Dispatchers.IO).launch {
                while (isActive && !closed && bluetoothReceiverCurrent()) {
                    bluetoothSample = protocol.bluetoothProfileSamplingGeneration?.let { generation ->
                        val now = System.nanoTime()
                        runInterruptible { BtProfiles.classicAudioState(context, receiver) }?.let { (hfp, a2dp) ->
                            Iap2BluetoothProfileSample(generation, Iap2BluetoothProfiles(hfp, a2dp),
                                now + TimeUnit.SECONDS.toNanos(2))
                        }
                    }
                    delay(500)
                }
            }
        }

        private fun samplePbap() = bluetoothReceiver?.let { receiver ->
            val context = callContext ?: return null
            CoroutineScope(Dispatchers.IO).launch {
                if (closed || !bluetoothReceiverCurrent()) return@launch
                val status = CarPbapStatus(context, receiver)
                var transport = protocol.outputGeneration
                try {
                    while (isActive && !closed && bluetoothReceiverCurrent()) {
                        val currentTransport = protocol.outputGeneration
                        if (transport != currentTransport) {
                            if (transport != 0L) status.invalidate()
                            transport = currentTransport
                        }
                        pbapSample = protocol.bluetoothProfileSamplingGeneration?.let { generation ->
                            val now = System.nanoTime()
                            runInterruptible { status.connectionState() }?.let { sample ->
                                Iap2PbapProfileSample(generation, now + TimeUnit.SECONDS.toNanos(2), sample.connected) {
                                    protocol.outputGeneration == currentTransport && sample.current()
                                }
                            }
                        }
                        delay(500)
                    }
                } finally {
                    pbapSample = null
                    status.close()
                }
            }
        }

        val thread = Thread({
            val bluetoothSampling = if (sampleClassicProfiles) sampleBluetoothProfiles() else null
            val pbapSampling = samplePbap()
            var lastPhase = ""
            var queuedFrames = 0L
            var queuedBytes = 0L
            var retryFence = 0L
            var handshakeFence = 0L
            var destinationFence = 0L
            var artworkFence = 0L
            var tunnelCutoff = -1L
            val noRejection = -2L
            fun refreshTransport() {
                val rejection = RustCoreBridge.nativeWifiIap2TransportRejection(id, protocol.outputGeneration, tunnelCutoff)
                if (rejection == noRejection) return
                if (rejection >= 0) tunnelCutoff = rejection
                protocol.transportRejected(System.nanoTime() / 1_000_000, tunnelReplaced = rejection >= 0)
            }
            val batch = ArrayList<Input>(65)
            try {
                while (!closed && !protocol.failed) {
                    input.poll(20, TimeUnit.MILLISECONDS)?.let(batch::add)
                    input.drainTo(batch, 64)
                    val previousGeneration = protocol.outputGeneration
                    refreshTransport()
                    for (event in batch) {
                        if (closed) break
                        if (protocol.failed) {
                            if (!tracingExpiredChallenge) break
                            if (event is Input.Bytes) retireExpiredInput(event)
                            continue
                        }
                        when (event) {
                            is Input.Bytes -> {
                                refreshTransport()
                                if (event.ticket > tunnelCutoff) {
                                    if (protocol.awaitingTrackedWrite) collectSocketWrites(protocol.outputGeneration)
                                    protocol.ingest(event.data, System.nanoTime() / 1_000_000,
                                        event.writtenSynAck, event.receivedAtMillis, event.eventChannel, event.standalone,
                                        event.replyGeneration)
                                }
                                RustCoreBridge.nativeFinishWifiIap2Ingress(id, event.ticket)
                            }
                            Input.ScreenSetupAccepted -> protocol.screenSetupAccepted()
                        }
                    }
                    batch.clear()
                    if (closed || protocol.failed) break
                    val now = System.nanoTime() / 1_000_000
                    val activeGeneration = protocol.outputGeneration
                    if (previousGeneration != activeGeneration) {
                        pending.clear()
                        retryFence = 0
                        handshakeFence = 0
                        destinationFence = 0
                        artworkFence = 0
                    }
                    collectSocketWrites(activeGeneration)
                    // Drain a fixed set of earlier ingress before expiry or destination confirmation.
                    retryFence = if (protocol.retryDeadlineReached(now))
                        RustCoreBridge.nativeWifiIap2IngressFence(id, retryFence) else 0L
                    handshakeFence = if (protocol.handshakeDeadlineReached(now))
                        RustCoreBridge.nativeWifiIap2IngressFence(id, handshakeFence) else 0L
                    destinationFence = if (protocol.hasWrittenDestinationOffer)
                        RustCoreBridge.nativeWifiIap2IngressFence(id, destinationFence) else 0L
                    artworkFence = if (protocol.artworkResponseDeadlineReached(now))
                        RustCoreBridge.nativeWifiIap2IngressFence(id, artworkFence) else 0L
                    val output = protocol.advance(now, allowRetryExpiry = retryFence == 0L,
                        allowDestinationConfirmation = destinationFence == 0L, allowHandshakeExpiry = handshakeFence == 0L,
                        allowArtworkResponseExpiry = artworkFence == 0L)
                    if (protocol.failed || closed) break
                    if (protocol.diagnosticPhase != lastPhase) {
                        lastPhase = protocol.diagnosticPhase
                        RustCoreBridge.nativeSetWifiIap2Phase(id, lastPhase)
                        HyperCarRepo.log("WIFI-IAP#$id: phase=$lastPhase")
                    }
                    // takeOutput batches several complete packets (ACK + identification + certificate).
                    // The box sends each separately; don't rely on BMW consuming concatenated frames.
                    val frames = WifiIap2Framing.split(output)
                    val hudFrames = protocol.takeHudOutput()
                    val socketWrites = protocol.takeSocketWrites().associateBy { it.offset }
                    var offset = 0
                    if (frames.size > 1) HyperCarRepo.log("WIFI-IAP#$id: split output into ${frames.size} commands bytes=${frames.joinToString { it.size.toString() }}")
                    if (pending.size + frames.size > 512) {
                        HyperCarRepo.log("WIFI-IAP#$id: persistent control output backlog")
                        break
                    }
                    frames.forEach {
                        val hud = hudFrames.firstOrNull { frame -> frame.offset == offset }
                        val write = socketWrites[offset]
                        val ticket = if (write?.cancellable == true) -write.ticket else write?.ticket ?: 0L
                        offset += it.size
                        pending.addLast(Output(it, hud, ticket, write?.hudFirst == true, write?.firstWriteDeadline ?: 0,
                            write?.let { protocol.needsLiveWrite(activeGeneration, it.ticket) } == true,
                            write?.let { protocol.hudReplay(activeGeneration, it.ticket) },
                            write?.let { protocol.hudLaneAuthority(activeGeneration, it.ticket) }))
                    }
                    val capacity = RustCoreBridge.nativeWifiIap2SendCapacity(id, activeGeneration)
                    if (capacity < 0) {
                        if (RustCoreBridge.nativeWifiIap2TransportRejection(id, activeGeneration, tunnelCutoff) != noRejection) continue
                        break
                    }
                    var accepted = true
                    for (index in 0 until minOf(capacity, pending.size)) {
                        val frame = pending.first()
                        if (!RustCoreBridge.nativeSendIap2(id, activeGeneration, frame.bytes,
                                frame.trace?.messageId ?: 0, frame.trace?.serial ?: 0, frame.ticket, frame.hudFirst,
                                frame.firstWriteDeadline, frame.liveFirst, frame.hudReplay?.route ?: 0L,
                                frame.hudReplay?.component ?: 0, frame.hudReplay?.maneuverIndex ?: 0, frame.laneAuthority?.route ?: 0,
                                frame.laneAuthority?.grant ?: 0)) {
                            accepted = false
                            break
                        }
                        pending.removeFirst()
                        queuedFrames++
                        queuedBytes += frame.bytes.size
                    }
                    if (!accepted) {
                        if (RustCoreBridge.nativeWifiIap2TransportRejection(id, activeGeneration, tunnelCutoff) != noRejection) continue
                        HyperCarRepo.log("WIFI-IAP#$id: transport closed during enqueue")
                        break
                    }
                    if (pending.isNotEmpty()) continue
                    protocol.outputEnqueued()
                    if (input.isEmpty() && capacity > 0) {
                        protocol.tryQueueStartupDetect { RustCoreBridge.nativeSendWifiIap2Detect(id, activeGeneration) }
                    }
                }
            } catch (_: InterruptedException) {
                // Normal generation teardown.
            } catch (error: Exception) {
                HyperCarRepo.log("WIFI-IAP#$id: ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                bluetoothSampling?.cancel()
                pbapSampling?.cancel()
                protocol.observeTransportBarrier()
                protocol.revokeDestinationTransport()
                if (tracingExpiredChallenge) {
                    // Pair with receive(). A callback admitted during expiry can still own a native ticket.
                    synchronized(WifiIap2Bridge) { closed = true }
                    while (true) {
                        val event = input.poll() ?: break
                        if (event is Input.Bytes) retireExpiredInput(event)
                    }
                } else closed = true
                RustCoreBridge.nativeMarkWifiIap2Ready(id, protocol.outputGeneration, false)
                protocol.end()
                clearVehicle(this)
                HyperCarRepo.log("WIFI-IAP#$id: END ${protocol.diagnosticSummary} native_queued_frames=$queuedFrames native_queued_bytes=$queuedBytes input_pending=${input.size}")
                RustCoreBridge.nativeSetWifiIap2Phase(id, if (protocol.failed) "FAILED" else "STOPPED")
                pending.clear()
                input.clear()
            }
        }, "wifi-iap2-$id").apply { isDaemon = true }

        private fun retireExpiredInput(event: Input.Bytes) {
            observeClosedIngress(event.data, event.receivedAtMillis, event.eventChannel, event.replyGeneration)
            RustCoreBridge.nativeFinishWifiIap2Ingress(id, event.ticket)
        }

        fun close() {
            protocol.revokeDestinationTransport()
            closed = true
            RustCoreBridge.nativeMarkWifiIap2Ready(id, protocol.outputGeneration, false)
            clearVehicle(this)
            thread.interrupt()
            input.clear()
        }
    }
}
