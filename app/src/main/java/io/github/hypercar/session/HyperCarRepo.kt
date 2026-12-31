@file:Suppress("DEPRECATION")   // allNetworks/WifiInfo/getDefaultAdapter 等平台 API 已废弃但无替代
package io.github.hypercar.session

import io.github.hypercar.iap2.MfiCertificateExports
import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import io.github.hypercar.R
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import io.github.hypercar.net.SessionSocketLease
import io.github.hypercar.session.SessionNetworkTrace.Event as NetworkEvent
import io.github.hypercar.headunit.HeadUnitActivationPolicy
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.RemoteProfiles
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.hypercar.autowake.AutoStart
import io.github.hypercar.autowake.CarCompanionWake
import io.github.hypercar.bluetooth.CarProfileGuard
import io.github.hypercar.bluetooth.CarHfpTimeline
import io.github.hypercar.bluetooth.BtProfiles
import io.github.hypercar.bluetooth.ReconnectDiscoverability
import io.github.hypercar.bluetooth.knownBondedCar
import io.github.hypercar.bluetooth.shouldDiscoverForCarAcl
import io.github.hypercar.bluetooth.DiscoverabilityHandoff
import io.github.hypercar.bluetooth.SystemDiscoverabilityPrompt
import io.github.hypercar.bluetooth.firstPairingDiscoverabilityReady
import io.github.hypercar.autowake.HyperCarService
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.carui.HomeStartFailure
import io.github.hypercar.carui.homeRecordingSummary
import io.github.hypercar.carui.CarMediaKeys
import io.github.hypercar.carui.MusicBridge
import io.github.hypercar.core.AudioStats
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.ReceiverPairingRecovery
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.HomeStartIssue
import io.github.hypercar.core.VideoStats
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Hcp3AudioHandoff
import io.github.hypercar.iap2.Iap2Coordinator
import io.github.hypercar.iap2.Iap2EndpointUpdate
import io.github.hypercar.iap2.RfcommClose
import io.github.hypercar.iap2.RfcommStamp
import io.github.hypercar.iap2.Iap2WifiCredentialHistory
import io.github.hypercar.net.BluetoothMac
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.CarPlayCtrlAdvertiser
import io.github.hypercar.net.CarDefaultRoute
import io.github.hypercar.net.CarDefaultRouteCheck
import io.github.hypercar.net.CarWifiApMemory
import io.github.hypercar.net.CarWifiFailure
import io.github.hypercar.net.CarWifiJoinPolicy
import io.github.hypercar.net.WifiBindRecovery
import io.github.hypercar.net.WifiRequestAssociation
import io.github.hypercar.net.CarWifiPolicy
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.VerifiedWifiWait
import io.github.hypercar.net.WifiReconnectSignals
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlDiscoveryTrace
import io.github.hypercar.net.SpecifierPermissions
import io.github.hypercar.net.WifiChannelHistory
import io.github.hypercar.net.WifiJoiner
import io.github.hypercar.net.RawWpaKey
import io.github.hypercar.net.RawKeyHandoff
import io.github.hypercar.net.RawKeyBinding
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.PhoneMacSource
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.VideoEncodingSelection
import io.github.hypercar.settings.VideoSourceStatus
import io.github.hypercar.yadea.YadeaP2p
import io.github.hypercar.yadea.YadeaProjectionService
import io.github.hypercar.yadea.YadeaScanHandoff
import io.github.hypercar.spike.SpikeShell
import io.github.hypercar.spike.MapShellRecovery
import io.github.hypercar.shizuku.ShizukuTools
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import io.github.hypercar.net.CtrlInvitationInbox
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.hypercar.iap2.BmwCaffProbe
import io.github.hypercar.iap2.Id6CaffProbeRounds

/**
 * 会话总管：上车秒连的完整链路。
 *
 * 时序（与 docs/AUTO-CONNECT.md 的 cardeck 链路同源，协商已下沉 Rust）：
 *  车机蓝牙 ACL 连上 → （清单静态接收器冷启动进程）→ HyperCarService FGS
 *    → [AutoStart.handler] → [connect]
 *    → iAP2 协商（0x5703 热点凭据 / 0x4301 AirPlay 端点）
 *    → HyperCar 专属局域网请求 + bindProcessToNetwork
 *    → 连 AirPlay 控制端口 → detachFd 移交 Rust → Rust 内完成全部 AirPlay 协商
 *    → 本机自绘界面自采自编，经 nativePushVideoFrame / nativePushAudioPcm 投喂 Rust
 */
object HyperCarRepo {
    private val proactiveActivation = AtomicReference<ProactiveActivation?>(null)
    private val connectionDiagnostics = ConnectionDiagnostics(SystemClock::elapsedRealtime)
    @Volatile private var wifiLosses = WifiLossSnapshots<Network>(0L)
    private data class WifiRetryTarget(val peer: String, val ticket: ProjectionTargetEpoch.ServiceStart)
    private data class WifiRetryStart(val originAttempt: Long, val target: WifiRetryTarget)
    @Volatile private var sessionWifiRetryTarget: WifiRetryTarget? = null
    private fun currentWifiRetryPeer(): String? = sessionWifiRetryTarget
        ?.takeIf { it.ticket.carSelection == projectionTargetEpoch.captureCarSelection() }?.peer
    private fun sessionTargetCar(): String? =
        currentWifiRetryPeer() ?: SettingsStore.targetCarMac
    private val connectionAttemptId get() = wifiLosses.attempt
    private data class LostHotspotRetry(
        val network: Network, val peer: String, val credentials: CarWifiRequestIdentity, val bssid: String,
    )
    private val carWithEntries = CarWithEntryGate { RustCoreBridge.nativeStopCarWith(it) }

    private fun finishDiagnostic(outcome: String, reason: String) {
        connectionDiagnostics.finish(connectionAttemptId, outcome, reason, endedUptime = SystemClock.uptimeMillis())
        mediaSummaryWrites.trySend(Unit)
        connectionDiagnostics.report().lastOrNull()?.let { log(it) }
    }

    private val _snapshots = MutableStateFlow(SessionSnapshot())
    val snapshots: StateFlow<SessionSnapshot> = _snapshots.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioScheduling = AudioScheduling { attempt, engine ->
        connectionAttemptId == attempt && engineCallbacks.projectionOwner.value == engine
    }
    private lateinit var diskLogs: SessionLogFile
    private val logWriter: SessionLogWriter = SessionLogWriter(
        logcat = AsyncLogcat::write,
        append = { lines, important, clearId -> diskLogs.appendBatch(lines, important, clearId) },
        publish = { clearId, clear, lines ->
            _snapshots.update { snapshot ->
                if (clearId != logs.clearId) return@update snapshot
                val base = if (clear) snapshot.clearLogsThrough(clearId) else snapshot
                base.appendLogs(lines)
            }
        },
    )
    private val logs = AsyncLogQueue(batchDelayMs = 80, onFailure = AsyncLogcat::writerFailure, write = ::writeBatch)

    private fun writeBatch(batch: List<AsyncLogQueue.Line>) {
        batch.forEach { if (it.recorded && logRecording && it.epoch == logs.epoch) audioScheduling.offer(it.text, it.epoch) }
        logWriter.write(batch)
    }
    private val mediaLog = MediaDiagnosticLog(logs)
    private val hfpLog = MediaDiagnosticLog(logs, AsyncLogQueue.Source.HFP)
    private val authenticationLog = MediaDiagnosticLog(logs, AsyncLogQueue.Source.AUTH)
    private val hfpTimeline = CarHfpTimeline(scope, hfpLog::offer, mediaLog::tryOffer)
    @Volatile private var bmwKeyWindow: BmwHandoffDiagnostics.KeyWindow? = null
    internal fun noteHfpIap2CallState(id: Long, state: String) = hfpTimeline.iap2CallState(id, state)
    @Volatile private var projectionAudioDiagnosticScope: io.github.hypercar.carui.CapturePcmDiagnosticWindow.Scope? = null
    internal fun currentProjectionAudioDiagnosticScope() = projectionAudioDiagnosticScope?.takeIf {
        sessionLive.get() && connectionAttemptId == it.attempt && sessionCarSource == it.source &&
            engineCallbacks.projectionOwner.value == it.engine
    }
    internal fun logMediaPlaybackDiagnostic(attempt: Long, engine: Long, source: String, line: String) {
        val projection = currentProjectionAudioDiagnosticScope()
        if (projection?.attempt == attempt && projection.engine == engine && projection.source == source) {
            mediaLog.offer("AUDIO-PLAYER-PROGRESS: attempt=$attempt engine=$engine source=$source $line")
        }
    }
    internal fun noteInstrument(owner: Long?, event: InstrumentEvent) {
        if (owner != null && connectionDiagnostics.instrumentEvent(connectionAttemptId, owner, event)) {
            mediaSummaryWrites.trySend(Unit)
        }
    }

    private val mediaSummaryWrites = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var mediaSummaryStore: MediaSummaryStore? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var iap2: Iap2Coordinator? = null
    internal val hasStandbyListener: Boolean get() = iap2?.isRunning == true

    @Volatile private var wifiJoiner: WifiJoiner? = null
    // One join at a time under carWifiRequests. Only the exact provisional
    // owner's loss callback can detach its lease during a raw key replacement.
    @Volatile private var rawReplacement: RawKeyHandoff<WifiJoiner, Network>? = null
    private val hotspotHandoff = CarHotspotReconnect.Handoff<WifiJoiner, Network>()
    private val wifiRecoveryLease = io.github.hypercar.net.WifiRecoveryLease<WifiJoiner> { request ->
        if (request.release() == null && wifiJoiner === request) {
            hotspotHandoff.clear(request)
            wifiJoiner = null
            joinedNetwork = null
            joinedSsid = null
        }
    }

    private fun releaseRetainedWifi() {
        val releasedBlockedLease = extraWifiWakeBlockedBy?.second?.let(wifiRecoveryLease::isRetained) == true
        wifiRecoveryLease.close()
        if (releasedBlockedLease) wifiReconnectMonitor?.signals?.signal()
    }

    /** Caller holds autoConnectChanges; adoption never withdraws the physical association. */
    private fun adoptRetainedWifi(network: Network, peer: String?, confirmedBluetoothHotspot: Boolean = false): Boolean {
        val request = wifiJoiner ?: return true
        if (!wifiRecoveryLease.isRetained(request)) return true
        if (peer == null || !request.adopt(network, connectionAttemptId) {
                wifiRecoveryLease.adopt(request, peer, confirmedBluetoothHotspot)
            }) {
            return false
        }
        log("WIFI-LEASE: 本轮采用已保留的同车请求，不重新关联热点")
        return true
    }

    /**
     * `_carplay-ctrl._tcp` 广播器（真车邀请驱动流程的核心：车机在 WiFi 上发现它才下发
     * 0x4301）。生命周期与本会话一致：拿到 0x5703 → 绑网 → 注册；拆除时注销。
     */
    @Volatile private var ctrlAdvertiser: CarPlayCtrlAdvertiser? = null

    /** 本轮已经静默加入过的车机热点（避免「先拿凭据入网」与「端点到了再入网」重复连接）。 */
    @Volatile
    private var joinedSsid: String? = null

    @Volatile
    private var joinedNetwork: Network? = null

    /** AirPlay 会话是否已建立（冗余端点去重，cardeck「推流中忽略 0x5703/0x4301」教训）。 */
    @Volatile
    private var streaming = false

    private val videoCapabilityGeneration = java.util.concurrent.atomic.AtomicLong()
    private val engineCallbacks = EngineCallbackGate()
    internal val projectionOwner = engineCallbacks.projectionOwner
    internal fun requestPlaybackAudio(owner: Long, automaticResume: Boolean = false) =
        engineCallbacks.requestPlayback(owner, automaticResume) {
            sessionLive.get() && RustCoreBridge.nativeRequestAudioOwnership()
        }

    internal fun notifyMediaPlayback(owner: Long, playing: Boolean, stopped: Boolean, player: Long) =
        engineCallbacks.notifyMediaPlayback(owner) {
            sessionLive.get() && RustCoreBridge.nativeNotifyMediaPlayback(playing, stopped, player)
        }

    internal fun notifyTrackSkip(owner: Long, dispatchedNanos: Long) = engineCallbacks.notifyMediaPlayback(owner) {
        sessionLive.get() && RustCoreBridge.nativeNotifyTrackSkip(dispatchedNanos)
    }

    internal fun notifyMediaBoundary(owner: Long, trackChanged: Boolean, player: Long, restart: Boolean) =
        engineCallbacks.notifyMediaPlayback(owner) {
            sessionLive.get() && RustCoreBridge.nativeNotifyMediaBoundary(trackChanged, player, restart)
        }

    private suspend fun startNativeForSession(
        fd: Int, sockets: SessionSocketLease<Network>, attempt: Long, activation: ProactiveActivation,
        advertiser: CarPlayCtrlAdvertiser, target: AirplayTarget,
        checkEndpoint: (AirplayTarget) -> AirplayTarget, rememberEndpoint: (AirplayTarget) -> Unit,
        handoff: AirplayHandoff,
        canLearnM2Pro: (AirplayTarget, String) -> Boolean, configure: (AirplayTarget) -> String,
        freshCredentials: () -> CarPlayEndpoint?,
        toyotaEndpoint: CarPlayEndpoint? = null,
    ): Boolean {
        var confirmedTarget = target
        val transferLosses = wifiLosses
        val initialSource = iap2?.activeEndpointSource
        val initialCredentials = freshCredentials()
        return handOffControlSocket(autoConnectChanges, iap2EndpointChanges,
            closeUnclaimed = { runCatching { ParcelFileDescriptor.adoptFd(fd).close() } },
            sourceGeneration = { confirmedTarget.sourceGeneration },
            claimNetwork = if (!handoff.requiresLiveWifi && target.dualStack == null) null else { claim ->
                transferLosses === wifiLosses && transferLosses.attempt == attempt && sockets.isActive &&
                    transferLosses.claimLiveNetwork(sockets.network, claim)
            },
            checkCurrent = {
                if (!sessionLive.get() || connectionAttemptId != attempt || sessionSockets !== sockets || !sockets.isActive ||
                    boundNetwork != sockets.network || !cachedHotspotMatchesTarget())
                    throw CancellationException("旧核心启动结果已失效")
                confirmedTarget = checkEndpoint(confirmedTarget)
            },
            prepare = {
                val config = org.json.JSONObject(configure(confirmedTarget)).put("carwith_source_owner", attempt)
                val stationMac = wifiStationSnapshot?.takeIf { it.first == attempt && it.second == sockets.network }?.third
                if (stationMac != null) config.put("wifi_mac_address", stationMac)
                log("SESSION-IDENTITY: wifi_station_mac=${stationMac != null} device_identity_preserved=true")
                io.github.hypercar.navigation.CarWithNavigation.prepareConfig(config.toString())
            },
            start = { json, transfer ->
                val m2proDiagnostics = json.contains("\"m2pro_bluetooth_handoff\":true")
                val iap2Profile = sessionProfile
                val toyotaDiagnostics = sessionProfile?.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID
                val toyotaRoute = if (toyotaDiagnostics) toyotaLibraryRoute(sockets.network, confirmedTarget, toyotaEndpoint) else null
                val corsair = iap2Profile?.id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID
                val corsairLocal = iap2Profile?.useCorsairA2dp == true && json.contains("\"corsair_audio\":\"a2dp\"")
                val callbackOwner = engineCallbacks.begin(nativeMedia = corsairLocal)
                bmwKeyWindow = null
                val engineLosses = wifiLosses
                io.github.hypercar.carui.CarReceiverUi.reset()
                log("CORE-OWNER: start owner=$callbackOwner attempt=$attempt network=${sockets.network}")
                val videoGeneration = videoCapabilityGeneration.incrementAndGet()
                SettingsStore.videoCapabilities.begin(videoGeneration)
                val receiver = sessionReceiverMac
                val recovery = receiver?.let { PairingRecoveryAttempt(it, initialCredentials, initialSource) }
                val bmwId85 = iap2Profile?.id == HeadUnitProfiles.BMW_ID85.id
                val bmwHandoff = if (bmwId85) {
                    val identity = sessionPhoneIdentity?.takeIf {
                        it.first == attempt && it.second.equals(receiver, true)
                    }?.third
                    BmwHandoffDiagnostics(
                        discovery = handoff.confirmsDiscovery(confirmedTarget, sockets.network.networkHandle),
                        invited = advertiser.lastInvitation != null,
                        source = identity?.source,
                        matched = identity?.controllerMatched == true,
                        stationKnown = wifiStationSnapshot?.let { it.first == attempt && it.second == sockets.network } == true,
                        // The CSM worker withdraws its HID registration before the
                        // native writer is notified of a failed or retiring link.
                        readyCurrent = { id, generation ->
                            RustCoreBridge.nativeWifiIap2BarrierReached(id, generation) &&
                                io.github.hypercar.iap2.WifiIap2Bridge.trackKeys(callbackOwner, id)?.generation == generation
                        },
                        stillSilent = { id ->
                            RustCoreBridge.nativeWifiIap2SilentPeer(id) &&
                                io.github.hypercar.iap2.WifiIap2Bridge.trackKeys(callbackOwner, id)?.generation == 0L
                        },
                    )
                } else null
                val bluetoothProfileReceiver = if (bmwId85) {
                    receiver?.takeIf { PairingEvidence.receiverKey(it) != null }
                } else {
                    io.github.hypercar.net.CarNetworkReuse.mac(receiver)?.takeUnless { it == "ff:ff:ff:ff:ff:ff" }
                        ?.takeUnless { address ->
                            io.github.hypercar.headunit.ReceiverCompatibility.isDesktopReceiver(
                                iap2Profile?.id.orEmpty(), io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(address))
                        }
                }
                val bluetoothReceiverCurrent = {
                    sessionLive.get() && connectionAttemptId == attempt && sessionSockets === sockets &&
                        engineCallbacks.isCurrent(callbackOwner) && receiver.equals(sessionReceiverMac, ignoreCase = true)
                }
                fun currentCorsair() = bluetoothProfileReceiver != null &&
                    engineCallbacks.projectionOwner.value == callbackOwner && bluetoothReceiverCurrent() &&
                    iap2?.activePeerAddress?.let { it.equals(bluetoothProfileReceiver, true) } != false
                fun sampleAudioProfiles(stage: String, delayMs: Long) {
                    val tag = when {
                        corsair -> "CORSAIR"
                        iap2Profile?.id == HeadUnitProfiles.GM_CADILLAC_ID -> "CADILLAC"
                        else -> return
                    }
                    if (bluetoothProfileReceiver == null) return
                    scope.launch {
                        delay(delayMs)
                        if (!bluetoothReceiverCurrent()) return@launch
                        val state = CadillacHandoff.audioProfiles(appContext() ?: return@launch, bluetoothProfileReceiver)
                        if (bluetoothReceiverCurrent()) mediaLog.offer("$tag: attempt=$attempt engine=$callbackOwner stage=$stage $state")
                    }
                }
                if (corsair) {
                    mediaLog.offer("CORSAIR: attempt=$attempt a2dp=$corsairLocal targetKnown=${bluetoothProfileReceiver != null} source=$sessionCarSource")
                    sampleAudioProfiles("engine_start", 0)
                    sampleAudioProfiles("start+10s", 10_000)
                } else if (json.contains("\"cadillac_bluetooth_handoff\":true")) sampleAudioProfiles("engine_start", 0)
                val assessmentSource = sessionCarSource
                var assessmentHevc: Boolean? = null
                _snapshots.update { it.clearVideoAssessment() }
                val hfpTrace = appContext()?.takeIf { bmwId85 || bluetoothProfileReceiver != null }
                    ?.let { context ->
                        hfpTimeline.start(context, attempt, callbackOwner,
                            if (bmwId85) receiver else bluetoothProfileReceiver, sessionCallAudioEnabled, bluetoothReceiverCurrent)
                    }
                val displayPeer = receiver?.takeIf { !sessionSystemCarLife || it.equals(iap2?.activePeerAddress, true) }
                val displayKey = PairingEvidence.canvasKey(headUnitProfile.protocolProfileId, displayPeer)
                 val diagnosticNetwork = sockets.network.takeIf { BmwWifiLossPolicy.tracksFeedback(iap2Profile?.id) }
                 connectionDiagnostics.engineStarted(attempt, callbackOwner, receiver, SystemClock.uptimeMillis(),
                     System.currentTimeMillis(), diagnosticNetwork?.networkHandle)?.let { baseline ->
                     publishBmwLinkObservation(attempt, baseline.engine, baseline.at,
                         ConnectionDiagnostics.LinkObservation.WIFI_RADIO, baseline.detail)
                 }
                if (sessionCarSource == "carwith" && carWithEntries.provider(attempt) == CarWithSourceProvider.Oppo) {
                    noteInstrument(callbackOwner, InstrumentEvent.CarPlus)
                }
                if (instrumentMusicMode != io.github.hypercar.settings.InstrumentMusicMode.Standard) {
                    noteInstrument(callbackOwner, InstrumentEvent.LyricsEnabled)
                }
                // Use the engine's session snapshot, never a later settings change.
                val headsetDelegate = lazy {
                    if (!m2proDiagnostics && !corsairLocal) return@lazy null
                    val context = appContext() ?: return@lazy null
                    val policy = if (corsairLocal) {
                        io.github.hypercar.yadea.M2ProHeadset(bluetoothProfileReceiver, mediaLog::offer, ::currentCorsair)
                    } else io.github.hypercar.yadea.M2ProHeadset(receiver, mediaLog::offer)
                    val player = runCatching { io.github.hypercar.yadea.YadeaAudio(context, policy) {} }
                        .getOrElse {
                            val tag = if (corsairLocal) "CORSAIR: A2DP" else "M2PRO: headset"
                            mediaLog.offer("$tag unavailable ${it.javaClass.simpleName}")
                            return@lazy null
                        }
                    if (engineCallbacks.bindHeadset(callbackOwner, player)) player else {
                        player.close()
                        null
                    }
                }
                RustCoreBridge.setListener(EngineEventListener(engineCallbacks, callbackOwner, object : RustCoreBridge.EventListener by rustListener {
                    private val audioOrigin = AudioScheduling.Origin(attempt, callbackOwner, assessmentSource)
                    private val samsungAudio = CarLifeSourcePolicy.samsungAudioDiagnostics(assessmentSource, android.os.Build.MANUFACTURER)

                    private fun scopedModes(line: String): String =
                        if (samsungAudio && line.startsWith("MODES: ") && " audio=" in line)
                            "$line attempt=$attempt engine=$callbackOwner source=system_carlife"
                        else line
                    override fun onPipeline(json: String) {
                        val p = rustListener.acceptPipeline(json, bmwHandoff,
                            if (iap2Profile?.id == HeadUnitProfiles.HONDA_HFT1_ID)
                                io.github.hypercar.iap2.WifiIap2Bridge.hudStatus(callbackOwner) else null) ?: return
                        val hid = p.bmwTrackHid ?: return
                        if (bmwHandoff == null || !bluetoothReceiverCurrent()) return
                        val window = bmwHandoff.window ?: return
                        val report = bmwHandoff.mediaSummary(p,
                            io.github.hypercar.iap2.WifiIap2Bridge.trackKeys(callbackOwner, hid.wifiId),
                            iap2?.trackKeys(bluetoothProfileReceiver, attempt)) ?: return
                        if (connectionDiagnostics.bmwMedia(window, report) && report.emit) {
                            log("BMW-MEDIA: attempt=$attempt engine=$callbackOwner core=${p.generation} ${report.summary}")
                            mediaSummaryWrites.trySend(Unit)
                        }
                    }
                    override fun onQueuedMediaDiagnostic(line: String, eventWallMs: Long) {
                        audioOrigin.forward(mediaLog, scopedModes(line), eventWallMs)
                    }

                    override fun prepareBmwPhoneKey(usage: Int, receivedMs: Long): Runnable? {
                        val keys = bmwPhoneKeys ?: return null
                        return keys.prepare(usage, receivedMs) {
                            bmwPhoneKeys === keys && connectionAttemptId == attempt && sessionSockets === sockets &&
                                engineCallbacks.isCurrent(callbackOwner)
                        }
                    }

                    override fun prepareSamsungTrack(usage: Int, receivedNs: Long, ticket: Long,
                                                     registration: java.util.function.BooleanSupplier?): Runnable? {
                        if (assessmentSource != "system_carlife" || !carWithEntries.samsungTrackKeys(attempt)) return null
                        val context = appContext() ?: return null
                        return MusicBridge.prepareSamsungTrack(context, attempt, callbackOwner, usage, receivedNs, ticket, registration) {
                            sessionLive.get() && connectionAttemptId == attempt && sessionSockets === sockets &&
                                engineCallbacks.isCurrent(callbackOwner) && carWithEntries.samsungTrackKeys(attempt)
                        }
                    }

                    override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {
                        if (assessmentSource == "system_carlife" && frames > 0 && fps > 0) {
                            carWithEntries.noteSystemVideo(attempt, SystemClock.elapsedRealtime())
                        }
                        rustListener.onStats(fps, frames, kbps, audioPlaying, ducking)
                    }

                    override fun onCarLifeMedia(json: String, artwork: ByteArray?) {
                        io.github.hypercar.iap2.Iap2NowPlayingSource.receiveMedia(
                            callbackOwner, json, artwork,
                            carPlus = sessionCarSource == "carwith" && carWithEntries.provider(attempt) == CarWithSourceProvider.Oppo,
                        )
                        if (json.isNotEmpty() && json != "[]") noteInstrument(callbackOwner, InstrumentEvent.CarLife)
                    }

                    override fun onCarLifeStatus(status: Int) {
                        io.github.hypercar.iap2.Iap2NowPlayingSource.carLife.mediaStatus(callbackOwner, status)
                    }

                    override fun onM2ProAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) {
                        if (pcm.isEmpty() && !headsetDelegate.isInitialized()) return
                        if (corsairLocal && pcm.isNotEmpty() && !currentCorsair()) return
                        val player = headsetDelegate.value ?: return
                        when {
                            pcm.isNotEmpty() -> player.offer(tts, rate, channels, pcm)
                            tts && channels == 1 -> player.stop(true)
                            else -> player.configure(tts, 0, 0)
                        }
                    }

                    override fun onState(state: String, detail: String) {
                        if (toyotaDiagnostics && sessionSockets === sockets && connectionAttemptId == attempt &&
                            state in setOf("connected", "failed", "ended", "error")) {
                            mediaLog.offer("TOYOTA-SESSION: attempt=$attempt engine=$callbackOwner " +
                                "network=${sockets.network} state=$state detail=$detail")
                        }
                        if (state == "connected" && sessionSockets === sockets && connectionAttemptId == attempt) {
                            toyotaRoute?.takeIf { it.direct }?.let { proof ->
                                proof.cache?.let { SettingsStore.rememberToyotaLibraryRoute(proof.peer, it) }
                                val request = wifiJoiner?.takeIf { it.ownsLiveRequest(sockets.network) }
                                if (request != null) {
                                    toyotaLiveRoute = ToyotaLiveRoute(proof.peer, sockets.network, request,
                                        confirmedTarget.copy(sourceGeneration = null, dualStack = null, fallbackFrom = null),
                                        proof.ssid, proof.bssid)
                                }
                            }
                        }
                        rustListener.onEngineState(state, detail, callbackOwner, engineLosses, sockets, displayPeer)
                    }

                    override fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
                        receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean, replyGeneration: Long): Boolean =
                        io.github.hypercar.iap2.WifiIap2Bridge.receive(id, ticket, bytes, writtenSynAck, receivedAtMillis,
                            eventChannel, standalone, replyGeneration)

                    override fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean) {
                        val observeTracks = bmwTracks && bmwHandoff != null && profileId == HeadUnitProfiles.BMW_ID85.id
                        if (bmwHandoff != null) {
                            val previous = bmwHandoff.window
                            if (!bmwHandoff.bindWifi(id, attempt = attempt, owner = callbackOwner, enabled = observeTracks,
                                    peer = bluetoothProfileReceiver, markBluetoothIngress = { iap2?.markTrackBoundary() })) return
                            val window = bmwHandoff.window
                            bmwKeyWindow = window
                            val changed = if (window != null) connectionDiagnostics.bindBmwMedia(window)
                                else previous != null && connectionDiagnostics.retireBmwMedia(previous)
                            if (changed) mediaSummaryWrites.trySend(Unit)
                        }
                        hfpTrace?.bindIap2(id)
                        if (toyotaDiagnostics) {
                            mediaLog.offer("TOYOTA-SESSION: attempt=$attempt engine=$callbackOwner WIFI-IAP#$id " +
                                "identity=${if (toyotaRoute == null) "unconfirmed" else if (toyotaRoute.direct) "rfcomm" else "paired_route"}")
                        }
                        io.github.hypercar.iap2.WifiIap2Bridge.start(id, deviceId, deviceName, profileId,
                            bmwTracks = observeTracks,
                            confirmedToyotaRoute = toyotaRoute != null,
                            deviceUuidProfileId = iap2Profile?.takeIf { it.protocolProfileId == profileId }?.id.orEmpty(),
                            sendTransportIdentifier = iap2Profile?.id == HeadUnitProfiles.BMW_ID85.id &&
                                profileId == iap2Profile.id && iap2Profile.sendTransportIdentifier,
                            bluetoothReceiver = bluetoothProfileReceiver.takeIf { iap2Profile?.protocolProfileId == profileId },
                            bluetoothReceiverCurrent = bluetoothReceiverCurrent, projectionOwner = callbackOwner,
                            bluetoothProofTime = {
                                // HFT1 does not participate in Audi/Chery endpoint discovery.
                                initialSource?.takeIf { bluetoothReceiverCurrent() && it.canPublish &&
                                    iap2?.activeEndpointSource === it }?.mfiVerifiedAtMs
                            })
                    }

                    override fun onDisplaySize(width: Int, height: Int, maxFps: Int) {
                        if (sessionCarLifeMode) appContext()?.let { startCarWithSource(it, attempt) }
                        recordDisplaySize(width, height, maxFps, displayKey)
                        _snapshots.update {
                            if (it.connectionAttemptId == attempt) it.copy(receiverVideoTarget =
                                io.github.hypercar.settings.VideoReceiverTarget(assessmentSource, width, height,
                                    maxFps.takeIf { fps -> fps > 0 }, displayPeer, assessmentHevc)
                                    .takeIf { target -> target.width in 320..8192 && target.height in 240..8192 })
                            else it
                        }
                    }

                    override fun onReceiverUi(kind: String, payload: String) {
                        if (kind != "densoOutbackCanvas") {
                            rustListener.onReceiverUi(kind, payload)
                            return
                        }
                        if (!sessionCarLifeMode || sessionSystemCarLife || receiver == null ||
                            !io.github.hypercar.iap2.Iap2Peer.isDensoOutback(receiver) ||
                            sessionSockets !== sockets || boundNetwork != sockets.network) return
                        val area = org.json.JSONObject(payload)
                        val key = PairingEvidence.canvasKey("denso_outback", receiver) ?: return
                        SettingsStore.rememberCarWithDisplay(key, area.optInt("width"), area.optInt("height"),
                            area.optInt("maxFps").takeIf { it > 0 })
                    }

                    override fun onLog(line: String) {
                        if (line.startsWith("CARWITH-CADENCE: ")) {
                            // Keep system service queries off the native video and health tasks.
                            scope.launch {
                                fun currentEngine() = sessionLive.get() && connectionAttemptId == attempt &&
                                    sessionSockets === sockets && engineCallbacks.isCurrent(callbackOwner)
                                if (!currentEngine()) return@launch
                                val provider = carWithEntries.provider(attempt)?.label ?: assessmentSource
                                val thermal = runCatching {
                                    appContext()?.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus
                                }.getOrNull()
                                if (currentEngine()) {
                                    mediaLog.offer("$line attempt=$attempt engine=$callbackOwner provider=$provider thermalStatus=${thermal ?: "na"}")
                                }
                            }
                            return
                        }
                        hfpTrace?.nativeLine(line)
                        if (iap2Profile?.id == HeadUnitProfiles.GM_CADILLAC_ID) {
                            if (line.startsWith("HFP-NATIVE: disable_bluetooth_written ")) {
                                mediaLog.offer("CADILLAC: attempt=$attempt engine=$callbackOwner ${line.substringAfter("HFP-NATIVE: ")}")
                                sampleAudioProfiles("written+2s", 2_000)
                                sampleAudioProfiles("written+90s", 90_000)
                            } else if (line.startsWith("CADILLAC: ")) {
                                mediaLog.offer("$line attempt=$attempt engine=$callbackOwner")
                                return
                            }
                        }
                        if (line.startsWith("HFP-NATIVE: ")) return
                        if (toyotaDiagnostics && (line.startsWith("IAP2-LIBRARY: ") ||
                                line.startsWith("RTSP#") && (" ERROR CSeq=" in line ||
                                    (" TXQ CSeq=" in line && (" GET /info " in line || " POST /pair-verify " in line))))) {
                            mediaLog.offer("$line attempt=$attempt engine=$callbackOwner")
                            return
                        }
                        if (line.startsWith("M2PRO: ") || m2proDiagnostics && MediaDiagnosticLog.queuesM2ProSessionLine(line)) {
                            mediaLog.offer("$line attempt=$attempt engine=$callbackOwner")
                            return
                        }
                        if (line.startsWith("MEDIA-TIMELINE: ")) {
                            if (BmwWifiLossPolicy.tracksFeedback(iap2Profile?.id) && " feedback_ok " in line &&
                                sessionSockets === sockets && engineCallbacks.isCurrent(callbackOwner)) {
                                line.substringAfter("MEDIA-TIMELINE: ").substringBefore(' ').toLongOrNull()
                                    ?.let(sockets::noteFeedbackReply)
                            }
                            val atClose = if (iap2Profile?.id == HeadUnitProfiles.BMW_ID9.id &&
                                " control_read_end " in line && sessionSockets === sockets && engineCallbacks.isCurrent(callbackOwner))
                                _snapshots.value.takeIf { it.connectionAttemptId == attempt && it.pipeline.active }?.pipeline
                            else null
                            if (connectionDiagnostics.mediaEvent(attempt, callbackOwner, line, atClose)) {
                                mediaSummaryWrites.trySend(Unit)
                            }
                            mediaLog.offer(if (toyotaDiagnostics) "$line attempt=$attempt engine=$callbackOwner" else line)
                            return
                        }
                        if (MediaDiagnosticLog.queuesNativeLine(line)) {
                            mediaLog.offer(scopedModes(line))
                            return
                        }
                        if (!line.startsWith("AUDIO-UDP-DROP: ")) {
                            rustListener.onLog(if (line.startsWith("SESSION-CLOSE: "))
                                "$line attempt=$attempt engine=$callbackOwner" else line)
                            return
                        }
                        val receivedBootNs = SystemClock.elapsedRealtimeNanos()
                        scope.launch {
                            fun current() = sessionLive.get() && connectionAttemptId == attempt &&
                                sessionSockets === sockets && boundNetwork == sockets.network &&
                                engineCallbacks.isCurrent(callbackOwner)
                            val sampleStartBootNs = SystemClock.elapsedRealtimeNanos()
                            val wifi = if (current()) runCatching { audioWifiSnapshot(sockets.network) }
                                .getOrElse { "wifiSample=error error=${it.javaClass.simpleName}" }
                            else "wifiSample=session_changed"
                            val sampleEndBootNs = SystemClock.elapsedRealtimeNanos()
                            log("$line attempt=$attempt engine=$callbackOwner network=${sockets.network} " +
                                "receivedBootNs=$receivedBootNs sampleBootNs=$sampleStartBootNs,$sampleEndBootNs " +
                                if (current()) wifi else "wifiSample=session_changed")
                        }
                    }
                    override fun onEventChannel(rtsp: Long, uptime: Long, cause: String, videoTcp: String) {
                        connectionDiagnostics.eventChannel(attempt, callbackOwner, rtsp, uptime, cause, videoTcp)
                        if (cause != "open") mediaSummaryWrites.trySend(Unit)
                    }
                    override fun onReceiverAudioTake(taken: Boolean) {
                        val ticket = engineCallbacks.receiverAudioTake(callbackOwner, taken) ?: return
                        appContext()?.let { context ->
                            MusicBridge.onReceiverAudioTake(context, ticket) {
                                sessionLive.get() && connectionAttemptId == attempt &&
                                    sessionSockets === sockets && engineCallbacks.isCurrent(callbackOwner)
                            }
                        }
                    }
                    override fun onVideoCapabilities(hevcAllowed: Boolean) {
                        if (!sessionLive.get() || connectionAttemptId != attempt || sessionSockets !== sockets ||
                            videoCapabilityGeneration.get() != videoGeneration) return
                        if (SettingsStore.videoCapabilities.accept(videoGeneration, hevcAllowed)) {
                            assessmentHevc = hevcAllowed
                            if (displayKey != null && hevcAllowed) SettingsStore.rememberReceiverHevc(displayKey)
                            _snapshots.update {
                                if (it.connectionAttemptId == attempt) it.copy(
                                    receiverVideoTarget = it.receiverVideoTarget?.copy(hevcAllowed = hevcAllowed)
                                ) else it
                            }
                            log("VIDEO: receiver HEVC allowed=$hevcAllowed preference=${SettingsStore.videoCodec}")
                        }
                    }
                }))
                connectionDiagnostics.mark(attempt, ConnectionDiagnostics.Stage.AIRPLAY_START)
                log("CORE: 准备移交控制 socket（$airplayHost:$airplayPort fd=$fd）")
                if (toyotaDiagnostics) mediaLog.offer("TOYOTA-SESSION: attempt=$attempt engine=$callbackOwner " +
                    "network=${sockets.network} airplay_handoff endpoint=$airplayHost:$airplayPort")
                val started = try {
                    // Match the advertiser → iAP2 lock order used when pinning a Wi-Fi request.
                    synchronized(advertiser) {
                        transfer {
                            confirmedTarget.sourceGeneration?.takeIf { it.rfcommRegistration > 0L }?.let { source ->
                                sockets.bindRfcomm(source.rfcommRegistration, source::isFirstPairTargetCurrent)
                            }
                            proactiveActivation.set(activation)
                            val finalJson = if (m2proDiagnostics) org.json.JSONObject(json).apply {
                                if (optBoolean("m2pro_can_learn") &&
                                    (receiver == null || !canLearnM2Pro(confirmedTarget, receiver))) {
                                    put("m2pro_can_learn", false)
                                }
                            }.toString() else json
                            fun currentRecovery() = bluetoothReceiverCurrent() && sockets.isActive &&
                                boundNetwork == sockets.network && confirmedTarget.sourceIsCurrent && !activation.rejected
                            RustCoreBridge.nativeStart(finalJson, fd, socketProvider(sockets, pending = {
                                val coordinator = iap2
                                recovery != null && currentRecovery() && coordinator?.isSessionActive == true &&
                                    recovery.pending(coordinator.activeRegistration, coordinator.activePeerAddress, freshCredentials())
                            }) { begin, wifiId, bluetoothOnly ->
                                val current = freshCredentials()
                                val coordinator = iap2
                                val gate = if (current != null && coordinator != null && currentRecovery())
                                    recovery?.gate(begin, coordinator.activeRegistration, coordinator.activePeerAddress, current)
                                else null
                                val allowed = gate != null && receiver != null && current != null &&
                                    pairingRecoveryAllowed(gate, receiver, current, sockets.network, confirmedTarget,
                                        handoff, begin, wifiId, bluetoothOnly) && currentRecovery() &&
                                    (!begin || activation.awaitPairingCommit())
                                if (begin || !allowed || bluetoothOnly) {
                                    val link = if (iap2Profile?.id == HeadUnitProfiles.BMW_ID6.id) {
                                        val active = coordinator?.activeEndpointSource
                                        " id6Engine=$callbackOwner btActive=${coordinator?.isSessionActive == true}" +
                                            " initialLink=${initialSource != null} sameLink=${active != null && active === initialSource}" +
                                            " initialCredentials=${initialCredentials != null}"
                                    } else ""
                                    mediaLog.offer("PAIR: attempt=$attempt recovery " +
                                        "begin=$begin wifiProofRequested=${wifiId != 0L} bluetoothOnly=$bluetoothOnly allowed=$allowed " +
                                        "fresh=${current != null} gate=${gate != null} live5703=${current?.let { it.legacyWifiConfiguration || it.matchesLive5703 } == true} " +
                                        "btMfi=${current?.sourceGeneration?.mfiKey() != null}$link")
                                }
                                allowed
                            })
                        }
                    }
                } catch (cancelled: CancellationException) {
                    engineCallbacks.retireIfCurrent(callbackOwner) { SettingsStore.videoCapabilities.clear() }
                    hfpTimeline.retire(callbackOwner)
                    throw cancelled
                }
                if (started) rememberEndpoint(confirmedTarget)
                else hfpTimeline.retire(callbackOwner)
                started
            },
        )
    }

    private fun audioWifiSnapshot(network: Network): String {
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java)
            ?: return "wifiSample=no_connectivity_manager"
        val caps = cm.getNetworkCapabilities(network) ?: return "wifiSample=network_unavailable"
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val info = (caps.transportInfo as? android.net.wifi.WifiInfo)?.takeIf { isWifi }
        val properties = cm.getLinkProperties(network)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val bound = cm.boundNetworkForProcess == network
        return "wifiSample=available wifi=$isWifi processBound=$bound validated=$validated " +
            "if=${properties?.interfaceName ?: "NA"} rssiDbm=${info?.rssi ?: "NA"} " +
            "frequencyMHz=${info?.frequency ?: "NA"} txLinkMbps=${info?.txLinkSpeedMbps ?: "NA"} " +
            "rxLinkMbps=${info?.rxLinkSpeedMbps ?: "NA"} supplicant=${info?.supplicantState ?: "NA"}"
    }

    /** 本轮连接的计时基准（毫秒）；日志里统一打成 `+Nms`，便于定位慢在哪一步。 */
    @Volatile
    private var sessionStageStart: Long = 0L

    /** 本轮已确定的 AirPlay 控制端点；不用于失败后的旧端点重拨。 */
    @Volatile
    private var airplayHost: String? = null
    /** Keep route provenance so a late candidate can be rechecked against the dialing network. */
    private val lateAirplayEndpoint = AtomicReference<CarPlayEndpoint?>(null)
    private val retiredSsidAirplayAddresses = AtomicReference<Set<String>>(emptySet())

    @Volatile
    private var airplayPort: Int = 0

    @Volatile private var fallbackToRemember: io.github.hypercar.net.PhoneIdentitySnapshot.Identity? = null

    /** 当前车机档案（设置里可切换；每次连接重新读取）。 */
    @Volatile private var sessionProfile: HeadUnitProfile? = null
    // Zero keeps the stock receiver policy, even when a profile was changed between sessions.
    internal val mhi2qClusterFps: Int get() =
        if (sessionLive.get() && sessionProfile?.id == HeadUnitProfiles.AUDI_MHI2Q_ID)
            SettingsStore.mhi2qClusterFps else 0
    internal val mhi2qZoomAttempt: Long get() =
        if (sessionLive.get() && sessionProfile?.id == HeadUnitProfiles.AUDI_MHI2Q_ID &&
            sessionCarSource == "car_ui") connectionAttemptId else 0L
    internal fun isBmwId85CallSession(): Boolean = sessionLive.get() && sessionProfile?.id == HeadUnitProfiles.BMW_ID85.id
    internal fun corsairNativeAudio(): Boolean = sessionLive.get() && engineCallbacks.nativeMediaActive()
    private val headUnitProfile: HeadUnitProfile
        get() = sessionProfile ?: HeadUnitProfiles.current().withConnectionSettings()

    /** 相对 [sessionStageStart] 的毫秒数，用于阶段日志前缀。 */
    private fun stageMs(): Long =
        if (sessionStageStart == 0L) 0L else System.currentTimeMillis() - sessionStageStart

    @Volatile
    private var connecting = false

    /** 在途连接协程：下车/停止时必须取消，否则它会一直等 iAP2 端点（`connecting` 卡 true）。 */
    @Volatile
    private var connectJob: Job? = null

    /**
     * 本轮 ACL 连上的车机地址。传给 iAP2 作出站目标/入站白名单：
     * 只拨这台车、只收它的连入，避免把时间花在 HI-BOX 等旧 dongle 上。
     */
    @Volatile
    private var aclCarMac: String? = null
    private data class ManualAclAttempt(val id: Long, val startedAt: Long)
    @Volatile private var manualAclAttempt: ManualAclAttempt? = null
    private class AclDiscoverabilityEdge(
        val device: BluetoothDevice,
        val ticket: AclDiscoverabilityTicket,
        val manualAttempt: ManualAclAttempt?,
        val liveConnection: ConnectionDiagnostics.LiveAclConnection?,
    )
    private val aclDiscoverabilityChanges = Any()
    private val aclDiscoverabilityEdge = AtomicReference<AclDiscoverabilityEdge?>(null)
    private val cachedHotspotAcl = CarHotspotReconnect.AclTrigger()
    @Volatile private var observingBluetoothState = false

    internal val t113Reconnect = T113Reconnect()

    internal fun recordLiveCarAcl(address: String, connected: Boolean, observedAt: Long) {
        t113Reconnect.acl(address, connected, observedAt) { io.github.hypercar.iap2.RfcommTransport.lastRegistration }
        if (observingBluetoothState) connectionDiagnostics.recordLiveAcl(address, connected, observedAt)
    }

    private fun observeBluetoothState(context: Context) {
        connectionDiagnostics.clearLiveAcl()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                    intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) != BluetoothAdapter.STATE_ON) {
                    connectionDiagnostics.clearLiveAcl()
                    cachedHotspotAcl.disconnected()
                    activeEndpointInbox.get()?.second?.signalStateChanged()
                }
            }
        }
        observingBluetoothState = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
    }

    private fun liveCarAclConnected(context: Context, address: String): Boolean? {
        val enabled = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull()
        if (enabled != true) connectionDiagnostics.clearLiveAcl()
        return if (enabled == false) false else connectionDiagnostics.liveAclConnected(address)
    }

    /** 车机此刻是否在范围内：蓝牙链路现在是通的，或手机正连着这台车机记住的 Wi-Fi。 */
    private fun carLinkPresent(context: Context, address: String): Boolean =
        liveCarAclConnected(context, address) == true ||
            io.github.hypercar.bluetooth.BtProfiles.connectedNames(context, address, classicOnly = true).isNotEmpty() ||
            address.equals(knownWifiReceiver(wifiSsidFromApi(context)), ignoreCase = true)

    internal fun onCarAclDisconnected(address: String, profileDrop: Boolean, observedAt: Long): Boolean =
        synchronized(targetCarChanges) {
            projectionTargetEpoch.retireAcl(address)
            cachedHotspotAcl.onDisconnect(address, profileDrop, observedAt,
                retainForBmwWifiHandoff = headUnitProfile.usesBmwCtrlRecovery).also {
                activeEndpointInbox.get()?.second?.signalStateChanged()
            }
        }

    internal fun recordProfileDropAcl(address: String, observedAt: Long) {
        connectionDiagnostics.recordAcl(address, false, observedAt, profileDrop = true)
    }
    // Only a manual retry may keep an already-open shell window across attempt teardown.
    @Volatile private var discoveryHandoff: DiscoverabilityHandoff? = null

    /** Identity pinned to a known Wi-Fi resume; never reuse another receiver's Bluetooth identity. */
    @Volatile private var wifiReceiverMac: String? = null
    @Volatile private var sessionReceiverMac: String? = null
    @Volatile private var sessionWifiSsid: String? = null
    private val announcedHotspot = AtomicReference<Pair<Long, BluetoothHotspot>?>(null)
    private class PendingCarHotspot(
        val attempt: Long,
        val receiver: String,
        val network: Network,
        val credentials: CarHotspotReconnect.Credentials,
    )
    private val pendingCarHotspot = AtomicReference<PendingCarHotspot?>(null)
    @Volatile private var wifiStationSnapshot: Triple<Long, Network, String>? = null
    private class WifiStandbyMonitor(
        val callback: ConnectivityManager.NetworkCallback,
        val signals: WifiReconnectSignals,
        val stations: Map<Network, android.net.wifi.WifiInfo>,
        val shellProbe: DualWifiShellProbe = DualWifiShellProbe(),
    )
    @Volatile private var wifiReconnectMonitor: WifiStandbyMonitor? = null
    private var wifiReconnectCheck: Job? = null
    private data class RecoveryApProof(val advertiser: CarPlayCtrlAdvertiser, val network: Network, val receiver: String,
                                       val bssid: String?)
    private data class SessionWifiObservation(val monitor: ConnectivityManager.NetworkCallback, val network: Network,
                                              val info: android.net.wifi.WifiInfo?)
    private val recoveryApProof = AtomicReference<RecoveryApProof?>(null)
    @Volatile private var sessionWifiObservation: SessionWifiObservation? = null
    @Volatile private var sessionNetworkMonitor: ConnectivityManager.NetworkCallback? = null

    // ---- 掉线自动重连（方案 A-3）----
    // 车机侧链路断开（ACL 掉、AirPlay 会话结束、车机重启）后自动重新建链，
    // 不需要用户去点「连接」。用户主动断开时置 userDisconnectRequested，不再重连。
    @Volatile private var reconnectJob: Job? = null
    private var sessionUiJob: Job? = null
    @Volatile private var sessionCarSource = "car_ui"
    @Volatile internal var instrumentMusicMode = io.github.hypercar.settings.InstrumentMusicMode.Standard
        private set
    @Volatile private var sessionCallAudioEnabled = false
    @Volatile private var sessionSelfCallAudio = false
    @Volatile private var bmwPhoneKeys: io.github.hypercar.carui.BmwPhoneKeys? = null
    @Volatile private var carPlusWechat = false
    internal fun wechatEnabled() = sessionLive.get() && (sessionSelfCallAudio || carPlusWechat)
    private fun bmwPhoneKeysEnabled() = sessionLive.get() && CarLifeSourcePolicy.bmwPhoneKeys(
        sessionCarSource, carWithEntries.provider(connectionAttemptId), sessionProfile?.id, sessionCallAudioEnabled)
    internal fun selfCallsEnabled() = sessionLive.get() && sessionSelfCallAudio
    private val sessionCarLifeMode: Boolean get() = CarLifeSourcePolicy.isGateway(sessionCarSource)
    private val sessionSystemCarLife: Boolean get() = sessionCarSource == "system_carlife"
    @Volatile private var sessionIdentity: PairingIdentityFiles.Location? = null
    @Volatile private var sessionPhoneIdentity: Triple<Long, String, io.github.hypercar.net.PhoneIdentitySnapshot.Identity>? = null
    private var automaticResumeJob: Job? = null
    private val automaticModeRequest = AtomicLong()
    private val projectionTargetEpoch = ProjectionTargetEpoch()
    private val pendingPause = AtomicReference<ConnectionStopPolicy.AcceptedPause?>()

    val automaticPauseRemaining: Long get() = appContext()?.let {
        io.github.hypercar.autowake.AutomaticConnectionResume.remaining(it)
    } ?: 0L
    private val standbyEnabled: Boolean get() = SettingsStore.autoConnect && !SettingsStore.standbyPaused
    val automaticConnectionAllowed: Boolean get() = SettingsStore.projectionTarget == ProjectionTarget.CarPlay &&
        pendingPause.get()?.attempt != connectionAttemptId && automaticPauseRemaining == 0L && standbyEnabled

    private fun scheduleAutomaticResume(context: Context) {
        automaticResumeJob?.cancel()
        automaticResumeJob = null
        val remaining = automaticPauseRemaining
        runCatching { io.github.hypercar.autowake.AutomaticConnectionResume.schedule(context, remaining) }
            .onFailure { log("AUTO: 暂停恢复闹钟未登记：${it.message}；保留进程内定时器") }
        if (!SettingsStore.autoConnect || remaining <= 0) return
        automaticResumeJob = scope.launch {
            delay(remaining)
            startAutomaticListening(context) // recheck the persisted deadline before restoring listeners
        }
    }

    /** 连续失败次数（成功进 connected 时清零），用来做退避与上限。 */
    private val reconnectBudget = ReconnectBudget()
    @Volatile private var sessionWifiWakeReceiver: String? = null
    @Volatile private var sessionWifiWakePeer: String? = null
    @Volatile private var pendingExtraWifiWake: PendingExtraWifiWake? = null
    // Keep the seed after releasing a failed reservation so an unchanged hotspot cannot loop in the live wait.
    private var latestExtraWifiWake: PendingExtraWifiWake? = null
    private var extraWifiWakeBlockedBy: Pair<WifiReconnectSignals.ExtraWakeClaim, WifiJoiner>? = null
    @Volatile private var lastConnectInviteNudgeAt = 0L
    @Volatile private var lastHandoffInviteNudgeAt = 0L
    /** True while bound and waiting for ctrl invite / inbound iAP2 (not while streaming). */
    @Volatile private var awaitingCarInvitation = false
    private data class RetiredInvitationWait(val attempt: Long, val carSelection: Long)
    @Volatile private var retiredInvitationWait: RetiredInvitationWait? = null

    private fun invitationWaitRetired(attempt: Long): Boolean = retiredInvitationWait?.let {
        it.attempt == attempt && it.carSelection == projectionTargetEpoch.captureCarSelection()
    } == true

    /**
     * [Iap2Bluetooth.sessionStartCount] when this connect round started.
     * The process counter is not cleared on standby, so "this round" is the delta.
     */
    @Volatile private var roundSessionBaseline = 0
    @Volatile private var hcp3AudioHandoff: Hcp3AudioHandoff? = null

    @Volatile
    private var userDisconnectRequested = false

    /** 本次会话是否真正建立过链路（没建过就不要无限重连：那不是"掉线"）。 */
    @Volatile
    private var sessionHadLink = false

    /**
     * 会话资源是否还活着（蓝牙协商/WiFi 绑定/Rust 引擎）。拆除用它做幂等闸门：
     * 重复的 ACL 断开广播、service 二次转交都只会真正拆一次。
     */
    private val sessionLive = AtomicBoolean(false)

    /** 持有移交 Rust 的网络句柄（推流期间不能释放）。 */
    private val ctrlNetworkLock = Any()
    private val ctrlTargetProofLock = Any()
    /** VW may advertise on the current Wi-Fi before identifying it as the car's network. */
    @Volatile private var unverifiedInvitationNetwork: Network? = null
    @Volatile
    private var boundNetwork: Network? = null
        set(value) = synchronized(ctrlNetworkLock) {
            if (field != value) {
                unverifiedInvitationNetwork = null
                val advertiser = ctrlAdvertiser
                if (advertiser == null) {
                    recoveryApProof.set(null)
                    sessionWifiObservation = null
                    field = value
                } else {
                    advertiser.selectNetworkProof(value)
                    synchronized(advertiser) {
                        recoveryApProof.set(null)
                        sessionWifiObservation = null
                        field = value
                        advertiser.selectNetwork(value)
                    }
                }
            }
        }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            val app = context.applicationContext
            logs.setRecording(SettingsStore.debugLogEnabled)
            MfiCertificateExports.current.recording = logRecording
            _snapshots.update { it.copy(logRecording = logRecording) }
            val summaries = MediaSummaryStore(java.io.File(app.filesDir, "hypercar-media-summaries.txt"))
            mediaSummaryStore = summaries
            diskLogs = SessionLogFile(app.filesDir, clearSummaries = summaries::clear)
            appCtx = app
            installCrashHandler()
            scope.launch {
                // Restore history before publishing any new entries, off the startup thread.
                runCatching { diskLogs.recoverCrash() }.onFailure { AsyncLogcat.e("HyperCar", "Crash recovery failed", it) }
                runCatching { restoreDiskLogTail() }.onFailure { AsyncLogcat.w("HyperCar", "Log restore failed", it) }
                runCatching { diskLogs.append(listOf("===== HyperCar 启动 =====")) }
                    .onFailure { AsyncLogcat.w("HyperCar", "Log open failed", it) }
                logs.run()
            }
            scope.launch {
                ShizukuTools.status.collect { state ->
                    refreshSystemState()
                    if (state == io.github.hypercar.shizuku.ShizukuState.Ready && SettingsStore.autoConnect &&
                        SettingsStore.carSource == "car_ui" && !hasCurrentSession) startAutomaticListening(app)
                }
            }
            scope.launch {
                projectionOwner.collectLatest { owner ->
                    if (owner != null && SettingsStore.carRingtone) {
                        observeCarRingtone(app) { state ->
                            engineCallbacks.notifyMediaPlayback(owner) {
                                sessionLive.get() && projectionOwner.value == owner &&
                                    RustCoreBridge.nativeSetCarRingtone(state)
                            }
                        }
                    }
                }
            }
            scope.launch {
                projectionOwner.collectLatest { owner ->
                    if (owner == null || !bmwPhoneKeysEnabled()) return@collectLatest
                    val attempt = connectionAttemptId
                    val keys = io.github.hypercar.carui.BmwPhoneKeys(app, carPlusWechat) {
                        projectionOwner.value == owner && connectionAttemptId == attempt && bmwPhoneKeysEnabled()
                    }
                    bmwPhoneKeys = keys
                    try { keys.observe() } finally { bmwPhoneKeys = null }
                }
            }
            scope.launch {
                projectionOwner.collectLatest { owner ->
                    if (owner != null && (sessionCarSource == "car_ui" || carPlusWechat && bmwPhoneKeysEnabled())) {
                        io.github.hypercar.carui.WechatCalls.observe(app, carPlus = sessionCarSource == "carwith")
                    }
                }
            }
            observeBluetoothState(app)
            observeSessionScreen(app)
            scope.launch {
                audioScheduling.run { line, epoch ->
                    if (logRecording && epoch == logs.epoch) audioScheduling.observe(line, System.nanoTime(), epoch)?.let {
                        val state = AudioScheduling.backgroundState(appContext())
                        if (audioScheduling.isCurrent(line)) {
                            logs.enqueue("$it $state", AsyncLogQueue.Source.MEDIA, expectedEpoch = epoch)
                        }
                    }
                }
            }
            scope.launch {
                for (signal in mediaSummaryWrites) {
                    runCatching { summaries.saveCurrent(connectionDiagnostics) }
                        .onFailure { AsyncLogcat.w("HyperCar", "Media summary write failed", it) }
                }
            }
            // 环境自述：设备/系统/SDK/App 版本一次写进日志（导出时也会再写一份到文件头）。
            // 排查第一件事就是「哪台机、什么系统、哪个版本」，缺了它只能靠猜。
            log("ENV: ${DeviceInfo.fullSummary(app)}")
            val startupLogEpoch = logs.epoch
            scope.launch { captureCrashArtifacts(startupLogEpoch) }
            // ACL 广播唤醒入口（receiver → handler）：优先经 FGS 拿前台豁免与持锁，
            // 服务起来后再触发真正会话（handler 幂等，service 二次进入走直连分支）
            AutoStart.handler = handler@{ ctx, device, connected, observedAt, serviceStart ->
                val app = ctx.applicationContext
                val address = runCatching { device.address }.getOrNull()
                val forwarded = serviceStart != null
                if (!forwarded && address != null) {
                    connectionDiagnostics.recordAcl(address, connected, observedAt)
                }
                if (!connected) {
                    val cleanup = address?.let {
                        // Keep the discoverability edge for its short lifetime. HFP can disconnect before RFCOMM dials.
                        iap2?.captureBluetoothLost(address)
                    }
                    if (cleanup != null) scope.launch { cleanup() }
                }
                if (connected && !automaticConnectionAllowed) {
                    if (!forwarded && address != null) synchronized(targetCarChanges) {
                        val manual = manualAclAttempt
                        if (manual != null && observedAt >= manual.startedAt && manualAclStillCurrent(manual, address)) {
                            val edge = captureAclDiscoverability(device, false, observedAt, manual)
                            if (edge?.ticket?.pendingFor(manual.id) == true) ReconnectDiscoverability.wakeFromAcl()
                        }
                    }
                    if (SettingsStore.autoConnect) startAutomaticListening(app)
                    return@handler
                }
                if (!connected && !hasCurrentSession && !automaticConnectionAllowed) return@handler
                if (connected) {
                    if (forwarded && !isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return@handler
                    if (!StartupRequirements.read(app).canForwardWake) {
                        startAutomaticListening(app)
                        return@handler
                    }
                    // 记住刚连上 ACL 的车机：本轮 iAP2 只拨/只收这台，别再去碰
                    // HI-BOX 之类已配对的旧 dongle（每次 RFCOMM 失败都白占栈、添噪音，
                    // 2026-10-25 现场日志里 10 分钟里一半是它们的连接失败）
                    val edgeForService = address?.let {
                        synchronized(targetCarChanges) {
                            val target = SettingsStore.targetCarMac
                            if (target != null && !target.equals(address, ignoreCase = true) ||
                                serviceStart != null && !isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return@handler
                            val edge = if (forwarded) null else projectionTargetEpoch.observeAcl(address, observedAt)
                            if (edge != null) {
                                if (SettingsStore.isCarPaired(address) && knownAclCar(device, address, target)) {
                                    cachedHotspotAcl.connected(address, observedAt, edge)
                                } else {
                                    cachedHotspotAcl.disconnected()
                                }
                                activeEndpointInbox.get()?.second?.signalStateChanged()
                            }
                            if (address != aclCarMac) {
                                aclCarMac = address
                                if (target == null && currentWifiRetryPeer() == null) iap2?.wakeOutboundForTarget()
                                log("AUTO: 本轮 iAP2 目标锁定为 ACL 车机 $address（${bluetoothName(device) ?: "?"}）")
                            }
                            CarProfileGuard.noteCar(address)
                            edge
                        }
                        // 音频 profile 干预受车机档案控制；是否为本次失败根因仍需实车验证。
                    } ?: if (forwarded) null else return@handler
                    updateCarProfileGuard(app)
                    val serviceAcl = serviceStart?.source as? ProjectionTargetEpoch.Wake.Acl
                    if (address != null && (!forwarded || serviceAcl?.let(projectionTargetEpoch::hasLiveAcl) == true))
                        CarProfileGuard.onCarConnected(app, device, address)
                    val edge = captureAclDiscoverability(device, forwarded, observedAt)
                    val aclWake = address?.let { ConnectionDiagnostics.AclWake(it, observedAt) }
                    if (hasCurrentSession) {
                        // A genuine ACL edge may queue discoverability; it never starts AirPlay here.
                        val attempt = connectionAttemptId
                        if (sessionLive.get() && attempt == connectionAttemptId) edge?.ticket?.assign(attempt)
                        val ticketPending = edge?.ticket?.pendingFor(attempt) == true
                        if (ticketPending) ReconnectDiscoverability.wakeFromAcl()
                        scope.launch {
                            if (serviceStart != null && !isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return@launch
                            nudgeInvitationDiscovery(app, "ACL 连上", expectedAttempt = attempt,
                                discoverableArmed = ticketPending)
                        }
                    } else if (!HyperCarService.isRunning && edgeForService != null) {
                        runCatching {
                            app.startForegroundService(HyperCarService.startIntent(app, device, edgeForService))
                        }.onFailure {
                            // FGS 被系统拦（未授悬浮窗等）：降级直接连接（进程可能被回收）
                            log("AUTO: FGS 启动被拦（${it.message}）——降级直接拉起会话")
                            connectAutomatically(app, aclEdge = edge, aclWake = aclWake)
                        }
                    } else {
                        connectAutomatically(app, aclEdge = edge, aclWake = aclWake, serviceStart = serviceStart)
                    }
                } else {
                    // An ACL broadcast has no connection generation. The RFCOMM reader,
                    // the bound network monitor and RTSP each own their transport's end.
                    val attempt = connectionAttemptId
                    if (sessionLive.get() && RustCoreBridge.nativeCanKeepWifiSession()) {
                        iap2?.pauseOutboundForWifi()
                        log("HANDOFF: ACL 退场，保留 RFCOMM 收发与当前 Wi-Fi CarPlay 会话")
                    } else if (hasCurrentSession && !streaming && !hasAirPlayTransport) {
                        scope.launch {
                            val announced = currentBluetoothHotspot(attempt)
                            if (address != null && announced != null && !announced.peer.equals(address, true)) return@launch
                            val bound = boundNetwork != null
                            val present = bound || announced?.let { hotspotAssociation(app, it).associated } == true ||
                                knownCarWifiAssociated(app)
                            if (connectionAttemptId != attempt || !AclHandoffKeep.shouldRefreshInvitation(
                                    sessionLive.get(), streaming || hasAirPlayTransport, present)) return@launch
                            nudgeInvitationDiscovery(app, "ACL 退场交 Wi-Fi", handoffToWifi = true, expectedAttempt = attempt)
                        }
                    }
                }
                if (!forwarded) logAclEvent(device, connected)
            }
            // Rust 回调 → 快照（Rust 工作线程回调，直接改 StateFlow 是安全的）
            RustCoreBridge.setListener(rustListener)
        }
            // 首启时快照还没读过系统态：这里先算一次（否则 Shizuku 已授权也显示降级模式）
            push()
    }

    /**
     * ACL 事件日志只接收原始广播，短时间的重复广播去重；
     * 车机若在极短时间内反复重建 ACL，也不会把日志刷满（见 [log] 的限流兜底）。
     */
    private fun logAclEvent(device: BluetoothDevice, connected: Boolean) {
        val name = bluetoothName(device) ?: "未知设备"
        val address = runCatching { device.address }.getOrNull() ?: "?"
        val key = "$address/$connected"
        val now = SystemClock.elapsedRealtime()
        if (key == lastAclEventKey && now - lastAclEventAt < ACL_EVENT_LOG_DEDUPE_MILLIS) {
            lastAclEventAt = now
            return
        }
        lastAclEventKey = key
        lastAclEventAt = now
        log("AUTO: 车机蓝牙 ${if (connected) "连上" else "断开"}（$name）")
    }

    /** handler 只在主线程（receiver/service 都是主线程）调用，无需加锁。 */
    private var lastAclEventKey: String? = null
    private var lastAclEventAt = 0L

    // ---------------------------------------------------------------- 对 UI

    val hasCurrentSession: Boolean get() = sessionLive.get() || connecting || streaming
    // Keep ownership through the last encoder/audio cleanup, including service destruction.
    private val browserOwner = java.util.concurrent.atomic.AtomicReference<Any?>()
    internal suspend fun claimBrowserSource(owner: Any): Boolean = autoConnectChanges.withLock {
        SettingsStore.projectionTarget == ProjectionTarget.Browser && !hasCurrentSession &&
            _snapshots.value.link !is LinkState.Stopping && !yadeaSourceOwned &&
            !YadeaProjectionService.sessionState.value.active && browserOwner.compareAndSet(null, owner)
    }

    internal fun releaseBrowserSource(owner: Any) {
        browserOwner.compareAndSet(owner, null)
    }

    private val yadeaOwner = java.util.concurrent.atomic.AtomicLong()
    internal val yadeaSourceOwned: Boolean get() = yadeaOwner.get() != 0L
    private val yadeaScanHandoff = YadeaScanHandoff(YadeaP2p::closeAndAwait)

    internal suspend fun registerYadeaScanner(scanner: YadeaP2p): Boolean = autoConnectChanges.withLock {
        if (!SettingsStore.yadea.allowsWifiDirect(SettingsStore.projectionTarget) || scanner.closing ||
            yadeaOwner.get() != 0L || YadeaProjectionService.sessionState.value.active) return@withLock false
        yadeaScanHandoff.track(scanner)
        if (!SettingsStore.yadea.allowsWifiDirect(SettingsStore.projectionTarget)) {
            scanner.close()
            return@withLock false
        }
        !scanner.closing
    }

    internal suspend fun claimYadeaSource(): Long = autoConnectChanges.withLock {
        if (SettingsStore.projectionTarget != ProjectionTarget.Yadea ||
            hasCurrentSession || yadeaOwner.get() != 0L) return@withLock 0L
        connectionDiagnostics.reserveAttemptId().also { yadeaOwner.set(it) }
    }

    internal fun setProjectionTarget(context: Context, target: ProjectionTarget) {
        val app = context.applicationContext
        scope.launch {
            val changed = autoConnectChanges.withLock {
                if (browserOwner.get() != null || hasCurrentSession || yadeaOwner.get() != 0L || _snapshots.value.link is LinkState.Stopping ||
                    YadeaProjectionService.sessionState.value.active || SettingsStore.projectionTarget == target) {
                    return@withLock false
                }
                if (SettingsStore.projectionTarget == ProjectionTarget.Yadea && !yadeaScanHandoff.closeCurrent())
                    log("YADEA: 切换投屏目标时扫描清理未在期限内确认")
                synchronized(targetCarChanges) {
                    projectionTargetEpoch.advance()
                    _snapshots.update { it.copy(receiverPairingRecovery = null) }
                    cachedHotspotAcl.disconnected()
                    SettingsStore.projectionTarget = target
                }
                if (target != ProjectionTarget.CarPlay) stopStandbyListening(standbyReady = false)
                else if (SettingsStore.headUnitProfileId == HeadUnitProfiles.BMW_ID85.id)
                    reconnectBudget.grantWifiWakeAfterProjectionSwitch()
                true
            }
            if (!changed) return@launch
            SettingsRevision.bump()
            if (target == ProjectionTarget.CarPlay) startAutomaticListening(app)
        }
    }

    internal fun releaseYadeaSource(owner: Long) {
        yadeaOwner.compareAndSet(owner, 0L)
    }

    internal val hasAirPlayTransport: Boolean get() = sessionLive.get() && sessionSockets?.blocksBluetoothInbound == true

    /**
     * 会话是否已在途：车机已经应答（CarPlay 已被激活、Wi-Fi 链路或投屏已建立）。
     * 出站敲门循环的第三道闸门——车机把会话搬到 Wi-Fi 后蓝牙侧不再有 RFCOMM 会话，
     * 此时再敲门只会和正在跑的会话互相踩。
     */
    internal val sessionInFlight: Boolean get() = hasCarPlayActivation()

    internal fun hasCarPlayActivation(): Boolean {
        if (hasAirPlayTransport || streaming) return true
        val source = ctrlAdvertiser ?: return false
        val network = boundNetwork ?: return false
        // Even a provisional Wi-Fi binding can receive the current receiver's ctrl request.
        // Defer format changes only. Endpoint selection still requires the normal route checks.
        return sessionLive.get() && source.attemptId == connectionAttemptId &&
            !invitationWaitRetired(source.attemptId) && ctrlAdvertiser === source &&
            source.blocksAvailabilityOn(network)
    }
    internal fun endedAirPlayOwnsRfcomm(registration: Long): Boolean =
        sessionSockets?.endedWithRfcomm(registration) == true

    /** Source eligibility. Each iAP2 link checks its peer's declaration and subscriptions. */
    @Volatile private var hudSessionEnabled = false
    private val selfNavigationProvider get() = appContext()?.let(io.github.hypercar.carui.MapApps::selectedForNavigation)
    internal val hudNavigationAllowed: Boolean get() = hudSessionEnabled && hasCurrentSession &&
        sessionCarSource == SettingsStore.carSource &&
        (sessionCarLifeMode || selfNavigationProvider?.let {
            it.supportsAmapOutputs || it == io.github.hypercar.carui.MapProvider.GOOGLE ||
                (it == io.github.hypercar.carui.MapProvider.BAIDU && sessionCarSource == "car_ui")
        } == true)
    internal val googleHudNavigationAllowed: Boolean get() =
        hudSessionEnabled && hasCurrentSession && sessionCarSource == SettingsStore.carSource &&
            !sessionCarLifeMode && selfNavigationProvider == io.github.hypercar.carui.MapProvider.GOOGLE
    internal val baiduHudNavigationAllowed: Boolean get() =
        hudSessionEnabled && selfMapSession && sessionCarSource == "car_ui" && sessionCarSource == SettingsStore.carSource &&
            selfNavigationProvider == io.github.hypercar.carui.MapProvider.BAIDU
    internal val carWithHudNavigationAllowed: Boolean get() = hudNavigationAllowed && sessionCarLifeMode
    // Link and phone notifications must never feed an Auto route.
    private val selfMapSession get() = hasCurrentSession && !sessionCarLifeMode && !SettingsStore.carLifeMode
    internal val mapNavigationAllowed get() = selfMapSession &&
        selfNavigationProvider == io.github.hypercar.carui.MapProvider.AMAP
    internal val autoMapNavigationAllowed get() = selfMapSession && sessionCarSource == SettingsStore.carSource &&
        selfNavigationProvider == io.github.hypercar.carui.MapProvider.AMAP_AUTO
    internal val selfInstrumentProvider get() = if (selfMapSession)
        selfNavigationProvider?.takeIf {
            it.supportsInstrumentMap && (!it.needsMapTaskCheck ||
                sessionCarSource == "car_ui" && sessionCarSource == SettingsStore.carSource)
        } else null
    internal val selfInstrumentMapAllowed get() = selfInstrumentProvider != null
    private val sessionInstrumentMapEnabled: Boolean get() = when (sessionCarSource) {
        "carwith" -> SettingsStore.carWithInstrumentMap
        "system_carlife" -> SettingsStore.systemCarLifeInstrumentMap
        else -> false
    }
    internal val xiaomiInstrumentMapSelected: Boolean get() = sessionCarSource == "carwith" &&
        carWithEntries.provider(connectionAttemptId) == CarWithSourceProvider.Xiaomi
    internal val projectedInstrumentMapSelected: Boolean get() =
        carWithEntries.mapOwner(connectionAttemptId, sessionInstrumentMapEnabled) != null

    internal val carWithInstrumentMapAllowed: Boolean get() = carWithHudNavigationAllowed &&
        carWithEntries.mapOwner(connectionAttemptId, sessionInstrumentMapEnabled) != null

    internal val carWithHudMapAllowed: Boolean get() = sessionCarSource == "carwith" &&
        carWithHudNavigationAllowed && carWithEntries.hudMapOwner(connectionAttemptId) != null

    // A single grant snapshot ties the broker to its revision, even on a rapid same-Binder regrant.
    internal val instrumentMapAccess get() = cachedMapAccess(hudOnly = false)
    internal val mapObservationAccess get() = cachedMapAccess(hudOnly = !carWithInstrumentMapAllowed)
    private fun mapAccessAllowed(hudOnly: Boolean) =
        if (hudOnly) carWithHudMapAllowed && io.github.hypercar.core.CarWithInstrumentMap.hudWindowRequested
        else carWithInstrumentMapAllowed

    private fun cachedMapAccess(hudOnly: Boolean): CarWithEntryGate.MapAccess? {
        val attempt = connectionAttemptId
        if (!mapAccessAllowed(hudOnly)) return null
        val grant = ShizukuTools.currentGrant ?: return null
        return carWithEntries.cachedMapAccess(attempt, true, grant.revision, grant.binder, hudOnly)
            ?.takeIf { grant === ShizukuTools.currentGrant }
    }

    internal fun verifyInstrumentMapAccess() = verifyMapAccess(hudOnly = false)
    internal fun verifyMapObservationAccess() = verifyMapAccess(hudOnly = !carWithInstrumentMapAllowed)

    private fun verifyMapAccess(hudOnly: Boolean): CarWithEntryGate.MapAccess? {
        val attempt = connectionAttemptId
        if (!mapAccessAllowed(hudOnly)) return null
        val grant = ShizukuTools.verifyGrant() ?: return null
        val access = carWithEntries.mapAccess(attempt, mapAccessAllowed(hudOnly), grant.revision, hudOnly) {
            grant.binder.takeIf { grant === ShizukuTools.currentGrant }
        }
        return access?.takeIf { it === cachedMapAccess(hudOnly) }
    }

    private val mapBinding = java.util.concurrent.atomic.AtomicBoolean()
    private val mapRecovery = MapShellRecovery()

    internal fun mapShellReady(access: CarWithEntryGate.MapAccess) = mapRecovery.ready(access)

    internal fun restoreMapService(access: CarWithEntryGate.MapAccess) {
        val app = appContext() ?: return
        if (access !== mapObservationAccess || !mapBinding.compareAndSet(false, true)) return
        scope.launch {
            try {
                if (access !== mapObservationAccess || SpikeShell.mapServiceBinder != null) return@launch
                val start = android.os.SystemClock.elapsedRealtime()
                val lane = mapRecovery.begin(access, start) ?: return@launch
                log("CARWITH-MAP: grant=ready shell=missing bind=$lane")
                val result = if (lane == MapShellRecovery.Lane.MAP) {
                    SpikeShell.bindIsolatedMap(app, access.broker) { access === mapObservationAccess }
                } else {
                    // Recheck after taking the shared bind mutex. Never reprobe or detach a
                    // host just established by a call, projection or audio capture.
                    SpikeShell.connect(app, mapOnly = true) { access === mapObservationAccess && !SpikeShell.isConnected() }
                }
                if (access !== verifyMapObservationAccess()) return@launch
                val now = android.os.SystemClock.elapsedRealtime()
                if (SpikeShell.mapServiceBinder != null) {
                    mapRecovery.ready(access)
                    log("CARWITH-MAP: shell=ready bind=$lane elapsedMs=${now - start} resample=true")
                    io.github.hypercar.core.CarWithInstrumentMap.serviceReady(access)
                } else {
                    val wait = mapRecovery.failed(access, now, result == io.github.hypercar.spike.CALLBACK_TIMEOUT)
                    log("CARWITH-MAP: shell=$result bind=$lane elapsedMs=${now - start} retryMs=$wait")
                }
            } finally { mapBinding.set(false) }
        }
    }
    internal val systemCarLifeBmwHudTripAllowed: Boolean get() = carLifeLinkTripAllowed &&
        CarLifeSourcePolicy.roundedHudTrip(sessionCarSource, headUnitProfile)
    internal val systemCarLifeLinkAllowed: Boolean get() = sessionSystemCarLife && carLifeLinkTripAllowed
    internal val carWithBmwHudTripContinuityAllowed: Boolean get() = carWithHudNavigationAllowed && sessionCarSource == "carwith"
    internal val carPlusLinkTripAllowed: Boolean get() = carLifeLinkTripAllowed && sessionCarSource == "carwith" &&
        carWithEntries.provider(connectionAttemptId) == CarWithSourceProvider.Oppo
    internal val carLifeLinkTripAllowed: Boolean get() = carWithHudNavigationAllowed &&
        CarLifeSourcePolicy.allowsLinkTrip(sessionCarSource)
    internal val instrumentMapAllowed: Boolean get() = selfInstrumentMapAllowed || instrumentMapAccess != null
    internal val bmwId85InstrumentSession: Boolean get() = sessionLive.get() &&
        sessionProfile?.id == HeadUnitProfiles.BMW_ID85.id
    internal val instrumentPixelDiagnostics: Boolean get() = logRecording && bmwId85InstrumentSession

    private val silentLaunch = SilentLaunchPolicy()
    @Volatile private var lastSilentAttempt: Long? = null

    internal fun setSilentLaunch(enabled: Boolean) {
        SettingsStore.silentLaunch = enabled
        if (!enabled) silentLaunch.cancel()
    }

    private fun launchAllowed() = SettingsStore.silentLaunch && SilentLaunchPolicy.canStart(
        automaticAllowed = automaticConnectionAllowed,
        link = _snapshots.value.link,
        busy = hasCurrentSession || browserOwner.get() != null || yadeaOwner.get() != 0L ||
            YadeaProjectionService.sessionState.value.active,
        retrying = reconnectJob?.isActive == true || !reconnectBudget.mayWake(null),
    )

    internal fun connectOnLaunch(context: Context) {
        init(context)
        val ticket = captureCarPlayServiceStart(null) ?: return
        val attempt = connectionAttemptId
        if (!launchAllowed() || !SettingsStore.carSourceSelected || SettingsStore.pairedCars.isEmpty()) return
        val request = SilentLaunchPolicy.Request(attempt, SettingsStore.headUnitProfileId,
            SettingsStore.carSource, SystemClock.elapsedRealtime())
        if (!silentLaunch.arm(request)) return
        // No Activity prompt. Only an explicit tap can supply one. Keep automatic
        // permissions, VPN backoff, Bluetooth handoff and receiver screen priority.
        requestConnect(context, manual = false, source = SilentLaunchPolicy.SOURCE,
            serviceStart = ticket, launchRequest = request)
    }

    private fun launchCurrent(request: SilentLaunchPolicy.Request, ticket: ProjectionTargetEpoch.ServiceStart?) =
        isCarPlayServiceStartCurrent(ticket, automatic = true) && launchAllowed() &&
            silentLaunch.owns(request, connectionAttemptId, SettingsStore.headUnitProfileId, SettingsStore.carSource)

    private fun hasLaunchPairing() =
        SilentLaunchPolicy.paired(SettingsStore.targetCarMac, aclCarMac, SettingsStore.pairedCars) &&
            HeadUnitProfiles.selection().profile != null

    private suspend fun awaitLaunchReady(context: Context, request: SilentLaunchPolicy.Request,
                                         ticket: ProjectionTargetEpoch.ServiceStart?): Boolean {
        var grantChecked = false
        while (launchCurrent(request, ticket)) {
            val startup = StartupRequirements.read(context)
            val elapsed = SystemClock.elapsedRealtime() - request.started
            when (SilentLaunchPolicy.awaitReadiness(elapsed, startup, grantChecked)) {
                SilentLaunchPolicy.Decision.VERIFY_GRANT -> {
                    // Refresh once, then poll grant delivery within the same cancellable launch window.
                    ShizukuTools.verifyReady()
                    grantChecked = true
                }
                SilentLaunchPolicy.Decision.CONNECT -> return true
                SilentLaunchPolicy.Decision.WAIT -> delay(minOf(SilentLaunchPolicy.POLL_MS, SilentLaunchPolicy.READY_WINDOW_MS - elapsed))
                SilentLaunchPolicy.Decision.SKIP -> {
                    log("AUTO: silent-launch skipped wait_ms=$elapsed issues=${startup.automaticIssues.joinToString()}")
                    return false
                }
            }
        }
        return false
    }

    internal fun connect(context: Context, systemPrompt: SystemDiscoverabilityPrompt? = null) {
        requestConnect(context, manual = true, source = "manual", systemPrompt = systemPrompt,
            suppressManualWindow = ReconnectDiscoverability.windowOpenAtManualClick())
    }

    private val ctrlDiscoveryTrace = CtrlDiscoveryTrace(scope, ::log)

    private fun aclDiagnosticPeer(coordinator: Iap2Coordinator? = iap2): String? =
        sessionReceiverMac ?: coordinator?.activePeerAddress ?: SettingsStore.targetCarMac

    private fun connectAutomatically(context: Context, source: String = "acl", wakePeer: String? = null,
                                     aclEdge: AclDiscoverabilityEdge? = null, aclWake: ConnectionDiagnostics.AclWake? = null,
                                     serviceStart: ProjectionTargetEpoch.ServiceStart? = null) =
        requestConnect(context, manual = false, source = source, wakePeer = wakePeer, aclEdge = aclEdge,
            aclWake = aclWake, serviceStart = serviceStart)

    internal fun connectFromCompanion(context: Context, serviceStart: ProjectionTargetEpoch.ServiceStart, address: String) {
        if (!isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return
        if (!io.github.hypercar.autowake.CompanionWakePolicy.accepts(
                SettingsStore.autoConnect, SettingsStore.targetCarMac, address,
            )) return
        if (hasCurrentSession) {
            val attempt = connectionAttemptId
            scope.launch {
                if (isCarPlayServiceStartCurrent(serviceStart, automatic = true))
                    nudgeInvitationDiscovery(context.applicationContext, "companion", expectedAttempt = attempt,
                        wakeStillCurrent = { isCarPlayServiceStartCurrent(serviceStart, automatic = true) })
            }
            return
        }
        log("COMPANION: 恢复监听并请求自动会话；仍等待本轮车机邀请")
        connectAutomatically(context, "companion", address, serviceStart = serviceStart)
    }

    private fun manualAclStillCurrent(manual: ManualAclAttempt, peer: String): Boolean =
        manualAclAttempt === manual && sessionLive.get() && connectionAttemptId == manual.id &&
            SettingsStore.projectionTarget == ProjectionTarget.CarPlay && !userDisconnectRequested &&
            sessionTargetCar()?.equals(peer, ignoreCase = true) != false &&
            iap2?.activePeerAddress?.equals(peer, ignoreCase = true) != false &&
            wifiReceiverMac?.equals(peer, ignoreCase = true) != false

    private fun captureAclDiscoverability(
        device: BluetoothDevice,
        forwarded: Boolean,
        observedAt: Long,
        manual: ManualAclAttempt? = null,
    ): AclDiscoverabilityEdge? {
        val peer = runCatching { device.address }.getOrNull() ?: return null
        // A foreground-service round trip is not a new ACL; preserve the original age and ownership.
        if (forwarded) return aclDiscoverabilityEdge.get()?.takeIf {
            it.manualAttempt == null && it.ticket.peer.equals(peer, ignoreCase = true) && it.physicalLinkStillCurrent()
        }
        val coordinator = iap2
        val iap2Started = streaming || hasAirPlayTransport || coordinator?.isSessionActive == true ||
            (sessionLive.get() && (coordinator?.sessionStartCount ?: 0) > roundSessionBaseline)
        val target = SettingsStore.targetCarMac
        val profile = headUnitProfile.id
        val modeRevision = automaticModeRequest.get()
        if (!shouldDiscoverForCarAcl(automaticConnectionAllowed, knownAclCar(device, peer, target), iap2Started,
                ReconnectDiscoverability.discoverableWindowOpen(), profile,
                manualAttemptCurrent = manual != null && manualAclStillCurrent(manual, peer))) return null
        val liveConnection = connectionDiagnostics.liveAclConnection(peer, observedAt)
        if (observingBluetoothState && liveConnection == null) return null
        return synchronized(aclDiscoverabilityChanges) {
            if (liveConnection != null && !connectionDiagnostics.canCaptureAclDiscoverability(peer, liveConnection))
                return@synchronized null
            val current = aclDiscoverabilityEdge.get()
            current?.takeIf { it.manualAttempt === manual && it.liveConnection === liveConnection && it.ticket.peer.equals(peer, true) &&
                it.ticket.isFresh(observedAt, target, profile, modeRevision) }
                ?.let { return@synchronized it }
            val edgeAt = liveConnection?.firstReportAt ?: observedAt
            if (manual != null && edgeAt < manual.startedAt) return@synchronized null
            val ticket = AclDiscoverabilityTicket(peer, edgeAt, target, profile, modeRevision)
            if (!ticket.isFresh(observedAt, target, profile, modeRevision)) return@synchronized null
            if (manual != null) ticket.assign(manual.id)
            AclDiscoverabilityEdge(device, ticket, manual, liveConnection).also(aclDiscoverabilityEdge::set)
        }
    }

    private fun AclDiscoverabilityEdge.physicalLinkStillCurrent(): Boolean =
        liveConnection?.let { connectionDiagnostics.isLiveAclConnection(ticket.peer, it) } != false

    private fun knownAclCar(device: BluetoothDevice, peer: String, target: String?): Boolean = knownBondedCar(
        try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            // BLUETOOTH_CONNECT may be revoked between receiving the ACL and inspecting it.
            false
        } catch (_: RuntimeException) {
            false
        },
        peer, target, SettingsStore.isCarPaired(peer), wifiReceiverMac,
    )

    private fun aclDiscoverabilityStillValid(edge: AclDiscoverabilityEdge, attempt: Long, requireFresh: Boolean = true): Boolean {
        val target = SettingsStore.targetCarMac
        val profile = headUnitProfile.id
        val mode = automaticModeRequest.get()
        val currentPeer = edge.manualAttempt?.let { manualAclStillCurrent(it, edge.ticket.peer) }
            ?: (automaticConnectionAllowed && edge.ticket.peer.equals(aclCarMac, ignoreCase = true))
        return currentPeer &&
            sessionLive.get() && connectionAttemptId == attempt && !userDisconnectRequested &&
            !streaming && !hasAirPlayTransport &&
            edge.ticket.matchesScope(target, profile, mode) &&
            (!requireFresh || aclDiscoverabilityEdge.get() === edge && edge.physicalLinkStillCurrent() &&
                edge.ticket.isFresh(SystemClock.elapsedRealtime(), target, profile, mode)) &&
            knownAclCar(edge.device, edge.ticket.peer, target)
    }

    private suspend fun nudgeInvitationDiscovery(
        context: Context,
        reason: String,
        handoffToWifi: Boolean = false,
        expectedAttempt: Long = connectionAttemptId,
        discoverableArmed: Boolean = false,
        wakeStillCurrent: () -> Boolean = { true },
    ) {
        val advertiser = ctrlAdvertiser
        val now = SystemClock.elapsedRealtime()
        val keepWifi = runCatching { RustCoreBridge.nativeCanKeepWifiSession() }.getOrDefault(false)
        val anchor = InviteWakeNudge.cooldownAnchor(
            handoffToWifi, lastConnectInviteNudgeAt, lastHandoffInviteNudgeAt)
        if (!InviteWakeNudge.shouldNudge(sessionLive.get(), streaming, keepWifi, advertiser != null,
                now, anchor, handoffToWifi)) return
        val ssid = sessionWifiSsid ?: currentWifiSsid(context)
        if (expectedAttempt != connectionAttemptId || advertiser !== ctrlAdvertiser || !sessionLive.get() ||
            streaming || hasAirPlayTransport || !wakeStillCurrent()) return
        val network = boundNetwork
        val ensured = advertiser?.nudgeWhileWaiting(reason, ssid, network) == true
        val stamped = InviteWakeNudge.rememberNudge(ensured, now, anchor)
        if (stamped != anchor) {
            if (handoffToWifi) lastHandoffInviteNudgeAt = stamped else lastConnectInviteNudgeAt = stamped
        }
        val armed = when {
            handoffToWifi -> false
            reason == "ACL 连上" -> discoverableArmed
            else -> InviteWakeNudge.armDiscoverable(handoffToWifi) &&
                ReconnectDiscoverability.armForWake()
        }
        log("INVITE-WAKE: $reason；ctrl监听=${if (ensured) "保持/修复" else "未变"} 可发现请求=${if (armed) "已排队" else "无"}；" +
            "继续等车机 Wi-Fi ctrl 邀请（本次状态通知不直接触发拨号）")
        val wifiBound = wifiReceiverMac != null && boundNetwork != null
        val sessionCount = iap2?.sessionStartCount ?: 0
        val baseline = roundSessionBaseline
        val waitingForCarIap2 = KnownWifiWaitCopy.awaitingHeadUnitIap2(
            wifiBound, sessionCount, baseline, ReconnectDiscoverability.firstWindowOver(),
        )
        push(link = LinkState.Negotiating(
            when {
                handoffToWifi && waitingForCarIap2 ->
                    KnownWifiWaitCopy.boundNegotiatingStep(headUnitProfile.id, true)
                        ?: KnownWifiWaitCopy.HERO
                handoffToWifi -> "蓝牙已交棒，等待车机 Wi-Fi 邀请"
                else -> KnownWifiWaitCopy.wakeStep(headUnitProfile.id, wifiBound,
                    KnownWifiWaitCopy.sessionsThisRound(sessionCount, baseline))
            }))
    }

    private val vpnBindPause = AtomicReference<VpnBindPause?>(null)

    private fun vpnWait(context: Context, pause: VpnBindPause, peer: String?, wake: KnownWifiWake?): Long {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return 0
        val seen = pause.observe(SystemClock.elapsedRealtime()) { previous ->
            // A local-only lease can disappear during cleanup. Never infer a switch from
            // an unrelated default Wi-Fi while the original station is still present.
            val station = runCatching {
                val networks = wifiNetworks(context).filter { network ->
                    cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
                }
                val candidate = networks.firstOrNull { it.networkHandle == previous } ?: networks.singleOrNull()
                candidate?.takeIf { CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(it)) }?.let {
                    val info = cm.getNetworkCapabilities(it)?.transportInfo as? android.net.wifi.WifiInfo
                    it.networkHandle to CarWifiPolicy.connectedStationSsid(info?.ssid, info?.supplicantState)
                }
            }.getOrNull()
            VpnBindPause.Observation(WifiBindRecovery.defaultVpn(cm), station?.first, station?.second)
        }
        val hotspot = standbyEndpoint.get()?.takeIf { it.sourceIsCurrent }?.bluetoothHotspot
        return pause.remaining(SystemClock.elapsedRealtime(), connectionAttemptId,
            projectionTargetEpoch.captureCarSelection(), headUnitProfile.id, seen.defaultVpn,
            wake?.network?.networkHandle ?: wifiJoiner?.currentNetwork?.networkHandle,
            peer ?: hotspot?.peer ?: SettingsStore.targetCarMac, wake?.ssid ?: hotspot?.ssid, hotspot?.bssid, seen)
    }

    private fun requestConnect(context: Context, manual: Boolean, source: String, wakePeer: String? = null,
                               systemPrompt: SystemDiscoverabilityPrompt? = null,
                               suppressManualWindow: Boolean = false, aclEdge: AclDiscoverabilityEdge? = null,
                               aclWake: ConnectionDiagnostics.AclWake? = null, wifiWake: KnownWifiWake? = null,
                               serviceStart: ProjectionTargetEpoch.ServiceStart? = null, wifiRetry: WifiRetryStart? = null,
                               launchRequest: SilentLaunchPolicy.Request? = null) {
        init(context)
        val projectionTicket = projectionTargetEpoch.capture()
        val carSelection = projectionTargetEpoch.captureCarSelection()
        val wakeRequest = automaticModeRequest.get()
        val clickedAttempt = connectionAttemptId
        val bluetoothOrigin = serviceStart?.wakeAttempt ?: clickedAttempt.takeIf { aclWake != null }
        // Capture before Shizuku and network queries can suspend. A manual connection
        // or another wake can start and finish before this coroutine even runs.
        val initialPause = vpnBindPause.get()
        val standbyAtClick = if (source == "standby-iap2") standbyEndpoint.get() else null
        val retry = if (WaitingInvitationRetryPolicy.shouldSoftRestart(manual, retryableInvitationWait(),
                hasCurrentSession, streaming)) {
            WaitingInvitationRetryPolicy.Request(clickedAttempt, iap2?.captureSessionClose())
        } else null
        val confirmationDeadline = SystemClock.elapsedRealtime() + CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
        if (launchRequest == null) silentLaunch.ordinaryStarted()
        val job = scope.launch {
            if (launchRequest != null) {
                if (!hasLaunchPairing() || !awaitLaunchReady(context, launchRequest, serviceStart)) return@launch
            } else if (!hasCurrentSession && !ShizukuTools.verifyReady() && !manual && SettingsStore.carSource == "car_ui") {
                // Wait outside autoConnectChanges. Keep the original peer, timestamp and service ticket.
                ShizukuTools.awaitWakeGrant()
            }
            var pendingConfirmation = false
            var waitingOn = initialPause.takeUnless { manual }
            var loggedWait = false
            while (true) {
                if (pendingConfirmation) delay(50)
                if (launchRequest != null && !launchCurrent(launchRequest, serviceStart)) return@launch
                // Keep the original wake and its validation tickets. Never hold the connection
                // mutex during the wait or delay a live BMW invitation / manual retry.
                if (!manual && waitingOn == null && !hasCurrentSession) waitingOn = vpnBindPause.get()
                val pause = waitingOn
                if (pause != null && !pause.stillOwns(vpnBindPause.get(), clickedAttempt, connectionAttemptId)) return@launch
                if (!manual && pause != null && !hasCurrentSession && automaticConnectionAllowed &&
                    wakeRequest == automaticModeRequest.get() && carSelection == projectionTargetEpoch.captureCarSelection()) {
                    val remaining = vpnWait(context, pause, wakePeer ?: aclEdge?.ticket?.peer, wifiWake)
                    if (remaining > 0) {
                        if (!loggedWait) log("WIFI-BIND: attempt=$clickedAttempt source=$source vpn_wait_ms=$remaining")
                        loggedWait = true
                        delay(minOf(remaining, 500L))
                        continue
                    }
                }
                autoConnectChanges.lock()
                try {
                    if (!projectionTargetEpoch.allowsCarPlay(projectionTicket, SettingsStore.projectionTarget)) return@launch
                    if (SilentLaunchPolicy.retiredWake(bluetoothOrigin, lastSilentAttempt, hasCurrentSession)) return@launch
                    if (launchRequest != null && !launchCurrent(launchRequest, serviceStart)) return@launch
                    if (!manual && (wakeRequest != automaticModeRequest.get() ||
                            carSelection != projectionTargetEpoch.captureCarSelection())) return@launch
                    if (serviceStart != null && !isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return@launch
                    if (wifiRetry != null && (wifiRetry.originAttempt != connectionAttemptId || hasCurrentSession ||
                            !canRetryWifi(wifiRetry.target))) return@launch
                    if (retry != null && (retry.attempt != connectionAttemptId ||
                            carSelection != projectionTargetEpoch.captureCarSelection())) return@launch
                    if (!manual && !automaticConnectionAllowed) {
                        scheduleAutomaticResume(context.applicationContext)
                        return@launch
                    }
                    if (manual && initialPause != null && clickedAttempt != connectionAttemptId) return@launch
                    if (pause != null && !pause.stillOwns(vpnBindPause.get(), clickedAttempt, connectionAttemptId)) return@launch
                    if (!manual && !hasCurrentSession && vpnBindPause.get() !== pause) continue
                    if (!manual && pause != null) {
                        if (hasCurrentSession) return@launch
                        if (aclEdge != null &&
                            (aclDiscoverabilityEdge.get() !== aclEdge || !aclEdge.physicalLinkStillCurrent())) return@launch
                        if (source == "standby-iap2" &&
                            (standbyAtClick?.sourceIsCurrent != true || standbyEndpoint.get() !== standbyAtClick)) return@launch
                        if (wifiWake != null && !wifiWake.isCurrent(context, headUnitProfile.id)) return@launch
                    }
                    if (!hasCurrentSession) {
                        val readiness = StartupRequirements.read(context)
                        val issues = if (manual) readiness.manualIssues else readiness.automaticIssues
                        if (issues.isNotEmpty()) {
                            if (launchRequest != null) {
                                log("AUTO: silent-launch skipped reason=readiness_changed issues=${issues.joinToString()}")
                                return@launch
                            }
                            if (!manual && readiness.waitingForStandbyGrant) {
                                // An automatic foreground wake may already hold session locks.
                                // Return it to standby without clearing the paired iAP2 endpoint.
                                if (serviceStart?.source != null && clickedAttempt == connectionAttemptId &&
                                    HyperCarService.isRunning && !hasCurrentSession) {
                                    runCatching { context.startForegroundService(HyperCarService.listenIntent(context)) }
                                        .onFailure { log("AUTO: standby notification failed: ${it.message}") }
                                }
                                log("STARTUP: 等待 Shizuku 授权恢复，保留自动连接设置")
                                return@launch
                            }
                            log("STARTUP: 阻止连接：${issues.joinToString("；")}")
                            push(link = LinkState.Failed("请先完成使用引导：${issues.joinToString("；")}"))
                            return@launch
                        }
                    }
                    if (manual && !pendingConfirmation) {
                        // A deliberate start supersedes a previous manual-stop cooldown. Otherwise
                        // a failed manual retry falls back into the old ten-minute identity-only state.
                        clearAutomaticPause(context.applicationContext, "手动启动连接")
                    }
                    val claim = retry?.let { claimInvitationRetry(it, confirmationDeadline, carSelection) }
                    if (claim == InvitationRetryClaim.WAIT_FOR_CONFIRMATION) {
                        pendingConfirmation = true
                        continue
                    }
                    if (retry != null && claim == InvitationRetryClaim.CLAIMED) {
                        if (carSelection != projectionTargetEpoch.captureCarSelection()) return@launch
                        val closeOld = retry.markLocalStop()
                        val attempt = connectionAttemptId
                        val previous = discoveryHandoff
                        val origin = previous?.takeIf { it.successor == attempt }?.origin ?: attempt
                        val moving = DiscoverabilityHandoff(origin).takeIf { ReconnectDiscoverability.windowOpenAtManualClick() }
                        discoveryHandoff = moving
                        try {
                            softRestartInvitationWait(context, systemPrompt, suppressManualWindow, closeOld, carSelection)
                        } finally {
                            if (discoveryHandoff === moving) discoveryHandoff = null
                        }
                        return@launch
                    }
                    if (serviceStart != null && !isCarPlayServiceStartCurrent(serviceStart, automatic = true)) return@launch
                    if (launchRequest != null && (!hasLaunchPairing() || !launchCurrent(launchRequest, serviceStart))) return@launch
                    if (manual || automaticConnectionAllowed) {
                        val begin = {
                            beginConnect(context, source, manual, wakePeer, systemPrompt, suppressManualWindow, aclEdge, aclWake,
                                wifiWake, wifiRetry?.target)
                        }
                        if (serviceStart?.source is ProjectionTargetEpoch.Wake.Companion)
                            withCurrentCompanionServiceStart(serviceStart, begin)
                        else begin()
                    }
                    return@launch
                } finally { autoConnectChanges.unlock() }
            }
        }
        job.invokeOnCompletion {
            if (launchRequest != null) silentLaunch.finish(launchRequest)
            else silentLaunch.ordinaryFinished()
        }
    }

    private enum class InvitationRetryClaim { CLAIMED, WAIT_FOR_CONFIRMATION, SKIP }

    private fun retryableInvitationWait(): Boolean = awaitingCarInvitation ||
        WaitingInvitationRetryPolicy.stalled(sessionProfile?.id, _snapshots.value.link,
            connectJob?.isCompleted != false, hasAirPlayTransport)

    /** Claim the wait before releasing the same monitor that publishes a validated CTRL invitation. */
    private fun claimInvitationRetry(retry: WaitingInvitationRetryPolicy.Request, deadline: Long,
                                     carSelection: Long): InvitationRetryClaim =
        synchronized(ctrlNetworkLock) {
            fun claim(hasInvite: Boolean, advertiser: CarPlayCtrlAdvertiser?): InvitationRetryClaim {
                if (carSelection != projectionTargetEpoch.captureCarSelection()) return InvitationRetryClaim.SKIP
                if (!retry.mayCommit(connectionAttemptId, retryableInvitationWait(), hasCurrentSession, streaming, hasInvite)) {
                    advertiser?.keepConnectRequests()
                    return InvitationRetryClaim.SKIP
                }
                if (advertiser?.retireConnectRequests(deadline) == false) return InvitationRetryClaim.WAIT_FOR_CONFIRMATION
                retiredInvitationWait = RetiredInvitationWait(retry.attempt, carSelection)
                awaitingCarInvitation = false
                return InvitationRetryClaim.CLAIMED
            }
            val advertiser = ctrlAdvertiser
            if (advertiser == null) claim(false, null) else synchronized(advertiser) {
                claim(usableCtrlInvitation(advertiser) != null, advertiser)
            }
        }

    /**
     * Invite-wait rounds keep [sessionLive] true, so a normal CONNECT was ignored and the car
     * tap/ACL path could not open a fresh attempt. Manual retry ends the wait without the
     * ten-minute pause, then starts a new attempt with listening restored.
     */
    private suspend fun softRestartInvitationWait(context: Context, systemPrompt: SystemDiscoverabilityPrompt?,
                                                  suppressManualWindow: Boolean, endOldRfcomm: RfcommClose?, carSelection: Long) {
        val attempt = connectionAttemptId
        log("CONNECT: 等待邀请中手动重试——结束 attempt=$attempt 后重新开始，不创建10分钟暂停")
        prepareEndpointHandoff(endOldRfcomm)
        carWithEntries.retire(attempt)
        reconnectBudget.clear()
        userDisconnectRequested = false
        awaitingCarInvitation = false
        reconnectJob?.cancel()
        reconnectJob = null
        sessionSockets?.invalidate()
        val pending = connectJob
        connectJob = null
        pending?.cancel()
        withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { pending?.join() }
        // keepListening restores cafe accept without the ten-minute STOP_AND_PAUSE path.
        runDisconnect("手动重试等待中的邀请轮次", endOldRfcomm, keepListening = true, graceful = true,
            stopOrigin = "app_retry")
        reconnectJob?.cancel()
        reconnectJob = null
        connecting = false
        if (carSelection == projectionTargetEpoch.captureCarSelection() &&
            AutomaticConnectionPolicy.mayStart(true, SettingsStore.autoConnect, automaticPauseRemaining > 0)) {
            beginConnect(context, "manual-retry", manual = true, systemPrompt = systemPrompt,
                suppressManualWindow = suppressManualWindow)
        }
    }

    private fun beginConnect(context: Context, source: String, manual: Boolean, wakePeer: String? = null,
                             systemPrompt: SystemDiscoverabilityPrompt?,
                             suppressManualWindow: Boolean = false, aclEdge: AclDiscoverabilityEdge? = null,
                             aclWake: ConnectionDiagnostics.AclWake? = null, wifiWake: KnownWifiWake? = null,
                             wifiRetry: WifiRetryTarget? = null) {
        init(context)
        if (SettingsStore.projectionTarget != ProjectionTarget.CarPlay || yadeaOwner.get() != 0L) {
            log("CONNECT: 雅迪仪表投屏进行中，跳过 CarPlay 连接")
            return
        }
        if (manual && connecting && !sessionLive.get() && !streaming && connectJob?.isCompleted != false &&
            headUnitProfile.id == HeadUnitProfiles.LANTONDA_T113_ID) {
            log("CONNECT: 上轮任务已结束，清理残留的连接中标记")
            connecting = false
        }
        if (sessionLive.get() || connecting || streaming) {
            wifiWake?.signals?.deferWhile { hasCurrentSession }
            if (sessionLive.get()) {
                aclEdge?.ticket?.assign(connectionAttemptId)
            }
            log("CONNECT: 已在连接/已连接，忽略重复触发")
            return
        }
        val selection = connectionProfile() ?: return
        val profile = checkNotNull(selection.profile)
        val knownWifiReceiver = if (source == "known-wifi")
            PairingEvidence.receiverKey(wakePeer)?.let { "${profile.id}:$it" } else null
        val extraWifiWake = if (source == "known-wifi") {
            val wake = wifiWake ?: return
            if (wake.signals.deferWhile { reconnectJob?.isActive == true }) return
            val pending = synchronized(targetCarChanges) {
                val verifiedNetwork = wake.network.takeIf { wake.isCurrent(context, profile.id) }?.networkHandle
                if (wake.observedStation && verifiedNetwork == null) return
                val admission = reconnectBudget.reserveWifiWake(knownWifiReceiver, verifiedNetwork) ?: return
                if (admission is ReconnectBudget.WifiWake.Extra) {
                    val claim = claimExtraWifiWake(context, wake, checkNotNull(knownWifiReceiver), releasedLeaseRetry())
                    if (claim == null) {
                        reconnectBudget.releaseWifiWake(admission)
                        return
                    }
                    extraWifiWakeBlockedBy = null
                    PendingExtraWifiWake(wake, admission, claim)
                } else null
            }
            if (wake.early) log("WIFI-RESUME: BMW 已配对热点地址就绪 network=#${wake.network}，立即恢复 ctrl 监听")
            else log("WIFI-RESUME: 已接入已配对车机网络，恢复 ctrl 广播与监听，按车机激活状态建立 AirPlay")
            pending
        } else null
        sessionProfile = profile
        sessionWifiRetryTarget = wifiRetry
        sessionWifiWakeReceiver = knownWifiReceiver
        sessionWifiWakePeer = wifiWake?.peer
        // 手动/自动发起连接都算"用户想要连"，清掉断开标记与重连倒计时
        userDisconnectRequested = false
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectBudget.start(PairingEvidence.canvasKey(profile.id, wifiRetry?.peer) ?: knownWifiReceiver ?:
            wifiReceiverKey()?.let { "${profile.id}:$it" }, manual = source == "manual")
        sessionHadLink = false
        roundSessionBaseline = iap2?.sessionStartCount ?: 0
        sessionCarSource = SettingsStore.carSource
        val carWithProvider = if (sessionCarSource == "carwith") StartupRequirements.carWithSourceProvider(context) else null
        instrumentMusicMode = SettingsStore.instrumentMusicMode
        clearVideoAssessment()
        val callShellReady = ShizukuTools.isReady
        val selfCalls = SettingsStore.selfCallAudio
        val systemCalls = SettingsStore.systemCarLifeCallAudio
        val carPlusCalls = SettingsStore.carPlusCallAudio(profile.id)
        val xiaomiCalls = SettingsStore.xiaomiCallAudio(profile.id)
        sessionSelfCallAudio = CarLifeSourcePolicy.allowsSelfCallAudio(sessionCarSource, selfCalls, callShellReady)
        sessionCallAudioEnabled = sessionSelfCallAudio ||
            CarLifeSourcePolicy.allowsCallAudio(sessionCarSource, systemCalls, callShellReady, carWithProvider, carPlusCalls, xiaomiCalls)
        carPlusWechat = CarLifeSourcePolicy.carPlusWechat(sessionCarSource, carWithProvider, android.os.Build.VERSION.SDK_INT,
            sessionCallAudioEnabled, callShellReady, SettingsStore.carPlusWechat(profile.id))
        hudSessionEnabled = true
        io.github.hypercar.navigation.NavigationSources.clear()
        sessionIdentity = null
        sessionPhoneIdentity = null
        sessionReceiverMac = null
        lateAirplayEndpoint.set(null)
        retiredSsidAirplayAddresses.set(emptySet())
        airplayHost = null
        airplayPort = 0
        connecting = true
        lastConnectInviteNudgeAt = 0L
        lastHandoffInviteNudgeAt = 0L
        io.github.hypercar.carui.MusicNotificationListener.sync(context)
        wifiLosses = WifiLossSnapshots(connectionDiagnostics.begin(source,
            "${profile.id} remote=${selection.remote} " +
                "activation=${profile.requireAirplayActivation} outbound=${profile.allowOutboundIap2} " +
                "profileGuard=${profile.dropProfilesBeforeIap2}", SystemClock.uptimeMillis(), aclWake))
        vpnBindPause.set(null)
        t113Reconnect.begin(profile.id, manual, connectionAttemptId, SystemClock.elapsedRealtime())
        hcp3AudioHandoff = if (profile.preserveAudioAfterRfcomm) {
            projectionTargetEpoch.captureRfcommSelection(::sessionTargetCar)?.let { car ->
                val previous = iap2?.takeIf { profile.matchesCoordinatorProfile(coordinatorProfile) }
                Hcp3AudioHandoff(connectionAttemptId, car, previous?.activePeerAddress,
                    previous?.let { standbyEndpoint.get() }, if (previous == null) 0 else roundSessionBaseline)
            }
        } else null
        if (profile.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID) {
            mediaLog.offer("TOYOTA-SESSION: attempt=$connectionAttemptId start source=$source")
        }
        latestExtraWifiWake = extraWifiWake?.copy(attempt = connectionAttemptId)
        pendingExtraWifiWake = latestExtraWifiWake
        val moving = discoveryHandoff?.takeIf { source == "manual-retry" && it.successor == null }
        aclEdge?.ticket?.assign(connectionAttemptId)
        val callSwitch = when (sessionCarSource) {
            "car_ui" -> selfCalls.toString()
            "system_carlife" -> systemCalls.toString()
            "carwith" -> when (carWithProvider) {
                CarWithSourceProvider.Xiaomi -> xiaomiCalls.toString()
                CarWithSourceProvider.Oppo -> carPlusCalls.toString()
                null -> "auto"
            }
            else -> "n/a"
        }
        log("CALL-AUDIO: attempt=$connectionAttemptId source=$sessionCarSource provider=$carWithProvider " +
            "switch=$callSwitch shizuku=$callShellReady sessionEnabled=$sessionCallAudioEnabled sdk=${android.os.Build.VERSION.SDK_INT}")
        if (sessionCarLifeMode) {
            val enabled = sessionInstrumentMapEnabled
            val ready = enabled && ShizukuTools.isReady
            val systemPackage = if (sessionSystemCarLife && enabled) StartupRequirements.systemMapPackage(context) else null
            val owner = CarLifeSourcePolicy.instrumentMapCandidate(sessionCarSource, carWithProvider, systemPackage, enabled)
            carWithEntries.begin(connectionAttemptId, carWithProvider, owner, systemCarLife = sessionSystemCarLife)
            val reason = when {
                !enabled -> "disabled"
                !ready -> "shizuku_not_ready"
                owner == null -> "no_unique_map_provider"
                else -> "eligible"
            }
            log("CARWITH-MAP: attempt=$connectionAttemptId source=$sessionCarSource eligibility=$reason")
        }
        manualAclAttempt = if (manual) ManualAclAttempt(connectionAttemptId, SystemClock.elapsedRealtime()) else null
        if (source == SilentLaunchPolicy.SOURCE) lastSilentAttempt = connectionAttemptId
        sessionLive.set(true)
        val inboundPeer = sessionTargetCar() ?: wakePeer ?:
            if (sessionCarLifeMode) connectionDiagnostics.currentAclWakePeer(connectionAttemptId) else null
        if (profile.matchesCoordinatorProfile(coordinatorProfile)) {
            if (CarLifeSourcePolicy.canPrepareBmwInbound(sessionCarSource, profile, inboundPeer)) {
                iap2?.prepareInbound(connectionAttemptId, inboundPeer)
            }
            iap2?.claimStandbySteps(RfcommStamp(connectionAttemptId, SystemClock.uptimeMillis(),
                projectionTargetEpoch.captureCarSelection()), inboundPeer)
        }
        // Readers that observe the published successor must also see its live flag and ID.
        discoveryHandoff = moving?.let { DiscoverabilityHandoff(it.origin, connectionAttemptId) }
        standbyEndpoint.get()?.takeIf { it.sourceIsCurrent }?.bluetoothHotspot?.let {
            announcedHotspot.compareAndSet(null, connectionAttemptId to it)
        }
        connectionDiagnostics.report().lastOrNull()?.let(::log)
        updateCarProfileGuard(context)
        val attempt = connectionAttemptId
        runCatching { context.startForegroundService(HyperCarService.sessionIntent(context, attempt)) }
            .onFailure { log("SERVICE: 会话保活启动失败：${it.message}") }
        // 阶段计时基准：之后每条 CONNECT 日志都带 +Nms，一眼看出卡在哪一步
        sessionStageStart = System.currentTimeMillis()
        push(link = LinkState.Negotiating("检查 Shizuku"))
        connectJob?.cancel()
        connectJob = scope.launch {
            runConnect(context.applicationContext, attempt, wakePeer, manual, systemPrompt, suppressManualWindow)
        }
    }

    /**
     * 重置配对身份（设置页「重置配对身份」按钮）。
     *
     * 连接进行中不允许重置：身份文件在引擎启动时已被读进 Rust，删了也不会立刻生效，
     * 反而会让"这次连接用的旧身份、下次用新身份"造成两边状态错位。
     *
     * @return 给用户看的摘要（成功或拒绝原因）。
     */
    suspend fun resetPairingIdentity(mac: String): String = resetPairingData(mac)

    internal suspend fun resetPairingFromFailure(recovery: ReceiverPairingRecovery): String =
        // A confirmed reset must finish even if updating the snapshot removes its Compose card.
        withContext(NonCancellable) { resetPairingData(requireNotNull(recovery.receiver), recovery) }

    suspend fun resetAllPairingIdentities(): String = resetPairingData(null)

    private suspend fun resetPairingData(mac: String?, recovery: ReceiverPairingRecovery? = null): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val ctx = appContext() ?: return@withContext "应用上下文未就绪，稍后再试"
        autoConnectChanges.lock()
        try {
            if (hasCurrentSession) return@withContext "请先断开连接，再重置配对身份"
            if (recovery != null && (recovery.attempt != connectionAttemptId || !_snapshots.value.canResetPairing(recovery))) {
                return@withContext ctx.getString(R.string.phone_pairing_recovery_expired)
            }
            if (mac != null && PairingEvidence.receiverKey(mac) == null) {
                return@withContext "无效的车机地址，未清除配对信息"
            }
            // Retire queued profile checks before deleting the evidence they used.
            stopStandbyListening(standbyReady = false)
            runCatching {
                if (mac == null) {
                    val summary = PairingReset.runAll(ctx, ::log)
                    _snapshots.update { it.copy(receiverPairingRecovery = null) }
                    io.github.hypercar.autowake.CarCompanionWake.remove(ctx)
                    io.github.hypercar.iap2.Iap2Peer.clear()
                    updateTargetCar(null, null)
                    return@runCatching summary
                }
                val summary = PairingReset.run(ctx, mac, ::log)
                _snapshots.update { snapshot ->
                    if (snapshot.receiverPairingRecovery?.receiver.equals(mac, ignoreCase = true))
                        snapshot.copy(receiverPairingRecovery = null)
                    else snapshot
                }
                io.github.hypercar.settings.SettingsRevision.bump()
                io.github.hypercar.autowake.CarCompanionWake.removeFor(ctx, mac)
                if (mac.equals(io.github.hypercar.iap2.Iap2Peer.address, ignoreCase = true)) {
                    io.github.hypercar.iap2.Iap2Peer.clear()
                }
                val cleared = synchronized(targetCarChanges) {
                    if (SettingsStore.targetCarMac.equals(mac, ignoreCase = true)) {
                        updateTargetCar(null, null)
                        true
                    } else false
                }
                if (cleared) "$summary，目标车机已设为未指定"
                else "$summary，当前目标车机保持不变"
            }.getOrElse {
                log("PAIR-RESET: 清理失败，保留目标选择：${it.message}")
                "重置失败，请重试：${it.message}"
            }
        } finally {
            autoConnectChanges.unlock()
            startAutomaticListening(ctx)
        }
    }

    private val targetCarChanges = Any()

    internal suspend fun selectHeadUnitProfile(context: Context, profileId: String, expectedTargetMac: String?, keepTarget: Boolean): String? =
        autoConnectChanges.withLock {
            synchronized(targetCarChanges) {
                if (browserOwner.get() != null || hasCurrentSession || yadeaOwner.get() != 0L || YadeaProjectionService.sessionState.value.active)
                    return@synchronized context.getString(R.string.profile_disconnect_first)
                val selection = HeadUnitProfiles.catalog().select(profileId)
                selection.blockReason(context)?.let { return@synchronized it }
                if (SettingsStore.headUnitProfileId == profileId) return@synchronized null
                val target = SettingsStore.targetCarMac
                if (!target.orEmpty().equals(expectedTargetMac.orEmpty(), ignoreCase = true)) {
                    return@synchronized context.getString(R.string.profile_target_changed)
                }
                val targetName = SettingsStore.targetCarName
                projectionTargetEpoch.advanceCarSelection()
                cachedHotspotAcl.disconnected()
                _snapshots.update { it.copy(receiverPairingRecovery = null) }
                SettingsStore.headUnitProfileId = profileId
                updateTargetCar(target.takeIf { keepTarget }, targetName.takeIf { keepTarget }, profileChanged = true)
                null
            }
        }

    private fun cachedHotspotTarget(): String? =
        sessionTargetCar() ?: iap2?.activePeerAddress ?: cachedHotspotAcl.currentReceiver(SystemClock.elapsedRealtime())
            ?: hotspotHandoff.boundReceiver

    private fun cachedHotspotMatchesTarget(): Boolean =
        hotspotHandoff.matchesTarget(cachedHotspotTarget(), established = sessionHadLink)

    private data class TargetChangeCleanup(val attempt: Long, val selection: Long)

    private fun targetWifiCleanupNeeded() =
        !hotspotHandoff.matchesTarget(SettingsStore.targetCarMac, established = sessionHadLink) ||
            !sessionHadLink && (sessionWifiRetryTarget != null || sessionSockets?.rfcommTargetCurrent == false)

    /** 切换目标立即更新入站过滤，并退出旧目标尚未激活的缓存连接。 */
    fun updateTargetCar(mac: String?, name: String?) = updateTargetCar(mac, name, profileChanged = false)

    private fun updateTargetCar(mac: String?, name: String?, profileChanged: Boolean) = synchronized(targetCarChanges) {
        val target = io.github.hypercar.bluetooth.CarTargetPolicy.normalizeAddress(mac)
        val changed = !target.orEmpty().equals(SettingsStore.targetCarMac.orEmpty(), ignoreCase = true)
        if (!changed && !profileChanged) {
            SettingsStore.setTargetCar(target, name)
            SettingsRevision.bump()
            return@synchronized
        }
        fun clearPreviousTarget() {
            CarProfileGuard.stop()
            CarProfileGuard.noteCar(null)
            aclCarMac = null
            announcedHotspot.set(null)
            clearEndpointHandoff()
            iap2?.onTargetChanged()
        }
        val endOldRfcomm = if (changed) projectionTargetEpoch.publishCarTarget { commit ->
            val oldRfcomm = iap2?.captureSessionClose()
            // Once the new target is visible, its first inbound must survive old-target cleanup.
            clearPreviousTarget()
            synchronized(ctrlTargetProofLock) {
                val publish = {
                    _snapshots.update { it.clearVideoAssessment().copy(receiverPairingRecovery = null) }
                    SettingsStore.lastAirplayEndpoint = "" // Legacy endpoint had no receiver association.
                    cachedHotspotAcl.disconnected()
                    commit { SettingsStore.setTargetCar(target, name) }
                }
                val advertiser = ctrlAdvertiser
                if (advertiser != null) advertiser.changeProofReceiver(publish) else publish()
            }
            oldRfcomm
        } else {
            SettingsStore.setTargetCar(target, name)
            clearPreviousTarget()
            null
        }
        iap2?.wakeOutboundForTarget()
        appContext()?.let { context ->
            if (!changed) startAutomaticListening(context)
            else {
                val attempt = connectionAttemptId
                val selection = projectionTargetEpoch.captureCarSelection()
                scope.launch {
                    autoConnectChanges.withLock {
                        val reason = "目标已切换，撤销尚未建立会话的缓存热点"
                        runDisconnect(reason, endOldRfcomm, graceful = true, stopOrigin = "target_change",
                            targetChangeCleanup = TargetChangeCleanup(attempt, selection))
                    }
                    if (selection == projectionTargetEpoch.captureCarSelection()) startAutomaticListening(context)
                }
            }
        }
        io.github.hypercar.settings.SettingsRevision.bump()
        log("TARGET: 用户目标=${target ?: "自动"}，已清除旧 ACL 候选；入站过滤立即生效，已建立会话保持")
    }

    fun disconnect(expectedAttempt: Long) {
        // Invalidate on the tap, before the asynchronous stop can wait on the previous connect job.
        val mapTicket = CarUiCaster.projectionGeneration
        val oldRfcomm = iap2?.captureSessionClose()
        val decision = ConnectionStopPolicy.decide(true, expectedAttempt, connectionAttemptId, hasCurrentSession,
            _snapshots.value.link, SettingsStore.autoConnect)
        val pause = if (decision == ConnectionStopPolicy.Decision.STOP_AND_PAUSE) {
            captureCarPlayServiceStart(null)?.let { ConnectionStopPolicy.AcceptedPause(expectedAttempt, it) }
        } else null
        when (decision) {
            ConnectionStopPolicy.Decision.STOP, ConnectionStopPolicy.Decision.STOP_AND_PAUSE -> {
                val previous = pendingPause.get()
                if (connectionAttemptId != expectedAttempt || previous?.attempt == expectedAttempt) return
                if (pause != null && !pendingPause.compareAndSet(previous, pause)) return
                silentLaunch.cancel()
                // Transport loss may win the stop race after the tap was accepted.
                if (sessionCarSource == "car_ui" && connectionAttemptId == expectedAttempt)
                    CarUiCaster.noteManualMapStop(mapTicket)
                oldRfcomm?.noteLocalStop()
                iap2?.retireCafeHandoff(expectedAttempt, "pause")
                carWithEntries.retire(expectedAttempt)
            }
            else -> return
        }
        disconnect(userInitiated = true, expectedAttempt = expectedAttempt, reason = "用户断开当前会话",
            endOldRfcomm = oldRfcomm, acceptedPause = pause)
    }

    private fun clearAutomaticPause(context: Context, reason: String) {
        pendingPause.set(null)
        val hadPause = SettingsStore.automaticPause.isNotEmpty()
        val wasSuspended = SettingsStore.standbyPaused
        automaticResumeJob?.cancel()
        automaticResumeJob = null
        runCatching { io.github.hypercar.autowake.AutomaticConnectionResume.clear(context) }
            .onFailure { log("AUTO: 清除暂停恢复闹钟失败 ${it.message}") }
        if (hadPause) {
            io.github.hypercar.settings.SettingsRevision.bump()
            log("AUTO: $reason，清除旧自动连接暂停记录")
        }
        if (SettingsStore.autoConnect) {
            if (wasSuspended) CarCompanionWake.sync(context)
            startWifiReconnectMonitor(context)
        }
    }

    private fun persistManualPause() {
        reconnectBudget.clear()
        appContext()?.let { io.github.hypercar.autowake.AutomaticConnectionResume.pause(it) }
        SettingsRevision.bump()
    }

    private fun disconnect(
        userInitiated: Boolean,
        expectedAttempt: Long = connectionAttemptId,
        expectedEngine: Long? = null,
        reason: String,
        endOldRfcomm: RfcommClose?,
        lossNetwork: Network? = null,
        acceptedPause: ConnectionStopPolicy.AcceptedPause? = null,
        stillCurrent: () -> Boolean = { true },
    ) {
        val attempt = expectedAttempt
        scope.launch {
            autoConnectChanges.lock()
            try {
                if (expectedEngine != null && !engineCallbacks.isCurrent(expectedEngine)) return@launch
                val decision = ConnectionStopPolicy.decide(userInitiated, attempt, connectionAttemptId,
                    hasCurrentSession, _snapshots.value.link, SettingsStore.autoConnect)
                if (decision == ConnectionStopPolicy.Decision.IGNORE_INACTIVE && acceptedPause != null &&
                    pendingPause.get() === acceptedPause && isCarPlayServiceStartCurrent(acceptedPause.ticket, automatic = true) &&
                    acceptedPause.mayFinishAfterLoss(connectionAttemptId, hasCurrentSession, SettingsStore.autoConnect,
                        SettingsStore.standbyPaused || automaticPauseRemaining > 0)) {
                    // The transport already cleaned up. Persist the accepted pause without
                    // tearing down a second time or extending an existing deadline.
                    val app = appContext() ?: return@launch
                    synchronized(aclDiscoverabilityChanges) { aclDiscoverabilityEdge.set(null) }
                    cachedHotspotAcl.disconnected()
                    persistManualPause()
                    userDisconnectRequested = true
                    startIdentityOnly()
                    scheduleAutomaticResume(app)
                    log("AUTO: 断开清理先完成，保留手动暂停 attempt=$attempt")
                    return@launch
                }
                if (decision == ConnectionStopPolicy.Decision.IGNORE_STALE ||
                    decision == ConnectionStopPolicy.Decision.IGNORE_INACTIVE) {
                    log("SESSION-CONTROL: 忽略停止请求 decision=$decision user=$userInitiated expected=$attempt current=$connectionAttemptId state=${_snapshots.value.link.javaClass.simpleName}")
                    return@launch
                }
                if (!stillCurrent()) return@launch
                prepareEndpointHandoff(endOldRfcomm)
                if (userInitiated) {
                    synchronized(aclDiscoverabilityChanges) { aclDiscoverabilityEdge.set(null) }
                    cachedHotspotAcl.disconnected()
                }
                carWithEntries.retire(attempt)
                if (decision == ConnectionStopPolicy.Decision.STOP_AND_PAUSE) {
                    persistManualPause()
                    // releaseSessionResources closes the old RFCOMM after the AirPlay exit.
                    iap2?.pauseSessions(closeCurrent = false)
                    log("AUTO: 手动停止 attempt=$attempt，暂停自动建链 10 分钟；保留 iPhone SDP，手动启动将解除暂停")
                }
                userDisconnectRequested = !automaticConnectionAllowed
                reconnectJob?.cancel()
                reconnectJob = null
                sessionSockets?.invalidate()
                val pending = connectJob
                connectJob = null
                pending?.cancel()
                withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { pending?.join() }
                val keepListening = AutomaticConnectionPolicy.keepListeningAfterStop(standbyEnabled, automaticPauseRemaining > 0)
                runDisconnect(reason, endOldRfcomm, keepListening,
                    graceful = userInitiated, lossNetwork = lossNetwork,
                    stopOrigin = if (userInitiated) "app_stop" else "transport_or_policy")
                if (keepListening) startStandbyListening()
                else if (keepIdleIdentity) startIdentityOnly()
                else stopStandbyListening()
                appContext()?.let { scheduleAutomaticResume(it) }
            } finally {
                if (acceptedPause != null) pendingPause.compareAndSet(acceptedPause, null)
                autoConnectChanges.unlock()
            }
        }
    }

    fun setAutoConnect(context: Context, enabled: Boolean) {
        val request = synchronized(targetCarChanges) {
            if (!enabled) cachedHotspotAcl.disconnected()
            automaticModeRequest.incrementAndGet()
        }
        updateAutoConnect(context, enabled, request)
    }

    internal fun captureCarPlayServiceStart(source: ProjectionTargetEpoch.Wake?): ProjectionTargetEpoch.ServiceStart? = synchronized(targetCarChanges) {
        val projection = projectionTargetEpoch.capture()
        projectionTargetEpoch.captureServiceStart(SettingsStore.projectionTarget, automaticModeRequest.get(), projection, source,
            wakeAttempt = connectionAttemptId)
    }

    internal fun isCarPlayServiceStartCurrent(start: ProjectionTargetEpoch.ServiceStart?, automatic: Boolean): Boolean =
        synchronized(targetCarChanges) {
            if (!projectionTargetEpoch.allowsServiceStart(start, SettingsStore.projectionTarget,
                    automaticRequest = if (automatic) automaticModeRequest.get() else null,
                    currentPeer = SettingsStore.targetCarMac,
                    retainedAcl = { cachedHotspotAcl.matchesWake(it, SystemClock.elapsedRealtime()) }))
                return@synchronized false
            if (SilentLaunchPolicy.retiredWake(start?.wakeAttempt, lastSilentAttempt, hasCurrentSession))
                return@synchronized false
            val companion = start?.source as? ProjectionTargetEpoch.Wake.Companion ?: return@synchronized true
            val app = appContext() ?: return@synchronized false
            if (CarCompanionWake.hasExactAssociation(app, companion)) true
            else {
                projectionTargetEpoch.retireCompanion(companion)
                false
            }
        }

    internal fun <T> withCurrentCompanionServiceStart(start: ProjectionTargetEpoch.ServiceStart, use: () -> T): T? =
        synchronized(targetCarChanges) {
            if (!isCarPlayServiceStartCurrent(start, automatic = true)) return@synchronized null
            use()
        }

    internal fun observeCompanionPresence(associationId: Int, address: String): ProjectionTargetEpoch.Wake.Companion? =
        synchronized(targetCarChanges) {
            if (!automaticConnectionAllowed || !SettingsStore.targetCarMac.equals(address, ignoreCase = true))
                return@synchronized null
            projectionTargetEpoch.observeCompanion(associationId, address)
        }

    internal fun companionPresence(): ProjectionTargetEpoch.Wake.Companion? =
        synchronized(targetCarChanges) { projectionTargetEpoch.companionPresence() }

    internal fun retireCompanionPresence(associationId: Int, address: String?) =
        synchronized(targetCarChanges) { projectionTargetEpoch.retireCompanion(associationId, address) }

    internal fun retireCompanionPresence(presence: ProjectionTargetEpoch.Wake.Companion) =
        synchronized(targetCarChanges) { projectionTargetEpoch.retireCompanion(presence) }

    internal fun replaceCompanionAssociation(associationId: Int, address: String) =
        synchronized(targetCarChanges) { projectionTargetEpoch.replaceCompanionAssociation(associationId, address) }

    internal fun isCarPlayServiceSessionCurrent(attempt: Long): Boolean =
        sessionLive.get() && connectionAttemptId == attempt

    internal fun disableAutoConnectAfterServiceCheck(context: Context, check: ProjectionTargetEpoch.ServiceStart) {
        updateAutoConnect(context, enabled = false, request = check.automaticRequest, serviceCheck = check)
    }

    private fun updateAutoConnect(context: Context, enabled: Boolean, request: Long,
                                  serviceCheck: ProjectionTargetEpoch.ServiceStart? = null) {
        val app = context.applicationContext
        scope.launch {
            autoConnectChanges.lock()
            try {
                if (request != automaticModeRequest.get()) return@launch
                if (serviceCheck != null) {
                    if (!isCarPlayServiceStartCurrent(serviceCheck, automatic = true) ||
                        hasCurrentSession || !SettingsStore.autoConnect) return@launch
                    val readiness = StartupRequirements.read(app)
                    if (!readiness.bluetoothEnabled || readiness.waitingOnlyForShizuku || SettingsStore.standbyPaused ||
                        readiness.automaticStandbyIssues.isEmpty()) return@launch
                }
                if (enabled) {
                    val issues = StartupRequirements.read(app).automaticIssues
                    if (issues.isNotEmpty()) {
                        log("STARTUP: 无法开启自动上车连接：${issues.joinToString("；")}")
                        return@launch
                    }
                }
                synchronized(targetCarChanges) {
                    if (request != automaticModeRequest.get() || serviceCheck != null &&
                        (!isCarPlayServiceStartCurrent(serviceCheck, automatic = true) || hasCurrentSession || !SettingsStore.autoConnect)) return@launch
                    if (serviceCheck != null) cachedHotspotAcl.disconnected()
                    SettingsStore.autoConnect = enabled
                }
                if (enabled) clearAutomaticPause(app, "用户开启自动连接")
                else {
                    reconnectBudget.clear()
                    stopWifiReconnectMonitor()
                    reconnectJob?.cancel()
                    reconnectJob = null
                }
                io.github.hypercar.settings.SettingsRevision.bump()
            } finally { autoConnectChanges.unlock() }
            startAutomaticListening(app)
        }
    }

    internal val standbyMode get() = AutomaticConnectionPolicy.standby(
        SettingsStore.standbyPaused, automaticPauseRemaining > 0)

    internal fun standbyNotificationAction(context: Context, start: ProjectionTargetEpoch.ServiceStart,
                                           shown: AutomaticConnectionPolicy.Standby) {
        val app = context.applicationContext
        val attempt = connectionAttemptId
        scope.launch {
            autoConnectChanges.withLock {
                if (attempt != connectionAttemptId || !isCarPlayServiceStartCurrent(start, automatic = true) ||
                    !AutomaticConnectionPolicy.acceptsStandbyAction(SettingsStore.autoConnect, hasCurrentSession, shown, standbyMode))
                    return@launch
                val pause = shown == AutomaticConnectionPolicy.Standby.LISTENING
                if (!pause && !StartupRequirements.read(app).automaticReady) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(app, io.github.hypercar.R.string.notification_resume_blocked,
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                synchronized(targetCarChanges) {
                    if (!isCarPlayServiceStartCurrent(start, automatic = true)) return@launch
                    automaticModeRequest.incrementAndGet()
                    if (pause) SettingsStore.automaticPause = AutomaticConnectionPause.UNTIL_RESUMED
                }
                if (pause) {
                    SettingsRevision.bump()
                    log("AUTO: 通知栏暂停待机监听，等待手动恢复")
                } else clearAutomaticPause(app, "通知栏恢复监听")
            }
            startAutomaticListening(app)
        }
    }

    /** 只处理待机监听；当前手动/自动会话不随开关切换被拆除。 */
    fun startAutomaticListening(context: Context): Job {
        init(context)
        return scope.launch {
            if (!hasCurrentSession && automaticConnectionAllowed && SettingsStore.carSource == "car_ui" &&
                !ShizukuTools.isReady) ShizukuTools.awaitWakeGrant()
            autoConnectChanges.lock()
            try {
                if (SettingsStore.projectionTarget != ProjectionTarget.CarPlay) {
                    stopStandbyListening(standbyReady = false)
                    return@launch
                }
                scheduleAutomaticResume(context)
                val enabled = SettingsStore.autoConnect
                if (enabled && SettingsStore.standbyPaused) {
                    if (!hasCurrentSession) pauseStandby(context)
                    return@launch
                }
                val action = AutomaticConnectionPolicy.modeChanged(enabled, hasCurrentSession, enabled && automaticPauseRemaining > 0)
                if (action == AutomaticConnectionPolicy.IdleAction.KEEP_IDENTITY) {
                    startIdentityOnly()
                    return@launch
                }
                val readiness = if (enabled && !hasCurrentSession) StartupRequirements.read(context) else null
                if (readiness != null) {
                    if (readiness.waitingForStandbyGrant) return@launch
                    val issues = readiness.automaticStandbyIssues
                    if (issues.isNotEmpty()) {
                        stopStandbyListening(standbyReady = false)
                        log("STARTUP: 自动上车连接等待启动条件：${issues.joinToString("；")}")
                        return@launch
                    }
                }
                if (SettingsStore.autoConnect) startWifiReconnectMonitor(context)
                else stopWifiReconnectMonitor()
                io.github.hypercar.autowake.CarCompanionWake.sync(context)
                io.github.hypercar.carui.MusicNotificationListener.sync(context)
                when (action) {
                    AutomaticConnectionPolicy.IdleAction.KEEP_SESSION -> {
                        updateCarProfileGuard(context)
                        log("AUTO: 自动模式=${SettingsStore.autoConnect}；保留当前会话")
                    }
                    AutomaticConnectionPolicy.IdleAction.START_LISTENING -> startStandbyListening()
                    AutomaticConnectionPolicy.IdleAction.KEEP_IDENTITY -> startIdentityOnly()
                    AutomaticConnectionPolicy.IdleAction.STOP_LISTENING -> stopStandbyListening()
                }
            } finally { autoConnectChanges.unlock() }
        }
    }

    private val autoConnectChanges = kotlinx.coroutines.sync.Mutex()
    private val carWifiRequests = kotlinx.coroutines.sync.Mutex()
    private val iap2EndpointChanges = Any()
    private val activeEndpointInbox = AtomicReference<Pair<Long, CarHotspotReconnect.EndpointInbox>?>(null)
    private val standbyEndpoint = AtomicReference<CarPlayEndpoint?>(null)
    private val endpointHandoff = Iap2EndpointHandoff(::mergeEndpoint)
    private var endpointReceiver: ((Iap2EndpointUpdate) -> Boolean?)? = null
    private var retiringEndpointAttempt: Long? = null

    private fun prepareEndpointHandoff(old: RfcommClose?) = synchronized(iap2EndpointChanges) {
        endpointHandoff.prepare(old)
        endpointReceiver = null
        retiringEndpointAttempt = connectionAttemptId
        standbyEndpoint.set(null)
    }

    private fun clearEndpointHandoff() = synchronized(iap2EndpointChanges) {
        endpointHandoff.clear()
        standbyEndpoint.set(null)
    }

    private fun startEndpointReceiver(
        coordinator: Iap2Coordinator, attempt: Long? = null,
        onBufferedCredentials: ((CarPlayEndpoint) -> Unit)? = null, receiver: (Iap2EndpointUpdate) -> Boolean?,
    ) {
        synchronized(iap2EndpointChanges) {
            if (iap2 !== coordinator || attempt != null &&
                (!sessionLive.get() || connectionAttemptId != attempt || retiringEndpointAttempt == attempt)) return
            endpointHandoff.take()?.let { endpoint ->
                rememberHotspot(connectionAttemptId, endpoint)
                if (onBufferedCredentials != null && hasFreshWifiCredentials(endpoint, connectionAttemptId))
                    onBufferedCredentials(endpoint)
                standbyEndpoint.set(endpoint)
            }
            endpointReceiver = receiver
            retiringEndpointAttempt = null
        }
        coordinator.start(attempt) { propose ->
            synchronized(iap2EndpointChanges) {
                iap2 === coordinator && endpointHandoff.route(propose, endpointReceiver)
            }
        }
    }
    private fun retainedAirplayAddress() = synchronized(iap2EndpointChanges) { endpointHandoff.recoveryAddress() }
    @Volatile private var iap2WifiHistory = Iap2WifiCredentialHistory()

    private var coordinatorProfile: HeadUnitProfile? = null

    private fun HeadUnitProfile.withConnectionSettings(): HeadUnitProfile {
        if (id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID) return withCorsairAudio(SettingsStore.corsairA2dp)
        if (id == HeadUnitProfiles.AUDI_HCP3_ID) return copy(hcp3Trial = SettingsStore.hcp3Trial)
        if (!offersCompatibilityCaff) return this
        val target = SettingsStore.targetCarMac
        return withCompatibilityCaff(target?.takeIf { SettingsStore.compatibilityCaffEnabled(it) })
    }

    private fun connectionProfile(): RemoteProfiles.Selection? {
        val selection = HeadUnitProfiles.selection()
        val block = selection.block ?: return selection.copy(profile = selection.profile?.withConnectionSettings())
        stopStandbyListening(standbyReady = false)
        log("PROFILE: 阻止新连接：${block.diagnostic}")
        push(link = LinkState.Failed(block.diagnostic, profileBlock = block))
        return null
    }

    private fun coordinatorFor(context: Context, profile: HeadUnitProfile): Iap2Coordinator {
        val existing = iap2
        if (existing != null && profile.matchesCoordinatorProfile(coordinatorProfile)) return existing
        existing?.stop()
        if (!sessionLive.get()) iap2WifiHistory = Iap2WifiCredentialHistory()
        clearEndpointHandoff()
        coordinatorProfile = profile
        return Iap2Coordinator(
            context,
            targetMac = ::sessionTargetCar,
            preferredMac = { currentWifiRetryPeer() ?: aclCarMac },
            deviceMacProvider = BluetoothMac::resolve,
            profile = profile,
            canStartSession = {
                val activeProfile = sessionProfile?.takeIf { sessionLive.get() }
                profile.matchesCoordinatorProfile(activeProfile ?:
                    HeadUnitProfiles.selection().profile?.withConnectionSettings())
            },
            sessionInFlight = { sessionInFlight },
            silentAttempt = { lastSilentAttempt?.takeIf { sessionLive.get() && it == connectionAttemptId } },
            onInboundSession = connectionDiagnostics::rfcommAdmitted,
            onBluetoothStep = connectionDiagnostics::bluetoothStep,
            onMfiResult = { attempt, verified, ownsSession ->
                _snapshots.update { snapshot ->
                    if (sessionLive.get() && attempt == connectionAttemptId && !userDisconnectRequested &&
                        ownsSession() && !hasAirPlayTransport) snapshot.withMfiResult(attempt, verified)
                    else snapshot
                }
            },
            captureRfcommStamp = { uptime ->
                val publishedAttempt = connectionAttemptId.takeIf { sessionLive.get() } ?: 0L
                connectionDiagnostics.captureRfcommStamp(uptime, publishedAttempt)
            },
            carSelectionProvider = { projectionTargetEpoch.captureRfcommSelection(::sessionTargetCar) },
            wifiCredentialHistory = { iap2WifiHistory },
            carPresent = { address -> carLinkPresent(context, address) },
            log = ::log,
        ).also { iap2 = it }
    }

    private fun pauseStandby(context: Context) {
        if (hasCurrentSession) return
        cachedHotspotAcl.disconnected()
        stopStandbyListening(standbyReady = false, keepNotification = true)
        CarCompanionWake.sync(context)
        runCatching { context.startForegroundService(HyperCarService.listenIntent(context)) }
            .onFailure { log("SERVICE: 暂停通知启动失败：${it.message}") }
    }

    private fun startStandbyListening() {
        val context = appContext() ?: return
        if (SettingsStore.autoConnect && SettingsStore.standbyPaused) {
            pauseStandby(context)
            return
        }
        if (!automaticConnectionAllowed || hasCurrentSession) return
        val profile = connectionProfile()?.profile ?: return
        io.github.hypercar.carui.MusicNotificationListener.sync(context)
        if (StartupRequirements.read(context).automaticStandbyIssues.isNotEmpty()) {
            startAutomaticListening(context)
            return
        }
        startWifiReconnectMonitor(context)
        wifiReconnectMonitor?.signals?.replayForIdle()
        val coordinator = coordinatorFor(context, profile)
        startEndpointReceiver(coordinator) { update ->
            val endpoint = update.endpoint
            if (!endpoint.whileSourceCurrent {
                update.commit()
                rememberHotspot(connectionAttemptId, endpoint)
                standbyEndpoint.updateAndGet { previous ->
                    mergeEndpoint(previous?.takeIf { it.sourceGeneration === endpoint.sourceGeneration }, endpoint)
                }
            }) return@startEndpointReceiver false
            if (endpoint.sourceIsCurrent && SettingsStore.autoConnect) connectAutomatically(context, "standby-iap2")
            true
        }
        if (standbyEndpoint.get()?.sourceIsCurrent == true) connectAutomatically(context, "standby-iap2")
        if (coordinator.isRunning) {
            runCatching { context.startForegroundService(HyperCarService.listenIntent(context)) }
                .onFailure { log("SERVICE: 后台监听保活启动失败：${it.message}") }
            log("AUTO: 待机监听已启用，等待车机；尚未发起 AirPlay 会话")
            updateCarProfileGuard(context)
        }
    }

    private val keepIdleIdentity: Boolean get() = SettingsStore.projectionTarget == ProjectionTarget.CarPlay &&
        AutomaticConnectionPolicy.keepIdentityAfterStop(standbyEnabled, automaticPauseRemaining > 0)

    /** Keep the same SDP/SCN, but never run a handshake or outbound probe during cooldown. */
    private fun startIdentityOnly() {
        if (!keepIdleIdentity || hasCurrentSession) return
        val context = appContext() ?: return
        // A transport failure may have kept the session service alive just before
        // the accepted manual pause was persisted. A blocked selection stops it itself.
        val selection = connectionProfile() ?: return
        val profile = selection.profile ?: return stopStandbyListening(standbyReady = false)
        if (!StartupRequirements.bluetoothEnabled(context)) return stopStandbyListening(standbyReady = false)
        stopWifiReconnectMonitor()
        reconnectJob?.cancel()
        reconnectJob = null
        CarProfileGuard.stop()
        iap2WifiHistory = Iap2WifiCredentialHistory()
        clearEndpointHandoff()
        val coordinator = coordinatorFor(context, profile)
        coordinator.keepIdentityOnly()
        if (!coordinator.isRunning) return stopStandbyListening(standbyReady = false)
        val started = runCatching { context.startForegroundService(HyperCarService.identityIntent(context)) }
            .onFailure { log("SERVICE: 身份声明保活启动失败 ${it.message}") }
        if (started.getOrNull() == null) {
            stopForegroundService()
        } else {
            log("AUTO: 休眠中仅保留 iPhone/CarPlay 服务声明，不扫描、不拨号、不进行 iAP2 握手")
        }
        io.github.hypercar.carui.MusicNotificationListener.sync(context)
    }

    internal fun preserveHcp3Audio(receiver: String?): Boolean {
        val coordinator = iap2
        return coordinator?.isSessionActive == true || streaming || hasAirPlayTransport ||
            (sessionLive.get() && hcp3AudioHandoff?.protects(connectionAttemptId,
                projectionTargetEpoch.captureCarSelection(), receiver, coordinator?.sessionStartCount ?: 0) == true)
    }

    private fun updateCarProfileGuard(context: Context) {
        val profile = headUnitProfile
        if (io.github.hypercar.bluetooth.CarProfilePolicy.shouldGuard(
                profile.dropProfilesBeforeIap2, automaticConnectionAllowed, hasCurrentSession,
            )) CarProfileGuard.start(
                context,
                ::log,
                profileId = profile.id,
                preserve = {
                    profile.preserveAudioAfterRfcomm && preserveHcp3Audio(CarProfileGuard.knownCar())
                },
                keepCallAudio = profile.keepCallAudioProfile,
            )
        else CarProfileGuard.stop()
    }

    private fun stopStandbyListening(standbyReady: Boolean = true, keepNotification: Boolean = false) {
        if (standbyReady || hasCurrentSession) appContext()?.let { updateCarProfileGuard(it) }
        else CarProfileGuard.stop()
        stopWifiReconnectMonitor()
        if (hasCurrentSession) return
        reconnectJob?.cancel()
        reconnectJob = null
        iap2WifiHistory = Iap2WifiCredentialHistory()
        iap2?.stop()
        iap2 = null
        clearEndpointHandoff()
        if (!keepNotification) stopForegroundService()
        appContext()?.let { io.github.hypercar.carui.MusicNotificationListener.sync(it) }
        log("AUTO: 待机监听与自动重连已停止；手动连接仍可用")
    }

    private fun receiverForEngine(verifiedReceiver: String? = null): String? {
        val active = iap2?.activePeerAddress
        val desktop = io.github.hypercar.headunit.ReceiverCompatibility.isDesktopReceiver(
            headUnitProfile.id,
            io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(active),
        )
        val selected = verifiedReceiver ?: PairingEvidence.receiverMac(active, sessionReceiverMac, wifiReceiverMac, desktop)
        if (wifiReceiverMac != null && !wifiReceiverMac.equals(selected, true)) {
            log("RECEIVER: Wi-Fi 历史候选=$wifiReceiverMac；当前蓝牙对端=${active ?: "无"}，凭证身份=${selected ?: "由接收端 /info 判定"}；不以共享网络历史覆盖实际接收端")
        }
        pendingExtraWifiWake?.takeIf { selected != null && !it.wake.peer.equals(selected, true) }
            ?.let(::releaseExtraWifiWake)
        sessionReceiverMac = selected
        return selected
    }

    /** Same trust as Wi-Fi resume: paired car, credential marker, and a live network for this SSID. */
    private suspend fun knownCarWifiAssociated(context: Context): Boolean {
        val ssid = currentWifiSsid(context) ?: return false
        if (knownWifiReceiver(ssid) == null) return false
        return knownWifiNetwork(context, ssid) != null
    }

    private fun knownCarNetworkRecords(target: String?): Set<String> =
        KnownCarNetworkPolicy.withLegacyEndpoint(SettingsStore.knownCarNetworks, SettingsStore.lastAirplayEndpoint, target)

    private fun knownWifiReceiver(ssid: String?): String? {
        val target = sessionTargetCar()
        return pairedWifiReceiver(KnownCarNetworkPolicy.receiver(ssid, knownCarNetworkRecords(target), target))
    }

    private fun pairedWifiReceiver(mac: String?): String? {
        if (mac == null) return null
        val context = appContext() ?: return null
        return mac.takeIf { SettingsStore.isCarPaired(mac) &&
            PairingEvidence.read(context.filesDir, mac).mayDropProfiles }
    }

    private data class ToyotaLibraryRoute(val peer: String, val direct: Boolean, val ssid: String,
                                          val bssid: String? = null, val cache: String? = null)
    private data class ToyotaLiveRoute(val peer: String, val network: Network, val request: WifiJoiner,
                                       val target: AirplayTarget, val ssid: String, val bssid: String?)
    @Volatile private var toyotaLiveRoute: ToyotaLiveRoute? = null

    private fun toyotaLibraryRoute(network: Network, target: AirplayTarget,
                                   endpoint: CarPlayEndpoint?): ToyotaLibraryRoute? {
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java) ?: return null
        val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
        val bssid = CarWifiApMemory.normalize(info?.bssid)
        val visibleSsid = CarWifiPolicy.visibleSsid(info?.ssid)
        val ssid = sessionWifiSsid ?: endpoint?.ssid ?: return null
        if (boundNetwork != network || (visibleSsid != null && visibleSsid != ssid)) return null
        val gateway = cm.getLinkProperties(network)?.routes?.any { route ->
            route.isDefaultRoute && route.gateway?.hostAddress?.let { sameControlAddress(it, target.host) } == true
        } == true
        val source = target.sourceGeneration
        val directPeer = source?.confirmedWildlander()
        val directEndpoint = source != null && source === endpoint?.sourceGeneration &&
            endpoint.bluetoothHotspot?.peer.equals(directPeer, true) && endpoint.ssid == ssid &&
            target.port == (endpoint.airPlayPort.takeIf { it > 0 } ?: 7000) &&
            (endpoint.ipAddresses.any { sameControlAddress(it, target.host) } ||
                gateway && joinedNetwork == network && joinedSsid == ssid)
        if (directPeer != null && directEndpoint) {
            return ToyotaLibraryRoute(directPeer, direct = true, ssid, bssid,
                cache = bssid?.let { "$it|${target.port}|${target.host}|$ssid" })
        }
        val pairedPeer = knownWifiReceiver(ssid) ?: return null
        if (source != null) return null
        val live = toyotaLiveRoute
        if (live != null && network == live.network && live.peer.equals(pairedPeer, true) && live.ssid == ssid &&
            (bssid == null || live.bssid == null || bssid == live.bssid) &&
            wifiJoiner === live.request && live.request.ownsLiveRequest(network) &&
            target.port == live.target.port && (target.sameRoute(live.target) || gateway)) {
            return ToyotaLibraryRoute(pairedPeer, direct = false, ssid)
        }
        if (bssid == null) return null
        val saved = SettingsStore.toyotaLibraryRoute(pairedPeer) ?: return null
        val fields = saved.split('|', limit = 4)
        return if (fields.size == 4 && bssid == fields[0] && target.port == fields[1].toIntOrNull() && ssid == fields[3] &&
            (sameControlAddress(fields[2], target.host) || gateway))
            ToyotaLibraryRoute(pairedPeer, direct = false, ssid) else null
    }

    private fun preferredCarLink(cm: ConnectivityManager, ssid: String, matches: Collection<Network>,
                                 stations: Map<Network, android.net.wifi.WifiInfo> = emptyMap()): Network? {
        if (matches.size <= 1) return matches.singleOrNull()
        val caps = matches.associateWith { cm.getNetworkCapabilities(it) }
        return CarWifiPolicy.preferLocal(matches, { network ->
            val live = caps[network]?.transportInfo as? android.net.wifi.WifiInfo
            val observed = stations[network]
            CarWifiPolicy.verifiedAp(ssid, live?.ssid, live?.bssid, observed?.ssid, observed?.bssid)
        }) { network ->
            val c = caps[network]
            c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))
        }
    }

    private fun knownWifiNetwork(context: Context, ssid: String, requireVisibleSsid: Boolean = false): Network? {
        val networks = wifiNetworks(context)
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val knownReceiver = knownWifiReceiver(ssid) != null
        val usable = networks.filter {
            io.github.hypercar.net.CarWifiPolicy.canReuse(cm.getNetworkCapabilities(it),
                wifiJoiner?.ownsLiveRequest(it) == true || knownReceiver)
        }
        val exact = usable.filter { network ->
            val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
            CarWifiPolicy.visibleSsid(info?.ssid) == ssid
        }
        // Some ROMs redact WifiInfo; one Wi-Fi handle is unambiguous. Never choose an arbitrary
        // network when concurrent station connections are present and SSID information is hidden.
        val selected = preferredCarLink(cm, ssid, exact) ?: networks.singleOrNull()?.takeUnless { requireVisibleSsid }?.takeIf {
            val actual = (cm.getNetworkCapabilities(it)?.transportInfo as? android.net.wifi.WifiInfo)?.ssid
            it in usable && CarWifiPolicy.visibleSsid(actual) == null
        }
        return selected?.takeIf { CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(it)) }
    }

    /** VW may withhold 0x5703 until initial AirPlay pairing; advertise only for an explicitly selected peer. */
    private suspend fun prepareInvitationNetwork(context: Context, advertiser: CarPlayCtrlAdvertiser,
                                                 observedStations: Map<Network, android.net.wifi.WifiInfo>,
                                                 shellProbe: DualWifiShellProbe,
                                                 credentialsPending: () -> Boolean) {
        val attempt = connectionAttemptId
        val profile = headUnitProfile
        if (!profile.advertiseOnCurrentWifi || profile.usesBmwCtrlRecovery) {
            resumeKnownCarNetwork(context, advertiser, observedStations, shellProbe, credentialsPending)
            return
        }
        val target = SettingsStore.targetCarMac
        if (!HeadUnitActivationPolicy.canAdvertiseCurrentWifi(profile, target, iap2?.activePeerAddress)) return
        val discovery = hotspotHandoff.discoveryToken()
        val ssid = if (discovery != null) currentWifiSsid(context) else null
        val network = ssid?.let { knownWifiNetwork(context, it) }
        autoConnectChanges.lock()
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!sessionLive.get() || connectionAttemptId != attempt || ctrlAdvertiser !== advertiser) return
            if (!target.equals(SettingsStore.targetCarMac, ignoreCase = true)) return
            if (!canApplyWifiDiscovery(context, advertiser, discovery)) return
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            val verified = boundNetwork?.takeUnless { it == unverifiedInvitationNetwork }
            if (verified != null) {
                if (CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(verified)))
                    joinedSsid?.let { advertiser.ensureForNetwork(it, network = verified) }
                return
            }
            if (ssid == null || network == null || !CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))) return
            val changed = boundNetwork != network || joinedSsid != ssid || wifiReceiverMac != target
            if (changed) {
                if (!adoptRetainedWifi(network, PairingEvidence.receiverKey(target))) return
                if (!cm.bindProcessToNetwork(network)) {
                    log("WIFI-INVITE: 当前 Wi-Fi 绑定失败，继续等车机热点/邀请")
                    return
                }
                wifiReceiverMac = target
                sessionWifiSsid = ssid
                boundNetwork = network
                unverifiedInvitationNetwork = network.takeUnless { knownWifiReceiver(ssid).equals(target, ignoreCase = true) }
                joinedNetwork = network
                joinedSsid = ssid
                watchSessionNetwork(context, network)
                log("WIFI-INVITE: profile=${profile.id} target=$target network=#$network；先广播等邀请，不推断已配对或主动直连")
            }
            advertiser.ensureForNetwork(ssid, network = network)
        } finally { autoConnectChanges.unlock() }
    }

    internal class SelectedEndpoint(val endpoint: CarPlayEndpoint, val invitation: CtrlInvitation<Network>? = null,
        val discoveryNetwork: Network? = null, val discoveryCurrent: (() -> Boolean)? = null,
        val dualStack: DualStackAirplayService? = null,
        val verifiedReceiver: String? = null, val fallbackPort: Int? = null,
        val admitDiscoveryDial: ((AirplayTarget) -> Boolean)? = null, val singleDiscoveryDial: Boolean = false,
        val portRedial: LegacyWifiAirplayFallback.PortRedial<Network>? = null, val fromCache: Boolean = false,
        val discoveryBindingCurrent: (() -> Boolean)? = null, val syntheticGateway: Boolean = false) {
        // Cached routes may be tried without an invitation. Their failure says nothing about
        // the current iAP2 session or an invitation still being acknowledged.
        val waitAfterDialFailure: Boolean get() = fromCache || invitation != null || endpoint.proactive

        companion object {
            fun remembered(ssid: String?, host: String, port: Int) = SelectedEndpoint(CarPlayEndpoint(
                ssid = ssid, passphrase = null, airPlayPort = port,
                deviceIdentifier = null, publicKeyHex = null, sourceVersion = null,
                ipAddresses = listOf(host), gateway = host,
            ), fromCache = true)
        }
    }
    private class WifiCredentialsChanged : CancellationException()
    private class CtrlInvitationExpired : CancellationException()

    private fun usableCtrlInvitation(
        advertiser: CarPlayCtrlAdvertiser,
        selected: CtrlInvitation<Network>? = null,
    ): CtrlInvitation<Network>? {
        if (advertiser.attemptId != 0L && invitationWaitRetired(advertiser.attemptId)) return null
        val invite = selected ?: advertiser.lastInvitation ?: return null
        val now = SystemClock.elapsedRealtime()
        val retryTarget = sessionWifiRetryTarget
        if (invite.isOn(boundNetwork) && cachedHotspotMatchesTarget() &&
            (invite.verifiedReceiver == null || SettingsStore.targetCarMac?.equals(invite.verifiedReceiver, true) != false) &&
            (retryTarget == null || retryTarget.peer.equals(wifiReceiverMac, true)) &&
            HeadUnitActivationPolicy.acceptsInvitation(headUnitProfile, invite.receivedAtMillis, now)) return invite
        if (advertiser.discardInvitation(invite)) {
            log("CTRL: 忽略过期/跨网络/旧目标邀请 profile=${headUnitProfile.id} age=${now - invite.receivedAtMillis}ms inviteNetwork=${invite.network} currentNetwork=$boundNetwork")
        }
        return null
    }

    private fun currentCafeInvitation(source: CarPlayCtrlAdvertiser, invite: CtrlInvitation<Network>, peer: String): Boolean {
        val attempt = source.attemptId
        val age = SystemClock.elapsedRealtime() - invite.receivedAtMillis
        return sessionLive.get() && connectionAttemptId == attempt && !invitationWaitRetired(attempt) &&
            !userDisconnectRequested && ctrlAdvertiser === source && headUnitProfile.id == "bmw_id85" &&
            source.observedInvitation() === invite && invite.isOn(boundNetwork) && invite.network != unverifiedInvitationNetwork &&
            age in 0L..HeadUnitActivationPolicy.FRESH_INVITE_MILLIS && cachedHotspotMatchesTarget() &&
            peer.equals(wifiReceiverMac ?: sessionReceiverMac ?: bmwInvitationPeer(attempt), ignoreCase = true) &&
            io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(sessionTargetCar(), peer)
    }

    // Admission may hold the Bluetooth monitor while the advertiser is delivering a callback.
    internal fun prefersCtrlOverCafe(peer: String?): Boolean {
        val source = ctrlAdvertiser ?: return false
        if (peer == null) return false
        val invite = source.observedInvitation() ?: return false
        return currentCafeInvitation(source, invite, peer)
    }

    /** Called under autoConnectChanges by both known-network discovery paths. */
    private fun canApplyWifiDiscovery(context: Context, advertiser: CarPlayCtrlAdvertiser, token: Any?): Boolean {
        val provisional = hotspotHandoff.provisionalNetwork
        if (provisional != null && boundNetwork == provisional && cachedHotspotMatchesTarget()) {
            if (headUnitProfile.usesBmwCtrlRecovery) publishCachedBmwCtrl(context, advertiser)
            else joinedSsid?.let { advertiser.ensureForNetwork(it, network = provisional) }
        }
        return hotspotHandoff.canCommitDiscovery(token)
    }

    private fun publishCachedBmwCtrl(context: Context, advertiser: CarPlayCtrlAdvertiser): Boolean {
        val binding = hotspotHandoff.provisionalCtrlBinding ?: return false
        val request = binding.request
        val network = binding.network
        val revision = advertiser.revisionForBoundCredentials(network, binding.credentialRevision) ?: return false
        fun routeCurrent() = hotspotHandoff.provisionalCtrlBinding === binding && wifiJoiner === request &&
            cachedHotspotMatchesTarget() && wifiReceiverMac.equals(binding.receiver, true) &&
            request.ownsBinding(network) && request.ownsLiveRequest(network) && request.isReady(network) &&
            bmwCtrlPublicationRouteCurrent(context, advertiser, network, binding.ssid, binding.receiver, binding.bssid) &&
            pendingPause.get()?.attempt != advertiser.attemptId

        return advertiser.ensureForNetwork(binding.ssid, network, revision, binding.receiver) {
            if (routeCurrent()) true else {
                advertiser.observeNetworkProof(network) {
                    hotspotHandoff.provisionalCtrlBinding === binding && advertiser.hasNetworkProof(network)
                }
                false
            }
        }
    }

    // Capture the actual lease and proof generation before Android can switch
    // networks. Only a failed raw replacement can invoke this one-shot check.
    private fun cachedBmwCtrlRecheck(context: Context, attempt: Long, endpoint: CarPlayEndpoint,
                                     endpoints: CarHotspotReconnect.EndpointInbox): (() -> Unit)? {
        val binding = hotspotHandoff.provisionalCtrlBinding ?: return null
        val request = binding.request
        val network = binding.network
        val delivery = request.deliveryOf(network) ?: return null
        val advertiser = ctrlAdvertiser?.takeIf { it.attemptId == attempt } ?: return null
        val selection = projectionTargetEpoch.captureCarSelection()
        val revision = endpoints.ctrlRevisionFor(endpoint, advertiser::networkProofRevision) ?: return null
        if (advertiser.revisionForBoundCredentials(network, binding.credentialRevision) != null) return null
        return {
            // The caller still holds autoConnectChanges. Do not hold the
            // endpoint inbox across Android or mDNS calls.
            val renewed = hotspotHandoff.revalidateCtrl(binding, endpoint, revision) {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val caps = cm?.getNetworkCapabilities(network)
                caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    request.ownsBinding(network) && request.isReady(network) &&
                    bmwCtrlPublicationRouteCurrent(context, advertiser, network, binding.ssid, binding.receiver, binding.bssid) &&
                    request.deliveryOf(network) == delivery && wifiJoiner === request &&
                    wifiReceiverMac.equals(binding.receiver, true) && cachedHotspotMatchesTarget() &&
                    connectionAttemptId == attempt && pendingPause.get()?.attempt != attempt &&
                    selection == projectionTargetEpoch.captureCarSelection() &&
                    endpoint.canRequestHotspot(currentBluetoothHotspot(attempt)) &&
                    endpoints.ctrlRevisionFor(endpoint) { advertiser.revisionForBoundCredentials(network, revision) } != null
            }
            if (renewed) {
                val published = publishCachedBmwCtrl(context, advertiser)
                log("BMW-RESUME: attempt=$attempt stage=raw_key_failed cached_route=reverified ctrl_submitted=$published")
            }
        }
    }

    private fun bmwInvitationPeer(attempt: Long): String? =
        if (headUnitProfile.usesBmwCtrlRecovery)
            sessionTargetCar() ?: iap2?.activePeerAddress ?: connectionDiagnostics.connectedAclPeer(attempt)
        else null

    private fun observedWifiStations(context: Context, cm: ConnectivityManager,
                                     networks: List<Network> = wifiNetworks(context),
                                     observations: Map<Network, android.net.wifi.WifiInfo>): List<Pair<Network, String>> {
        if (networks.isEmpty()) return emptyList()
        val primary = wifiStationInfo(context)
        val primaryNetwork = primaryWifiNetwork(cm, networks, primary)
        return networks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val station = observations[network] ?: caps.transportInfo as? android.net.wifi.WifiInfo
            val visible = CarWifiPolicy.connectedStationSsid(station?.ssid, station?.supplicantState)
            val name = visible ?: CarWifiPolicy.connectedStationSsid(primary?.ssid, primary?.supplicantState)
                ?.takeIf { primaryNetwork == network && !CarWifiPolicy.isStationJoining(station?.supplicantState) }
                ?: return@mapNotNull null
            if (CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))) network to name else null
        }.let { stations ->
            // Keep ambiguous Wi-Fi peers ambiguous for the paired receiver checks below.
            if (stations.size < 2 || stations.any { it.second != stations.first().second }) return stations
            val local = preferredCarLink(cm, stations.first().second, stations.map { it.first }, observations)
            if (local != null) stations.filter { it.first == local } else stations
        }
    }

    /** The primary station can identify a handle only if its address names exactly one live link. */
    @Suppress("DEPRECATION")
    private fun primaryWifiNetwork(cm: ConnectivityManager, networks: List<Network>,
                                   primary: android.net.wifi.WifiInfo?): Network? {
        if (primary?.supplicantState != android.net.wifi.SupplicantState.COMPLETED) return null
        val ipv4 = primary.ipAddress.takeIf { it != 0 } ?: return null
        val address = java.net.InetAddress.getByAddress(ByteArray(4) { (ipv4 ushr (it * 8)).toByte() })
        return KnownCarNetworkPolicy.uniqueStationLink(networks, address) { network ->
            val caps = cm.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                cm.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
            else emptyList()
        }
    }

    private data class ShellWifiStation(val network: Network, val station: CarWifiApMemory.StatusStation, val at: Long) {
        fun isCurrent(context: Context, cm: ConnectivityManager, observations: Map<Network, android.net.wifi.WifiInfo>): Boolean {
            if (!ShizukuTools.isReady || SystemClock.elapsedRealtime() - at >= 5_000) return false
            val links = wifiLinkAddresses(cm, wifiNetworks(context))
            if (KnownCarNetworkPolicy.uniqueStationLink(links.keys.toList(), station.address) { links[it].orEmpty() } != network)
                return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val info = observations[network] ?: caps.transportInfo as? android.net.wifi.WifiInfo
            val visible = CarWifiPolicy.visibleSsid(info?.ssid)
            return !CarWifiPolicy.isStationJoining(info?.supplicantState) &&
                (visible == null || visible == station.ssid) &&
                !KnownCarNetworkPolicy.conflictingBssid(station.ap.bssid, CarWifiApMemory.normalize(info?.bssid))
        }
    }

    private fun wifiLinkAddresses(cm: ConnectivityManager, networks: List<Network>): Map<Network, List<String>> =
        networks.associateWith { network ->
            val caps = cm.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                cm.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull {
                    it.address.hostAddress?.takeIf { _ -> CarWifiPolicy.isUsableAddress(it.address) }
                }
            } else emptyList()
        }

    // Read only when the Android APIs cannot identify a known station. Do not run a shell command on each wait tick.
    private class DualWifiShellProbe {
        private var lastRead = -5_000L
        private var matches = emptyList<ShellWifiStation>()

        suspend fun find(context: Context, cm: ConnectivityManager, networks: List<Network>,
                         observations: Map<Network, android.net.wifi.WifiInfo>, peer: String?): ShellWifiStation? {
            if (!ShizukuTools.isReady) return null
            val now = SystemClock.elapsedRealtime()
            if (now - lastRead >= 3_000) {
                lastRead = now
                val before = wifiLinkAddresses(cm, networks)
                val status = ShizukuTools.exec("timeout 2 cmd wifi status", 3_000)
                val after = wifiLinkAddresses(cm, wifiNetworks(context))
                matches = if (status.code == 0) CarWifiApMemory.stationsFromStatus(status.out).mapNotNull { station ->
                    val network = KnownCarNetworkPolicy.uniqueStationLink(before.keys.toList(), station.address) {
                        before[it].orEmpty()
                    } ?: return@mapNotNull null
                    if (KnownCarNetworkPolicy.uniqueStationLink(after.keys.toList(), station.address) {
                            after[it].orEmpty()
                        } != network) return@mapNotNull null
                    ShellWifiStation(network, station, now)
                } else emptyList()
            }
            val candidates = matches.filter { it.isCurrent(context, cm, observations) }
            val match = bmwRecoveryHotspot(candidates.map { it.network to it.station.ssid }, peer) ?: return null
            return candidates.singleOrNull { it.network == match.first && it.station.ssid == match.second }
        }
    }

    private fun bmwRecoveryHotspot(stations: List<Pair<Network, String>>, peer: String?): Pair<Network, String>? {
        val target = sessionTargetCar()
        val records = knownCarNetworkRecords(target)
        return KnownCarNetworkPolicy.bmwRecoveryHotspot(stations, records, peer) { ssid ->
            pairedWifiReceiver(KnownCarNetworkPolicy.receiver(ssid, records, target))
        }
    }

    private suspend fun resumeKnownCarNetwork(context: Context, advertiser: CarPlayCtrlAdvertiser,
                                              observedStations: Map<Network, android.net.wifi.WifiInfo>,
                                              shellProbe: DualWifiShellProbe,
                                              credentialsPending: () -> Boolean) {
        if (CarHotspotPhasePolicy.cacheResumeBlockReason(headUnitProfile.id) != null) return
        val losses = wifiLosses
        val attempt = losses.attempt
        val ctrlRevision = advertiser.networkProofRevision()
        val discovery = hotspotHandoff.discoveryToken()
        val retainedRequest = wifiJoiner
        val retainedNetwork = retainedRequest?.let { request ->
            request.currentNetwork?.takeIf { request.ownsLiveRequest(it) && request.isReady(it) }
        }
        val retainedSsid = joinedSsid?.takeIf {
            boundNetwork == null && retainedNetwork != null && joinedNetwork == retainedNetwork &&
                retainedRequest?.requiresDifferentHotspot(it) == false
        }
        val peer = bmwInvitationPeer(attempt)
        val bmwRecovery = headUnitProfile.usesBmwCtrlRecovery
        val selectedCar = if (bmwRecovery) SettingsStore.targetCarMac else null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val reserved = pendingExtraWifiWake?.takeIf {
            discovery != null && retainedSsid == null && boundNetwork == null && it.attempt == attempt &&
                (peer == null || peer.equals(it.wake.peer, true)) && it.wake.signals.isCurrent(it.claim) &&
                it.wake.copy(early = false).networkIsCurrent(context, headUnitProfile.id)
        }
        val observedNetworks = if (bmwRecovery && discovery != null && retainedSsid == null)
            wifiNetworks(context) else null
        val multipleStations = observedNetworks.orEmpty().size > 1
        val stations = if (observedNetworks != null && reserved == null)
            observedWifiStations(context, cm, observedNetworks, observedStations) else null
        val resumePeer = peer ?: sessionWifiWakePeer
        val fromApi = stations?.let { bmwRecoveryHotspot(it, resumePeer) }
        val shellStation = reserved?.wake?.shellStation ?: if (multipleStations && reserved == null && fromApi == null) {
            shellProbe.find(context, cm, observedNetworks.orEmpty(), observedStations, resumePeer)
        } else null
        val associated = fromApi ?: shellStation?.takeIf { reserved == null }?.let { it.network to it.station.ssid }
        val readPrimaryStation = discovery != null && !multipleStations && associated == null &&
            retainedSsid == null && reserved == null
        val primaryStation = if (readPrimaryStation || stations != null || reserved != null) wifiStationInfo(context) else null
        val stationSsid = if (reserved != null)
            CarWifiPolicy.connectedStationSsid(primaryStation?.ssid, primaryStation?.supplicantState)
        else if (readPrimaryStation) currentWifiSsid(context, primaryStation)
        else if (stations != null) CarWifiPolicy.connectedStationSsid(primaryStation?.ssid, primaryStation?.supplicantState)
        else null
        val stationNetwork = when {
            multipleStations || associated != null -> primaryWifiNetwork(cm, observedNetworks.orEmpty(), primaryStation)
            stationSsid != null -> KnownCarNetworkPolicy.singleStationNetwork(observedNetworks) { wifiNetworks(context) }
            else -> null
        }
        val ssid = when {
            discovery == null -> null
            reserved != null -> reserved.wake.ssid
            multipleStations || associated != null -> associated?.second
            else -> retainedSsid ?: stationSsid
        }
        val mac = ssid?.let(::knownWifiReceiver)
        val network = if (ssid != null && mac != null)
            reserved?.wake?.network ?: retainedNetwork?.takeIf { retainedSsid != null } ?: associated?.first
                ?: knownWifiNetwork(context, ssid) else null
        autoConnectChanges.lock()
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!sessionLive.get() || connectionAttemptId != attempt || ctrlAdvertiser !== advertiser) return
            val currentPeer = bmwInvitationPeer(attempt)
            pendingExtraWifiWake?.takeIf {
                currentPeer?.equals(it.wake.peer, true) == false || !it.wake.signals.isCurrent(it.claim)
            }?.let(::releaseExtraWifiWake)
            if (bmwRecovery && credentialsPending()) return
            if (!canApplyWifiDiscovery(context, advertiser, discovery) || ssid == null || mac == null || network == null) return
            if (currentPeer != null && !mac.equals(currentPeer, true)) return
            fun bmwResumeStillCurrent(): Boolean =
                sessionLive.get() && wifiLosses === losses && ctrlAdvertiser === advertiser &&
                    headUnitProfile.usesBmwCtrlRecovery &&
                    SettingsStore.targetCarMac.equals(selectedCar, ignoreCase = true) &&
                    bmwInvitationPeer(attempt)?.equals(mac, true) != false &&
                    iap2?.activePeerAddress?.equals(mac, true) != false &&
                    !losses.observedNetworkLoss(network) && !credentialsPending()

            fun retainsNetworkRequest(): Boolean = retainedSsid != null && retainedRequest != null &&
                wifiJoiner === retainedRequest && retainedRequest.ownsLiveRequest(network)
            fun liveBluetoothPeer(): String? = KnownCarNetworkPolicy.bmwLivePeer(
                iap2?.takeIf { it.isSessionActive }?.activePeerAddress,
                connectionDiagnostics.connectedAclPeer(attempt),
                mac,
            ) { liveCarAclConnected(context, it) == true }
            fun retainsReadyNetworkRequest(): Boolean = retainsNetworkRequest() && retainedRequest?.isReady(network) == true
            fun apChangeProofIsCurrent(): Boolean = retainsReadyNetworkRequest() || liveBluetoothPeer().equals(mac, true)

            fun reservedProofIsCurrent(): Boolean = reserved != null && pendingExtraWifiWake === reserved &&
                reserved.wake.network == network && reserved.wake.peer.equals(mac, true) &&
                reserved.wake.signals.isCurrent(reserved.claim) &&
                reserved.wake.copy(early = false).networkIsCurrent(context, headUnitProfile.id)

            fun observedWifiInfo(caps: NetworkCapabilities): android.net.wifi.WifiInfo? {
                val live = sessionWifiObservation?.takeIf { it.monitor === sessionNetworkMonitor && it.network == network }
                if (live != null) return live.info
                return observedStations[network] ?: reserved?.wake?.monitor?.stations?.get(network)
                    ?: caps.transportInfo as? android.net.wifi.WifiInfo
            }

            fun queriedWifiInfo(caps: NetworkCapabilities) = caps.transportInfo as? android.net.wifi.WifiInfo

            fun wifiSnapshotsAgree(caps: NetworkCapabilities, observed: android.net.wifi.WifiInfo?): Boolean {
                val queried = queriedWifiInfo(caps)
                return KnownCarNetworkPolicy.bmwApObservationsAgree(
                    ssid, CarWifiPolicy.visibleSsid(queried?.ssid), CarWifiApMemory.normalize(queried?.bssid),
                    CarWifiPolicy.visibleSsid(observed?.ssid), CarWifiApMemory.normalize(observed?.bssid),
                )
            }

            fun shellProofIsCurrent(): Boolean = shellStation?.let {
                it.network == network && it.station.ssid == ssid && it.isCurrent(context, cm, observedStations) &&
                    (reserved == null || reservedProofIsCurrent())
            } == true

            fun associatedIsCurrent(): Boolean {
                if (associated == null) return true
                val currentStations = observedWifiStations(context, cm, observations = observedStations)
                val current = bmwRecoveryHotspot(currentStations, bmwInvitationPeer(attempt) ?: sessionWifiWakePeer)
                return current == associated || current == null && fromApi == null && shellProofIsCurrent()
            }

            fun liveRecoveryBssid(info: android.net.wifi.WifiInfo?, queried: android.net.wifi.WifiInfo?): String? =
                CarWifiApMemory.normalize(info?.bssid) ?: CarWifiApMemory.normalize(queried?.bssid)
                    ?: CarWifiApMemory.normalize(primaryStation?.bssid)
                    ?.takeIf { stationNetwork == network && stationSsid == ssid }
                    ?: shellStation?.station?.ap?.bssid?.takeIf { shellProofIsCurrent() }

            fun readBmwNetworkProof(): Pair<String, Boolean>? {
                if (!headUnitProfile.usesBmwCtrlRecovery || knownWifiReceiver(ssid) != mac ||
                    iap2?.activePeerAddress?.equals(mac, ignoreCase = true) == false) return null
                val caps = cm.getNetworkCapabilities(network) ?: return null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
                val info = observedWifiInfo(caps)
                if (!wifiSnapshotsAgree(caps, info)) return null
                val queried = queriedWifiInfo(caps)
                val visibleSsid = CarWifiPolicy.visibleSsid(info?.ssid) ?: CarWifiPolicy.visibleSsid(queried?.ssid)
                val singleStationSsid = stationSsid?.takeIf { stationNetwork == network }
                val invitedPeer = bmwInvitationPeer(attempt)
                val savedBssid = SettingsStore.carHotspotBssid(mac, ssid)
                val liveBssid = liveRecoveryBssid(info, queried)
                return KnownCarNetworkPolicy.bmwCtrlProof(
                    invitedPeer ?: sessionWifiWakePeer ?: mac, mac, ssid,
                    visibleSsid ?: singleStationSsid ?: ssid.takeIf { shellProofIsCurrent() },
                    savedBssid, liveBssid, retainsReadyNetworkRequest(),
                    liveBluetoothPeer = liveBluetoothPeer(),
                    verifiedReservedSsid = if (reservedProofIsCurrent()) reserved?.wake?.ssid else null)
                    ?.let { it to (savedBssid != null && liveBssid != null && savedBssid != liveBssid) }
            }
            val retryTarget = sessionWifiRetryTarget
            if (retryTarget != null && retainedSsid == null && !bmwRecovery) {
                // Keep the existing timed-retry rule for other profiles.
                val expectedBssid = SettingsStore.carHotspotBssid(retryTarget.peer, ssid)
                val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
                if (expectedBssid == null || expectedBssid != io.github.hypercar.net.CarWifiApMemory.normalize(info?.bssid)) return
            }
            if (reserved != null && (pendingExtraWifiWake !== reserved || boundNetwork != null ||
                    !reserved.wake.copy(early = false).networkIsCurrent(context, headUnitProfile.id))) return
            if (!associatedIsCurrent()) return
            if (!CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))) return
            if (retainedSsid != null && (retainedRequest == null || wifiJoiner !== retainedRequest ||
                    !wifiRecoveryLease.isRetained(retainedRequest) || !retainedRequest.ownsLiveRequest(network) ||
                    !retainedRequest.isReady(network) ||
                    knownWifiReceiver(ssid) != mac)) return
            val changed = boundNetwork != network || joinedSsid != ssid || wifiReceiverMac != mac
            // A visible saved SSID is enough for known BMW networks when BSSID is unavailable. Read Wi-Fi
            // evidence once; the post-bind checks use the current attempt and loss state.
            val bssidAtCheck = if (bmwRecovery) {
                val caps = cm.getNetworkCapabilities(network) ?: return
                val observed = observedWifiInfo(caps)
                if (!wifiSnapshotsAgree(caps, observed)) {
                    if (boundNetwork == network) advertiser.observeNetworkProof(network) { true }
                    return
                }
                liveRecoveryBssid(observed, queriedWifiInfo(caps))
            } else null
            val bssidPreviouslyProved = recoveryApProof.get()?.takeIf { it.advertiser === advertiser && it.network == network }?.bssid
            if (bmwRecovery && boundNetwork == network && advertiser.hasNetworkProof(network) &&
                KnownCarNetworkPolicy.conflictingBssid(bssidPreviouslyProved, bssidAtCheck)) {
                advertiser.observeNetworkProof(network) { true }
                return
            }
            val proof = if (bmwRecovery && (changed || !advertiser.hasNetworkProof(network))) {
                if (!bmwResumeStillCurrent()) return
                readBmwNetworkProof() ?: return
            } else null
            if (changed) {
                if (!reserveExtraWifiWakeInRound(context, attempt, ssid, mac, network)) return
                val retained = wifiJoiner?.takeIf { wifiRecoveryLease.isRetained(it) }
                if (!adoptRetainedWifi(network, PairingEvidence.receiverKey(mac))) {
                    pendingExtraWifiWake?.takeIf { it.wake.network == network }?.let { pending ->
                        if (retained != null) extraWifiWakeBlockedBy = pending.claim to retained
                        releaseExtraWifiWake(pending)
                    }
                    return
                }
                val boundReservation = pendingExtraWifiWake?.takeIf { it.wake.network == network }
                val previous = cm.boundNetworkForProcess
                if (!runCatching { cm.bindProcessToNetwork(network) }.getOrDefault(false)) {
                    boundReservation?.let(::releaseExtraWifiWake)
                    log("WIFI-RESUME: 已知车机网络绑定失败，等待下次检查")
                    return
                }
                if (bmwInvitationPeer(attempt)?.equals(mac, true) == false ||
                    bmwRecovery && (!bmwResumeStillCurrent() || proof?.second == true && !apChangeProofIsCurrent()) ||
                    boundReservation?.let { !it.wake.signals.isCurrent(it.claim) } == true) {
                    if (previous != network && cm.boundNetworkForProcess == network)
                        runCatching { cm.bindProcessToNetwork(previous) }
                    boundReservation?.let(::releaseExtraWifiWake)
                    return
                }
                wifiReceiverMac = mac
                CarProfileGuard.noteCar(mac)
                sessionWifiSsid = ssid
                boundNetwork = network
                joinedNetwork = network
                joinedSsid = ssid
                watchSessionNetwork(context, network)
                if (!bmwRecovery) log("WIFI-RESUME: 绑定已知车机 Wi-Fi 并恢复 ctrl 广播 network=#$network peer=$mac" +
                    if (associated != null) "，双 Wi-Fi 已匹配车机网络" else "")
            }
            if (bmwRecovery && (cm.boundNetworkForProcess != network || !bmwResumeStillCurrent() ||
                    proof?.second == true && !apChangeProofIsCurrent() ||
                    proof?.first == "reserved_ssid" && !reservedProofIsCurrent())) return
            val bmwSubmitted = if (bmwRecovery) {
                unverifiedInvitationNetwork = null
                synchronized(advertiser) {
                    val caps = cm.getNetworkCapabilities(network) ?: return
                    val latestInfo = observedWifiInfo(caps)
                    val latestBssid = liveRecoveryBssid(latestInfo, queriedWifiInfo(caps))
                    if (!wifiSnapshotsAgree(caps, latestInfo) ||
                        KnownCarNetworkPolicy.conflictingBssid(bssidAtCheck, latestBssid)) {
                        advertiser.observeNetworkProof(network) { true }
                        return
                    }
                    if (proof != null && readBmwNetworkProof() == null) {
                        advertiser.revokeNetworkProof(network)
                        return
                    }
                    val baseline = RecoveryApProof(advertiser, network, mac, latestBssid ?: bssidAtCheck
                        ?: bssidPreviouslyProved ?: SettingsStore.carHotspotBssid(mac, ssid))
                    recoveryApProof.set(baseline)
                    advertiser.ensureForNetwork(ssid, network = network, verifiedRevision = ctrlRevision,
                        verifiedReceiver = mac, proofStillCurrent = verify@{
                            val currentCaps = cm.getNetworkCapabilities(network) ?: return@verify false
                            val observed = observedWifiInfo(currentCaps)
                            val currentBssid = liveRecoveryBssid(observed, queriedWifiInfo(currentCaps))
                            if (!wifiSnapshotsAgree(currentCaps, observed) ||
                                KnownCarNetworkPolicy.conflictingBssid(baseline.bssid, currentBssid)) {
                                advertiser.observeNetworkProof(network) { true }
                                return@verify false
                            }
                            currentCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                                !currentCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                                CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network)) &&
                                (proof?.second != true || apChangeProofIsCurrent()) &&
                                (proof?.first != "reserved_ssid" || reservedProofIsCurrent()) &&
                                associatedIsCurrent()
                        })
                }
            } else false
            val verifiedAfterMonitorChange = !changed && latestExtraWifiWake?.wake?.monitor !== wifiReconnectMonitor
            commitExtraWifiWakeOnBind(context, attempt, network, mac, verifiedHandoff = verifiedAfterMonitorChange)
            // 同一网络不会反复重注册；上次注册失败则允许重试。
            if (!bmwRecovery) {
                unverifiedInvitationNetwork = null
                advertiser.ensureForNetwork(ssid, network = network)
            }
            if (bmwRecovery && changed) {
                ctrlDiscoveryTrace.enqueue("BMW-RESUME: attempt=$attempt stage=ctrl_prepare peer=$mac " +
                    "network=#$network proof=${proof?.first} bluetoothSession=${iap2?.isSessionActive == true} " +
                    "concurrentWifi=$multipleStations submitted=$bmwSubmitted port=${advertiser.port} elapsedMs=${SystemClock.elapsedRealtime()}")
            }
        } finally { autoConnectChanges.unlock() }
    }

    /** Both Android loss callbacks are serialized here. A cached association is optional until activation. */
    private fun releaseLostProvisionalHotspot(
        context: Context, network: Network, expectedRequest: WifiJoiner? = null,
    ): Boolean {
        val request = hotspotHandoff.provisionalRequest(network) ?: return false
        if (boundNetwork != network || wifiJoiner !== request ||
            (expectedRequest != null && request !== expectedRequest)) return false
        if (!request.retireIfUndelivered()) {
            log("WIFI-JOIN: attempt=$connectionAttemptId previous=redelivered stale_loss=ignored")
            return true
        }
        if (rawReplacement?.lostProvisional(request, network) == true)
            log("WIFI-JOIN: attempt=$connectionAttemptId previous=lost_provisional replacement=continue")
        wifiJoiner = null
        clearSessionWifiBinding(context)
        hotspotHandoff.clear(request)
        log("CAR-WIFI-RESUME: 缓存热点已断开，保留本轮蓝牙监听，等待新热点参数或车机邀请")
        return true
    }

    /** Called with autoConnectChanges held, before replacing a Wi-Fi association. */
    private fun clearSessionWifiBinding(context: Context, unbind: Boolean = true) {
        val network = boundNetwork
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val monitor = sessionNetworkMonitor
        sessionNetworkMonitor = null
        monitor?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        boundNetwork = null // Also retires the ctrl listener and any invitation tied to this network.
        joinedNetwork = null
        joinedSsid = null
        wifiReceiverMac = null
        sessionWifiSsid = null
        wifiStationSnapshot = null
        if (unbind && network != null && cm?.boundNetworkForProcess == network) runCatching { cm.bindProcessToNetwork(null) }
    }

    // Called only under autoConnectChanges after the rollback owner check.
    // Keep the previous request alive, but never advertise an unverified route
    // or touch a different process binding found during readback.
    private fun invalidateRawRoute(context: Context) {
        val network = boundNetwork ?: return
        hotspotHandoff.provisionalRequest(network)?.let(hotspotHandoff::clear)
        clearSessionWifiBinding(context, unbind = false)
        log("WIFI-BIND: attempt=$connectionAttemptId phase=raw_key_rollback previous_route=unverified ctrl=withdrawn")
    }

    private fun canStopAfterWifiLoss(credentials: CarWifiRequestIdentity?, ownerIsCurrent: () -> Boolean): Boolean {
        val inbox = activeEndpointInbox.get()?.takeIf { it.first == connectionAttemptId }?.second
        val activation = proactiveActivation.get()
        return inbox?.canStopAfterWifiLoss(credentials, !streaming && activation == null, activation, ownerIsCurrent)
            ?: ownerIsCurrent()
    }

    private fun recoverActivationWifiLoss(credentials: CarWifiRequestIdentity?, endOldRfcomm: RfcommClose?,
                                          ownerIsCurrent: () -> Boolean): Boolean =
        synchronized(iap2EndpointChanges) {
            val inbox = activeEndpointInbox.get()?.takeIf { it.first == connectionAttemptId }?.second
            if (!sessionLive.get() || inbox == null || !ownerIsCurrent()) {
                return@synchronized false
            }
            val activation = proactiveActivation.get() ?: return@synchronized false
            if (!activation.interceptWifiLoss(credentials, SystemClock.elapsedRealtime(), endOldRfcomm)) return@synchronized false
            activation.wifiLoss?.let { loss ->
                val peer = sessionReceiverMac ?: iap2?.activePeerAddress ?: currentBluetoothHotspot(connectionAttemptId)?.peer ?: wifiReceiverMac
                val lost = loss.credentials
                if (peer != null && lost != null)
                    iap2WifiHistory.forReceiver(peer).retireRecoveryCredential(lost)
                inbox.beginWifiRecovery(lost, loss.observedAt + WIFI_LOSS_CREDENTIAL_WAIT_MILLIS)
            }
            true
        }

    /** Decide and finish admitting work to the old connect job under the iAP2 producer's lock. */
    private fun commitWifiLoss(credentials: CarWifiRequestIdentity?, endOldRfcomm: RfcommClose?,
                               ownerIsCurrent: () -> Boolean): Boolean =
        synchronized(iap2EndpointChanges) {
            if (recoverActivationWifiLoss(credentials, endOldRfcomm, ownerIsCurrent)) return@synchronized false
            if (!canStopAfterWifiLoss(credentials, ownerIsCurrent)) return@synchronized false
            prepareEndpointHandoff(endOldRfcomm)
            connectJob?.cancel()
            true
        }

    /** Both Android observers can lose interest in a Network while its bound RTSP socket still works. */
    private fun verifyStreamingWifiLoss(context: Context, losses: WifiLossSnapshots<Network>,
        network: Network, ownerCurrent: () -> Boolean, onRetained: () -> Unit = {}, confirm: () -> Unit) {
        val sockets = sessionSockets
        val engine = engineCallbacks.current()
        val profile = sessionProfile?.id
        val activating = proactiveActivation.get() != null
        if (!BmwWifiLossPolicy.verify(profile, streaming, activating, projectionOwner.value == engine) ||
            sockets?.network != network || boundNetwork != network || !engineCallbacks.isCurrent(engine) ||
            !ownerCurrent() || !sockets.beginWifiLossCheck()) {
            confirm()
            return
        }
        // Native feedback timestamps use CLOCK_MONOTONIC, like uptimeMillis (excluding suspend).
        val observedAt = SystemClock.uptimeMillis()
        log("WIFI-LOSS: attempt=${losses.attempt} network=#$network checking_engine=$engine profile=$profile activating=$activating")
        scope.launch {
            fun current() = sessionLive.get() && wifiLosses === losses && sessionSockets === sockets &&
                boundNetwork == network && engineCallbacks.isCurrent(engine) && ownerCurrent()
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val result = sockets.verifyWifiLoss(observedAt, ::current) {
                    runCatching {
                        cm?.boundNetworkForProcess == network &&
                            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))
                    }.getOrDefault(false)
                }
                if (!current()) return@launch
                log("WIFI-LOSS: attempt=${losses.attempt} network=#$network check=$result engine=$engine elapsed_ms=${SystemClock.uptimeMillis() - observedAt} fresh_feedback=${sockets.hasFeedbackAfter(observedAt)}")
                when (result) {
                    SessionSocketLease.WifiLossResult.KEEP -> onRetained()
                    SessionSocketLease.WifiLossResult.STALE -> Unit
                    else -> confirm()
                }
            } finally { sockets.finishWifiLossCheck() }
        }
    }

    private fun publishBmwLinkObservation(attempt: Long, engine: Long, at: Long,
                                          kind: ConnectionDiagnostics.LinkObservation, detail: String) {
        mediaLog.offer("BMW-LINK: attempt=$attempt engine=$engine uptime_ms=$at ${kind.label} $detail")
        mediaSummaryWrites.trySend(Unit)
    }

    private fun noteBmwWifiLoss(attempt: Long, network: Network, at: Long, observedEngine: Long, source: String) {
        // The diagnostic transport owns the BMW network handle even while the live route is being cleared.
        val detail = "source=$source session_live=${sessionLive.get()}"
        val engine = connectionDiagnostics.wifiLost(attempt, network.networkHandle, observedEngine, at, detail) ?: return
        publishBmwLinkObservation(attempt, engine, at, ConnectionDiagnostics.LinkObservation.WIFI_LOST, detail)
    }

    @Volatile private var warnedDefaultAttempt = -1L // Updated on Main, once per attempt

    private val phoneUiVisible = MutableStateFlow(false)
    internal val phoneUiVisibility = phoneUiVisible.asStateFlow()

    internal fun projectionPumpState(engine: Long, epoch: Long) = audioScheduling.pumpState(engine, epoch)

    internal fun onPhoneUiVisibility(visible: Boolean) {
        if (phoneUiVisible.value == visible) return
        phoneUiVisible.value = visible
        val losses = wifiLosses
        val network = boundNetwork ?: return
        if (!sessionLive.get() || sessionNetworkMonitor == null) return
        noteNetworkEvent(losses, network, if (visible) NetworkEvent.APP_FOREGROUND else NetworkEvent.APP_BACKGROUND)
    }

    private fun observeSessionScreen(app: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val losses = wifiLosses
                val network = boundNetwork ?: return
                if (!sessionLive.get() || sessionNetworkMonitor == null) return
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> noteNetworkEvent(losses, network, NetworkEvent.SCREEN_OFF)
                    Intent.ACTION_SCREEN_ON -> noteNetworkEvent(losses, network, NetworkEvent.SCREEN_ON)
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
        runCatching { ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onFailure { log("NET-LINK: screen_events=unavailable reason=${it.javaClass.simpleName}") }
    }

    // No scans or default-STA fallbacks: only cache the session Network's capabilities.
    private fun SessionNetworkTrace.sampleRadio(caps: NetworkCapabilities) {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        radio(SystemClock.elapsedRealtime(), info?.rssi?.takeIf { it in -126..0 } ?: caps.signalStrength, info?.frequency)
    }

    private fun noteNetworkEvent(losses: WifiLossSnapshots<Network>, network: Network, event: NetworkEvent,
                                 engine: Long = engineCallbacks.diagnosticOwner(), at: Long = SystemClock.elapsedRealtime(),
                                 trace: SessionNetworkTrace? = losses.networkTrace) {
        if (trace == null || losses !== wifiLosses || losses.networkTrace !== trace) return
        val epoch = diagnosticLogEpoch() ?: return
        val snapshot = trace.record(losses.attempt, network.networkHandle, event, at, engine, epoch) ?: return
        val wall = System.currentTimeMillis()
        val locks = HyperCarService.sessionLockState()
        val visible = phoneUiVisible.value
        // Power queries cross Binder. Keep them off the control socket and connectivity callbacks.
        scope.launch {
            fun current() = wifiLosses === losses && losses.networkTrace === trace &&
                engineCallbacks.diagnosticOwner() == engine && logs.epoch == epoch
            // Keep the immutable event even when teardown raced the asynchronous Binder query.
            val background = if (current()) AudioScheduling.backgroundState(appContext()) else null
            val power = background?.takeIf { current() } ?: "process=NA"
            logs.enqueue("NET-LINK: attempt=${losses.attempt} engine=$engine handle=${network.networkHandle} " +
                "event=${event.name} mono_ms=$at since_screen_off_ms=${snapshot.sinceOffMs} " +
                "source=${trace.source} phone_ui_visible=$visible since_background_ms=${snapshot.sinceBackgroundMs} " +
                "blocked=${snapshot.blocked} since_blocked_ms=${snapshot.sinceBlockedMs} " +
                "since_transport_end_ms=${snapshot.sinceEndMs} since_loss_ms=${snapshot.sinceLossMs} " +
                "rssi_dbm=${snapshot.rssi} frequency_mhz=${snapshot.frequency} radio_age_ms=${snapshot.radioAgeMs} " +
                "$locks power_sample_delay_ms=${SystemClock.elapsedRealtime() - at} $power",
                eventWallMs = wall, expectedEpoch = epoch)
        }
    }

    private fun monitorCarDefault(context: Context, cm: ConnectivityManager, expected: Network,
                                  callback: ConnectivityManager.NetworkCallback, losses: WifiLossSnapshots<Network>,
                                  networkTrace: SessionNetworkTrace, check: CarDefaultRouteCheck) {
        fun current() = sessionNetworkMonitor === callback && wifiLosses === losses && sessionLive.get() &&
            boundNetwork == expected && !losses.observedNetworkLoss(expected) && !userDisconnectRequested
        scope.launch {
            var previous: CarDefaultRoute? = null
            var readFailed = false
            delay(2_000)
            while (current()) {
                val revision = check.revision
                val route = try {
                    CarDefaultRoute.read(cm, expected) { networkTrace.sampleRadio(it) }.also { readFailed = false }
                } catch (e: RuntimeException) {
                    if (!readFailed && current()) log("NET-DEFAULT: attempt=${losses.attempt} unavailable=${e.javaClass.simpleName}")
                    readFailed = true
                    null
                }
                if (!current()) break
                val verified = unverifiedInvitationNetwork != expected && route?.processNetwork == expected.networkHandle
                if (route != null && previous != route) {
                    log("NET-DEFAULT: attempt=${losses.attempt} $route localOnly=${!route.internet} suspect=${route.suspect}")
                }
                previous = route
                // Recheck the entire route on IO before notifying. Validation
                // alone can stay true across a DNS or gateway change.
                if (check.persistent(SystemClock.elapsedRealtime(), route?.takeIf { verified }, revision) && route != null &&
                    warnedDefaultAttempt != losses.attempt) {
                    val readStarted = SystemClock.elapsedRealtime()
                    val confirmed = runCatching { CarDefaultRoute.read(cm, expected) {} }.getOrNull()
                    val notified = confirmed == route && withContext(Dispatchers.Main.immediate) {
                        if (current() && warnedDefaultAttempt != losses.attempt &&
                            runCatching { cm.activeNetwork == expected && cm.boundNetworkForProcess == expected }
                                .getOrDefault(false) && current() && unverifiedInvitationNetwork != expected &&
                            check.canNotify(revision, readStarted, SystemClock.elapsedRealtime())) {
                            warnedDefaultAttempt = losses.attempt
                            log("NET-DEFAULT: attempt=${losses.attempt} warning=car_hotspot_is_default validated=${route.validated} " +
                                "dnsCount=${route.dnsCount} gateway=${route.gateway} cellularValidated=${route.cellularValidated}")
                            android.widget.Toast.makeText(context.applicationContext,
                                if (route.validated) io.github.hypercar.R.string.car_wifi_incomplete_warning
                                else io.github.hypercar.R.string.car_wifi_default_warning, android.widget.Toast.LENGTH_LONG).show()
                            true
                        } else false
                    }
                    if (!notified) check.invalidate()
                }
                delay(if (route?.suspect == true && warnedDefaultAttempt != losses.attempt) 5_000 else 15_000)
            }
        }
    }

    private fun watchSessionNetwork(context: Context, expected: Network,
        announcedCredentials: CarWifiRequestIdentity? = null, verifiedCredentialHotspot: BluetoothHotspot? = null) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = wifiJoiner
        val losses = wifiLosses
        val verifyLoss = BmwWifiLossPolicy.tracksFeedback(headUnitProfile.id)
        val bmwRecovery = headUnitProfile.usesBmwCtrlRecovery
        val audi = headUnitProfile.id == "audi_mib3"
        val observedSockets = sessionSockets?.takeIf { it.network == expected }
        val watchedRequest = request?.takeIf { it.ownsLiveRequest(expected) || it.ownsBinding(expected) }
        val watchedDelivery = watchedRequest?.monitorDelivery()
        // A station adopted independently after a failed SAE submission has
        // no specifier delivery. Its negotiated security is not known to us.
        val credentials = if (watchedRequest != null && watchedDelivery != null && watchedRequest.transitionSaeSubmitted) {
            // onLost can clear the live handle just before monitor registration.
            (watchedRequest.hotspotIdentity ?: announcedCredentials)?.forRecovery(saeSubmitted = true)
        } else request?.hotspotIdentityFor(expected) ?: announcedCredentials
        val reusedSsid = credentials?.ssid ?: joinedSsid.takeIf { joinedNetwork == expected } ?: sessionWifiSsid
        val reusedTrace = reusedSsid?.takeIf { request?.ownsLiveRequest(expected) != true }?.let { ssid ->
            io.github.hypercar.net.WifiJoinDiagnostics(context, ssid) {
                log("WIFI-JOIN: attempt=${losses.attempt} source=system_reuse $it")
            }
        }
        val trace = request?.lossTraceFor(expected) ?: reusedTrace
        val networkTrace = SessionNetworkTrace(losses.attempt, expected.networkHandle, sessionCarSource)
        val previousMonitor = sessionNetworkMonitor
        sessionNetworkMonitor = null
        previousMonitor?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        if (bmwRecovery && verifiedCredentialHotspot != null && verifiedCredentialHotspot.bssid != null &&
            boundNetwork == expected) {
            ctrlAdvertiser?.takeIf { it.attemptId == losses.attempt }?.let { advertiser ->
                // A verified live credential binding can replace the AP while Android keeps the handle.
                val previous = recoveryApProof.get()?.takeIf { it.advertiser === advertiser && it.network == expected }
                val bssid = KnownCarNetworkPolicy.bmwSessionBssid(previous?.bssid, verifiedCredentialHotspot.bssid, null)
                recoveryApProof.set(RecoveryApProof(advertiser, expected, verifiedCredentialHotspot.peer, bssid))
            }
        }
        val defaultCheck = CarDefaultRouteCheck(reusedSsid)
        val callback = object : ConnectivityManager.NetworkCallback(defaultCheck.callbackFlags(bmwRecovery)) {
            private var lastCapabilities: String? = null
            private var lastLink: String? = null
            private var lastVpn = false
            override fun onAvailable(network: Network) {
                if (network != expected || sessionNetworkMonitor !== this) return
                // Android can redeliver the same handle with unchanged capabilities.
                defaultCheck.invalidate()
                reusedTrace?.available(network)
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network != expected || sessionNetworkMonitor !== this || wifiLosses !== losses) return
                noteNetworkEvent(losses, network, if (blocked) NetworkEvent.ACCESS_BLOCKED else NetworkEvent.ACCESS_ALLOWED,
                    trace = networkTrace)
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network != expected || sessionNetworkMonitor !== this) return
                val state = "wifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} internet=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}"
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val visible = runCatching { CarWifiPolicy.visibleSsid((caps.transportInfo as? android.net.wifi.WifiInfo)?.ssid) }.getOrNull()
                defaultCheck.capabilitiesChanged(state != lastCapabilities || vpn != lastVpn, visible)
                lastVpn = vpn
                networkTrace.sampleRadio(caps)
                if (lastCapabilities == null) noteNetworkEvent(losses, network, NetworkEvent.ATTACHED, trace = networkTrace)
                val wifiInfo = if (bmwRecovery) caps.transportInfo as? android.net.wifi.WifiInfo else null
                if (bmwRecovery && boundNetwork == network && wifiLosses === losses) {
                    ctrlAdvertiser?.takeIf { it.attemptId == losses.attempt }?.let { advertiser ->
                        advertiser.observeNetworkProof(network) observe@{
                            if (sessionNetworkMonitor !== this || boundNetwork != network || wifiLosses !== losses ||
                                ctrlAdvertiser !== advertiser) return@observe false
                            sessionWifiObservation = SessionWifiObservation(this, network, wifiInfo)
                            val ssid = CarWifiPolicy.visibleSsid(wifiInfo?.ssid)
                            val bssid = CarWifiApMemory.normalize(wifiInfo?.bssid)
                            val proof = recoveryApProof.get()?.takeIf { it.advertiser === advertiser && it.network == network }
                            val baseline = KnownCarNetworkPolicy.bmwSessionBssid(proof?.bssid, null, bssid)
                            if (proof != null && proof.bssid != baseline) {
                                recoveryApProof.compareAndSet(proof, proof.copy(bssid = baseline))
                            }
                            // An old monitor can see the replacement before the verified bind installs its new baseline.
                            val replacement = announcedHotspot.get()?.takeIf { it.first == losses.attempt }?.second
                                ?.takeIf { it.peer.equals(proof?.receiver, true) && it.ssid == reusedSsid }?.bssid
                            ssid != null && reusedSsid != null && ssid != reusedSsid ||
                                KnownCarNetworkPolicy.bmwSessionApConflicts(proof?.bssid, bssid,
                                    advertiser.hasNetworkProof(network), replacement)
                        }
                    }
                }
                if (verifyLoss && boundNetwork == network && wifiLosses === losses) noteRadio(network, wifiInfo, state)
                if (state != lastCapabilities) { lastCapabilities = state; log("NET-WATCH: network=#$network $state") }
            }

            private fun noteRadio(network: Network, info: android.net.wifi.WifiInfo?, state: String) {
                val at = SystemClock.uptimeMillis()
                val bssid = info?.bssid?.takeUnless { it.isBlank() || it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
                val frequency = info?.frequency?.takeIf { it > 0 }
                val rssi = info?.rssi?.takeIf { it in -126..0 }
                val reading = ConnectionDiagnostics.WifiRadioReading(state, bssid, frequency, rssi)
                connectionDiagnostics.wifiRadio(losses.attempt, network.networkHandle, at, reading)?.let { sample ->
                    publishBmwLinkObservation(losses.attempt, sample.engine, sample.at,
                        ConnectionDiagnostics.LinkObservation.WIFI_RADIO, sample.detail)
                }
            }
            override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) {
                if (network != expected || sessionNetworkMonitor !== this) return
                defaultCheck.invalidate()
                ctrlAdvertiser?.let { advertiser ->
                    synchronized(advertiser) {
                        if (sessionNetworkMonitor === this && boundNetwork == network && ctrlAdvertiser === advertiser)
                            advertiser.networkAddresses(network, properties.linkAddresses.map { it.address }.toSet())
                    }
                }
                val state = "if=${properties.interfaceName} addresses=${properties.linkAddresses} routes=${properties.routes}"
                if (state != lastLink) { lastLink = state; log("NET-WATCH: network=#$network $state") }
            }
            override fun onLost(network: Network) {
                val observedUptime = SystemClock.uptimeMillis()
                val observedAt = SystemClock.elapsedRealtimeNanos()
                // A raw replacement can commit the new owner on the same netId
                // just before the session monitor is replaced.
                fun sameOwner() = wifiJoiner.let { active ->
                    active === request || watchedRequest == null && active?.ownsBinding(network) != true
                }
                if (network != expected || sessionNetworkMonitor !== this || !sameOwner()) return
                val requestLoss = watchedDelivery?.let { watchedRequest?.monitorLost(losses.attempt, network, it) }
                if (watchedDelivery != null && requestLoss == null) return
                // Cancel queued warnings now, even when the session defers confirming a loss.
                defaultCheck.invalidate()
                noteNetworkEvent(losses, network, NetworkEvent.MONITOR_LOST, at = observedAt / 1_000_000, trace = networkTrace)
                val owner = this
                if (verifyLoss && wifiLosses === losses) {
                    noteBmwWifiLoss(losses.attempt, network, observedUptime,
                        engineCallbacks.diagnosticOwner(), "session_monitor")
                }
                // Discovery can install the network monitor before the engine claims its socket.
                val lostSockets = if ((audi || verifyLoss) && wifiLosses === losses && boundNetwork == network)
                    sessionSockets?.takeIf { it.network == network } else observedSockets
                val cutoff = iap2?.captureWifiClose(if (lostSockets != null) lostSockets.rfcommRegistration else losses.boundRfcomm(network))
                trace?.lost(cm, network, boundNetwork == network, "session_monitor", observedAt)
                fun monitorCurrent() = sessionNetworkMonitor === owner && wifiLosses === losses &&
                    sameOwner() && requestLoss?.isCurrent() != false
                verifyStreamingWifiLoss(context, losses, network, ::monitorCurrent,
                    onRetained = { requestLoss?.retain() }) {
                    if (monitorCurrent()) {
                        requestLoss?.confirm()
                        confirmMonitorLoss(network, lostSockets, cutoff, ::monitorCurrent)
                    }
                }
            }

            private fun confirmMonitorLoss(network: Network, lostSockets: SessionSocketLease<Network>?, cutoff: RfcommClose?,
                                          monitorCurrent: () -> Boolean) {
                if (!monitorCurrent()) return
                recordWifiLoss(losses, network, monitorCurrent)
                if (!monitorCurrent()) return
                if (boundNetwork == network && sessionSockets === lostSockets) lostSockets?.noteTransportEnded()
                val endOldRfcomm = losses.first(network, monitorCurrent) { cutoff }
                if (recoverActivationWifiLoss(credentials, endOldRfcomm) {
                        monitorCurrent() && boundNetwork == network
                    }) return
                scope.launch {
                    autoConnectChanges.lock()
                    try {
                        if (monitorCurrent() && boundNetwork == network) {
                            if (releaseLostProvisionalHotspot(context, network)) return@launch
                            if (!commitWifiLoss(credentials, endOldRfcomm) { monitorCurrent() && boundNetwork == network }) {
                                log("WIFI: 旧网络丢失，保留本轮现场凭据更新")
                                return@launch
                            }
                            log("NET-WATCH: network=#$network lost；终止本轮网络，不切到其他网络")
                            sessionSockets?.takeIf { it.network == expected }?.invalidate()
                            val pending = connectJob
                            withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { pending?.join() }
                            runDisconnect("已知车机 Wi-Fi 已断开", endOldRfcomm, lossNetwork = network)
                        }
                    } finally { autoConnectChanges.unlock() }
                }
            }
        }
        losses.networkTrace = networkTrace
        sessionNetworkMonitor = callback
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback) }
            .onSuccess {
                monitorCarDefault(context, cm, expected, callback, losses, networkTrace, defaultCheck)
                reusedTrace?.log("monitor_registered handle=${expected.networkHandle}")
                reusedTrace?.station()
            }
            .onFailure { sessionNetworkMonitor = null; log("WIFI-RESUME: 会话网络监听失败：${it.message}") }
    }

    @Synchronized private fun startWifiReconnectMonitor(context: Context) {
        if (wifiReconnectMonitor != null || !automaticConnectionAllowed) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val signals = WifiReconnectSignals()
        val stations = java.util.concurrent.ConcurrentHashMap<Network, android.net.wifi.WifiInfo>()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) = signals.available(network.networkHandle)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                updateWifiStation(stations, network, caps)
                signals.signal()
            }
            override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) = signals.signal()
            override fun onLost(network: Network) {
                stations.remove(network)
                signals.lost(network.networkHandle)
                scope.launch {
                    autoConnectChanges.withLock {
                        val pending = pendingExtraWifiWake ?: return@withLock
                        if (pending.wake.signals === signals && pending.wake.network == network &&
                            !signals.isCurrent(pending.claim)) releaseExtraWifiWake(pending)
                    }
                }
            }
        }
        val monitor = WifiStandbyMonitor(callback, signals, stations)
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
            wifiReconnectMonitor = monitor
            wifiReconnectCheck = scope.launch {
                signals.collect(tryReady = {
                    // Leave redacted or unsettled station metadata to the normal API/shell check.
                    try {
                        tryReadyBmwWifiReconnect(context, cm, monitor)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                }) {
                    try { checkWifiReconnect(context, monitor) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { log("WIFI-RESUME: 网络复核失败：${error.javaClass.simpleName}") }
                }
            }
            signals.signal()
        }.onFailure { log("WIFI-RESUME: 网络监听未启动：${it.message}") }
    }

    private fun updateWifiStation(stations: MutableMap<Network, android.net.wifi.WifiInfo>,
                                  network: Network, caps: NetworkCapabilities) {
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        if (info == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) stations.remove(network)
        else stations[network] = info
    }

    private fun tryReadyBmwWifiReconnect(context: Context, cm: ConnectivityManager, monitor: WifiStandbyMonitor): Boolean {
        if (hasCurrentSession || !automaticConnectionAllowed ||
            !headUnitProfile.usesBmwCtrlRecovery) return false
        val networks = wifiNetworks(context)
        val stations = observedWifiStations(context, cm, networks, monitor.stations)
        bmwRecoveryHotspot(stations, SettingsStore.targetCarMac)?.let { (network, ssid) ->
            return wakeOnKnownWifi(context, ssid, monitor, networks, observedCandidate = network)
        }
        return networks.size == 1 && wifiSsidFromApi(context)?.let { wakeOnKnownWifi(context, it, monitor) } == true
    }

    private suspend fun checkWifiReconnect(context: Context, monitor: WifiStandbyMonitor) {
        if (!automaticConnectionAllowed || monitor.signals.deferWhile { hasCurrentSession || reconnectJob?.isActive == true }) return
        // The shell can report the SSID while Android is replacing its Network. Verify the
        // handle was already present before the SSID read so it cannot name a replacement AP.
        val observedNetworks = wifiNetworks(context)
        if (observedNetworks.isEmpty()) return
        if (headUnitProfile.usesBmwCtrlRecovery && observedNetworks.size > 1) {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            val stations = observedWifiStations(context, cm, observedNetworks, monitor.stations)
            val selected = SettingsStore.targetCarMac
            val fromApi = bmwRecoveryHotspot(stations, selected)
            val shellStation = if (fromApi == null) monitor.shellProbe.find(context, cm, observedNetworks, monitor.stations, selected)
                else null
            val (network, ssid) = fromApi ?: shellStation?.let { it.network to it.station.ssid } ?: return
            wakeOnKnownWifi(context, ssid, monitor, observedNetworks, observedCandidate = network, shellStation = shellStation)
            return
        }
        val ssid = currentWifiSsid(context)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (monitor.signals.deferWhile { hasCurrentSession || reconnectJob?.isActive == true } || ssid == null) return
        wakeOnKnownWifi(context, ssid, monitor, observedNetworks)
    }

    private data class KnownWifiWake(
        val monitor: WifiStandbyMonitor,
        val profileId: String,
        val ssid: String,
        val peer: String,
        val network: Network,
        val early: Boolean,
        val observedStation: Boolean = false,
        val shellStation: ShellWifiStation? = null,
    ) {
        val signals: WifiReconnectSignals get() = monitor.signals

        fun isCurrent(context: Context, selectedProfile: String): Boolean = !hasCurrentSession &&
            reconnectJob?.isActive != true && networkIsCurrent(context, selectedProfile)

        fun networkIsCurrent(context: Context, selectedProfile: String): Boolean {
            if (wifiReconnectMonitor !== monitor || selectedProfile != profileId || !automaticConnectionAllowed) return false
            return runCatching {
                if (observedStation) {
                    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
                    val live = observedWifiStations(context, cm, observations = monitor.stations)
                    val current = bmwRecoveryHotspot(live, SettingsStore.targetCarMac)
                    val shellCurrent = shellStation?.let {
                        it.network == network && it.station.ssid == ssid && it.isCurrent(context, cm, monitor.stations)
                    } == true
                    return (current == (network to ssid) || current == null && shellCurrent) && knownWifiReceiver(ssid) == peer
                }
                val station = wifiStationInfo(context)
                val stationSsid = CarWifiPolicy.connectedStationSsid(station?.ssid, station?.supplicantState)
                if (early && stationSsid != ssid) return false
                // A redacted single Wi-Fi handle can still use the SSID proved by the settled
                // read, provided the station does not now report another association.
                val requireVisibleSsid = stationSsid != null && stationSsid != ssid ||
                    CarWifiPolicy.isStationJoining(station?.supplicantState)
                knownWifiReceiver(ssid) == peer &&
                    knownWifiNetwork(context, ssid, requireVisibleSsid = requireVisibleSsid) == network
            }.getOrDefault(false)
        }
    }

    private fun wakeOnKnownWifi(
        context: Context, ssid: String, monitor: WifiStandbyMonitor,
        observedNetworks: List<Network>? = null,
        observedCandidate: Network? = null,
        shellStation: ShellWifiStation? = null,
    ): Boolean {
        if (wifiReconnectMonitor !== monitor || !automaticConnectionAllowed ||
            monitor.signals.deferWhile { hasCurrentSession || reconnectJob?.isActive == true }) return false
        val wakePeer = knownWifiReceiver(ssid) ?: return false
        val network = observedCandidate ?: knownWifiNetwork(context, ssid) ?: return false
        if (observedNetworks != null && network !in observedNetworks) return false
        val profileId = headUnitProfile.id
        val receiver = PairingEvidence.receiverKey(wakePeer)?.let { "$profileId:$it" }
        if (reconnectJob?.isActive == true || !reconnectBudget.mayWake(receiver)) return false
        requestConnect(context, manual = false, source = "known-wifi", wakePeer = wakePeer,
            wifiWake = KnownWifiWake(monitor, profileId, ssid, wakePeer, network,
                early = observedNetworks == null, observedStation = observedCandidate != null, shellStation = shellStation))
        return true
    }

    private data class PendingExtraWifiWake(
        val wake: KnownWifiWake,
        val reservation: ReconnectBudget.WifiWake.Extra,
        val claim: WifiReconnectSignals.ExtraWakeClaim,
        val attempt: Long = 0L,
    )

    private fun claimExtraWifiWake(context: Context, wake: KnownWifiWake, receiver: String,
        releasedLeaseRetry: WifiReconnectSignals.ExtraWakeClaim? = null): WifiReconnectSignals.ExtraWakeClaim? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val link = cm.getLinkProperties(wake.network) ?: return null
        if (!CarWifiPolicy.hasUsableAddress(link)) return null
        val addresses = link.linkAddresses.filter { CarWifiPolicy.isUsableAddress(it.address) }
            .mapTo(mutableSetOf()) { it.toString() }
        return wake.signals.claimExtraWake(receiver, wake.network.networkHandle, addresses, releasedLeaseRetry)
    }

    private fun releasedLeaseRetry(): WifiReconnectSignals.ExtraWakeClaim? =
        extraWifiWakeBlockedBy?.takeUnless { (_, lease) -> wifiRecoveryLease.isRetained(lease) }?.first

    /** Call under autoConnectChanges. Release the Wi-Fi reservation without touching Bluetooth or the live attempt. */
    private fun releaseExtraWifiWake(pending: PendingExtraWifiWake) {
        if (pendingExtraWifiWake !== pending || pending.attempt != connectionAttemptId) return
        reconnectBudget.releaseWifiWake(pending.reservation)
        pendingExtraWifiWake = null
        if (wifiReconnectMonitor === pending.wake.monitor) pending.wake.signals.signal()
    }

    /** A live invite/BT peer can supersede the Wi-Fi candidate, and only fresh usable evidence can retry it. */
    private fun reserveExtraWifiWakeInRound(context: Context, attempt: Long, ssid: String, peer: String,
        network: Network): Boolean {
        val seed = latestExtraWifiWake?.wake ?: return true
        val currentPeer = bmwInvitationPeer(attempt)
        val pending = pendingExtraWifiWake
        if (pending != null && (pending.wake.network != network || !peer.equals(seed.peer, true) ||
                !pending.wake.signals.isCurrent(pending.claim) || currentPeer != null && !currentPeer.equals(seed.peer, true))) {
            releaseExtraWifiWake(pending)
        }
        if (currentPeer != null && !currentPeer.equals(peer, true)) return false
        if (!peer.equals(seed.peer, true)) return true
        if (pendingExtraWifiWake != null) return true
        val monitor = wifiReconnectMonitor ?: return false
        val wake = seed.copy(monitor = monitor, ssid = ssid, network = network, early = false)
        if (!wake.networkIsCurrent(context, headUnitProfile.id)) return false
        val receiver = sessionWifiWakeReceiver ?: return false
        val reservation = when (val admission = reconnectBudget.reserveWifiWake(receiver, network.networkHandle)) {
            null -> return false
            ReconnectBudget.WifiWake.Regular -> {
                latestExtraWifiWake = null
                extraWifiWakeBlockedBy = null
                return true
            }
            is ReconnectBudget.WifiWake.Extra -> admission
        }
        val claim = claimExtraWifiWake(context, wake, receiver, releasedLeaseRetry())
        if (claim == null) {
            reconnectBudget.releaseWifiWake(reservation)
            return false
        }
        latestExtraWifiWake = PendingExtraWifiWake(wake, reservation, claim, attempt)
        pendingExtraWifiWake = latestExtraWifiWake
        extraWifiWakeBlockedBy = null
        return true
    }

    /** The admission check reserves a slot. Only an actual binding to that network spends it. */
    private fun commitExtraWifiWakeOnBind(context: Context, attempt: Long, network: Network, verifiedPeer: String?,
        verifiedHandoff: Boolean = false) {
        val held = pendingExtraWifiWake
        val pending = held ?: latestExtraWifiWake?.takeIf { verifiedHandoff } ?: return
        if (pending.attempt != attempt || !pending.wake.peer.equals(verifiedPeer, true)) return
        synchronized(targetCarChanges) {
            val monitor = wifiReconnectMonitor ?: return
            val replaced = monitor !== pending.wake.monitor
            if (replaced && (!verifiedHandoff || held != null) || !replaced && pending.wake.network != network) return
            if (pendingExtraWifiWake !== held || latestExtraWifiWake !== pending || !sessionLive.get() || connectionAttemptId != attempt ||
                boundNetwork != network || headUnitProfile.id != pending.wake.profileId || !automaticConnectionAllowed ||
                bmwInvitationPeer(attempt)?.equals(pending.wake.peer, true) == false) return
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            val bound = cm.boundNetworkForProcess?.takeIf { it == network } ?: return
            val receiver = sessionWifiWakeReceiver ?: return
            val reservation = held?.reservation ?: (reconnectBudget.reserveWifiWake(receiver, bound.networkHandle)
                as? ReconnectBudget.WifiWake.Extra) ?: return
            // An invite/BT binding may have completed after the original observation was withdrawn.
            // A replacement monitor must independently have seen this same bound Network come up.
            val claim = if (replaced) {
                claimExtraWifiWake(context, pending.wake.copy(monitor = monitor, network = network), receiver)
            } else pending.claim
            val committed = claim != null && monitor.signals.commitIfCurrent(claim) {
                reconnectBudget.commitWifiWake(reservation, bound.networkHandle)
            }
            if (!committed && held == null) reconnectBudget.releaseWifiWake(reservation)
            if (committed) {
                pendingExtraWifiWake = null
                latestExtraWifiWake = null
                extraWifiWakeBlockedBy = null
                log("WIFI-RESUME: 已绑定本轮热点，消耗额外唤醒机会 attempt=$attempt network=#$network")
            }
        }
    }

    @Synchronized private fun stopWifiReconnectMonitor() {
        val monitor = wifiReconnectMonitor ?: return
        monitor.signals.retire()
        wifiReconnectMonitor = null
        extraWifiWakeBlockedBy = null
        pendingExtraWifiWake?.takeIf { it.wake.monitor === monitor }?.let(::releaseExtraWifiWake)
        wifiReconnectCheck?.cancel()
        wifiReconnectCheck = null
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java)
        runCatching { cm?.unregisterNetworkCallback(monitor.callback) }
    }

    fun clearLogs() {
        MfiCertificateExports.current.clear()
        connectionDiagnostics.clearLogHistory()
        // Clear in FIFO order so outstanding writes cannot repopulate the UI.
        val ctx = appCtx ?: return
        logs.enqueue("ENV: ${DeviceInfo.fullSummary(ctx)}", AsyncLogQueue.Source.CLEAR)
        // A stalled file writer must not leave the old text available for copying or feedback.
        _snapshots.update { it.clearLogsThrough(logs.clearId) }
    }

    // ---------------------------------------------------------------- 连接主流程

    private class CaffAttempt(
        private val context: Context,
        private val attempt: Long,
        wakePeer: String?,
    ) {
        private val since = SystemClock.uptimeMillis()
        val baseline = roundSessionBaseline
        private val profile = headUnitProfile
        private val compatibilityTarget = profile.compatibilityCaffTarget
        private val compatibility = compatibilityTarget != null
        private val selectedAtStart = synchronized(targetCarChanges) {
            SettingsStore.targetCarMac to projectionTargetEpoch.captureCarSelection()
        }
        private val target = selectedAtStart.first
        private val carSelection = selectedAtStart.second
        private val id6 = profile.id == HeadUnitProfiles.BMW_ID6.id
        private val id6Probes = Id6CaffProbeRounds(attempt).takeIf { id6 }
        private val id85 = profile.id == HeadUnitProfiles.BMW_ID85.id && !profile.allowOutboundIap2
        private val device = if (id6) null else resolveTarget(wakePeer)
        private val firstPair = id85 && !compatibility && runCatching {
            val address = device?.address ?: return@runCatching false
            val paired = SettingsStore.isCarPaired(address)
            BmwCaffProbe.isId85FirstPair(profile.id, compatibility, paired,
                !paired && PairingEvidence.read(context.filesDir, address).receiverCredentialPresent)
        }.getOrDefault(false)
        private val probe = if (compatibility) BmwCaffProbe(attempt, inboundGraceMs = 8_000L)
            else BmwCaffProbe(attempt, id85FirstPair = firstPair, id85Reconnect = id85 && !firstPair)
        private var coordinatorBaseline = baseline
        private var job: Job? = null
        private val invitationObserved = kotlinx.coroutines.CompletableDeferred<Unit>()

        private fun resolveTarget(wakePeer: String?, target: String? = this.target): BluetoothDevice? {
            if (profile.allowOutboundIap2 || !(compatibility || id85 || id6 && !target.isNullOrBlank())) return null
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                return null
            return runCatching {
                val devices = context.getSystemService(BluetoothManager::class.java).adapter.bondedDevices
                if (compatibilityTarget != null) {
                    val current = sessionTargetCar()
                    return@runCatching devices.firstOrNull { compatibilityTarget.equals(it.address, true) &&
                        compatibilityTarget.equals(current, true) }
                }
                if (id6) return@runCatching devices.firstOrNull { it.address.equals(target, true) }
                val bonded = devices.map { it.address }.toSet()
                val knownBmw = devices.filter {
                    io.github.hypercar.bluetooth.CarTargetPolicy.acceptsAcl(
                        null, it.address, it.name.orEmpty(), knownCar = false, hasIap2 = false)
                }.map { it.address }.toSet()
                val mac = BmwCaffProbe.target(profile.id, target, wakePeer ?: aclCarMac, bonded, knownBmw)
                devices.firstOrNull { it.address == mac }
            }.getOrNull()
        }

        fun recordCoordinatorBaseline(coordinator: Iap2Coordinator) {
            if (compatibility) coordinatorBaseline = coordinator.sessionStartCount
        }

        // Only the paired MGU's waiting phase. A short profile connection can
        // start and end entirely between two samples, including during SDP.
        private fun observeClassic(peer: String): BroadcastReceiver? {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val name = when (intent.action) {
                        BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> "hfp"
                        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> "a2dp"
                        else -> return
                    }
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    if (!peer.equals(device.address, true) || connectionAttemptId != attempt || invitationObserved.isCompleted ||
                        !sessionLive.get() || userDisconnectRequested || headUnitProfile.id != profile.id ||
                        carSelection != projectionTargetEpoch.captureCarSelection()) return
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    val yielded = when (state) {
                        BluetoothProfile.STATE_CONNECTING -> probe.classicResumed()
                        BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_DISCONNECTED,
                        BluetoothProfile.STATE_DISCONNECTING ->
                            probe.classicChanged(name == "hfp", state == BluetoothProfile.STATE_CONNECTED)
                        else -> false
                    }
                    val previous = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
                    log("BT-CAFF#$attempt: stage=classic_edge profile=$name previous=${CarHfpTimeline.profileState(previous)} " +
                        "state=${CarHfpTimeline.profileState(state)} elapsed_ms=${SystemClock.uptimeMillis() - since} " +
                        "query_invalidated=$yielded attempted=${probe.attempted}")
                }
            }
            val filter = IntentFilter(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED).apply {
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            }
            return try {
                ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                receiver
            } catch (error: Exception) {
                log("BT-CAFF#$attempt: reconnect skip=classic_observer_unavailable error=${error.javaClass.simpleName}")
                null
            }
        }

        fun start(scope: CoroutineScope, coordinator: Iap2Coordinator, advertiser: CarPlayCtrlAdvertiser,
                  invited: AtomicBoolean) {
            if (id6) {
                if (target == null) log("BT-CAFF#$attempt: ID6 主动兜底需要在目标车机中选中已蓝牙配对的设备；继续监听")
            } else if (device == null) {
                when {
                    id85 -> log("BT-CAFF#$attempt: stage=target_selection selected=false explicit_target=${!target.isNullOrBlank()}；继续监听")
                    compatibility -> log("BT-CAFF#$attempt: 兼容模式目标没有当前蓝牙配对；继续监听")
                }
                return
            }
            fun compatibilityStillCurrent() = !compatibility ||
                carSelection == projectionTargetEpoch.captureCarSelection() &&
                SettingsStore.projectionTarget == ProjectionTarget.CarPlay && SettingsStore.headUnitProfileId == profile.id
            fun roundCurrent() = connectionAttemptId == attempt && sessionLive.get() && !userDisconnectRequested &&
                headUnitProfile.id == profile.id &&
                iap2 === coordinator &&
                !invited.get() && !hasAirPlayTransport && compatibilityStillCurrent()
            fun roundWaiting() = roundCurrent() && coordinator.sessionStartCount == coordinatorBaseline
            fun ctrlAllowsFallback() = ctrlAdvertiser === advertiser && !advertiser.hasUnresolvedOrPublishedInvite
            job = scope.launch {
                var classicObserver: BroadcastReceiver? = null
                try {
                    if (id6Probes != null) {
                        pollId6(coordinator, advertiser, id6Probes, ::roundCurrent, ::ctrlAllowsFallback)
                        return@launch
                    }
                    val peer = device ?: return@launch
                    if (probe.id85Reconnect && BmwCaffProbe.isPairedMgu(profile.id, compatibility, SettingsStore.isCarPaired(peer.address)))
                        classicObserver = observeClassic(peer.address)
                    fun waiting() = roundWaiting() && SettingsStore.targetCarMac == target &&
                        (classicObserver == null || SettingsStore.isCarPaired(peer.address)) &&
                        (!firstPair || carSelection == projectionTargetEpoch.captureCarSelection() &&
                            !SettingsStore.isCarPaired(peer.address))
                    while (waiting() && !probe.finished && !probe.attempted) {
                        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                            break
                        if (peer.bondState != BluetoothDevice.BOND_BONDED) break
                        val network = boundNetwork
                        val proofRevision = advertiser.networkProofRevision()
                        val listener = if (network != null && ctrlAdvertiser === advertiser &&
                            peer.address.equals(wifiReceiverMac, ignoreCase = true))
                            advertiser.readyListenerGeneration(network) else null
                        val ctrlReady = listener != null
                        val knownNetwork = network?.takeIf { probe.id85Reconnect && ctrlReady }
                        val reconnect = if (classicObserver != null)
                            reconnectCheck(peer.address, advertiser, knownNetwork, listener, proofRevision) else null
                        coordinator.pollBmwProbe(probe, peer, since, ctrlReady, null, null, null, reconnect) {
                            // Read the pending ACK last, even if ctrl became ready during SDP.
                            // Avoid taking the advertiser monitor inside Bluetooth admission.
                            waiting() && (!probe.id85Reconnect || carSelection == projectionTargetEpoch.captureCarSelection()) &&
                                (knownNetwork == null || boundNetwork == knownNetwork &&
                                    peer.address.equals(wifiReceiverMac, ignoreCase = true) &&
                                    advertiser.isAdvertising && advertiser.hasNetworkProof(knownNetwork) &&
                                    advertiser.networkProofRevision() == proofRevision) &&
                                ctrlAllowsFallback()
                        }
                        // Passive RFCOMM and ctrl listeners outlive this polling job.
                        if (probe.reconnectQueriesExhausted()) break
                        delay(300)
                    }
                    // A refused CAFF socket can precede profile loss by several seconds.
                    // Observe only, without polling or delaying the invitation/accept job.
                    if (classicObserver != null && probe.attempted && roundWaiting())
                        invitationObserved.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    cancelProbe()
                    log("BT-CAFF#$attempt: probe failed=${error.message}")
                } finally {
                    classicObserver?.let { runCatching { context.unregisterReceiver(it) } }
                }
            }
        }

        private fun reconnectCheck(peer: String, advertiser: CarPlayCtrlAdvertiser, network: Network?,
                                 listener: Long?, revision: Long): BmwCaffProbe.ReconnectCheck? {
            val ssid = joinedSsid
            val now = SystemClock.uptimeMillis()
            if (network == null || listener == null || ssid.isNullOrBlank() ||
                network != joinedNetwork || network == unverifiedInvitationNetwork ||
                !peer.equals(advertiser.verifiedReceiverOn(network), true) ||
                advertiser.hasUnresolvedOrPublishedInvite || !SettingsStore.isCarPaired(peer)) {
                probe.offlineDue(null, now)
                return null
            }
            val ctrl = BmwCaffProbe.OfflineCtrl(peer, ssid, network.networkHandle, listener, revision, advertiser.acceptGeneration)
            val due = probe.offlineDue(ctrl, now)

            // valid() also checks the attempt, selection, binding and pending ctrl ACK.
            // Only read fast snapshots here: promotion runs under the Bluetooth lock.
            fun current() = joinedNetwork == network && joinedSsid == ssid && unverifiedInvitationNetwork != network &&
                !wifiLosses.observedNetworkLoss(network) && SettingsStore.isCarPaired(peer) &&
                advertiser.listenerStillReady(network, listener, ctrl.acceptGeneration) &&
                peer.equals(advertiser.verifiedReceiverOn(network), true)

            fun verify(): Boolean {
                val paired = KnownCarNetworkPolicy.id85ReconnectTarget(ssid, peer, SettingsStore.knownCarNetworks,
                    SettingsStore.isCarPaired(peer), PairingEvidence.read(context.filesDir, peer))
                if (!paired) return false
                val expected = recoveryApProof.get()?.takeIf {
                    it.advertiser === advertiser && it.network == network && peer.equals(it.receiver, true)
                }?.bssid ?: SettingsStore.carHotspotBssid(peer, ssid)
                return bmwCtrlPublicationRouteCurrent(context, advertiser, network, ssid, peer, expected)
            }
            // An online profile can also reach its ordinary dial threshold
            // while the same receiver is still sending a ctrl request.
            return BmwCaffProbe.ReconnectCheck(::current, ::verify, due) {
                // Read the published invitation after the client. The worker
                // detaches the client only after handing off its request.
                advertiser.hasCtrlClient(network) || advertiser.hasUnresolvedOrPublishedInvite
            }
        }

        fun suggestNewDevice(): Boolean {
            val peer = device ?: return false
            if (!firstPair || !probe.finished || !probe.attempted || connectionAttemptId != attempt ||
                carSelection != projectionTargetEpoch.captureCarSelection() || SettingsStore.isCarPaired(peer.address) ||
                PairingEvidence.read(context.filesDir, peer.address).receiverCredentialPresent) return false
            return BtProfiles.hasHfpOnExistingProxy(peer) && carSelection == projectionTargetEpoch.captureCarSelection()
        }

        private suspend fun pollId6(coordinator: Iap2Coordinator, advertiser: CarPlayCtrlAdvertiser,
                                    probes: Id6CaffProbeRounds, roundCurrent: () -> Boolean,
                                    ctrlAllowsFallback: () -> Boolean) {
            var knownPeer: Pair<Long, BluetoothDevice>? = null
            while (roundCurrent()) {
                val selected = projectionTargetEpoch.captureRfcommSelection { SettingsStore.targetCarMac }
                if (selected != null) {
                    val currentProbe = probes.select(selected.generation) ?: return
                    val address = selected.target
                    if (address != null && !currentProbe.finished && !currentProbe.attempted &&
                        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                        val peer = knownPeer?.takeIf { it.first == selected.generation &&
                            it.second.bondState == BluetoothDevice.BOND_BONDED }?.second
                            ?: resolveTarget(wakePeer = null, target = address)?.also {
                                knownPeer = selected.generation to it
                                log("BT-CAFF#$attempt: ID6 已选定本轮目标，等待入站及主动兜底")
                            }
                        if (peer != null) {
                            fun selectionCurrent() =
                                projectionTargetEpoch.captureRfcommSelection { SettingsStore.targetCarMac } == selected
                            // Do not use the attempt-wide Bluetooth session count after retargeting.
                            // Bluetooth checks the last inbound arrival for the selected generation.
                            fun canProbe() = roundCurrent() && selectionCurrent() && ctrlAllowsFallback()
                            val network = boundNetwork
                            val ctrlReady = network != null && ctrlAdvertiser === advertiser &&
                                peer.address.equals(wifiReceiverMac, ignoreCase = true) && advertiser.listeningOn(network)
                            coordinator.pollBmwProbe(currentProbe, peer, since, ctrlReady,
                                { liveCarAclConnected(context, peer.address) }, ::selectionCurrent, ::canProbe, valid = ::canProbe)
                        }
                    }
                }
                delay(300)
            }
        }

        private fun cancelProbe(): Boolean = id6Probes?.close() ?: run {
            probe.cancel()
            probe.attempted
        }

        fun onInvitation() {
            invitationObserved.complete(Unit)
            if (cancelProbe()) log("BT-CAFF#$attempt: ctrl invitation received")
        }

        fun close(invited: Boolean) {
            invitationObserved.complete(Unit)
            val attempted = cancelProbe()
            job?.cancel()
            if (attempted && !invited) log("BT-CAFF#$attempt: wait ended without ctrl invitation")
        }
    }

    private suspend fun runConnect(context: Context, diagnosticId: Long, wakePeer: String?, manual: Boolean,
                                   systemPrompt: SystemDiscoverabilityPrompt?,
                                    suppressManualWindow: Boolean) {
        if (!sessionLive.get() || connectionAttemptId != diagnosticId) return
        val audiDiscovery = AudiBoundDiscovery<Network>()
        val legacyWifiDiscovery = LegacyWifiAirplayFallback<Network>()
        val retryTarget = sessionWifiRetryTarget
        val retryUntil = SystemClock.elapsedRealtime() + WIFI_RETRY_INVITATION_MS
        var failureActivation: ProactiveActivation? = null
        var recoveryLoss: ProactiveActivation.WifiLoss? = null
        var retriedLostHotspot = false
        fun fail(reason: String) {
            val loss = failureActivation?.wifiLoss ?: recoveryLoss
            if (loss != null) HyperCarRepo.fail(reason, diagnosticId, endOldRfcomm = loss.rfcommClose)
            else HyperCarRepo.fail(reason, diagnosticId)
        }
        var startup = StartupRequirements.read(context)
        if (!manual && startup.waitingOnlyForShizuku) {
            ShizukuTools.awaitWakeGrant()
            if (!sessionLive.get() || connectionAttemptId != diagnosticId) return
            startup = StartupRequirements.read(context)
        }
        val startupIssues = startup.manualIssues
        if (startupIssues.isNotEmpty()) {
            fail("启动条件已变化：${startupIssues.joinToString("；")}")
            return
        }
        if (sessionCarSource == "carwith") {
            val provider = carWithEntries.provider(diagnosticId)
            if (provider == null || !StartupRequirements.canLaunchCarWith(context, provider)) {
                fail("本轮车联启动入口已不可用")
                return
            }
        }
        val bluetoothPermission = context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val dependencies = ConnectionPreflight.State(
            bluetoothEnabled = runCatching { context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull(),
            bluetoothPermission = bluetoothPermission,
            wifiEnabled = runCatching { context.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled }.getOrNull(),
            shizukuReady = ShizukuTools.isReady,
        )
        val findings = ConnectionPreflight.findings(dependencies)
        val preflight = "bluetooth=${dependencies.bluetoothEnabled} permission=$bluetoothPermission " +
            "wifi=${dependencies.wifiEnabled} shizuku=${dependencies.shizukuReady}"
        connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.DEPENDENCIES_CHECKED, preflight)
        log("PREFLIGHT: $preflight；${findings.joinToString("；").ifBlank { "依赖检查通过" }}")
        var discoveryJob: Job? = null
        val caff = CaffAttempt(context, diagnosticId, wakePeer)
        var connectionEndpoints: Pair<Long, CarHotspotReconnect.EndpointInbox>? = null
        val invited = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            if (!precheckDegradedMode(context)) return
            // 无 Shizuku 时由系统处理入网确认。手机身份在下面单独解析。
            if (!ShizukuTools.isReady) {
                // 降级模式预检：权限缺失/定位服务关闭时提前失败并给出可操作原因，
                // 不要等 requestNetwork 静默 onUnavailable 才让用户一头雾水。
                val first = !SettingsStore.degradedFirstConnectDone
                log(
                    "SHIZUKU: 未就绪——降级模式" +
                        if (first) "（热点首连需在系统确认框点「连接」）"
                        else "（热点已获系统批准）"
                )
            }
            push(link = LinkState.Negotiating("解析本机蓝牙身份"))
            // deviceID 不是「随便一个唯一值」：按 deviceID 过滤的接收端会逐字符比对。
            // WinPlay 就是拿它和「目标蓝牙设备」（Windows 里配对的经典蓝牙地址）比，
            // 不一致直接对会话级 SETUP 回 403（cpStack.ts 的 deviceFilter）。
            // 所以这里明确区分「真实 MAC」和「伪 MAC」，伪 MAC 时把后果写进日志。
            val manualBmw = BmwManualReconnect.start(headUnitProfile, manual, retryTarget != null) {
                val target = sessionTargetCar()
                SettingsStore.pairedCars.mapNotNullTo(mutableSetOf()) { record ->
                    val peer = record.substringBefore('|')
                    peer.takeIf { target?.equals(peer, true) != false && !isDesktopHotspotPeer(headUnitProfile.id, peer) &&
                        PairingEvidence.read(context.filesDir, peer).mayDropProfiles }
                }
            }
            val coordinator = coordinatorFor(context, headUnitProfile)
            caff.recordCoordinatorBaseline(coordinator)
            val phoneIdentity = coordinator.identityForSession(sessionTargetCar() ?: coordinator.activePeerAddress ?: wakePeer)
            val deviceMac = phoneIdentity.address
            val usesFallbackPhoneIdentity = phoneIdentity.source == PhoneMacSource.GENERATED
            fallbackToRemember = phoneIdentity.takeIf { headUnitProfile.id != HeadUnitProfiles.BMW_ID85.id &&
                SettingsStore.manualBtMac == null && usesFallbackPhoneIdentity }
            if (sessionCarLifeMode && !prepareCarWithSource(context, diagnosticId, deviceMac, wakePeer)) {
                if (carWithEntries.current(diagnosticId)) fail("CarWith 源端守候服务准备失败")
                return
            }
            log(when {
                headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id ->
                    "BT: 手机身份候选来源=${phoneIdentity.source}，已有控制器地址匹配记录=${phoneIdentity.controllerMatched}"
                SettingsStore.manualBtMac.equals(deviceMac, ignoreCase = true) -> "BT: 使用高级设置已保存的手机标识；iAP2、mDNS 与 AirPlay 共用"
                usesFallbackPhoneIdentity -> "BT: 使用已有稳定手机标识；真实蓝牙地址未取得，严格接收端仍可能拒绝"
                else -> "BT: 使用已解析手机标识；iAP2、mDNS 与 AirPlay 共用"
            })

            // ---- iAP2 协商（蓝牙侧）----
            push(link = LinkState.Negotiating("等待车机蓝牙 iAP2 协商"))
            // 档案自述：现场日志第一眼就能看出「用的是哪份车机档案、几个关键开关是什么」，
            // 省得再靠日志反推（2026-10-25 图标回归就是被档案里三个布尔左右的）。
            val p = headUnitProfile
            val bmwCtrlHandoff = p.usesBmwCtrlRecovery
            val lincoln = p.id == HeadUnitProfiles.LINCOLN_ID
            val credentialPeer = (sessionTargetCar() ?: wakePeer ?: coordinator.activePeerAddress
                ?: if (manual) manualCachedHotspotTarget(context, p.id) else null)
                ?.takeIf { bmwCtrlHandoff }
            val cachedCtrlCredentials = AtomicReference<Result<CarWifiRequestIdentity?>?>()
            if (credentialPeer != null) CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch(Dispatchers.IO) {
                cachedCtrlCredentials.set(runCatching {
                    CarHotspotReconnect.load(context, credentialPeer)?.let {
                        CarWifiRequestIdentity(it.ssid, it.passphrase, it.securityType)
                    }
                })
            }
            val observedController = AtomicReference<String?>()
            if (p.id == HeadUnitProfiles.GM_CADILLAC_ID) {
                CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
                    observedController.set(kotlinx.coroutines.withTimeoutOrNull(2_000) { BluetoothMac.resolve() })
                }
            }
            fun controllerCheck(address: String?): String {
                val controller = observedController.get()
                return when {
                    controller == null || address == null -> "unavailable"
                    controller.equals(address, true) -> "match"
                    else -> "mismatch"
                }
            }
            if (p.id == HeadUnitProfiles.BMW_ID85.id) {
                CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
                    val controller = kotlinx.coroutines.withTimeoutOrNull(2_000) { BluetoothMac.resolve() }
                    if (sessionLive.get() && connectionAttemptId == diagnosticId && iap2 === coordinator) {
                        if (controller != null) {
                            observedController.set(controller)
                            SettingsStore.rememberId85ObservedHardwareMac(phoneIdentity.settingsRevision, controller)
                            // RECORD may precede this lookup. Only enrich the still-current successful receiver.
                            if (projectionOwner.value != null) sessionPhoneIdentity?.takeIf {
                                it.first == diagnosticId && it.second.equals(sessionReceiverMac, true) &&
                                    it.third.address.equals(controller, true)
                            }?.let { (_, receiver, identity) ->
                                if (SettingsStore.confirmedId85PhoneIdentity(receiver)?.address == controller)
                                    coordinator.rememberConfirmedPhoneIdentity(receiver, identity)
                            }
                        }
                        ctrlDiscoveryTrace.enqueue("BMW-IDENTITY: attempt=$diagnosticId stage=phone " +
                            "controllerBt=${controller ?: "-"} candidateBt=$deviceMac source=${phoneIdentity.source} check=${controllerCheck(deviceMac)} " +
                            "elapsedMs=${SystemClock.elapsedRealtime()}")
                    }
                }
            }
            log(
                "PROFILE: ${p.id}（${p.label}）0x4300=${p.sendCarPlayAvailability} " +
                    "EA=${p.openEaSessions} 0x4E0E=${p.sendTransportIdentifier} " +
                    "断HFP/A2DP=${p.dropProfilesBeforeIap2} 主动拨号=${p.allowOutboundIap2} 连上敲门=${p.dialOnCarBluetoothLink} 档案A退场=${p.abortWhenCarPlayWindowClosed} " +
                    "当前WiFi广播=${p.advertiseOnCurrentWifi} 新鲜邀请=${p.requireFreshCtrlInvite}"
            )
            // 等「可用」端点（有 IP），而不是等第一个回调：iAP2 两条消息分工不同——
            // 0x5703 只带热点凭据（无 IP/端口），0x4301 才带 AirPlay 端口与车机地址，
            // 谁先到由车机决定。WinPlay 实测 0x5703 先到、0x4301 晚 143ms：
            // 旧实现取首个回调就继续，于是在 19:46:57.019 立刻判「端点无可用 IP」失败，
            // 而真正可用的 ips=[192.168.137.1] 在下一条消息里被当成「冗余端点」丢掉。
            //
            // **真车死锁的解药**（2026-10-24 对照 cardeck 定谳）：0x5703 一到就立刻
            // 绑 WiFi + 广播 `_carplay-ctrl._tcp`——车机是在 WiFi 上发现该服务后
            // `GET /ctrl-int/1/connect` 邀请手机，**邀请成功才下发 0x4301**。
            // 若等 0x4301 才去入网，双方互等（旧实现就是这样，真车上永远拿不到端点）。
            val controlServiceName = io.github.hypercar.net.ControlServiceName.forProfile(
                p.protocolProfileId, io.github.hypercar.bluetooth.LocalDeviceName.snapshot())
            lateinit var advertiser: CarPlayCtrlAdvertiser
            advertiser = CarPlayCtrlAdvertiser(context, { deviceMac }, ::log, onDiagnostic = { event, port ->
                if (p.id == HeadUnitProfiles.BMW_ID85.id && event in setOf(
                        CarPlayCtrlAdvertiser.Event.REGISTERED, CarPlayCtrlAdvertiser.Event.INVITED)) {
                    val txtId = advertiser.advertisedPhoneIdentity()
                    ctrlDiscoveryTrace.enqueue("BMW-IDENTITY: attempt=$diagnosticId stage=${event.name.lowercase()} " +
                        "txtId=${txtId ?: "-"} check=${controllerCheck(txtId)} network=#$boundNetwork port=$port elapsedMs=${SystemClock.elapsedRealtime()}")
                }
                if (event == CarPlayCtrlAdvertiser.Event.INVITED && invited.compareAndSet(false, true)) {
                    caff.onInvitation()
                }
                connectionDiagnostics.mark(diagnosticId, when (event) {
                    CarPlayCtrlAdvertiser.Event.REGISTERED -> ConnectionDiagnostics.Stage.CTRL_REGISTERED
                    CarPlayCtrlAdvertiser.Event.TCP_ACCEPTED -> ConnectionDiagnostics.Stage.CTRL_TCP_ACCEPTED
                    CarPlayCtrlAdvertiser.Event.INVITE_HEAD -> ConnectionDiagnostics.Stage.CTRL_INVITE_HEAD
                    CarPlayCtrlAdvertiser.Event.INVITE_ACK -> ConnectionDiagnostics.Stage.CTRL_INVITE_ACK
                    CarPlayCtrlAdvertiser.Event.INVITED -> ConnectionDiagnostics.Stage.CTRL_INVITED
                }, detail = if (event == CarPlayCtrlAdvertiser.Event.REGISTERED) port.toString() else "")
            }, serviceNameProvider = { controlServiceName }, attemptId = diagnosticId,
                requireNetworkProof = bmwCtrlHandoff || lincoln,
                expireUnconfirmed = manualBmw != null,
                invitationNetworkCurrent = if (bmwCtrlHandoff || lincoln) ({ network ->
                    val losses = wifiLosses
                    sessionLive.get() && connectionAttemptId == diagnosticId && losses.attempt == diagnosticId &&
                        boundNetwork == network && !losses.observedNetworkLoss(network)
                }) else null,
                verifiedBluetoothMacProvider = if (p.id == HeadUnitProfiles.BMW_ID85.id || lincoln) ({ receiver ->
                    coordinator.identityForReceiver(receiver).address
                }) else null,
                onCtrlEpochChanged = { connectionDiagnostics.newCtrlEpoch(diagnosticId) },
                activeProjectionEngine = if (p.id == HeadUnitProfiles.BMW_ID85.id) ({ projectionOwner.value }) else null,
                onLiveConnectHead = { engine, receivedAt, network, verifiedReceiver ->
                    val current = connectionAttemptId == diagnosticId && engineCallbacks.isCurrent(engine)
                    val sockets = sessionSockets.takeIf { current }
                    val pipeline = _snapshots.value.takeIf { current && it.connectionAttemptId == diagnosticId }?.pipeline
                    val receiver = sessionReceiverMac.takeIf { current }
                    val sameReceiver = verifiedReceiver?.let { receiver?.equals(it, true) }
                    val sameBoundNetwork = boundNetwork.takeIf { current }?.let { it == network }
                    val detail = "phase=head_received projection_active_at_receipt=true " +
                        "same_bound_network=${sameBoundNetwork ?: "unknown"} same_socket_network=${sockets?.let { it.network == network } ?: "unknown"} " +
                        "same_verified_receiver=${sameReceiver ?: "unknown"} wifi_iap2=${pipeline?.wifiIap2 ?: "unknown"} " +
                        "video=${pipeline?.videoStream ?: "unknown"} feedback_recent=${sockets?.hasFeedbackAfter(receivedAt - 2_000) ?: "unknown"}"
                    if (connectionDiagnostics.ctrlInvitationReceived(diagnosticId, engine, network.networkHandle, receivedAt, detail)) {
                        publishBmwLinkObservation(diagnosticId, engine, receivedAt, ConnectionDiagnostics.LinkObservation.CTRL_INVITE, detail)
                    }
                },
                onNetworkInvitation = { source, invite ->
                if (p.id == "audi_mib3") audiDiscovery.cancelQuery {
                    sessionLive.get() && connectionAttemptId == diagnosticId && ctrlAdvertiser === source &&
                        source.observedInvitation() === invite && invite.isOn(boundNetwork) && cachedHotspotMatchesTarget()
                }
                val peer = invite.verifiedReceiver ?: wifiReceiverMac ?: sessionReceiverMac ?: bmwInvitationPeer(diagnosticId)
                if (p.id == HeadUnitProfiles.BMW_ID85.id && peer != null && iap2 === coordinator &&
                    currentCafeInvitation(source, invite, peer)) {
                    coordinator.retireCafeHandoff(diagnosticId, "ctrl-invite",
                        currentInvite = { iap2 === coordinator && currentCafeInvitation(source, invite, peer) }, peer = peer)
                }
                if (sessionLive.get() && connectionAttemptId == diagnosticId && ctrlAdvertiser === source &&
                    source.observedInvitation() === invite && invite.network == boundNetwork) {
                    activeEndpointInbox.get()?.takeIf { it.first == diagnosticId }?.second?.signalStateChanged()
                }
            })
            synchronized(ctrlNetworkLock) {
                if (!sessionLive.get() || connectionAttemptId != diagnosticId) return
                ctrlAdvertiser?.stop()
                advertiser.selectNetwork(boundNetwork)
                synchronized(ctrlTargetProofLock) { ctrlAdvertiser = advertiser }
            }
            caff.start(CoroutineScope(kotlinx.coroutines.currentCoroutineContext()), coordinator, advertiser, invited)
            val lastSeen = AtomicReference<CarPlayEndpoint?>(null)
            val baselineSessions = coordinator.sessionStartCount
            roundSessionBaseline = baselineSessions
            val discoveryAttempt = connectionAttemptId
            val waitingForDiscoveryEndpoint = AtomicBoolean(false)
            discoveryJob = CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch discovery@{
                var pickedAcl: AclDiscoverabilityEdge? = null
                val discoveryTarget = SettingsStore.targetCarMac
                val discoveryProfile = headUnitProfile.id
                val discoveryListenerReady = coordinator.discoveryListenerCheck {
                    ctrlDiscoveryTrace.enqueue("BT-DISCOVERY: attempt=$discoveryAttempt $it")
                }
                fun discoveryScopeCurrent() = discoveryTarget.equals(SettingsStore.targetCarMac, ignoreCase = true) &&
                    discoveryProfile == headUnitProfile.id
                fun aclListenerReady() = iap2 === coordinator && discoveryListenerReady() &&
                    !coordinator.isSessionActive && coordinator.sessionStartCount <= baselineSessions &&
                    !invited.get() && advertiser.lastInvitePeerIp == null
                fun networkKey(): String? {
                    val mac = wifiReceiverMac
                    val network = boundNetwork
                    val ssid = sessionWifiSsid
                    val target = SettingsStore.targetCarMac
                    return if (network != null && mac != null && ssid != null &&
                        (target.isNullOrBlank() || target.equals(mac, ignoreCase = true))) "$network|$ssid|$mac" else null
                }
                fun sessionStarted() = !sessionLive.get() || connectionAttemptId != discoveryAttempt || userDisconnectRequested || !discoveryScopeCurrent() ||
                    coordinator.isSessionActive || coordinator.sessionStartCount > baselineSessions ||
                    invited.get() || advertiser.lastInvitePeerIp != null || streaming || hasAirPlayTransport ||
                    !manual && !automaticConnectionAllowed
                fun preparationKey(): String? {
                    if (!manual && p.protocolProfileId != "bmw_id85") return null
                    val target = SettingsStore.targetCarMac
                    val allowed = sessionLive.get() && connectionAttemptId == discoveryAttempt && !userDisconnectRequested
                    val listening = discoveryListenerReady()
                    if (!allowed || !listening || (!manual && target.isNullOrBlank() && boundNetwork != null)) return null
                    return runCatching {
                        val devices = android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty()
                        ReconnectDiscoverability.preparationKey(p.protocolProfileId, manual, target, listening, allowed, SettingsStore.pairedCars) { mac ->
                            devices.firstOrNull { it.address.equals(mac, ignoreCase = true) }?.let { device ->
                                runCatching { device.name }.getOrNull().orEmpty()
                            }
                        }
                    }.getOrNull()
                }
                // Manual starts get the first chance to request the window. Offer a tap only if
                // no Activity actually launched their confirmation or permission dialog.
                val mayOfferDiscovery = AtomicBoolean(!manual)
                val preparedConfirmation = AtomicReference<(() -> Boolean)?>(null)
                val aclOffer = AtomicReference<AclDiscoverabilityEdge?>(null)
                val shellAclOffer = AtomicReference<AclDiscoverabilityEdge?>(null)
                val renewalOffer = AtomicReference<(() -> Any?)?>(null)
                fun shellAclStillConnected(edge: AclDiscoverabilityEdge) =
                    edge.liveConnection != null && aclDiscoverabilityEdge.get() === edge &&
                        edge.ticket.takenBy(discoveryAttempt) && aclListenerReady() &&
                        aclDiscoverabilityStillValid(edge, discoveryAttempt, requireFresh = false) &&
                        edge.physicalLinkStillCurrent()
                fun shellAclOfferReady() = shellAclOffer.get()?.let(::shellAclStillConnected) == true
                fun urgentAclOffer() = shellAclOffer.get()?.takeIf(::shellAclStillConnected) ?:
                    aclOffer.get()?.takeIf { edge ->
                        aclDiscoverabilityEdge.get() === edge && edge.physicalLinkStillCurrent() &&
                            aclListenerReady() && aclDiscoverabilityStillValid(edge, discoveryAttempt, requireFresh = false)
                    }
                fun urgentDiscoveryOffer() = urgentAclOffer() ?: renewalOffer.get()?.invoke()
                val bmwDiscoveryRecovery = p.id == HeadUnitProfiles.BMW_ID85.id
                fun discoveryOfferCurrent() =
                    !sessionStarted() && iap2 === coordinator && coordinator.sessionStartCount <= caff.baseline
                fun manualOfferWaiting() = manual && !suppressManualWindow && waitingForDiscoveryEndpoint.get()
                fun firstPairingOffer() = firstPairingDiscoverabilityReady(
                    manualOfferWaiting(), boundNetwork != null, aclListenerReady(), ::preparationKey,
                )
                fun preparedConfirmationOffer() = preparedConfirmation.get()?.takeIf {
                    (manual || p.usesBmwCtrlRecovery) && !suppressManualWindow &&
                        waitingForDiscoveryEndpoint.get() && aclListenerReady() && it()
                }
                fun confirmWithoutShell() = firstPairingOffer() || shellAclOfferReady() ||
                    preparedConfirmationOffer() != null
                if (!suppressManualWindow && !ShizukuTools.isReady &&
                    !ReconnectDiscoverability.windowOpenAtManualClick() &&
                    ReconnectDiscoverability.deferManualPrompt(
                        manual, bmwCtrlHandoff || p.protocolProfileId == "bmw_id85" || p.listing.brandId == "bmw",
                        discoveryTarget, SettingsStore::isCarPaired, { bondedDeviceOf(it) != null },
                    )) {
                    log("BT-DISCOVERY: attempt=$discoveryAttempt 已配对目标先静默重连，8s 未建立会话再恢复可发现确认")
                    kotlinx.coroutines.delay(8_000L)
                    if (!discoveryOfferCurrent()) return@discovery
                }
                launch {
                    ReconnectDiscoverability.offerInvitationWindow(
                        attempt = discoveryAttempt,
                        current = ::discoveryOfferCurrent,
                        waiting = {
                            manualOfferWaiting() || bmwDiscoveryRecovery && !suppressManualWindow && awaitingCarInvitation ||
                                shellAclOfferReady() || preparedConfirmationOffer() != null ||
                                bmwDiscoveryRecovery && urgentDiscoveryOffer() != null
                        },
                        prepared = {
                            !advertiser.hasUnresolvedOrPublishedInvite && (confirmWithoutShell() ||
                                bmwDiscoveryRecovery && (urgentDiscoveryOffer() != null ||
                                    mayOfferDiscovery.get() && discoveryListenerReady() && !suppressManualWindow &&
                                    (preparationKey() != null || networkKey() != null && advertiser.isAdvertising)))
                        },
                        log = ::log,
                        urgent = ::urgentDiscoveryOffer,
                        manualConfirmation = ::confirmWithoutShell,
                        bmwReconnectRecovery = bmwDiscoveryRecovery,
                        opportunity = ::preparedConfirmationOffer,
                    )
                }
                try { ReconnectDiscoverability.watch(context,
                    attempt = discoveryAttempt,
                    networkKey = ::networkKey,
                    servicesReady = { discoveryListenerReady() && advertiser.isAdvertising },
                    sessionStarted = ::sessionStarted,
                    immediatePreparation = manual,
                    systemPrompt = systemPrompt,
                    suppressManualWindow = suppressManualWindow,
                    onForegroundUnavailable = { mayOfferDiscovery.set(true) },
                    onAclForegroundUnavailable = { aclOffer.set(pickedAcl) },
                    onShellAclForegroundUnavailable = { shellAclOffer.set(pickedAcl) },
                    onPreparedForegroundUnavailable = { preparedConfirmation.set(it) },
                    bmwReconnectRecovery = bmwDiscoveryRecovery,
                    onRenewalFailed = { fromAcl, windowStillCurrent ->
                        val renewalEdge = if (fromAcl) pickedAcl else null
                        val renewalUrgency = renewalEdge ?: Any()
                        // Keep the offer publisher alive so the next physical ACL keeps its own opportunity.
                        renewalOffer.set {
                            renewalUrgency.takeIf {
                                aclListenerReady() && windowStillCurrent() &&
                                    (!fromAcl || renewalEdge?.let(::shellAclStillConnected) == true)
                            }
                        }
                    },
                    observeAclPreparation = observe@{
                        val edge = aclDiscoverabilityEdge.get() ?: return@observe null
                        if (!edge.ticket.pendingFor(discoveryAttempt) || !aclListenerReady() ||
                            !aclDiscoverabilityStillValid(edge, discoveryAttempt)) return@observe null
                        edge.ticket.peer to edge.ticket.receivedAt
                    },
                    claimAclPreparation = { (peer, receivedAt) ->
                        synchronized(aclDiscoverabilityChanges) claim@{
                            val edge = aclDiscoverabilityEdge.get() ?: return@claim false
                            if (edge.ticket.peer != peer || edge.ticket.receivedAt != receivedAt || !aclListenerReady() ||
                                !aclDiscoverabilityStillValid(edge, discoveryAttempt)) return@claim false
                            val taken = edge.liveConnection?.let { link ->
                                connectionDiagnostics.takeAclDiscoverability(peer, link) { edge.ticket.take(discoveryAttempt) }
                            } ?: edge.ticket.take(discoveryAttempt)
                            if (taken) pickedAcl = edge
                            taken
                        }
                    },
                    aclPreparationStillValid = { peer ->
                        val edge = pickedAcl
                        edge != null && edge.ticket.peer == peer && edge.ticket.takenBy(discoveryAttempt) && aclListenerReady() &&
                            aclDiscoverabilityStillValid(edge, discoveryAttempt)
                    },
                    aclWindowStillCurrent = { peer ->
                        val edge = pickedAcl
                        edge != null && edge.ticket.peer == peer && edge.ticket.takenBy(discoveryAttempt) &&
                            aclDiscoverabilityStillValid(edge, discoveryAttempt, requireFresh = false)
                    },
                    aclFallbackStillConnected = { peer ->
                        pickedAcl?.let { it.ticket.peer == peer && shellAclStillConnected(it) } == true
                    },
                    discoverableStillUseful = {
                        var handoff: DiscoverabilityHandoff?
                        var live: Boolean
                        var liveAttempt: Long
                        do {
                            handoff = discoveryHandoff
                            live = sessionLive.get()
                            liveAttempt = connectionAttemptId
                            // If teardown or successor publication changed the handoff during
                            // these reads, don't use the mixed snapshot to close the window.
                        } while (handoff !== discoveryHandoff)
                        val sameRound = live && liveAttempt == discoveryAttempt
                        val manualHandoff = handoff?.keepsWindow(discoveryAttempt, liveAttempt, live) == true
                        discoveryScopeCurrent() && !streaming && !hasAirPlayTransport && !userDisconnectRequested && when {
                            sameRound -> !coordinator.isSessionActive && coordinator.sessionStartCount <= baselineSessions &&
                                !invited.get() && advertiser.lastInvitePeerIp == null
                            manualHandoff -> iap2?.isSessionActive != true &&
                                (iap2?.sessionStartCount ?: 0) <= roundSessionBaseline && ctrlAdvertiser?.lastInvitePeerIp == null
                            else -> false
                        }
                    },
                    preparationKey = ::preparationKey,
                    enqueueDiagnostic = ctrlDiscoveryTrace::enqueue,
                    log = ::log,
                ) } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Exception) {
                    log("BT-DISCOVERY: 可发现兜底失败：${t.message}，保留原连接流程")
                }
            }
            // **等端点超时也不拆 iAP2**（2026-10-24 iPhone HCI 对照 / 2026-10-25 现场）：
            // 真 iPhone 在拿到 0x5703 后 ≥34s 不发任何 iAP2 报文、也从不主动拆链；
            // 而「拆除会让车机收起 CarPlay 图标」——一旦车机把本机从 CarPlay 设备里摘掉，
            // 它连 iAP2 都不再发起（10-25 日志：10 分钟里 0 次连入）。所以这里改成
            // 「超时只提示、不拆链，继续下一轮等」，直到用户断开 / ACL 断开 / 拿到端点。
            val joinHints = AtomicReference<CarPlayEndpoint?>(null)
            val lastRequestedCredentials = AtomicReference<CarWifiRequestIdentity?>(null)
            val wifiHistory = iap2WifiHistory
            var lastCtrlEndpoint: CarPlayEndpoint? = null // guarded by iap2EndpointChanges
            fun keepFirstCtrlInvitation(endpoint: CarPlayEndpoint): Boolean {
                val invite = advertiser.observedInvitation()
                if (invite == null && manualBmw == null) return false
                val network = boundNetwork ?: return false
                if (joinedNetwork != network || unverifiedInvitationNetwork == network ||
                    !cachedHotspotMatchesTarget() || !endpoint.sourceIsCurrent ||
                    invite != null && !HeadUnitActivationPolicy.acceptsInvitation(p, invite.receivedAtMillis, SystemClock.elapsedRealtime()))
                    return false
                val ssid = joinedSsid ?: return false
                val receiver = if (invite == null) advertiser.verifiedReceiverOn(network) ?: return false
                    else invite.verifiedReceiver ?: wifiReceiverMac ?: knownWifiReceiver(ssid) ?: return false
                if (sessionTargetCar()?.equals(receiver, true) == false ||
                    coordinator.activePeerAddress?.equals(receiver, true) == false) return false
                val live = wifiJoiner?.takeIf { it.ownsLiveRequest(network) }?.hotspotIdentity
                val saved = if (live == null && credentialPeer.equals(receiver, true))
                    (cachedCtrlCredentials.get() ?: return false).getOrElse { return false } else null
                val credentials = live ?: saved?.takeIf { it.ssid == ssid }
                val keep = if (invite != null) {
                    CarHotspotReconnect.keepsAcknowledgedInvite(invite, network, receiver, ssid, endpoint, credentials)
                } else {
                    val ap = recoveryApProof.get()?.takeIf {
                        it.advertiser === advertiser && it.network == network && it.receiver.equals(receiver, true)
                    }
                    manualBmw?.keepPendingCtrl(endpoint, receiver, ssid, credentials, ap?.bssid,
                        advertiser.hasUnresolvedOrPublishedInvite) == true
                }
                return keep && boundNetwork == network && joinedNetwork == network
            }
            val revokeCtrlForCredentials: (CarPlayEndpoint) -> Unit = { endpoint ->
                if (bmwCtrlHandoff || lincoln) {
                    val previous = lastCtrlEndpoint
                    val preserve = if (previous == null) bmwCtrlHandoff && keepFirstCtrlInvitation(endpoint)
                        else previous.bluetoothHotspot == endpoint.bluetoothHotspot && previous.matchesHotspotRequest(endpoint) &&
                            (!lincoln || previous.sourceGeneration === endpoint.sourceGeneration)
                    if (!preserve) {
                        advertiser.revokeNetworkProof()
                    }
                    lastCtrlEndpoint = endpoint
                }
            }
            val endpoints = CarHotspotReconnect.EndpointInbox(
                iap2EndpointChanges, standbyEndpoint, SystemClock::elapsedRealtime,
                isRetired = { endpoint ->
                    endpoint.bluetoothHotspot?.let { hotspot ->
                        val history = wifiHistory.forReceiver(hotspot.peer)
                        endpoint.passphrase?.let {
                            history.isRetiredRecoveryCredential(hotspot.ssid, it, endpoint.wifiSecurityType, hotspot.bssid)
                        } == true || endpoint.replayedWifiConfiguration?.let {
                            history.isRetiredRecoveryCredential(it.ssid, it.passphrase, it.securityType, it.bssid)
                        } == true
                    } == true
                },
                hasProposedCredentials = { endpoint ->
                    endpoint.bluetoothHotspot?.let { hotspot ->
                        endpoint.canRequestHotspot(hotspot) &&
                            hotspot.applies(diagnosticId, connectionAttemptId, coordinator.activePeerAddress, sessionTargetCar()) &&
                            supportsReportedHotspot(context, endpoint)
                    } == true
                },
                onFreshCredentialsEnqueued = { report ->
                    if (p.id == HeadUnitProfiles.LANTONDA_T113_ID && report.legacyWifiConfiguration)
                        t113Reconnect.credentials(diagnosticId, report.bluetoothHotspot?.peer,
                            report.sourceGeneration?.rfcommRegistration)
                    manualBmw?.onCredentials(report)
                    revokeCtrlForCredentials(report)
                },
            ) {
                hasFreshWifiCredentials(it, diagnosticId)
            }
            fun publishEndpointHint(endpoint: CarPlayEndpoint) {
                endpoint.whileSourceCurrent {
                    rememberHotspot(diagnosticId, endpoint)
                    val transition = endpoints.classifyHintTransition(joinHints.get(), endpoint)
                    if (transition.retiredSsidAddresses.isNotEmpty()) {
                        retiredSsidAirplayAddresses.updateAndGet { it + transition.retiredSsidAddresses }
                    }
                    if (transition.invalidateLateAddress) lateAirplayEndpoint.set(null)
                    joinHints.set(mergeEndpoint(transition.mergeFrom, endpoint))
                }
            }
            connectionEndpoints = diagnosticId to endpoints
            if (!sessionLive.get() || connectionAttemptId != diagnosticId || iap2 !== coordinator) return
            activeEndpointInbox.set(connectionEndpoints)
            // Cover publication before the inbox was installed. Only wake the normal endpoint verifier.
            if (ctrlAdvertiser === advertiser && advertiser.observedInvitation()?.isOn(boundNetwork) == true) {
                endpoints.signalStateChanged()
            }
            startEndpointReceiver(coordinator, diagnosticId, onBufferedCredentials = revokeCtrlForCredentials) { update ->
                if (connectionAttemptId != diagnosticId || !sessionLive.get() || !endpoints.isAccepting()) return@startEndpointReceiver null
                // Check deferral before looking at the currently bound WLAN.
                val endpoint = update.endpoint
                if (retryTarget != null && !retryTarget.peer.equals(
                        endpoint.bluetoothHotspot?.peer ?: coordinator.activePeerAddress, true,
                    )) return@startEndpointReceiver false
                fun publish(endpoint: CarPlayEndpoint) {
                    if (!endpoint.sourceIsCurrent) return
                    if (p.id == "audi_mib3" && (endpoint.ipAddresses.isNotEmpty() ||
                            hasFreshWifiCredentials(endpoint, diagnosticId) &&
                            audiDiscovery.binding?.credentials?.matchesHotspotRequest(endpoint, associated = true) != true))
                        audiDiscovery.cancelQuery()
                    connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.IAP2_PARAMETERS,
                        "wifiCredentials=${!endpoint.ssid.isNullOrBlank()} endpoint=${endpoint.ipAddresses.isNotEmpty()}")
                    recordLateAirplayEndpoint(context, coordinator, diagnosticId, endpoint)
                }
                val accepted = endpoints.offer(
                    endpoint,
                    onDeferredAccept = { released ->
                        update.commitDeferred(released)
                        publishEndpointHint(released)
                    },
                    onDeferredAddress = { released ->
                        endpointHandoff.acceptDeferredAddress(released)
                        publishEndpointHint(released)
                        publish(released)
                    },
                    onDeferredPublish = ::publish,
                    onRetainedAddress = endpointHandoff::retainAddress,
                    onAccept = {
                        update.commit()
                        publishEndpointHint(endpoint)
                    },
                )
                if (accepted) publish(endpoint)
                accepted
            }
            // startEndpointReceiver already resumes the outbound worker on an existing listener.
            if (manual && p.id == HeadUnitProfiles.LANTONDA_T113_ID) {
                log("BT-PHASE1: T113 手动连接，等待本轮蓝牙热点凭据")
            }
            var endpointWait = EndpointWait.INITIAL
            val citroenReconnect = CitroenPairedReconnect<Network>().takeIf {
                p.id == HeadUnitProfiles.CITROEN.id && !sessionCarLifeMode
            }
            val cacheAttempt = CarHotspotReconnect.RestoreAttempt(if (manual) null else cachedHotspotAcl)
            var lastCacheSkip: String? = null
            fun cachedHotspotTrigger(): CarHotspotReconnect.RestoreAttempt.Trigger? {
                val allowed = manual || automaticConnectionAllowed
                val target = if (manual) manualCachedHotspotTarget(context, p.id) else sessionTargetCar()
                val trigger = if (allowed) cacheAttempt.candidate(target, SystemClock.elapsedRealtime()) else null
                val skip = when {
                    !allowed -> "automatic_disabled_or_paused"
                    manual && target == null -> "target_not_selected"
                    trigger == null -> if (manual) return null else "no_recent_target_acl"
                    else -> carHotspotCacheBlockReason(context, p.id, trigger.receiver)
                }
                if (skip != null) {
                    if (skip != lastCacheSkip) {
                        lastCacheSkip = skip
                        log("CAR-WIFI-RESUME: attempt=$diagnosticId trigger=${if (manual) "manual" else "acl"} skipped=$skip")
                    }
                    return null
                }
                return trigger
            }
            var invitationWifiFailure: String? = null
            suspend fun waitForInvitation(
                reason: String,
                wifiFailure: String? = null,
                keepLateReport: Boolean = false,
                wait: EndpointWait = EndpointWait.INVITATION_ONLY,
            ) {
                endpointWait = wait
                invitationWifiFailure = wifiFailure
                awaitingCarInvitation = true
                sessionSockets?.invalidate() // Retire only the failed engine's socket factory, not Wi-Fi.
                if (!keepLateReport) lateAirplayEndpoint.set(null)
                lastSeen.set(null)
                airplayHost = null
                airplayPort = 0
                connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.WAITING_INVITATION, reason)
                connectionDiagnostics.report().lastOrNull()?.let { log(it) }
                log("ACTIVATION: $reason；保留身份、Wi-Fi 与广播，等待车机新邀请或 iAP2 端点")
                val step = KnownWifiWaitCopy.invitationStep(wifiFailure, "等待车机开启 CarPlay")
                push(link = LinkState.Negotiating(step))
            }
            // Keep discovery and activation in separate coroutine state machines. A single
            // large register file here has triggered ART VerifyError in minified builds.
            suspend fun runActivationLoop() {
                var pendingPortRedial: SelectedEndpoint? = null
                activation@ while (sessionLive.get()) {
                    var candidate = pendingPortRedial
                    pendingPortRedial = null
                    var waitRounds = 0
                    waitingForDiscoveryEndpoint.set(true)
                    while (candidate == null) {
                        suspend fun awaitEndpoint(): SelectedEndpoint? =
                            awaitUsableEndpoint(
                                context, coordinator, lastSeen, advertiser, endpointWait, invitationWifiFailure != null,
                                { KnownWifiWaitCopy.identityHint(phoneIdentity.source,
                                    controllerCheck(advertiser.advertisedPhoneIdentity() ?: deviceMac)) },
                                manual, endpoints, joinHints, lastRequestedCredentials, audiDiscovery, legacyWifiDiscovery,
                                citroenReconnect, manualBmw, caff, ::cachedHotspotTrigger,
                                { trigger, request -> cacheAttempt.submit(trigger, SystemClock.elapsedRealtime(), request) },
                            )
                        candidate = if (retryTarget != null && !sessionHadLink) {
                            withTimeoutOrNull(retryUntil - SystemClock.elapsedRealtime()) { awaitEndpoint() }.also {
                                if (it == null) {
                                    HyperCarRepo.fail(KnownWifiWaitCopy.invitationTimeout(invitationWifiFailure),
                                        diagnosticId, endOldRfcomm = null)
                                    return
                                }
                            }
                        } else awaitEndpoint() ?: if (!endpointWait.allowProbes || manualBmw?.waiting == true || legacyWifiDiscovery.ownsDiscoveryWindow ||
                            audiDiscovery.binding?.network?.let { it == boundNetwork } == true) null
                            else gatewayFallbackEndpoint(context, lastSeen.get())?.let {
                                SelectedEndpoint(it, syntheticGateway = headUnitProfile.id == HeadUnitProfiles.AUDI_MHI2Q_ID)
                            }
                        if (candidate == null) {
                            if (manualBmw?.waiting == true) {
                                log("BMW-RESUME: attempt=$diagnosticId stage=waiting_wifi 保持监听，继续等系统入网、热点参数或邀请")
                                continue
                            }
                            waitRounds++
                            val seen = lastSeen.get()
                            val reason =
                                if (seen == null) {
                                    if (coordinator.sessionStartCount == 0) {
                                        "暂未建立车机 iAP2 会话（${connectionDiagnostics.aclObservation(diagnosticId, aclDiagnosticPeer(coordinator))}）——" +
                                            "请在车机确认 Apple CarPlay 已启用；继续保留广播与监听"
                                    } else {
                                        "车机连入了 iAP2 但没给 0x5703/0x4301——请在车机上点一次 Apple CarPlay"
                                    }
                                } else {
                                    "车机未给出可用 AirPlay 地址（ssid=${seen.ssid ?: "-"} ips=${seen.ipAddresses}）"
                                }
                            log(
                                "SESSION: 第 ${waitRounds} 轮等待结束（${reason}）——" +
                                    "**保持 iAP2 链路不拆**，继续等（拆链会让车机收起 CarPlay 图标）",
                            )
                            val step = KnownWifiWaitCopy.invitationStep(invitationWifiFailure, "等车机 CarPlay（保持 iAP2，不拆链）")
                            push(link = LinkState.Negotiating(step))
                        }
                    }
                    waitingForDiscoveryEndpoint.set(false)
                    var endpoint = candidate.endpoint
                    val selectedInvite = candidate.invitation
                    val discoveryCurrent = candidate.discoveryCurrent
                    if (discoveryCurrent?.invoke() == false) continue@activation
                    if (retryTarget != null && !canRetryWifi(retryTarget)) {
                        HyperCarRepo.fail("同车 Wi-Fi 恢复已失效", diagnosticId, allowReconnect = false, endOldRfcomm = null)
                        return
                    }
                    if (!endpoint.sourceIsCurrent) continue@activation
                    if (endpoints.credentialsChanged { endpoint.matchesHotspotRequest(it) }) {
                        log("CAR-WIFI-RESUME: 端点选定后收到现场热点凭据，优先处理凭据")
                        continue@activation
                    }

                    // ---- 静默入车机热点 + 绑网 ----
                    push(link = LinkState.Negotiating("静默加入车机热点"))
                    val proposedHost = pickHost(endpoint)
                    if (proposedHost == null) {
                        // awaitUsableEndpoint 已保证有 IP，这里只是防御
                        fail("端点无可用 IP（0x5703 有凭据、0x4301 未给出地址）")
                        return
                    }
                    // 端点定谳：把「凭什么地址」摊开写清楚（真车排查全靠这一行）
                    log(
                        "CONNECT +${stageMs()}ms 端点确定：$proposedHost:${endpoint.airPlayPort}" +
                            " ssid=${endpoint.ssid ?: "-"}" +
                            " 有密码=${!endpoint.passphrase.isNullOrBlank()}" +
                            " ips=${endpoint.ipAddresses}" +
                            " gateway=${endpoint.gateway ?: "-"}" +
                            " devId=${endpoint.deviceIdentifier ?: "-"}" +
                            " srcvers=${endpoint.sourceVersion ?: "-"}",
                    )
                    val wifiJoin = candidate.discoveryNetwork?.let { CarWifiJoinOutcome(it) }
                        ?: joinAndBind(context, endpoint, selectedInvite, endpoints,
                            reuseOnly = manualBmw?.verificationOnly(endpoint) == true,
                            pairedManualBmw = manualBmw?.accepts(endpoint.bluetoothHotspot?.peer) == true)
                    val network = wifiJoin.network
                    if (!endpoint.sourceIsCurrent) continue@activation
                    if (network != null) connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.WIFI_BOUND)
                    if (network == null) {
                        if (wifiJoin.transitionCtrlPending) {
                            waitForInvitation("混合模式入网期间收到 ctrl，优先核实车机邀请")
                            continue@activation
                        }
                        if (wifiJoin.transitionChanged || endpoints.shouldRetryJoin(endpoint,
                                checkJoinChannel = preferSuccessfulBmwAp(), saeSubmitted = wifiJoin.saeSubmitted)) {
                            log("CAR-WIFI-RESUME: 入网期间收到现场热点凭据，优先处理凭据")
                            continue@activation
                        }
                        if (selectedInvite != null) {
                            advertiser.discardInvitation(selectedInvite)
                            val detail = wifiJoin.failureMessage("所选邀请的入网复核未通过", "邀请已失效或热点凭据已更新")
                            waitForInvitation(detail, wifiJoin.failure)
                            continue@activation
                        }
                        if (wifiJoin.awaitingRedeliveryCheck) {
                            waitForInvitation("系统已重新交付车机 Wi-Fi，等待重新核实网络")
                            continue@activation
                        }
                        if (manualBmw?.waitAfter(endpoint, hasFreshWifiCredentials(endpoint, diagnosticId), wifiJoin.waitStage) == true) {
                            waitForInvitation("宝马手动重连入网未完成 stage=${wifiJoin.waitStage}", BmwManualReconnect.WAIT_STEP)
                            continue@activation
                        }
                        if (wifiJoin.preservedRequest) {
                            waitForInvitation("WPA2 原始密钥入网未完成，保留当前网络等待邀请", wifiJoin.failure)
                            continue@activation
                        }
                        fail(wifiJoin.failureMessage("车机热点入网失败", "没有匹配本车且可绑定的有效网络"))
                        return
                    }
                    manualBmw?.bound()
                    val verified = verifyBoundAirplayEndpoint(context, endpoint, network)
                    val host = verified?.let(::pickHost)
                    if (verified == null || host == null) {
                        log("ENDPOINT: 仅含地址的 0x4301 不属于当前绑定网络，继续等待车机端点或邀请")
                        continue@activation
                    }
                    endpoint = verified
                    val cheryDiscovery = if (p.id == HeadUnitProfiles.CHERY_H3_ID && candidate.singleDiscoveryDial)
                        audiDiscovery.cached else null
                    fun installLease(): SessionSocketLease<Network> {
                        bindWifiRfcomm(diagnosticId, network, endpoint)
                        val lease = wifiLosses.takeIf { it.attempt == diagnosticId }?.socketLease(network)
                            ?: SessionSocketLease(network)
                        sessionSockets?.invalidate()
                        sessionSockets = lease
                        return lease
                    }
                    val sockets = if (cheryDiscovery == null) installLease() else autoConnectChanges.withLock {
                        if (!sessionLive.get() || diagnosticId != connectionAttemptId || wifiLosses.attempt != diagnosticId ||
                            network != boundNetwork || discoveryCurrent?.invoke() != true) null else installLease()
                    } ?: continue@activation
                    if (candidate.discoveryNetwork == null) watchSessionNetwork(context, network, endpoint.hotspotIdentity())
                    log("NET: 本轮 socket 固定使用网络 #$network；${describeNetwork(context, network)}")
                    // **不再预探测端口**：老代码在这里对 7000/7001/7100/5000/62078 各 connect 一次再 close
                    // （只为打日志），但很多接收端（DiPlay/xcertplay 这类单控制器实现、以及部分车机）
                    // 会把「连上又立刻断开」当成控制器掉线，随即关掉 AirPlay 服务——于是我们真正去连时
                    // 就只剩 ECONNREFUSED（2026-10-26 12:47 桌面联调现场：54.3s 探测 7000=开，
                    // 57.3s 真连 7000 全 refused）。连接尝试本身就会把「开/关」打进日志，不需要额外探。

                    // ---- 定端口：mDNS 自报优先，拿不到再试 7000/7001/7100 ----
                    push(link = LinkState.Negotiating("查找车机 AirPlay 服务"))
                    // 车机档案决定端口策略：宝马走 mDNS（车机确实广播 _airplay._tcp），
                    // WinPlay 是固定 7000 的普通接收端——先问 mDNS 只会白等 3 秒。
                    val headUnit = headUnitProfile
                    // 端点来自车机 ctrl 邀请时**跳过 mDNS**：地址与端口都是车机亲口给的
                    // （2026-10-25 车友日志：邀请后还去 browse 3s，结果 PTR/SRV/A 全 0——
                    //  这台车根本不广播 `_airplay._tcp`，而车机 20s 后就把 RFCOMM 拆了）。
                    // 同理 **0x4301 已经给出地址+端口时也跳过**：那同样是车机亲口说的
                    // （2026-10-26 12:47 桌面联调：0x4301 在 54.17s 就给了 192.168.1.208:7000，
                    //  我们还去等 3s mDNS，结果 57.3s 才去连、接收端已经把 7000 关了）。
                    val haveEndpoint = !candidate.syntheticGateway && endpoint.ipAddresses.isNotEmpty() && endpoint.airPlayPort > 0
                    val desktop = io.github.hypercar.headunit.ReceiverCompatibility.isDesktopReceiver(headUnit.id,
                        io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(iap2?.activePeerAddress))
                    val mdnsEndpoint = if (headUnit.id != "audi_mib3" && candidate.verifiedReceiver == null && !endpoint.fromInvite &&
                        (desktop || (headUnit.preferMdnsAirplay && !haveEndpoint))) {
                        AirplayServiceProbe(context, ::log).browse(network, strictNetwork = true, accept = ::matchesAirplayService)
                    } else {
                        when {
                            endpoint.fromInvite ->
                                log("MDNS: 端点来自 ctrl 邀请（${endpoint.ipAddresses}）——跳过 mDNS 查询")
                            haveEndpoint ->
                                log("MDNS: 已有${if (candidate.fromCache) "缓存" else if (endpoint.proactive) "主动发现" else "iAP2"}端点 ${endpoint.ipAddresses}:${endpoint.airPlayPort}——跳过 mDNS 查询")
                        }
                        null
                    }
                    val apHost = mdnsEndpoint?.host ?: host
                    val candidatePorts = if (mdnsEndpoint != null) {
                        listOf(mdnsEndpoint.port)
                    } else if (haveEndpoint) {
                        listOfNotNull(endpoint.airPlayPort, candidate.fallbackPort).distinct()
                    } else {
                        headUnit.fallbackAirplayPorts.distinct().ifEmpty { listOf(7000) }
                    }
                    log(
                        "CONNECT +${stageMs()}ms AirPlay 目标：" +
                            if (mdnsEndpoint != null) {
                                "$apHost:${mdnsEndpoint.port}（mDNS _airplay._tcp，实例=${mdnsEndpoint.instance}" +
                                    (mdnsEndpoint.model?.let { "，model=$it" } ?: "") + "）"
                            } else {
                                "$apHost 候选端口=$candidatePorts（mDNS 未拿到，逐个试连）"
                            },
                    )
                    airplayHost = apHost

                    if ((selectedInvite != null || headUnitProfile.requireFreshCtrlInvite) &&
                        usableCtrlInvitation(advertiser, selectedInvite)?.host?.let { sameControlAddress(it, apHost) } != true) {
                        waitForInvitation("车机邀请已过期或端点已改变，等待新邀请")
                        continue@activation
                    }
                    // ---- 连 AirPlay 控制端口并移交 FD ----
                    if (endpoint.proactive && !endpoint.fromInvite &&
                        usableCtrlInvitation(advertiser)?.host?.let { sameControlAddress(it, apHost) } != true) {
                        waitForInvitation("发现的端点缺少本轮车机邀请")
                        continue@activation
                    }
                    push(link = LinkState.Negotiating("连接车机 AirPlay 端口"))
                    val carNetworkSsid = if (headUnit.usesBmwCtrlRecovery && candidate.discoveryNetwork == null) {
                        val caps = context.getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network)
                        val visible = CarWifiPolicy.visibleSsid((caps?.transportInfo as? android.net.wifi.WifiInfo)?.ssid)
                        KnownCarNetworkPolicy.sessionSsid(network, visible, joinedNetwork, joinedSsid)
                            ?: if (wifiNetworks(context).singleOrNull() == network)
                                currentWifiSsid(context)?.takeIf { wifiNetworks(context).singleOrNull() == network } else null
                    } else if (candidate.discoveryNetwork != null) endpoint.ssid else currentWifiSsid(context)
                    val requiresInvitation = selectedInvite != null || headUnitProfile.requireFreshCtrlInvite || endpoint.proactive
                    val candidateHosts = mdnsEndpoint?.addresses ?: endpoint.ipAddresses.takeIf { it.isNotEmpty() }
                        ?: listOf(apHost)
                    fun isAttemptedPort(target: AirplayTarget, invite: () -> CtrlInvitation<Network>?): Boolean =
                        legacyWifiDiscovery.attemptedPortRedial(network, projectionTargetEpoch.captureCarSelection())
                            ?.matches(target, invite()) == true
                    fun checkBeforeDial() {
                        if (discoveryCurrent?.invoke() == false) throw AirplayEndpointChanged()
                        if (endpoints.credentialsChanged { fresh ->
                            val info = context.getSystemService(ConnectivityManager::class.java)
                                ?.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
                            matchesAdvertisedAp(network, fresh.bluetoothHotspot?.bssid, info) &&
                                (wifiJoiner?.hotspotIdentityFor(network)?.matchesRequest(fresh.ssid, fresh.passphrase,
                                    fresh.wifiSecurityType) == true ||
                                    (!endpoint.fromInvite && endpoint.matchesHotspotRequest(fresh)))
                        }) throw WifiCredentialsChanged()
                        if (lincoln && !advertiser.hasNetworkProof(network)) throw AirplayEndpointChanged()
                        if (requiresInvitation && usableCtrlInvitation(advertiser, selectedInvite) == null) {
                            throw CtrlInvitationExpired()
                        }
                    }
                    val pairingCarSelection = projectionTargetEpoch.captureCarSelection()
                    val checkDiscoveryRoute: ((AirplayTarget) -> Unit)? = when {
                        candidate.discoveryNetwork != null -> { target ->
                            val verified = verifyBoundAirplayEndpoint(context, endpoint.copy(ipAddresses = listOf(target.host)), network)
                            if (verified == null) throw AirplayEndpointChanged()
                        }
                        // Check only before opening. A matching report after connect confirms the existing socket.
                        p.id == HeadUnitProfiles.CHERY_H3_ID && selectedInvite != null -> { _ ->
                            val failed = legacyWifiDiscovery.attemptedPortRedial(network, pairingCarSelection)
                            if (failed != null && failed.matchesPeer(selectedInvite.host) &&
                                failed.acceptsFresh(endpoints.handoffReport(failed.route, null))) throw AirplayEndpointChanged()
                        }
                        else -> null
                    }
                    val cachedRoute = candidate.fromCache && mdnsEndpoint == null
                    val dualStack = if (mdnsEndpoint != null) verifyDualStackService(context, network, mdnsEndpoint)
                        else candidate.dualStack
                    fun retireFailedRedial() {
                        val redial = candidate.portRedial ?: return
                        val used = redial.cacheReport ?: return
                        fun consume() {
                            redial.ctrlBoundary?.let(advertiser::retireRedialBatch)
                            advertiser.discardRedialAcks(redial.cacheAcks)
                            endpoints.consumeCacheReports(used, redial.route, lateAirplayEndpoint,
                                if (cheryDiscovery != null && redial.route.dualStack != null) redial::matchesPeer else null)
                        }
                        if (cheryDiscovery == null) return consume()
                        synchronized(advertiser) {
                            synchronized(iap2EndpointChanges) {
                                if (sessionSockets !== sockets || connectionAttemptId != diagnosticId ||
                                    network != boundNetwork || ctrlAdvertiser !== advertiser ||
                                    legacyWifiDiscovery.attemptedPortRedial(network, projectionTargetEpoch.captureCarSelection()) !== redial ||
                                    coordinator.activeEndpointSource !== redial.route.sourceGeneration) return
                                redial.retireAuthenticated(wifiLosses, ::consume)
                            }
                        }
                    }
                    fun routeInvitation(): CtrlInvitation<Network>? {
                        if (cachedRoute) return verifiedRouteInvitation(advertiser, network)
                        return advertiser.pendingInvitationRoute(network)?.takeIf { invite ->
                            HeadUnitActivationPolicy.acceptsInvitation(headUnit, invite.receivedAtMillis, SystemClock.elapsedRealtime()) &&
                                (invite.verifiedReceiver == null || invite.verifiedReceiver.equals(candidate.verifiedReceiver, true))
                        } ?: usableCtrlInvitation(advertiser, selectedInvite)
                    }
                    fun queuePortRedial(route: AirplayTarget) {
                        sockets.invalidate()
                        if (connectionAttemptId != diagnosticId || sessionSockets !== sockets || !sessionLive.get()) return
                        airplayHost = null
                        airplayPort = 0
                        failureActivation = null
                        if (cachedRoute) {
                            endpointWait = EndpointWait.INVITATION_ONLY
                            if (candidate.portRedial == null) invalidateRememberedEndpoint(carNetworkSsid, AirplayTarget(apHost, candidatePorts.first()))
                        }
                        if (candidate.portRedial != null) {
                            retireFailedRedial()
                            return
                        }
                        pendingPortRedial = replacementEndpoint(context, advertiser, network, pairingCarSelection,
                            legacyWifiDiscovery, endpoint, route, cachedRoute, discoveryCurrent, ::routeInvitation,
                            cheryDiscovery, endpoints, candidate.verifiedReceiver,
                            bindingCurrent = candidate.discoveryBindingCurrent)
                    }
                    val connected = try {
                        checkBeforeDial()
                        connectAirplayEndpoint(context, sockets,
                            (listOf(apHost) + candidateHosts).distinct().flatMap { address ->
                                val verifiedNetwork = endpoint.verifiedAirplayNetworkHandle.takeIf { mdnsEndpoint == null }
                                candidatePorts.map { port ->
                                    val proof = dualStack?.takeIf { it.dialHost == address && it.port == port && !cachedRoute }
                                        ?: candidate.portRedial?.route?.takeIf { cheryDiscovery != null &&
                                            it.host == address && it.port == port && it.sourceGeneration === endpoint.sourceGeneration
                                        }?.dualStack
                                    AirplayTarget(address, port, verifiedNetwork ?: proof?.network, endpoint.sourceGeneration, proof)
                                }
                            }, advertiser, selectedInvite, cachedRoute,
                            checkDiscoveryRoute, candidate.admitDiscoveryDial,
                            candidate.singleDiscoveryDial, ::isAttemptedPort, ::checkBeforeDial)
                    } catch (_: WifiCredentialsChanged) {
                        retireFailedRedial()
                        sockets.invalidate()
                        log("CAR-WIFI-RESUME: 拨号阶段收到现场热点凭据，返回入网")
                        continue@activation
                    } catch (_: CtrlInvitationExpired) {
                        waitForInvitation("拨号阶段所选邀请失效")
                        continue@activation
                    } catch (changed: AirplayPortChanged) {
                        queuePortRedial(changed.route)
                        continue@activation
                    } catch (_: AirplayEndpointChanged) {
                        retireFailedRedial()
                        if (candidate.discoveryNetwork != null) sockets.invalidate()
                        log("ENDPOINT: 拨号或移交时端点已变更，重新选择 network=#$network host=$apHost " +
                            "invite=${advertiser.lastInvitation?.host} sourceCurrent=${endpoint.sourceIsCurrent} pendingActivation=${endpoints.hasPendingActivation()}")
                        continue@activation
                    }
                    if (connected == null) {
                        if (candidate.discoveryNetwork != null) {
                            retireFailedRedial()
                            sockets.invalidate()
                            val tag = when {
                                cachedRoute -> "ENDPOINT"
                                p.id == HeadUnitProfiles.AUDI_MIB3.id -> "AUDI-MDNS"
                                p.id == HeadUnitProfiles.CHERY_H3_ID -> "CHERY-MDNS"
                                candidate.singleDiscoveryDial -> "LEGACY-WIFI-MDNS"
                                headUnitProfile.id == HeadUnitProfiles.CITROEN.id -> "CITROEN-RESUME"
                                else -> "AUDI-MDNS"
                            }
                            log("$tag: 本次拨号窗口耗尽，保留监听并继续处理车机报文")
                            continue@activation
                        }
                        if (!endpoint.sourceIsCurrent) continue@activation
                        if (candidate.waitAfterDialFailure) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            if (!sessionLive.get() || connectionAttemptId != diagnosticId || sessionSockets !== sockets) return
                            selectedInvite?.let(advertiser::discardInvitation)
                            if (candidate.fromCache) {
                                waitForInvitation("退出缓存拨号，等待本轮车机报文",
                                    keepLateReport = true, wait = EndpointWait.CACHE_MISS)
                            } else waitForInvitation("主动控制端口不可用；候选地址已失效")
                            continue@activation
                        }
                        fail("AirPlay 端点暂不可用；已失效旧缓存并重新发现，等待车机下一轮邀请")
                        return
                    }
                    val apHostFinal = connected.target.host
                    val controlFd = connected.socket
                    var activationInvite = if (cachedRoute) routeInvitation() else usableCtrlInvitation(advertiser, selectedInvite)
                    var handoffReport: CarPlayEndpoint? = null
                    val dualStackInvite = connected.target.confirmsDualStackInvite(activationInvite?.host)
                    if (dualStackInvite) log("ENDPOINT: 同一 mDNS 服务，复用 IPv4 控制连接 network=#$network " +
                        "invite=${activationInvite?.host} socket=${connected.target}")
                    if (!candidate.singleDiscoveryDial && (requiresInvitation || activationInvite != null) &&
                        !dualStackInvite && activationInvite?.host?.let { sameControlAddress(it, apHostFinal) } != true) {
                        runCatching { ParcelFileDescriptor.adoptFd(controlFd).close() }
                        if (candidate.discoveryNetwork != null) sockets.invalidate()
                        if (selectedInvite == null && activationInvite != null) {
                            log("ENDPOINT: 移交前收到新 ctrl 邀请 ${activationInvite.host}，重新选择端点")
                            continue@activation
                        }
                        waitForInvitation("连接期间车机邀请失效，已关闭候选 socket，等待新邀请")
                        continue@activation
                    }
                    val activation = ProactiveActivation()
                    failureActivation = activation
                    var pairingReceiver: String? = null
                    val lostHotspotRetry = if (!retriedLostHotspot && p.id == HeadUnitProfiles.BMW_ID85.id) {
                        captureLostHotspotRetry(context, advertiser, network)
                    } else null
                    fun canLearnM2Pro(target: AirplayTarget, receiver: String): Boolean =
                        headUnitProfile.id == HeadUnitProfiles.MOTORCYCLE_ID && iap2 === coordinator &&
                            canLearnM2ProEndpoint(context, diagnosticId, sockets, receiver, target,
                                joinHints.get(), usableCtrlInvitation(advertiser, selectedInvite))
                    suspend fun startControl(link: AirplayEndpointConnector.Connected<Int>): Boolean {
                        val port = link.target.port
                        val linkHost = link.target.host
                        return startNativeForSession(link.socket, sockets, diagnosticId, activation, advertiser, link.target, { current ->
                            checkBeforeDial()
                            if (checkDiscoveryRoute != null) {
                                checkDiscoveryRoute(current)
                                checkBeforeDial()
                            }
                            val currentInvite = usableCtrlInvitation(advertiser, selectedInvite)
                            if (requiresInvitation && currentInvite == null) throw CtrlInvitationExpired()
                            if (!current.sourceIsCurrent || !current.allowsNetwork(sockets.network.networkHandle))
                                throw AirplayEndpointChanged()
                            if (current.dualStack != null) {
                                val latest = verifiedRouteInvitation(advertiser, network)
                                if (wifiLosses.observedNetworkLoss(network) ||
                                    latest != null && !current.acceptsCtrlRoute(latest.host, currentInvite?.receiverId, latest.receiverId))
                                    throw AirplayEndpointChanged()
                            }
                            if (candidate.singleDiscoveryDial || cachedRoute) {
                                val invite = routeInvitation()
                                val snapshot = if (cheryDiscovery != null)
                                    endpoints.handoffReport(current, lateAirplayEndpoint.get()) else lateAirplayEndpoint.get()
                                val report = lateAirplayTarget(context, sockets.network, snapshot, invite?.host,
                                    preferredRoute = current, chery = cheryDiscovery != null)
                                val confirmed = if (!cachedRoute && audiDiscovery.cached.dialed)
                                    audiDiscovery.cached.confirmHandoff(current, invite?.host, report)
                                else current.confirmAirplayHandoff(invite?.host, report)
                                if (cachedRoute) {
                                    handoffReport = snapshot.takeIf { report != null }
                                    activationInvite = invite
                                } else if (currentInvite != null && (sameControlAddress(currentInvite.host, current.host) ||
                                        current.confirmsDualStackInvite(currentInvite.host)))
                                    activationInvite = currentInvite
                                confirmed
                            } else {
                                if (currentInvite != null && !sameControlAddress(currentInvite.host, linkHost) &&
                                    !current.confirmsDualStackInvite(currentInvite.host)) throw AirplayEndpointChanged()
                                val newest = lateAirplayTarget(context, sockets.network, lateAirplayEndpoint.get(), currentInvite?.host,
                                    preferredRoute = current.takeIf { it.dualStack != null })
                                    ?.takeUnless { isAttemptedPort(it) { currentInvite } }
                                if (current.fallbackFrom != null) current.confirmAirplayHandoff(currentInvite?.host, newest)
                                else {
                                    if (newest != null && !current.sameRoute(newest)) throw AirplayEndpointChanged()
                                    newest?.let(current::withRouteEvidence) ?: current
                                }
                            }
                        },
                            rememberEndpoint = { rememberAirplayEndpoint(carNetworkSsid, it) },
                            handoff = AirplayHandoff(cachedRoute, candidate.discoveryNetwork?.networkHandle),
                            freshCredentials = endpoints::latestFreshCredentials,
                            canLearnM2Pro = ::canLearnM2Pro, toyotaEndpoint = endpoint, configure = { actualTarget ->
                            airplayHost = linkHost
                            airplayPort = port
                            push(link = LinkState.Negotiating("Rust 核心层协商 AirPlay 会话"))
                            sessionWifiSsid = carNetworkSsid
                            val id85 = p.id == HeadUnitProfiles.BMW_ID85.id
                            val routePeer = if (id85) endpoint.bluetoothHotspot?.peer else null
                            val ctrlPeer = if (id85) usableCtrlInvitation(advertiser, selectedInvite)?.verifiedReceiver
                                ?: advertiser.verifiedReceiverOn(sockets.network) else null
                            if (ctrlPeer != null && routePeer != null && !ctrlPeer.equals(routePeer, true)) throw AirplayEndpointChanged()
                            val receiver = receiverForEngine(candidate.verifiedReceiver ?: routePeer ?: ctrlPeer)
                            pairingReceiver = receiver?.takeIf { peer ->
                                PairingEvidence.receiverKey(peer) != null &&
                                    listOf(candidate.verifiedReceiver, routePeer, ctrlPeer,
                                        coordinator.activePeerAddress, advertiser.verifiedReceiverOn(sockets.network))
                                        .any { peer.equals(it, ignoreCase = true) }
                            }
                            _snapshots.update { snapshot ->
                                val previous = snapshot.receiverPairingRecovery
                                if (previous?.receiver != null && !previous.receiver.equals(pairingReceiver, true))
                                    snapshot.copy(receiverPairingRecovery = null)
                                else snapshot
                            }
                            val enginePhoneIdentity = if (id85) coordinator.identityForReceiver(receiver) else phoneIdentity
                            val engineDeviceMac = enginePhoneIdentity.address
                            sessionPhoneIdentity = receiver?.takeIf { id85 }?.let { Triple(diagnosticId, it, enginePhoneIdentity) }
                            val identity = PairingIdentityFiles.location(context.filesDir, receiver)
                            ensurePairingIdentity(identity)
                            sessionIdentity = identity
                            val identityPath = identity.file.absolutePath
                            val m2proCanLearn = receiver != null && canLearnM2Pro(actualTarget, receiver)
                            val m2proReceiver = receiver?.takeIf {
                                headUnitProfile.id == HeadUnitProfiles.MOTORCYCLE_ID &&
                                    (m2proCanLearn || (joinedNetwork == sockets.network &&
                                        it.equals(knownWifiReceiver(joinedSsid), true)))
                            }
                            val json = SettingsStore.engineConfigJson(linkHost, port, engineDeviceMac, identityPath,
                                manualConnection = manual,
                                id9U12Confirmed = headUnitProfile.id == HeadUnitProfiles.BMW_ID9.id &&
                                    coordinator.confirmsId9U12(receiver, diagnosticId),
                                receiverBluetoothMac = receiver, carWithSource = sessionCarLifeMode,
                                xiaomiCarWith = sessionCarSource == "carwith" &&
                                    carWithEntries.provider(diagnosticId) == CarWithSourceProvider.Xiaomi,
                                receiverModel = coordinator.activePeerAddress?.takeIf { it.equals(receiver, ignoreCase = true) }
                                    ?.let { io.github.hypercar.iap2.Iap2Peer.modelFor(it) } ?: mdnsEndpoint?.model,
                                headUnitProfile = headUnitProfile, systemCarLifeSource = sessionSystemCarLife,
                                systemCarLifeCallAudio = sessionCallAudioEnabled,
                                carPlusCallAudio = sessionCallAudioEnabled,
                                selfCallAudio = sessionSelfCallAudio,
                                bondedReceiverName = m2proReceiver?.let(::bondedNameOf),
                                m2proCanLearn = m2proCanLearn)
                            val densoPeer = receiver != null &&
                                (io.github.hypercar.iap2.Iap2Peer.isDensoOutback(receiver) &&
                                    currentBluetoothHotspot(diagnosticId)?.let {
                                        receiver.equals(it.peer, true) && joinedNetwork == sockets.network && joinedSsid == it.ssid
                                    } == true ||
                                    joinedNetwork == sockets.network && receiver.equals(knownWifiReceiver(joinedSsid), true) &&
                                    SettingsStore.carWithDisplay(PairingEvidence.canvasKey("denso_outback", receiver)) != null)
                            val sessionJson = when {
                                p.id == HeadUnitProfiles.GM_CADILLAC_ID -> {
                                    val active = coordinator.activePeerAddress
                                    val idle = CadillacHandoff.idle(context)
                                    val enabled = CadillacHandoff.eligible(p.id, receiver, active,
                                        io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(receiver),
                                        enginePhoneIdentity, observedController.get(), idle)
                                    log("CADILLAC: attempt=$diagnosticId eligible=$enabled idle=$idle source=${enginePhoneIdentity.source} " +
                                        "controller=${controllerCheck(engineDeviceMac)} active_peer=${receiver != null && receiver.equals(active, true)}")
                                    org.json.JSONObject(json).put("cadillac_bluetooth_handoff", enabled).toString()
                                }
                                densoPeer -> org.json.JSONObject(json).put("denso_outback_hint", true).toString()
                                else -> json
                            }
                            if (p.id == HeadUnitProfiles.BMW_ID85.id) {
                                ctrlDiscoveryTrace.enqueue("BMW-IDENTITY: attempt=$diagnosticId stage=airplay_start " +
                                    "deviceID=$engineDeviceMac source=${enginePhoneIdentity.source} check=${controllerCheck(engineDeviceMac)} " +
                                    "peer=${receiver ?: "-"} network=#${sockets.network} " +
                                    "paired=${receiver?.let(SettingsStore::isCarPaired) == true} elapsedMs=${SystemClock.elapsedRealtime()}")
                            }
                            log("SESSION-ORIGIN: ctrlInvite=${advertiser.lastInvitation != null} endpointFromInvite=${endpoint.fromInvite} " +
                                "bluetoothSession=${coordinator.isSessionActive} knownWifi=${wifiReceiverMac != null} network=$boundNetwork")
                            log("CORE +${stageMs()}ms 引擎配置：$sessionJson")
                            sessionJson
                        })
                    }
                    val started = try {
                        if (connected.target.fallbackFrom == null) startControl(connected)
                        else try {
                            startControl(connected)
                        } catch (changed: AirplayPortChanged) {
                            // The old FD was closed by handOffControlSocket. Keep the same lease
                            // and require the live report again immediately before the single dial.
                            val route = changed.route
                            var usedReport: CarPlayEndpoint? = null
                            var usedInvite: CtrlInvitation<Network>? = null
                            fun admit(target: AirplayTarget): Boolean = synchronized(advertiser) {
                                synchronized(iap2EndpointChanges) {
                                    val invite = verifiedRouteInvitation(advertiser, network) ?: return false
                                    val report = lateAirplayEndpoint.get() ?: return false
                                    val latest = lateAirplayTarget(context, network, report, invite.host, connected.target)
                                        ?: return false
                                    if (wifiLosses.observedNetworkLoss(network) || !sockets.isActive ||
                                        !connected.target.acceptsCtrlRoute(invite.host, activationInvite?.receiverId, invite.receiverId) ||
                                        target.sourceGeneration == null || latest.sourceGeneration !== target.sourceGeneration ||
                                        !target.sameRoute(latest)) return false
                                    usedReport = report
                                    usedInvite = invite
                                    true
                                }
                            }
                            log("ENDPOINT: 双栈回退交接前 0x4301 更新端口 ${connected.target} → $route，复核后只拨一次")
                            val replacement = connectAirplayEndpoint(context, sockets, listOf(route), advertiser,
                                selectedInvite, false, checkDiscoveryRoute, ::admit, true, ::isAttemptedPort, ::checkBeforeDial)
                            if (replacement == null) {
                                usedReport?.let { endpoints.consumeCacheReports(it, route, lateAirplayEndpoint) }
                                usedInvite?.let(advertiser::discardUsedRoute)
                                waitForInvitation("双栈回退新端口不可用，等待新邀请或端点", keepLateReport = true)
                                continue@activation
                            }
                            activationInvite = usedInvite
                            startControl(replacement)
                        }
                    } catch (_: WifiCredentialsChanged) {
                        retireFailedRedial()
                        sockets.invalidate()
                        log("CAR-WIFI-RESUME: 移交控制 socket 前收到现场热点凭据，返回入网")
                        continue@activation
                    } catch (_: CtrlInvitationExpired) {
                        waitForInvitation("移交控制 socket 前所选邀请失效")
                        continue@activation
                    } catch (changed: AirplayPortChanged) {
                        queuePortRedial(changed.route)
                        continue@activation
                    } catch (_: AirplayEndpointChanged) {
                        retireFailedRedial()
                        if (candidate.discoveryNetwork != null || cachedRoute) sockets.invalidate()
                        if (cachedRoute) endpointWait = EndpointWait.INVITATION_ONLY
                        log("ENDPOINT: 移交控制 socket 前收到新邀请或 iAP2 端点，重新选择端点")
                        continue@activation
                    }
                    log("CORE: nativeStart 返回 $started")
                    if (!started) {
                        activation.interceptTerminal("核心层启动未完成；保留链路等待新邀请（查看旧引擎清理日志）")
                    }
                    // Teardown owns nativeStop. A stale startup continuation must never stop a newer engine.
                    autoConnectChanges.lock()
                    try {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!sessionLive.get() || connectionAttemptId != diagnosticId || sessionSockets !== sockets) return
                        if (started && audiDiscovery.cached.cacheDialed && candidate.singleDiscoveryDial && !cachedRoute &&
                            candidate.discoveryNetwork == network && boundNetwork == network) {
                            hotspotHandoff.confirm(network)
                            val brand = if (p.id == HeadUnitProfiles.CHERY_H3_ID) "CHERY" else "AUDI"
                            log("$brand-MDNS: attempt=$diagnosticId network=#$network 缓存入网端点已移交核心")
                        }
                        streaming = true
                    } finally { autoConnectChanges.unlock() }
                    val rejected = activation.result.await()
                    if (rejected == null) {
                        proactiveActivation.compareAndSet(activation, null)
                        failureActivation = null
                        recoveryLoss = null
                        endpoints.finishRecovery()
                        break@activation
                    }
                    val wifiLoss = autoConnectChanges.withLock {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!sessionLive.get() || connectionAttemptId != diagnosticId || sessionSockets !== sockets) return
                        hfpTimeline.retire(engineCallbacks.current())
                        engineCallbacks.retire()
                        SettingsStore.receiverMaxFps = null
                        io.github.hypercar.carui.CarDisplayLayout.viewAreaChoices.value = null
                        io.github.hypercar.carui.CarReceiverUi.reset()
                        // Stop only the failed media engine. Keep the same identity, Wi-Fi lease,
                        // RFCOMM session and ctrl listener/port alive for the receiver's next invite.
                        streaming = false
                        // Keep the source service and launch alive across media activations.
                        if (!sessionCarLifeMode) {
                            sessionUiJob?.cancel()
                            sessionUiJob = null
                        }
                        CarUiCaster.stopAsync()
                        MusicBridge.onCarDisconnected()
                        // Every failed activation consumes its invitation. CAS preserves a newer
                        // invitation arriving during negotiation, even from the same address.
                        if (activation.requiresFreshInvitation) activationInvite?.let {
                            if (cachedRoute) advertiser.discardUsedRoute(it) else advertiser.discardInvitation(it)
                        }
                        if (cachedRoute) {
                            candidate.portRedial?.let { advertiser.discardRedialAcks(it.cacheAcks) }
                            val used = handoffReport ?: candidate.portRedial?.cacheReport
                            if (used != null) endpoints.consumeCacheReports(used,
                                connected.target.copy(sourceGeneration = used.sourceGeneration), lateAirplayEndpoint)
                        }
                        waitForInvitation(rejected, keepLateReport = cachedRoute)
                        if (activation.pairingInterrupted || ReceiverPairingRecovery.isIdentityFailure(rejected)) {
                            synchronized(targetCarChanges) {
                                if (pairingCarSelection == projectionTargetEpoch.captureCarSelection()) {
                                    val peer = pairingReceiver
                                    val name = knownReceiverName(peer, SettingsStore.targetCarMac,
                                        SettingsStore.targetCarName, io.github.hypercar.iap2.Iap2Peer.address,
                                        io.github.hypercar.iap2.Iap2Peer.name, peer?.let(::bondedNameOf))
                                    _snapshots.update {
                                        it.copy(receiverPairingRecovery = ReceiverPairingRecovery(diagnosticId, peer, name))
                                    }
                                }
                            }
                        }
                        RustCoreBridge.nativeStop()
                        val lost = synchronized(iap2EndpointChanges) {
                            proactiveActivation.compareAndSet(activation, null)
                            activation.wifiLoss
                        }
                        if (lost != null) recoveryLoss = lost
                        failureActivation = null
                        if (lost != null && boundNetwork == sockets.network) {
                            val request = wifiJoiner
                            wifiJoiner = null
                            clearSessionWifiBinding(context)
                            if (request != null) {
                                hotspotHandoff.clear(request)
                                request.release(keepConnected = false)
                                if (wifiRecoveryLease.isRetained(request)) releaseRetainedWifi()
                            }
                        }
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!sessionLive.get() || connectionAttemptId != diagnosticId) return
                        lost
                    }
                    if (wifiLoss != null) {
                        val deadline = wifiLoss.observedAt + WIFI_LOSS_CREDENTIAL_WAIT_MILLIS
                        val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                        log("CAR-WIFI-RESUME: attempt=$diagnosticId 旧 Wi-Fi 已断开，等待车机更新凭据 remainingMs=$remaining")
                        push(link = LinkState.Negotiating("等待车机更新 Wi-Fi 凭据"))
                        suspend fun waitForReplacement(waitUntil: Long = deadline) = endpoints.awaitReplacementCredentials(
                            wifiLoss.credentials, deadline, ::publishEndpointHint, waitUntilMillis = waitUntil,
                        ) { selected ->
                            val hotspot = checkNotNull(selected.bluetoothHotspot)
                            wifiHistory.forReceiver(hotspot.peer).restoreSelected(
                                hotspot.ssid, checkNotNull(selected.passphrase), wifiLoss.credentials,
                                securityType = selected.wifiSecurityType, channel = selected.wifiChannel, bssid = hotspot.bssid,
                            )
                        }
                        val retry = matchingLostHotspotRetry(lostHotspotRetry, wifiLoss.credentials)
                        var replacement = retry?.let { waitForReplacement(wifiLoss.observedAt + 2_500L) }
                        if (replacement == null && retry != null && endpoints.canRetryLostHotspot() &&
                            connectionAttemptId == diagnosticId && pairingCarSelection == projectionTargetEpoch.captureCarSelection()) {
                            retriedLostHotspot = true
                            if (rejoinLostBmwHotspot(context, advertiser, endpoints, retry, diagnosticId, pairingCarSelection)) {
                                endpoints.finishRecoveryJoin()
                                continue@activation
                            }
                        }
                        if (replacement == null) replacement = waitForReplacement()
                        if (replacement == null) {
                            fail("旧 Wi-Fi 断开后未收到新的车机热点凭据")
                            return
                        }
                        log("CAR-WIFI-RESUME: attempt=$diagnosticId 已收到新凭据，继续本轮入网")
                        val ssid = checkNotNull(replacement.ssid)
                        lastRequestedCredentials.set(replacement.hotspotIdentity())
                        val proofRequired = bmwCtrlHandoff || lincoln
                        val ctrlRevision = if (proofRequired)
                            endpoints.ctrlRevisionFor(replacement, advertiser::networkProofRevision) else 0L
                        val wifiJoin = joinAndBind(context, replacement, replaceAssociation = true, lockedRecoveryAttempt = diagnosticId)
                        val network = wifiJoin.network
                        if (network != null && replacement.sourceIsCurrent) {
                            lastSeen.set(replacement)
                            connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.WIFI_BOUND)
                            if (!proofRequired || ctrlRevision != null && !wifiLosses.observedNetworkLoss(network))
                                advertiser.ensureForNetwork(ssid, network = network, verifiedRevision = ctrlRevision,
                                    verifiedReceiver = replacement.bluetoothHotspot?.peer,
                                    proofStillCurrent = if (bmwCtrlHandoff) ({
                                        replacement.sourceIsCurrent && replacement.bluetoothHotspot?.let { hotspot ->
                                            bmwCtrlPublicationRouteCurrent(context, advertiser, network, ssid,
                                                hotspot.peer, hotspot.bssid)
                                        } == true
                                    }) else null)
                        }
                        var previousCredentials: CarPlayEndpoint = replacement
                        endpoints.finishRecoveryJoin { deferred ->
                            val hotspot = deferred.bluetoothHotspot ?: return@finishRecoveryJoin false
                            val deferredPassword = deferred.passphrase ?: return@finishRecoveryJoin false
                            if (!sessionLive.get() || connectionAttemptId != diagnosticId || iap2 !== coordinator ||
                                !hotspot.applies(diagnosticId, diagnosticId, coordinator.activePeerAddress, sessionTargetCar())) {
                                return@finishRecoveryJoin false
                            }
                            val receiverHistory = wifiHistory.forReceiver(hotspot.peer)
                            if (receiverHistory.isRetiredRecoveryCredential(hotspot.ssid, deferredPassword,
                                    deferred.wifiSecurityType, hotspot.bssid)) return@finishRecoveryJoin false
                            if (!deferred.addressOnlyAirplayReport && !previousCredentials.matchesHotspotRequest(deferred)) {
                                val previousHotspot = checkNotNull(previousCredentials.bluetoothHotspot)
                                wifiHistory.forReceiver(previousHotspot.peer).retireRecoveryCredential(
                                    previousHotspot.ssid, checkNotNull(previousCredentials.passphrase), previousCredentials.wifiSecurityType,
                                    previousHotspot.bssid,
                                )
                                previousCredentials = deferred
                            }
                            true
                        }
                        if (network == null || !replacement.sourceIsCurrent) {
                            if (endpoints.shouldRetryJoin(replacement, checkJoinChannel = preferSuccessfulBmwAp())) {
                                log("CAR-WIFI-RESUME: 已选凭据入网未完成，等待本轮有效热点凭据")
                                continue@activation
                            }
                            fail(wifiJoin.failureMessage("车机热点重新入网失败", "没有匹配本车的有效网络"))
                            return
                        }
                    }

                }

            }
            runActivationLoop()
        } catch (cancelled: CancellationException) {
            // disconnect() 掐掉在途连接：正常取消，不算失败（也不要把 Failed 写进快照）
            throw cancelled
        } catch (t: Throwable) {
            fail("会话异常: ${t.message}")
        } finally {
            iap2?.cancelPreparedInbound(diagnosticId)
            connectionEndpoints?.let {
                activeEndpointInbox.compareAndSet(it, null)
                it.second.close()
            }
            caff.close(invited.get())
            discoveryJob?.cancel()
            if (connectionAttemptId == diagnosticId) {
                connecting = false
                if (!hasCurrentSession) wifiReconnectMonitor?.signals?.replayForIdle()
            }
            appContext()?.let { io.github.hypercar.carui.MusicNotificationListener.sync(it) }
        }
    }

    /**
     * 会话拆除（幂等）：只有真正还活着的会话才拆一次。
     *
     * 幂等闸门不可省：ACL 断开广播 + service 的 ACTION_STOP 转交会让本方法被重复调用，
     * 每调一次都 nativeStop + 重建快照 + 记一行日志，历史版本正是在这里配合
     * ACTION_STOP 回灌，把「断开」刷成了每秒几百条。
     */
    private suspend fun runDisconnect(
        reason: String,
        endOldRfcomm: RfcommClose?,
        keepListening: Boolean = AutomaticConnectionPolicy.keepListeningAfterStop(standbyEnabled, automaticPauseRemaining > 0),
        graceful: Boolean = false,
        lossNetwork: Network? = null,
        stopOrigin: String = "transport_or_policy",
        targetChangeCleanup: TargetChangeCleanup? = null,
    ) {
        val engine = engineCallbacks.current()
        fun retirePresentationSources() {
            carWithEntries.retire(connectionAttemptId)
            videoCapabilityGeneration.incrementAndGet()
            SettingsStore.videoCapabilities.clear()
        }
        val ended = if (targetChangeCleanup == null) {
            retirePresentationSources()
            engineCallbacks.endConnection { sessionLive.compareAndSet(true, false) }
        } else {
            val claimed = synchronized(targetCarChanges) {
                // Claim the old attempt before waiting for its connect job. A later selection
                // can be published during the wait, but its admission is outside the captured close.
                targetChangeCleanup.attempt == connectionAttemptId &&
                    targetChangeCleanup.selection == projectionTargetEpoch.captureCarSelection() &&
                    targetWifiCleanupNeeded() && sessionLive.compareAndSet(true, false)
            }
            if (!claimed) return
            // autoConnectChanges still owns the attempt. Do not nest the audio and target locks.
            engineCallbacks.endConnection { true }
        }
        if (targetChangeCleanup != null) {
            retirePresentationSources()
            prepareEndpointHandoff(endOldRfcomm)
            sessionSockets?.invalidate()
            val pending = connectJob
            connectJob = null
            pending?.cancel()
            withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { pending?.join() }
        }
        // 幂等：重复的断开事件（ACL 断开广播 + 引擎 ended + service 转交）只真正拆一次。
        // 但**状态必须回 Idle**——曾经这里直接 return，导致链路已断、界面还显示"已连接"。
        if (!ended) {
            _snapshots.update { s ->
                if (s.link is LinkState.Connected) {
                    s.clearVideoAssessment().copy(link = LinkState.Idle, pipeline = s.pipeline.copy(active = false))
                } else {
                    s
                }
            }
            awaitingCarInvitation = false
            return
        }
        awaitingCarInvitation = false
        if (sessionProfile?.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID) {
            mediaLog.offer("TOYOTA-SESSION: attempt=$connectionAttemptId engine=$engine stop_origin=$stopOrigin reason=$reason")
        }
        push(link = LinkState.Stopping)
        closedPipelineGeneration.accumulateAndGet(_snapshots.value.pipeline.generation, ::maxOf)
        finishDiagnostic("STOPPED", reason)
        val hadLink = sessionHadLink
        val wifiLost = !graceful && confirmedBmwWifiLoss(lossNetwork)
        val wifiRetry = sessionWifiRetryTarget ?: if (wifiLost && hadLink) captureWifiRetryTarget() else null
        val receiver = retryReceiver()
        if (sessionProfile?.id == HeadUnitProfiles.LANTONDA_T113_ID) {
            val peer = sessionTargetCar() ?: sessionReceiverMac ?: iap2?.activePeerAddress ?: wifiReceiverMac
            t113Reconnect.stopped(sessionProfile?.id, stopOrigin, peer?.takeIf {
                CarHotspotPhasePolicy.releaseLease(HeadUnitProfiles.LANTONDA_T113_ID, stopOrigin) &&
                    bondedDeviceOf(it) != null
            })
        }
        if (targetChangeCleanup == null) prepareEndpointHandoff(endOldRfcomm)
        releaseSessionResources(endOldRfcomm, keepListening, graceful, stopOrigin,
            closeTargetRfcommOnly = targetChangeCleanup != null)
        log("SESSION: 已断开（$reason）")
        _snapshots.update { s ->
            s.clearVideoAssessment().copy(
                link = LinkState.Idle,
                pipeline = s.pipeline.copy(active = false),
                video = VideoStats(),
                audio = AudioStats(),
                shizukuReady = ShizukuTools.isReady,
                logRecording = logRecording,
            )
        }
        if (targetChangeCleanup == null) {
            if (!wifiLost || wifiRetry != null) scheduleAutoReconnect(reason, hadLink, receiver, wifiRetry)
            else log("RECONNECT: 车机 Wi-Fi 丢失，缺少本轮已配对车机身份，保留待机监听")
            if (SettingsStore.autoConnect) scheduleStandbyAfterCleanup()
        }
    }

    private fun wifiReceiverKey(): String? = PairingEvidence.receiverKey(
        sessionReceiverMac ?: iap2?.activePeerAddress ?: wifiReceiverMac ?: aclCarMac ?: SettingsStore.targetCarMac)

    private fun retryReceiver(): String? = ReconnectBudget.receiverForRetry(headUnitProfile.id,
        sessionWifiRetryTarget?.peer ?: sessionReceiverMac, iap2?.takeIf { it.isSessionActive }?.activePeerAddress,
        sessionWifiWakeReceiver, wifiReceiverKey())

    private fun confirmedBmwWifiLoss(network: Network?): Boolean {
        if (network == null || boundNetwork != network || headUnitProfile.id != HeadUnitProfiles.BMW_ID85.id) return false
        val losses = wifiLosses
        if (losses.observedNetworkLoss(network)) return true
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java) ?: return false
        val at = SystemClock.elapsedRealtimeNanos()
        val endedDuringCheck = sessionSockets?.takeIf { it.network == network }?.endedDuringWifiLossCheck == true
        val routeGone = runCatching {
            val caps = cm.getNetworkCapabilities(network)
            caps == null || endedDuringCheck && (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                !CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network)))
        }.getOrDefault(false)
        if (!routeGone) return false
        if (wifiLosses !== losses || boundNetwork != network) return false
        if (endedDuringCheck) wifiJoiner?.monitorLost(losses.attempt, network)?.confirm()
        recordWifiLoss(losses, network)
        wifiJoiner?.lossTraceFor(network)?.lost(cm, network, true, "native_network_missing", at)
        log("WIFI-LOSS: attempt=$connectionAttemptId handle=${network.networkHandle} source=native_network_missing mono_ms=${at / 1_000_000}")
        return true
    }

    private fun recordWifiLoss(losses: WifiLossSnapshots<Network>, network: Network, current: () -> Boolean = { true }) {
        val advertiser = ctrlAdvertiser?.takeIf { it.attemptId == losses.attempt }
        if (advertiser != null) advertiser.revokeNetworkProof(network) { losses.observeNetworkLoss(network, current) }
        else losses.observeNetworkLoss(network, current)
    }

    private fun captureWifiRetryTarget(): WifiRetryTarget? {
        val peer = sessionReceiverMac ?: return null
        val ticket = captureCarPlayServiceStart(null) ?: return null
        return WifiRetryTarget(peer, ticket).takeIf(::canRetryWifi)
    }

    private fun canRetryWifi(target: WifiRetryTarget): Boolean =
        isCarPlayServiceStartCurrent(target.ticket, automatic = true) &&
            HeadUnitProfiles.current().id == HeadUnitProfiles.BMW_ID85.id &&
            ReconnectBudget.mayRecoverWifi(target.peer, SettingsStore.targetCarMac, iap2?.activePeerAddress,
                SettingsStore.isCarPaired(target.peer))

    /** Bounded recovery continues through failed retries, replenished only by stable video. */
    private fun scheduleAutoReconnect(reason: String, hadLink: Boolean, receiver: String?, wifiRetry: WifiRetryTarget? = null) {
        if (!automaticConnectionAllowed || userDisconnectRequested) return
        val ctx = appContext() ?: return
        if (wifiRetry != null && !canRetryWifi(wifiRetry)) return
        val retry = reconnectBudget.failed(PairingEvidence.canvasKey(HeadUnitProfiles.BMW_ID85.id, wifiRetry?.peer) ?: receiver,
            hadLink, SystemClock.elapsedRealtime())
        if (retry == null) {
            log("RECONNECT: 无可用恢复预算（未建立过链路或已耗尽）——保持待机，等待车机新连接")
            return
        }
        val owner = connectionAttemptId
        val retryDelay = retry.delayMs
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            log("RECONNECT: $reason——${retryDelay}ms 后重试（${retry.number}/${ReconnectBudget.MAX_RETRIES}）" +
                if (wifiRetry != null) " source=wifi_loss same_receiver=true" else "")
            delay(retryDelay)
            if (connectionAttemptId != owner || userDisconnectRequested || !automaticConnectionAllowed || hasCurrentSession) return@launch
            if (wifiRetry != null) requestConnect(ctx, manual = false, source = "wifi-loss-retry",
                wakePeer = wifiRetry.peer, wifiRetry = WifiRetryStart(owner, wifiRetry))
            else connectAutomatically(ctx, "retry")
        }
    }

    /** 直接停止服务，避免 ACTION_STOP 再回灌 ACL 断开事件。 */
    private fun stopForegroundService() {
        val context = appContext() ?: return
        runCatching { context.stopService(Intent(context, HyperCarService::class.java)) }
            .onFailure { log("SERVICE: 停止前台保活失败：${it.message}") }
    }

    /** 释放保活服务、iAP2、Rust 和 WiFi 绑定；拆除与失败路径共用。 */
    private fun releaseSessionResources(endOldRfcomm: RfcommClose?, keepListening: Boolean, graceful: Boolean = false,
                                        stopOrigin: String = "failure", closeTargetRfcommOnly: Boolean = false) {
        val closeContext = if (graceful) {
            "attempt=$connectionAttemptId origin=$stopOrigin engine=${engineCallbacks.current()} network=${boundNetwork?.networkHandle}"
        } else null
        val toyotaCleanup = if (sessionProfile?.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID)
            "TOYOTA-SESSION: attempt=$connectionAttemptId engine=${engineCallbacks.current()} graceful=$graceful" else null
        val closeBrand = when (sessionProfile?.id) {
            HeadUnitProfiles.AUDI_MIB3.id -> "AUDI"
            HeadUnitProfiles.CHERY_H3_ID -> "CHERY"
            else -> null
        }
        val receiverClose = if (closeBrand != null)
            "$closeBrand-CLOSE: attempt=$connectionAttemptId origin=$stopOrigin graceful=$graceful " +
                "engine=${engineCallbacks.current()} network=${boundNetwork?.networkHandle} " +
                "rfcomm=${iap2?.activeRegistration} ctrl=${ctrlAdvertiser != null}" else null
        toyotaCleanup?.let { mediaLog.offer("$it cleanup=begin") }
        val releasedWake = latestExtraWifiWake?.wake
        pendingExtraWifiWake?.let { reconnectBudget.releaseWifiWake(it.reservation) }
        pendingExtraWifiWake = null
        latestExtraWifiWake = null
        sessionWifiWakeReceiver = null
        sessionWifiWakePeer = null
        wifiLosses.retire()
        iap2WifiHistory = Iap2WifiCredentialHistory()
        hfpTimeline.retire(engineCallbacks.current())
        engineCallbacks.retire()
        pendingCarHotspot.set(null)
        SettingsStore.receiverMaxFps = null
        io.github.hypercar.carui.CarDisplayLayout.viewAreaChoices.value = null
        io.github.hypercar.carui.CarReceiverUi.reset()
        val advertised = announcedHotspot.getAndSet(null)
        val requestPeer = advertised?.second?.takeIf {
            it.applies(advertised.first, connectionAttemptId, iap2?.activePeerAddress, sessionTargetCar()) &&
                wifiJoiner?.requiresDifferentHotspot(it.ssid) == false
        }
        val requestReceiver = PairingEvidence.receiverKey(requestPeer?.peer) ?: wifiReceiverKey()
        hudSessionEnabled = false
        io.github.hypercar.carui.CarSpeechValidation.cancel()
        io.github.hypercar.voice.VoiceAssistantController.cancel()
        // Retire the UI and capture its map evidence before clearing the Link reader.
        // Display and encoder cleanup can block in shell calls, so it runs asynchronously.
        sessionUiJob?.cancel()
        sessionUiJob = null
        CarUiCaster.stopAsync(manualDisconnect = if (sessionCarSource == "car_ui") stopOrigin == "app_stop" else null)
        io.github.hypercar.navigation.NavigationSources.clear()
        sessionSockets?.invalidate() // 阻止旧引擎继续创建/移交 socket，先于 nativeStop。
        sessionSockets = null
        CarProfileGuard.stop() // 清除旧会话的延迟检查；重新待机时再启动。
        MusicBridge.onCarDisconnected()
        streaming = false
        // 在解绑网络、结束蓝牙旧会话之前完成有界业务退出；断网/EOF 路径只强制清理。
        if (closeContext != null) {
            val started = SystemClock.elapsedRealtime()
            log("SESSION-CLOSE: graceful begin $closeContext")
            runCatching { RustCoreBridge.nativeStopGracefully() }
                .onSuccess { log("SESSION-CLOSE: graceful completed=$it $closeContext elapsed_ms=${SystemClock.elapsedRealtime() - started}") }
                .onFailure { log("SESSION-CLOSE: graceful failed $closeContext error=${it.javaClass.simpleName}") }
        } else {
            runCatching { RustCoreBridge.nativeStop() }
        }
        if (!keepListening) stopForegroundService()
        runCatching { RustCoreBridge.nativeStopCarWith(connectionAttemptId) }
        proactiveActivation.set(null)
        val retainBluetooth = keepListening || closeTargetRfcommOnly
        if (retainBluetooth) {
            endOldRfcomm?.close?.invoke()
            iap2?.resumeOutboundForWifi()
        } else if (keepIdleIdentity) {
            iap2?.pauseSessions()
            clearEndpointHandoff()
        } else {
            runCatching { iap2?.stop() }
            iap2 = null
            clearEndpointHandoff()
        }
        val ctrlStopped = synchronized(ctrlNetworkLock) {
            val stopped = runCatching { ctrlAdvertiser?.stop() }.isSuccess
            ctrlAdvertiser = null
            stopped
        }
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java)
        sessionNetworkMonitor?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        sessionNetworkMonitor = null
        val request = wifiJoiner
        val provisional = boundNetwork?.let(hotspotHandoff::provisionalRequest)
        closeContext?.let { log("SESSION-CLOSE: wifi_cleanup begin $it") }
        val retainNetwork = request?.release(keepConnected = !CarHotspotPhasePolicy.releaseLease(headUnitProfile.id, stopOrigin) &&
            request !== provisional && cachedHotspotMatchesTarget())
        if (request != null && retainNetwork != null) {
            request.unbindProcess()
            wifiRecoveryLease.retain(request, requestReceiver.orEmpty())
            joinedNetwork = retainNetwork
            log("WIFI-LEASE: CarPlay 暂停/结束，保留已连接车机热点；仅解绑进程，不撤销热点请求")
        } else {
            releaseRetainedWifi()
            request?.let(hotspotHandoff::clear)
            wifiJoiner = null
            joinedSsid = null
            joinedNetwork = null
        }
        val previousNetwork = boundNetwork
        if (previousNetwork != null && cm?.boundNetworkForProcess == previousNetwork)
            runCatching { cm.bindProcessToNetwork(null) }
        fallbackToRemember = null
        iap2?.invalidatePhoneIdentity(if (retainBluetooth) endOldRfcomm else null, retainBluetooth)
        boundNetwork = null
        wifiReceiverMac = null
        sessionReceiverMac = null
        sessionWifiRetryTarget = null
        sessionIdentity = null
        sessionPhoneIdentity = null
        sessionWifiSsid = null
        wifiStationSnapshot = null
        sessionProfile = null
        appContext()?.let { io.github.hypercar.carui.MusicNotificationListener.sync(it) }
        if (releasedWake != null && wifiReconnectMonitor === releasedWake.monitor) {
            releasedWake.signals.signal()
        }
        toyotaCleanup?.let { mediaLog.offer("$it cleanup=complete") }
        if (receiverClose != null) {
            log("$receiverClose cleanup=complete ctrlStopOk=$ctrlStopped keepListener=$keepListening " +
                "rfcommAfter=${iap2?.activeRegistration} wifiRequest=${request != null} retained=${retainNetwork != null}")
            // Only observe the original Network. Releasing a request does not prove Android left the AP.
            if (previousNetwork != null && cm != null) scope.launch(Dispatchers.IO) {
                delay(2_000)
                val visible = runCatching { cm.getNetworkCapabilities(previousNetwork) != null }.getOrNull()
                log("$receiverClose afterMs=2000 oldNetworkVisible=$visible reused=${boundNetwork == previousNetwork}")
            }
        }
    }

    // ---------------------------------------------------------------- WiFi

    /** Learn only from a successful current engine's Network, never from a scan or receiver MAC. */
    private val wifiChannelHistory = WifiChannelHistory()

    private fun preferSuccessfulBmwAp(): Boolean =
        headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id && !headUnitProfile.allowOutboundIap2

    private suspend fun rememberSuccessfulHotspotAp(context: Context, receiver: String, ssid: String,
        network: Network, attempt: Long, engine: Long) {
        fun current() = sessionLive.get() && streaming && connectionAttemptId == attempt &&
            engineCallbacks.current() == engine && sessionSockets?.network == network && boundNetwork == network &&
            (sessionWifiSsid ?: joinedSsid) == ssid
        if (!current()) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        val addresses = cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address.hostAddress }?.toSet().orEmpty()
        if (addresses.isEmpty()) return
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        val visibleSsid = CarWifiPolicy.visibleSsid(info?.ssid)
        if (visibleSsid != null && visibleSsid != ssid) return
        var ap = wifiJoiner?.observedApFor(network) ?: CarWifiApMemory.observed(info?.bssid, info?.frequency)
        if (ap?.frequency == null && preferSuccessfulBmwAp()) {
            val before = wifiNetworks(context)
            if (before.singleOrNull() == network) {
                val station = wifiStationInfo(context)
                if (station != null && CarWifiPolicy.connectedStationSsid(station.ssid, station.supplicantState) == ssid &&
                    KnownCarNetworkPolicy.singleStationNetwork(before) { wifiNetworks(context) } == network) {
                    val observed = CarWifiApMemory.observed(station.bssid, station.frequency)
                    if (observed != null && (ap == null || ap.bssid == observed.bssid)) ap = observed
                }
            }
        }
        fun uniqueAddresses(): Set<String> = addresses - wifiNetworks(context).filter { it != network }.flatMap { other ->
            cm.getLinkProperties(other)?.linkAddresses?.mapNotNull { it.address.hostAddress }.orEmpty()
        }.toSet()
        var shellAddresses: Set<String>? = null
        if (ap?.frequency == null && ShizukuTools.isReady) {
            val unique = uniqueAddresses()
            if (unique.isNotEmpty()) {
                val status = ShizukuTools.exec("timeout 2 cmd wifi status", 3_000)
                val observed = if (status.code == 0) CarWifiApMemory.recordFromStatus(status.out, unique, ssid) else null
                if (observed != null && (ap == null || ap.bssid == observed.bssid)) {
                    ap = observed
                    shellAddresses = unique
                }
            }
        }
        autoConnectChanges.withLock {
            if (!current() || cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address.hostAddress }?.toSet() != addresses ||
                shellAddresses?.let { uniqueAddresses() != it } == true)
                return@withLock
            if (ap != null) {
                SettingsStore.rememberCarHotspotAp(receiver, ssid, ap)
                log("WIFI-AP-MEMORY: 成功会话的 AP 已记住 frequency=${ap.frequency ?: 0}MHz；不记录 AP 地址")
            } else log("WIFI-AP-MEMORY: 本轮未取得可靠 AP 地址，保留原记录")
        }
    }

    private suspend fun ccncStationMac(context: Context, network: Network): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val identity = io.github.hypercar.net.WifiStationIdentity
        fun wifi() = cm.getNetworkCapabilities(network)?.takeIf {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val caps = wifi() ?: return null
        val link = cm.getLinkProperties(network) ?: return null
        val iface = identity.stationInterface(link.interfaceName) ?: return null
        val addresses = link.linkAddresses.map { it.address }.toSet()
        if (addresses.isEmpty()) return null
        val framework = identity.normalize((caps.transportInfo as? android.net.wifi.WifiInfo)?.macAddress)
        val shell = if (framework == null && ShizukuTools.isReady) {
            val result = try {
                ShizukuTools.exec("timeout 1 cat /sys/class/net/$iface/address", 1500)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            identity.normalize(result?.out?.trim())
        } else null
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val current = cm.getLinkProperties(network) ?: return null
        if (wifi() == null || current.interfaceName != iface ||
            current.linkAddresses.map { it.address }.toSet() != addresses) return null
        val mac = framework ?: shell ?: identity.fromLinkLocal(addresses)
        val source = when {
            framework != null -> "WifiInfo"
            shell != null -> "bound_interface"
            mac != null -> "EUI64"
            else -> "device_identity"
        }
        log("HYUNDAI-CCNC: SETUP network=#$network interface=$iface mac_source=$source")
        return mac
    }

    private suspend fun wifiStationMac(context: Context, network: Network): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        io.github.hypercar.net.WifiStationIdentity.normalize(info?.macAddress)?.let { return it }
        if (!ShizukuTools.isReady) return null
        val addresses = cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address.hostAddress }?.toSet().orEmpty()
        if (addresses.isEmpty()) return null
        // exec drains stdout before its process wait, so bound the child itself as well.
        val result = ShizukuTools.exec("timeout 2 cmd wifi status", 3_000)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
            cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address.hostAddress }?.toSet() != addresses) return null
        return io.github.hypercar.net.WifiStationIdentity.fromStatus(result.out, addresses)
    }

    /** Match this paired Bluetooth peer's fresh AP information before asking Wi-Fi to act. */
    private suspend fun matchingPairedCarNetwork(context: Context, endpoint: CarPlayEndpoint, allowShell: Boolean = true): Network? {
        val coordinator = iap2 ?: return null
        val peer = coordinator.activePeerAddress ?: return null
        val paired = coordinator.isSessionActive && SettingsStore.isCarPaired(peer) &&
            (SettingsStore.targetCarMac.isNullOrBlank() || peer.equals(SettingsStore.targetCarMac, true))
        if (!paired || endpoint.proactive || endpoint.ssid.isNullOrBlank()) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val networks = wifiNetworks(context)
        return preferredCarLink(cm, endpoint.ssid, networks.filter { network ->
            val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
            if (!matchesAdvertisedAp(network, endpoint.bluetoothHotspot?.bssid, info)) return@filter false
            val actual = CarWifiPolicy.visibleSsid(info?.ssid)
                ?: if (networks.size == 1) singleNetworkSsid(context, network, allowShell) else null
            io.github.hypercar.net.CarWifiPolicy.samePairedHotspot(paired, !endpoint.proactive, endpoint.ssid, actual)
        })
    }

    private fun matchesAdvertisedAp(network: Network, expected: String?, info: android.net.wifi.WifiInfo?,
                                    request: WifiJoiner? = wifiJoiner): Boolean =
        request?.matchesAdvertisedAp(network, expected, info?.bssid) ?: CarWifiApMemory.matchesAdvertised(expected, info?.bssid)

    private fun bmwCtrlPublicationRouteCurrent(context: Context, advertiser: CarPlayCtrlAdvertiser, network: Network,
                                               ssid: String, receiver: String, expectedBssid: String?): Boolean {
        val losses = wifiLosses
        if (!sessionLive.get() || userDisconnectRequested || ctrlAdvertiser !== advertiser ||
            advertiser.attemptId != losses.attempt || losses.observedNetworkLoss(network) ||
            boundNetwork != network || joinedNetwork != network || joinedSsid != ssid ||
            sessionTargetCar()?.equals(receiver, true) == false ||
            iap2?.activePeerAddress?.equals(receiver, true) == false) return false
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (cm.boundNetworkForProcess != network || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))) return false

        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        val observed = sessionWifiObservation?.takeIf { it.monitor === sessionNetworkMonitor && it.network == network }?.info
        val queriedBssid = CarWifiApMemory.normalize(info?.bssid)
        val monitorBssid = CarWifiApMemory.normalize(observed?.bssid)
        val requestBssid = if (expectedBssid != null && queriedBssid == null && monitorBssid == null)
            wifiJoiner?.let { it.observedApFor(network)?.bssid ?: it.hotspotIdentityFor(network)?.bssid }
        else null
        return KnownCarNetworkPolicy.bmwPublishedApMatches(
            ssid, expectedBssid, CarWifiPolicy.visibleSsid(info?.ssid), queriedBssid, requestBssid,
            monitorSsid = CarWifiPolicy.visibleSsid(observed?.ssid), monitorBssid = monitorBssid,
        )
    }

    private fun currentBluetoothHotspot(attempt: Long): BluetoothHotspot? {
        val (owner, hotspot) = announcedHotspot.get() ?: return null
        return hotspot.takeIf { sessionLive.get() && connectionAttemptId == attempt &&
            it.applies(owner, attempt, iap2?.activePeerAddress, SettingsStore.targetCarMac) }
    }

    private fun hasFreshWifiCredentials(endpoint: CarPlayEndpoint?, attempt: Long): Boolean =
        endpoint != null && endpoint.canRequestHotspot(currentBluetoothHotspot(attempt)) &&
            appContext()?.let { supportsReportedHotspot(it, endpoint) } == true

    private fun captureLostHotspotRetry(context: Context, advertiser: CarPlayCtrlAdvertiser,
                                        network: Network): LostHotspotRetry? {
        val peer = advertiser.verifiedReceiverOn(network) ?: return null
        val request = wifiJoiner?.takeIf { it.ownsBinding(network) && it.ownsLiveRequest(network) } ?: return null
        val credentials = request.hotspotIdentityFor(network)?.takeIf { it.passphrase.isNotEmpty() } ?: return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        val visibleSsid = CarWifiPolicy.visibleSsid(info?.ssid)
        if (visibleSsid != null && visibleSsid != credentials.ssid) return null
        val observedBssid = CarWifiApMemory.normalize(info?.bssid) ?: request.observedApFor(network)?.bssid
        val bssid = BmwWifiRejoin.exactBssid(credentials, observedBssid) ?: return null
        return LostHotspotRetry(network, peer, credentials, bssid)
    }

    private fun matchingLostHotspotRetry(retry: LostHotspotRetry?, lost: CarWifiRequestIdentity?): LostHotspotRetry? {
        if (retry == null || lost == null) return null
        val credentials = retry.credentials
        return retry.takeIf {
            lost.matchesRecoveryRequest(credentials.ssid, credentials.passphrase, credentials.securityType, retry.bssid)
        }
    }

    private suspend fun rejoinLostBmwHotspot(
        context: Context, advertiser: CarPlayCtrlAdvertiser, endpoints: CarHotspotReconnect.EndpointInbox,
        retry: LostHotspotRetry, attempt: Long, carSelection: Long,
    ): Boolean = carWifiRequests.withLock {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withLock false
        val credentials = retry.credentials
        fun current() = sessionLive.get() && !userDisconnectRequested && connectionAttemptId == attempt &&
            projectionTargetEpoch.captureCarSelection() == carSelection && ctrlAdvertiser === advertiser &&
            sessionTargetCar()?.equals(retry.peer, true) != false &&
            iap2?.activePeerAddress?.equals(retry.peer, true) != false && endpoints.canRetryLostHotspot()
        if (!current() || boundNetwork != null || wifiJoiner != null) return@withLock false
        val exactCredentials = CarWifiRequestIdentity(credentials.ssid, credentials.passphrase, credentials.securityType, retry.bssid)
        val joiner = createWifiJoiner(context, exactCredentials, retry.peer) { current() }
        var adopted = false
        try {
            log("CAR-WIFI-RESUME: attempt=$attempt 本轮已核实热点丢失，发起一次精确 AP 重入网")
            val result = withTimeoutOrNull(5_000L) {
                joiner.joinCarHotspotSilently(credentials.ssid, credentials.passphrase,
                    securityType = credentials.securityType, advertisedBssid = retry.bssid,
                    joinWaitMs = 5_000L, credentialsCurrent = ::current)
            }
            val network = (result as? WifiJoiner.JoinResult.Joined)?.network ?: return@withLock false
            adopted = autoConnectChanges.withLock bind@{
                if (!current() || boundNetwork != null || wifiJoiner != null) return@bind false
                val caps = cm.getNetworkCapabilities(network) ?: return@bind false
                val info = caps.transportInfo as? android.net.wifi.WifiInfo
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !joiner.ownsHotspot(network, credentials.ssid, credentials.passphrase) ||
                    !BmwWifiRejoin.acceptsNetwork(retry.network.networkHandle, network.networkHandle, credentials.ssid,
                        retry.bssid, CarWifiPolicy.visibleSsid(info?.ssid), info?.bssid) ||
                    !joiner.bindProcess(network, attempt = attempt)) return@bind false
                wifiJoiner = joiner
                wifiReceiverMac = retry.peer
                joinedSsid = credentials.ssid
                joinedNetwork = network
                boundNetwork = network
                val revision = advertiser.networkProofRevision()
                if (!current() || !joiner.isReady(network)) {
                    clearSessionWifiBinding(context)
                    wifiJoiner = null
                    return@bind false
                }
                advertiser.ensureForNetwork(credentials.ssid, network = network, verifiedRevision = revision,
                    verifiedReceiver = retry.peer, proofStillCurrent = {
                        joiner.ownsHotspot(network, credentials.ssid, credentials.passphrase) &&
                            bmwCtrlPublicationRouteCurrent(context, advertiser, network, credentials.ssid,
                                retry.peer, retry.bssid)
                    })
                if (!current() || !advertiser.hasNetworkProof(network) || !joiner.isReady(network)) {
                    clearSessionWifiBinding(context)
                    wifiJoiner = null
                    return@bind false
                }
                watchSessionNetwork(context, network, exactCredentials)
                connectionDiagnostics.mark(attempt, ConnectionDiagnostics.Stage.WIFI_BOUND)
                log("CAR-WIFI-RESUME: attempt=$attempt 精确 AP 已接入新网络 #$network，等待新的车机邀请")
                true
            }
            adopted
        } finally {
            if (!adopted) joiner.release(keepConnected = false)
        }
    }

    private fun supportsReportedHotspot(context: Context, endpoint: CarPlayEndpoint): Boolean {
        val password = endpoint.passphrase ?: return false
        if (headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID &&
            password.isEmpty() && endpoint.bluetoothHotspot?.bssid == null) return false
        return WifiJoiner.canRequestHotspot(endpoint.ssid, password, endpoint.wifiSecurityType, endpoint.bluetoothHotspot?.bssid) &&
            WifiJoiner.supportedSecurity(context, endpoint.wifiSecurityType, password) != null
    }

    private fun rememberHotspot(attempt: Long, endpoint: CarPlayEndpoint) {
        announcedHotspot.updateAndGet { previous ->
            when {
                !sessionLive.get() || connectionAttemptId != attempt -> previous
                endpoint.bluetoothHotspot != null -> attempt to endpoint.bluetoothHotspot
                endpoint.ssid != null -> null
                else -> previous
            }
        }
    }

    private fun manualObservation(network: Network, stations: Map<Network, android.net.wifi.WifiInfo>) =
        stations[network] ?: sessionWifiObservation?.takeIf { it.monitor === sessionNetworkMonitor && it.network == network }?.info

    private fun matchesManualAp(network: Network, hotspot: BluetoothHotspot, info: android.net.wifi.WifiInfo?,
                                observed: android.net.wifi.WifiInfo?): Boolean =
        BmwManualReconnect.observationsAgree(hotspot, CarWifiPolicy.visibleSsid(info?.ssid), info?.bssid,
            CarWifiPolicy.visibleSsid(observed?.ssid), observed?.bssid) &&
            matchesAdvertisedAp(network, hotspot.bssid, if (CarWifiApMemory.normalize(info?.bssid) != null) info else observed)

    private suspend fun hotspotAssociation(context: Context, hotspot: BluetoothHotspot,
        includeJoining: Boolean = false,
        manualStations: Map<Network, android.net.wifi.WifiInfo>? = null,
        snapshotOnly: Boolean = false,
    ): BluetoothHotspot.Association<Network> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val lincoln = headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID
        // A name alone cannot identify a Lincoln AP. Let the exact current request authenticate it.
        if (lincoln && hotspot.bssid == null) {
            return BluetoothHotspot.Association(false, null)
        }
        val networks = wifiNetworks(context)
        val candidates = networks.mapNotNull { network ->
            val caps = cm?.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val info = caps.transportInfo as? android.net.wifi.WifiInfo
            val observed = manualStations?.let { manualObservation(network, it) }
            if (manualStations != null) {
                if (!matchesManualAp(network, hotspot, info, observed)) return@mapNotNull null
            } else if (!matchesAdvertisedAp(network, hotspot.bssid, info)) return@mapNotNull null
            val name = CarWifiPolicy.visibleSsid(info?.ssid) ?: CarWifiPolicy.visibleSsid(observed?.ssid)
            // At the deadline the request may be losing its delivery. Verify
            // the system station independently. A live callback wins at settle.
            val owned = !snapshotOnly && !lincoln &&
                wifiJoiner?.let { it.ownsLiveRequest(network) && !it.requiresDifferentHotspot(hotspot.ssid) } == true
            network to (name ?: hotspot.ssid.takeIf { owned })
        }.toMap()
        if (hotspot.ssid in candidates.values) {
            val exact = candidates.filterValues { it == hotspot.ssid }.keys
            val match = if (cm == null || lincoln) exact.singleOrNull()
                else preferredCarLink(cm, hotspot.ssid, exact, manualStations.orEmpty())
            return BluetoothHotspot.Association(true, match)
        }
        // Filtering conflicting observations must not turn a second, anonymous
        // Wi-Fi handle into the primary station by elimination.
        if (manualStations != null && networks.size != 1) return BluetoothHotspot.Association(false, null)
        if (lincoln) {
            val candidate = candidates.keys.singleOrNull()
            if (cm != null && candidate != null && candidates[candidate] == null && !includeJoining && !snapshotOnly &&
                wifiNetworks(context).singleOrNull() == candidate) {
                return lincolnSystemHotspotAssociation(context, cm, hotspot, candidate)
            }
            return BluetoothHotspot.Association(false, null)
        }
        val station = wifiStationInfo(context)
        if (!CarWifiApMemory.matchesAdvertised(hotspot.bssid, station?.bssid)) return BluetoothHotspot.Association(false, null)
        val state = station?.supplicantState
        val connectedSsid = CarWifiPolicy.connectedStationSsid(station?.ssid, state)
        if (!includeJoining) {
            val currentSsid = connectedSsid ?: if (!snapshotOnly && state == android.net.wifi.SupplicantState.COMPLETED)
                currentWifiSsid(context) else null
            val match = hotspot.association(candidates, currentSsid)
            if (preferSuccessfulBmwAp() && match.network != null &&
                (networks.singleOrNull() != match.network || wifiNetworks(context).singleOrNull() != match.network))
                return BluetoothHotspot.Association(true, null)
            return match
        }
        val joiningSsid = CarWifiPolicy.joiningStationSsid(station?.ssid, state)
        val shellMatches = connectedSsid == null && joiningSsid == null &&
            (state == null || state == android.net.wifi.SupplicantState.COMPLETED || CarWifiPolicy.isStationJoining(state)) &&
            io.github.hypercar.spike.SpikeShell.isWifiStationJoiningOrConnected(hotspot.ssid)
        return hotspot.association(candidates, connectedSsid, joiningSsid ?: hotspot.ssid.takeIf { shellMatches })
    }

    private suspend fun lincolnSystemHotspotAssociation(context: Context, cm: ConnectivityManager,
        hotspot: BluetoothHotspot, candidate: Network): BluetoothHotspot.Association<Network> {
        val absent = BluetoothHotspot.Association<Network>(false, null)
        fun currentWifi(): Map<Network, String?> = wifiNetworks(context).mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            network to CarWifiPolicy.visibleSsid((caps.transportInfo as? android.net.wifi.WifiInfo)?.ssid)
        }.toMap()
        fun addresses() = cm.getLinkProperties(candidate)?.linkAddresses
            ?.mapNotNull { it.address.hostAddress }?.toSet().orEmpty()
        if (ShizukuTools.isReady) {
            val before = addresses()
            if (before.isNotEmpty() && wifiNetworks(context).singleOrNull() == candidate) {
                val status = ShizukuTools.exec("timeout 2 cmd wifi status", 3_000)
                val ap = if (status.code == 0) CarWifiApMemory.recordFromStatus(status.out, before, hotspot.ssid) else null
                if (ap != null && CarWifiApMemory.matchesAdvertised(hotspot.bssid, ap.bssid) &&
                    wifiNetworks(context).singleOrNull() == candidate && addresses() == before) {
                    val proof = hotspot.associationFromCallback(currentWifi(), candidate, hotspot.ssid)
                    if (proof.associated) {
                        log("WIFI-VERIFY: 林肯系统 Wi-Fi 状态与本轮热点和网络地址一致")
                        return proof
                    }
                }
            }
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
            context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled != true) return absent
        val ssid = kotlinx.coroutines.CompletableDeferred<String?>()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network != candidate || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                val info = caps.transportInfo as? android.net.wifi.WifiInfo
                val visible = CarWifiPolicy.visibleSsid(info?.ssid) ?: return
                if (visible != hotspot.ssid || CarWifiApMemory.matchesAdvertised(hotspot.bssid, info?.bssid))
                    ssid.complete(visible)
            }
            override fun onLost(network: Network) {
                if (network == candidate) ssid.complete(null)
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        if (runCatching { cm.registerNetworkCallback(request, callback) }.isFailure) return absent
        val observed = try {
            kotlinx.coroutines.withTimeoutOrNull(500) { ssid.await() }
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
        if (wifiNetworks(context).singleOrNull() != candidate) return absent
        return hotspot.associationFromCallback(currentWifi(), candidate, observed).also { proof ->
            if (proof.associated) log("WIFI-VERIFY: 林肯系统回调已核对热点 SSID 和 Wi-Fi 网络句柄")
        }
    }

    private suspend fun awaitBluetoothHotspotNetwork(context: Context, endpoint: CarPlayEndpoint, attempt: Long,
        credentialsCurrent: () -> Boolean): BluetoothHotspot.Association<Network> {
        val absent = BluetoothHotspot.Association<Network>(false, null)
        if (endpoint.proactive) return absent
        val hotspot = currentBluetoothHotspot(attempt)?.takeIf { it.ssid == endpoint.ssid } ?: return absent
        if (headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID && !endpoint.canRequestHotspot(hotspot)) return absent
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return absent
        val result = BluetoothHotspot.awaitReadyAssociation(
            isCurrent = { currentBluetoothHotspot(attempt) == hotspot && credentialsCurrent() },
            observe = { hotspotAssociation(context, hotspot) },
            isReady = { network -> CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network)) },
            onPending = {
                log("WIFI-REUSE: attempt=$attempt 已关联车机热点，等待唯一 Wi-Fi 句柄和地址")
            },
        )
        result.network?.let { log("WIFI-REUSE: attempt=$attempt 本轮蓝牙给出的 SSID 与已连接热点一致，使用网络 #$it") }
        if (result.associated && result.network == null)
            log("WIFI-REUSE: attempt=$attempt 等待车机热点地址超时，保留现有热点关联")
        return result
    }

    /** Recheck the live OS link; a remembered handle or a shared SSID alone is insufficient. */
    private suspend fun reusableCarNetwork(context: Context, endpoint: CarPlayEndpoint, explain: Boolean = false,
        matchedAssociation: Network? = null, allowShell: Boolean = true): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lincoln = headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID
        val pairedAssociation = matchedAssociation ?: if (lincoln) null else matchingPairedCarNetwork(context, endpoint, allowShell)
        if (pairedAssociation != null && matchesAdvertisedAp(pairedAssociation, endpoint.bluetoothHotspot?.bssid,
                cm.getNetworkCapabilities(pairedAssociation)?.transportInfo as? android.net.wifi.WifiInfo)) {
            val hasAddress = CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(pairedAssociation))
            if (hasAddress) {
                if (explain) log("WIFI-VERIFY: 本轮已配对蓝牙车机热点信息与当前连接一致，直接复用")
                return pairedAssociation
            }
            return null
        }
        val networks = wifiNetworks(context)
        // Our live request already selected this exact SSID/password. Do not require redacted
        // WifiInfo SSID, or confuse the receiver's deviceIdentifier with its AP BSSID.
        val owned = networks.filter { network ->
            val caps = cm.getNetworkCapabilities(network)
            val ownedRequest = if (lincoln) ownsLincolnHotspotRequest(network, endpoint)
                else wifiJoiner?.ownsHotspot(network, endpoint.ssid, endpoint.passphrase) == true
            val hasAddress = CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))
            ownedRequest && matchesAdvertisedAp(network, endpoint.bluetoothHotspot?.bssid, caps?.transportInfo as? android.net.wifi.WifiInfo) &&
                io.github.hypercar.net.CarWifiPolicy.canReuse(caps, verifiedRequest = true) &&
                io.github.hypercar.net.CarNetworkReuse.accepts(endpoint.ssid, null, endpoint.fromInvite,
                    io.github.hypercar.net.CarNetworkReuse.Evidence(null, null, hasAddress, false, false, ownedRequest))
        }
        if (owned.size == 1) {
            if (explain) log("WIFI-VERIFY: live_request=true credentials_match=true；复用本轮已取得的局域网")
            return owned.single()
        }
        if (lincoln) return null
        val verifiedRoute = if (!endpoint.requiresBoundAirplayRoute || endpoint.verifiedAirplayNetworkHandle != null)
            verifyBoundAirplayEndpoint(context, endpoint, boundNetwork) else null
        val peers = (verifiedRoute?.ipAddresses.orEmpty() + listOfNotNull(verifiedRoute?.gateway)).mapNotNull {
            runCatching { android.net.InetAddresses.parseNumericAddress(it.substringBefore('%')) }.getOrNull()
        }
        val actualPeerIdentity = iap2?.activePeerAddress?.let { io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(it) }
            .orEmpty().lowercase()
        val desktopPeer = actualPeerIdentity.contains("winplay") || actualPeerIdentity.contains("diplay")
        val eligible = networks.filter { network ->
            val caps = cm.getNetworkCapabilities(network)
            val lp = cm.getLinkProperties(network)
            val info = caps?.transportInfo as? android.net.wifi.WifiInfo
            if (!matchesAdvertisedAp(network, endpoint.bluetoothHotspot?.bssid, info)) return@filter false
            val ssid = CarWifiPolicy.visibleSsid(info?.ssid)
                ?: if (networks.size == 1) singleNetworkSsid(context, network, allowShell) else null
            val hasAddress = CarWifiPolicy.hasUsableAddress(lp)
            val route = lp?.routes?.any { r -> r.destination.prefixLength > 0 && peers.any { r.destination.contains(it) } } == true
            val pinnedSame = network == joinedNetwork && !joinedSsid.isNullOrBlank() && joinedSsid == endpoint.ssid
            val safe = io.github.hypercar.net.CarWifiPolicy.canReuse(caps, verifiedRequest = pinnedSame)
            val identity = io.github.hypercar.net.CarWifiPolicy.canReuseDesktop(desktopPeer, endpoint.ssid, ssid, hasAddress,
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) ||
                io.github.hypercar.net.CarNetworkReuse.accepts(endpoint.ssid, null, endpoint.fromInvite,
                    io.github.hypercar.net.CarNetworkReuse.Evidence(ssid, null,
                        hasAddress, route, network == boundNetwork || network == joinedNetwork))
            if (explain) {
                val actual = io.github.hypercar.net.CarNetworkReuse.mac(info?.bssid)
                log("WIFI-VERIFY: safe=$safe identity=$identity ssid_match=${!endpoint.ssid.isNullOrBlank() && endpoint.ssid == ssid} " +
                    "receiver_id_is_ap=false bssid_known=${actual != null} " +
                    "address=$hasAddress route_to_peer=$route ipv6=${lp?.linkAddresses?.any { it.address is java.net.Inet6Address } == true} " +
                    "internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true} " +
                    "validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true}")
            }
            safe && identity
        }
        if (explain) log("WIFI-VERIFY: wifi_candidates=${networks.size} verified_candidates=${eligible.size}; association alone is not a usable network")
        return eligible.firstOrNull { it == boundNetwork } ?:
            if (endpoint.ssid.isNullOrBlank() || desktopPeer) eligible.singleOrNull() else preferredCarLink(cm, endpoint.ssid, eligible)
    }

    private data class CarWifiJoinOutcome(
        val network: Network?,
        val failure: String? = null,
        val waitStage: String? = null,
        val preservedRequest: Boolean = false,
        val saeSubmitted: Boolean = false,
    ) {
        val awaitingRedeliveryCheck: Boolean get() = waitStage == "redelivery_pending"
        val transitionCtrlPending: Boolean get() = waitStage == "transition_ctrl_pending"
        val transitionChanged: Boolean get() = waitStage == "transition_changed"

        fun failureMessage(prefix: String, fallback: String): String =
            failure ?: "$prefix：$fallback"
    }

    private suspend fun joinAndBind(context: Context, endpoint: CarPlayEndpoint, invitation: CtrlInvitation<Network>? = null,
        endpoints: CarHotspotReconnect.EndpointInbox? = null,
        replaceAssociation: Boolean = false,
        lockedRecoveryAttempt: Long? = null,
        afterCachedJoin: Boolean = false,
        pairedManualBmw: Boolean = false,
        reuseOnly: Boolean = false,
        manualStations: Map<Network, android.net.wifi.WifiInfo> = emptyMap(),
        latestDeviceIdentifier: () -> String? = { endpoint.deviceIdentifier }): CarWifiJoinOutcome {
        val attempt = connectionAttemptId
        var failure: String? = null
        var waitStage: String? = null
        var saeSubmitted = false
        val handoff = RawKeyHandoff<WifiJoiner, Network>()
        carWifiRequests.lock()
        val result = try {
            val network = joinAndBindLocked(context, endpoint, invitation, endpoints, replaceAssociation,
                latestDeviceIdentifier, attempt, lockedRecoveryAttempt, afterCachedJoin, pairedManualBmw, reuseOnly, manualStations,
                handoff, reportWait = { waitStage = it }, reportFailure = { failure = it }, onSaeSubmitted = { saeSubmitted = true })
            CarWifiJoinOutcome(network, failure, waitStage, preservedRequest = handoff.preservedRequest, saeSubmitted = saeSubmitted)
        } finally {
            // A rejected binding may have the same handle as the retained request.
            if (rawReplacement === handoff) rawReplacement = null
            try { handoff.discard { it.releaseWithoutUnbinding() } }
            finally { carWifiRequests.unlock() }
        }
        val network = result.network
        if (network != null) vpnBindPause.get()?.takeIf { it.attempt == attempt }?.let { vpnBindPause.compareAndSet(it, null) }
        // Resolve before opening the control TCP socket; optional shell metadata must not
        // delay the first SETUP on an already accepted receiver connection.
        val ccnc = headUnitProfile.id == HeadUnitProfiles.HYUNDAI_CCNC_ID
        if (network != null && (ccnc || headUnitProfile.protocolProfileId == "bmw_id85") &&
            wifiStationSnapshot?.let { it.first == attempt && it.second == network } != true) {
            val mac = try { if (ccnc) ccncStationMac(context, network) else wifiStationMac(context, network) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                log("SESSION-IDENTITY: Wi-Fi 地址未取得，沿用设备身份：${error.javaClass.simpleName}")
                null
            }
            autoConnectChanges.lock()
            try {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!sessionLive.get() || connectionAttemptId != attempt || boundNetwork != network)
                    throw CancellationException("旧网络身份结果已失效")
                wifiStationSnapshot = mac?.let { Triple(attempt, network, it) }
                if (headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id) {
                    ctrlDiscoveryTrace.enqueue("BMW-IDENTITY: attempt=$attempt stage=wifi_station " +
                        "network=#$network stationMac=${mac ?: "-"} elapsedMs=${SystemClock.elapsedRealtime()}")
                }
            } finally { autoConnectChanges.unlock() }
        }
        return result
    }

    /** A ctrl invitation already has a network. Revalidate that binding without starting a join. */
    private fun reuseInvitationNetwork(context: Context, cm: ConnectivityManager, endpoint: CarPlayEndpoint,
        selected: CtrlInvitation<Network>, endpoints: CarHotspotReconnect.EndpointInbox, attempt: Long,
        reportFailure: (String) -> Unit): Network? {
        fun reject(reason: CarWifiFailure): Network? {
            log("WIFI-REUSE: invitation attempt=$attempt phase=${reason.code}")
            reportFailure(reason.message)
            return null
        }
        val invite = ctrlAdvertiser?.let { usableCtrlInvitation(it, selected) } ?: return null
        val network = boundNetwork ?: return reject(CarWifiFailure.UNVERIFIED_NETWORK)
        val caps = cm.getNetworkCapabilities(network) ?: return reject(CarWifiFailure.CAPABILITIES_UNAVAILABLE)
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return reject(CarWifiFailure.NOT_WIFI)
        }
        val link = cm.getLinkProperties(network) ?: return reject(CarWifiFailure.NO_USABLE_ADDRESS)
        val peer = runCatching { android.net.InetAddresses.parseNumericAddress(invite.host.substringBefore('%')) }
            .getOrNull() ?: return reject(CarWifiFailure.NO_INVITATION_ROUTE)
        val boundSsid = joinedSsid.takeIf { joinedNetwork == network }
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        if (!matchesAdvertisedAp(network, endpoint.bluetoothHotspot?.bssid, info)) return reject(CarWifiFailure.AP_MISMATCH)
        val ssid = CarWifiPolicy.visibleSsid(info?.ssid)
        val failure = CarWifiPolicy.invitationNetworkFailure(
            knownCar = boundSsid != null || (wifiReceiverMac != null && knownWifiReceiver(ssid).equals(wifiReceiverMac, true)),
            sameNetwork = invite.isOn(network), peerMatches = invite.host in endpoint.ipAddresses,
            announcedSsid = endpoint.ssid, currentSsid = ssid, boundSsid = boundSsid,
            hasAddress = CarWifiPolicy.hasUsableAddress(link),
            routeToPeer = link.routes.any { it.destination.prefixLength > 0 && it.destination.contains(peer) })
        if (failure != null) return reject(failure)
        val bindFailure = try {
            if (cm.boundNetworkForProcess == network || cm.bindProcessToNetwork(network)) null
            else CarWifiFailure.BIND_REFUSED
        } catch (error: RuntimeException) {
            log("WIFI-REUSE: invitation attempt=$attempt bind exception=${error.javaClass.simpleName}")
            CarWifiFailure.BIND_EXCEPTION
        }
        if (bindFailure != null) {
            pendingExtraWifiWake?.takeIf { it.wake.network == network }?.let(::releaseExtraWifiWake)
            return reject(bindFailure)
        }
        endpoints.whenCredentialsDrained {
            hotspotHandoff.confirm(network)
            unverifiedInvitationNetwork = null
            network
        } ?: return null
        commitExtraWifiWakeOnBind(context, attempt, network, wifiReceiverMac ?: knownWifiReceiver(boundSsid ?: ssid),
            verifiedHandoff = true)
        log("WIFI-REUSE: 已核实邀请来源，沿用车机网络 #$network")
        return network
    }

    private fun ownsLincolnHotspotRequest(network: Network, endpoint: CarPlayEndpoint,
                                          owner: WifiJoiner? = wifiJoiner): Boolean {
        val peer = endpoint.bluetoothHotspot?.peer ?: return false
        val request = owner ?: return false
        return request.wasStartedFor(connectionAttemptId, peer) && request.ownsLiveRequest(network) &&
            request.hotspotIdentityFor(network)?.matchesRequest(endpoint.ssid, endpoint.passphrase,
                endpoint.wifiSecurityType) == true
    }

    private fun manualCtrlPending(advertiser: CarPlayCtrlAdvertiser, endpoint: CarPlayEndpoint): Boolean {
        val network = boundNetwork ?: return false
        val peer = endpoint.bluetoothHotspot?.peer ?: return false
        return ctrlAdvertiser === advertiser && joinedNetwork == network && joinedSsid == endpoint.ssid &&
            advertiser.awaitingPublicationOn(network, peer)
    }

    /** Called under autoConnectChanges only after publishing the replacement owner. */
    private fun retireReplacedWifi(previous: WifiJoiner) {
        hotspotHandoff.clear(previous)
        previous.releaseWithoutUnbinding()
        if (wifiRecoveryLease.isRetained(previous)) releaseRetainedWifi()
    }

    // A failed candidate must not turn a newly delivered lease into a session
    // failure. Return it to the existing discovery loop for an independent
    // address, receiver and AP check. Do not reuse the failed report's hints.
    private fun recheckRedeliveredWifi(
        context: Context, owner: WifiJoiner, previous: Network, delivery: WifiRequestAssociation.Delivery?,
    ): Boolean {
        val network = owner.currentNetwork ?: return false
        val next = owner.deliveryOf(network) ?: return false
        if (next == delivery || next.attempt != connectionAttemptId || wifiJoiner !== owner || boundNetwork != previous)
            return false
        val ssid = owner.hotspotIdentityFor(network)?.ssid ?: return false
        val receiver = hotspotHandoff.boundReceiver ?: wifiReceiverMac ?: knownWifiReceiver(ssid)
        if (owner.deliveryOf(network) != next) return false
        hotspotHandoff.clear(owner)
        clearSessionWifiBinding(context, unbind = false)
        joinedNetwork = network
        joinedSsid = ssid
        wifiReceiverMac = receiver
        PairingEvidence.receiverKey(receiver)?.let { wifiRecoveryLease.retain(owner, it) }
        if (network == previous) wifiLosses.redelivered(network) {
            wifiJoiner === owner && owner.deliveryOf(network) == next
        }
        log("WIFI-JOIN: attempt=$connectionAttemptId raw_wpa_key previous=redelivered action=recheck")
        return true
    }

    private suspend fun joinAndBindLocked(context: Context, endpoint: CarPlayEndpoint,
        invitation: CtrlInvitation<Network>?, endpoints: CarHotspotReconnect.EndpointInbox?,
        replaceAssociation: Boolean, latestDeviceIdentifier: () -> String?, attempt: Long, lockedRecoveryAttempt: Long?,
        afterCachedJoin: Boolean, pairedManualBmw: Boolean, reuseOnly: Boolean,
        manualStations: Map<Network, android.net.wifi.WifiInfo>,
        handoff: RawKeyHandoff<WifiJoiner, Network>,
        reportWait: (String) -> Unit, reportFailure: (String) -> Unit, onSaeSubmitted: () -> Unit): Network? {
        if (!endpoint.sourceIsCurrent) return null
        val retryTarget = sessionWifiRetryTarget
        fun ensureCurrent() {
            if (!sessionLive.get() || connectionAttemptId != attempt || !cachedHotspotMatchesTarget())
                throw CancellationException("旧车机入网结果已失效")
        }
        val selectionAtJoin = projectionTargetEpoch.captureCarSelection()
        var vpnHint = false
        fun reportBindingFailure(failure: CarWifiFailure) {
            reportFailure(if (vpnHint && failure == CarWifiFailure.BIND_REFUSED) WifiBindRecovery.VPN_HINT else failure.message)
            if (pairedManualBmw || failure == CarWifiFailure.CAPABILITIES_UNAVAILABLE)
                BmwManualReconnect.bindingWaitStage(failure)?.let(reportWait)
        }
        fun requestHotspot(): BluetoothHotspot? {
            if (lockedRecoveryAttempt == null) return currentBluetoothHotspot(attempt)
            // The SSID was verified when this report entered the inbox. Later reports
            // cannot replace it for this request, but the connection owner must still match.
            return endpoint.bluetoothHotspot?.takeIf {
                sessionLive.get() && connectionAttemptId == attempt &&
                    it.applies(lockedRecoveryAttempt, attempt, iap2?.activePeerAddress, sessionTargetCar())
            }
        }
        val rawKey = endpoint.passphrase?.let(RawWpaKey::matches) == true
        var transitionRequest: WifiJoiner? = null
        fun credentialsSuperseded(): Boolean = if (!endpoint.sourceIsCurrent ||
            rawKey && (userDisconnectRequested || pendingPause.get()?.attempt == attempt ||
                selectionAtJoin != projectionTargetEpoch.captureCarSelection())) true
            else if (lockedRecoveryAttempt != null) !endpoint.canRequestHotspot(requestHotspot())
            else endpoints?.credentialsChanged { next ->
                val confirmsSae = CarWifiJoinPolicy.confirmsSae(endpoint.wifiSecurityType, next.wifiSecurityType,
                    transitionRequest?.transitionSaeSubmitted == true)
                endpoint.matchesHotspotRequest(next, associated = confirmsSae)
            } == true
        fun invitationPending(advertiser: CarPlayCtrlAdvertiser): Boolean {
            val network = boundNetwork ?: return false
            if (ctrlAdvertiser !== advertiser || joinedSsid != endpoint.ssid || !advertiser.hasNetworkProof(network)) return false
            if (!pairedManualBmw) return advertiser.blocksAvailabilityOn(network)
            return manualCtrlPending(advertiser, endpoint) || advertiser.observedInvitation()?.isOn(network) == true
        }
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lincoln = headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID
        fun matchesCurrentAp(network: Network, caps: NetworkCapabilities? = cm.getNetworkCapabilities(network)): Boolean {
            val info = caps?.transportInfo as? android.net.wifi.WifiInfo
            if (reuseOnly) return matchesManualAp(network, endpoint.bluetoothHotspot ?: return false,
                info, manualObservation(network, manualStations))
            val apOwner = handoff.apOwner(wifiJoiner, network, WifiJoiner::ownsLiveRequest)
            if (!matchesAdvertisedAp(network, endpoint.bluetoothHotspot?.bssid, info, apOwner)) return false
            val visible = CarWifiPolicy.visibleSsid(info?.ssid)
            return (!lincoln && !preferSuccessfulBmwAp()) || endpoint.ssid == null ||
                visible == null || visible == endpoint.ssid
        }
        fun verifiedLincolnNetwork(network: Network, observedNetwork: Network?): Boolean {
            val hotspot = requestHotspot() ?: return false
            if (!endpoint.canRequestHotspot(hotspot) || credentialsSuperseded()) return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
            val info = caps.transportInfo as? android.net.wifi.WifiInfo
            return hotspot.canBindVerifiedNetwork(network, wifiNetworks(context),
                CarWifiPolicy.visibleSsid(info?.ssid), observedNetwork,
                ownsLincolnHotspotRequest(network, endpoint, handoff.candidate ?: wifiJoiner))
        }
        val bindDeadline = SystemClock.uptimeMillis() + WifiJoiner.SPECIFIER_WAIT_MS
        var replacingExpired = false
        // Serialize the two short waits with onLost cleanup. No delay on a successful bind.
        suspend fun recoverBind(network: Network, failure: CarWifiFailure, deadline: Long,
                                matching: Network?, token: WifiRequestAssociation.Delivery?,
                                retry: () -> CarWifiFailure?): WifiBindRecovery.Result {
            val request = handoff.candidate ?: wifiJoiner
            val trace = "WIFI-BIND: attempt=$attempt handle=${network.networkHandle} phase=recheck " +
                "owner_attempt=${token?.attempt} delivery=${token?.sequence} request_network=${request?.currentNetwork}"
            fun current(): Boolean {
                ensureCurrent()
                return (if (handoff.candidate != null) handoff.current(wifiJoiner, boundNetwork)
                    else wifiJoiner === request) && !credentialsSuperseded() &&
                    request?.currentNetwork?.let { it != network } != true &&
                    ctrlAdvertiser?.let(::invitationPending) != true
            }
            fun inspect() = WifiBindRecovery.inspect(cm, network, endpoint.ssid, request?.ownsLiveRequest(network) == true,
                { caps -> matchesCurrentAp(network, caps) && (!lincoln || verifiedLincolnNetwork(network, matching)) }
            ) { log("$trace $it") }
            val vpn = if (failure == CarWifiFailure.BIND_REFUSED) WifiBindRecovery.defaultVpn(cm) else null
            val evidence = WifiBindRecovery.VpnEvidence(vpn)
            val result = WifiBindRecovery.recover(failure, deadline, SystemClock::uptimeMillis,
                current = ::current, inspect = ::inspect,
                bind = {
                    if (request?.deliveryOf(network) != token) CarWifiFailure.UNVERIFIED_NETWORK
                    else retry().also {
                        if (vpn != null && it == CarWifiFailure.BIND_REFUSED) evidence.observe(WifiBindRecovery.defaultVpn(cm))
                        log("$trace retry=${it?.code ?: "ok"}")
                    }
                })
            if (result == WifiBindRecovery.Result.REPEATED_REFUSAL && vpn != null && current() &&
                evidence.suspected(result, inspect(), WifiBindRecovery.defaultVpn(cm)) &&
                request?.deliveryOf(network) == token && selectionAtJoin == projectionTargetEpoch.captureCarSelection() &&
                SystemClock.uptimeMillis() < deadline && current()) {
                val hotspot = endpoint.bluetoothHotspot
                val pause = VpnBindPause(attempt, selectionAtJoin, headUnitProfile.id, vpn, network.networkHandle,
                    hotspot?.peer ?: sessionTargetCar() ?: iap2?.activePeerAddress, endpoint.ssid, hotspot?.bssid,
                    SystemClock.elapsedRealtime())
                val previous = vpnBindPause.get()
                if (current() && vpnBindPause.compareAndSet(previous, pause)) vpnHint = true
            }
            log("$trace result=$result default_vpn=${vpn ?: "-"} vpn_suspected=$vpnHint " +
                "remaining_ms=${(deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)}")
            return result
        }
        if (endpoint.fromInvite) {
            if (invitation == null || endpoints == null) return null
            autoConnectChanges.lock()
            try {
                ensureCurrent()
                return reuseInvitationNetwork(context, cm, endpoint, invitation, endpoints, attempt, reportFailure)
            } finally { autoConnectChanges.unlock() }
        }
        val joinJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        val rawBinding = if (!rawKey) null else RawKeyBinding<Network>(
            { cm.boundNetworkForProcess }, { cm.bindProcessToNetwork(it) }
        ) { log("WIFI-BIND: attempt=$attempt phase=raw_key_rollback result=$it") }
        fun awaitRecheck() {
            reportWait("redelivery_pending")
            endpoints?.signalStateChanged()
        }
        fun acceptRawBinding(requireHotspot: Boolean, ownsDelivery: () -> Boolean, publish: () -> Unit): Boolean {
            if (requireHotspot && ctrlAdvertiser?.let(::invitationPending) == true) return false
            return synchronized(iap2EndpointChanges) {
                if (joinJob?.isActive == false || !sessionLive.get() || connectionAttemptId != attempt ||
                    userDisconnectRequested || selectionAtJoin != projectionTargetEpoch.captureCarSelection() ||
                    credentialsSuperseded() || requireHotspot && !endpoint.canRequestHotspot(requestHotspot()) ||
                    !ownsDelivery()) false
                else endpoint.whileSourceCurrent(publish)
            }
        }
        val retainedPeer = PairingEvidence.receiverKey(endpoint.bluetoothHotspot?.peer)
        val retained = if (retainedPeer != null && lockedRecoveryAttempt == null && !replaceAssociation && preferSuccessfulBmwAp()) {
            autoConnectChanges.withLock {
                val request = wifiJoiner ?: return@withLock null
                val deadline = wifiRecoveryLease.addressDeadline(request, retainedPeer) ?: return@withLock null
                val network = request.currentNetwork ?: return@withLock null
                if (!endpoint.canRequestHotspot(requestHotspot()) ||
                    !matchesCurrentAp(network) ||
                    request.hotspotIdentityFor(network)?.matchesRequest(endpoint.ssid, endpoint.passphrase, endpoint.wifiSecurityType) != true)
                    return@withLock null
                Triple(request, network, deadline)
            }
        } else null
        val retainedNetwork = retained?.let { (request, network, deadline) ->
            // A shared cache request already has an owner. Leave address progress to the
            // discovery listener instead of blocking that listener for a second wait.
            if (reuseOnly && !request.isReady(network)) {
                reportWait("address_pending")
                return null
            }
            VerifiedWifiWait.awaitRetained(deadline, SystemClock::uptimeMillis, current = {
                sessionLive.get() && connectionAttemptId == attempt && wifiJoiner === request && boundNetwork == null &&
                    request.ownsLiveRequest(network) && endpoint.canRequestHotspot(requestHotspot()) && !credentialsSuperseded()
            }) { network.takeIf(request::isReady) } ?: run {
                reportWait("address_pending")
                return null
            }
        }
        val bluetoothAssociation = if (retainedNetwork == null && lockedRecoveryAttempt == null && !replaceAssociation) {
            if (reuseOnly) requestHotspot()?.takeIf { endpoint.canRequestHotspot(it) }?.let {
                hotspotAssociation(context, it, manualStations = manualStations)
            }
            else awaitBluetoothHotspotNetwork(context, endpoint, attempt) { !credentialsSuperseded() }
        } else null
        val matchingAssociation = if (lockedRecoveryAttempt == null) {
            retainedNetwork ?: bluetoothAssociation?.network ?:
                (if (lincoln || reuseOnly) null else matchingPairedCarNetwork(context, endpoint))
        } else null
        var reuse = if (reuseOnly) matchingAssociation else if (lockedRecoveryAttempt == null)
            reusableCarNetwork(context, endpoint, matchedAssociation = matchingAssociation) else null
        var protectedSameAssociation = if (lincoln) {
            matchingAssociation?.let { verifiedLincolnNetwork(it, it) }
                ?: (bluetoothAssociation?.associated == true)
        } else matchingAssociation != null || bluetoothAssociation?.associated == true
        val replacingCredentials: Boolean
        val credentials = endpoint.hotspotIdentity()
        // Both the capture and the failure handler run under autoConnectChanges.
        // A new onAvailable may reuse a handle while the candidate is scanning.
        fun rawRejectionHandler(): (() -> Unit)? {
            if (!rawKey || reuseOnly || replacingExpired) return null
            val owner = wifiJoiner
            val ownsRoute = rawBindingOwner(attempt, ::awaitRecheck)
            val network = boundNetwork
            if (network == null) {
                // Another report can arrive before discovery verifies the retained
                // delivery. It is still ineligible for ctrl or failure suppression.
                if (owner == null || !wifiRecoveryLease.isRetained(owner)) return null
                return {
                    if (ownsRoute() && !credentialsSuperseded() && wifiRecoveryLease.isRetained(owner) &&
                        owner.currentNetwork?.let(owner::deliveryOf)?.attempt == attempt) {
                        if (handoff.submitted) endpoints?.consumeFailedRawRepeats(endpoint)
                        awaitRecheck()
                    }
                }
            }
            val delivery = owner?.deliveryOf(network)
            val recheckCtrl = if (headUnitProfile.usesBmwCtrlRecovery && endpoints != null && lockedRecoveryAttempt == null)
                cachedBmwCtrlRecheck(context, attempt, endpoint, endpoints) else null
            fun recheck() {
                try { recheckCtrl?.invoke() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: RuntimeException) {
                    log("BMW-RESUME: attempt=$attempt stage=raw_key_failed recheck=${error.javaClass.simpleName}")
                }
            }
            return {
                var ownsProcess = false
                handoff.rejectReplacement(owner, network,
                    current = { ownsRoute() && sessionLive.get() && connectionAttemptId == attempt &&
                        joinJob?.isActive != false && !credentialsSuperseded() },
                    live = {
                        try {
                            // isReady verifies both capabilities and a usable address.
                            // A system-associated network has no specifier callback.
                            val ready = if (owner == null)
                                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                                    CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(network))
                            else delivery != null && owner.isReady(network)
                            ownsProcess = cm.boundNetworkForProcess == network
                            // Known-network discovery can bind a redelivery directly
                            // through cm. The session owner, actual route and exact
                            // live delivery are authoritative in that case.
                            ready && ownsProcess && !wifiLosses.observedNetworkLoss(network) &&
                                (owner == null || owner.deliveryOf(network) == delivery)
                        } catch (error: RuntimeException) {
                            ownsProcess = false
                            log("WIFI-JOIN: attempt=$attempt previous_check=${error.javaClass.simpleName}")
                            false
                        }
                    },
                    retire = {
                        // Release only the captured callback generation. The process may
                        // already be on a different route after a failed rollback.
                        val retired = when {
                            owner == null -> true
                            delivery == null -> owner.retireIfUndelivered()
                            else -> owner.releaseExpired(delivery, unbind = false)
                        }
                        if (retired && ownsRoute()) {
                            wifiJoiner = null
                            owner?.let(hotspotHandoff::clear)
                            if (owner != null && wifiRecoveryLease.isRetained(owner)) releaseRetainedWifi()
                            clearSessionWifiBinding(context, unbind = ownsProcess)
                        } else if (!retired && owner != null && ownsRoute() &&
                            recheckRedeliveredWifi(context, owner, network, delivery)) {
                            if (handoff.submitted) endpoints?.consumeFailedRawRepeats(endpoint)
                            awaitRecheck()
                        }
                        log("WIFI-JOIN: attempt=$attempt raw_wpa_key previous_invalid=true retired=$retired")
                    },
                    remember = {
                        endpoints?.rememberFailedRawJoin(endpoint, owner, network.networkHandle, delivery)
                        endpoints?.consumeFailedRawRepeats(endpoint)
                    },
                    recheckCtrl = if (recheckCtrl == null) null else ::recheck)
            }
        }
        val rejectReplacement: (() -> Unit)?
        var associationPendingAfterScan = false
        var invitationPendingAfterScan = false
        var submittedBeforeInvitation = false
        val joiner: WifiJoiner
        val transitionInbox: CarHotspotReconnect.EndpointInbox?
        fun ownsJoin(request: WifiJoiner): Boolean = if (handoff.candidate === request)
            handoff.current(wifiJoiner, boundNetwork) && sessionLive.get() && connectionAttemptId == attempt
        else wifiJoiner === request
        autoConnectChanges.lock()
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            ensureCurrent()
            if (credentialsSuperseded()) return null
            val offered = endpoint.canRequestHotspot(requestHotspot())
            val freshCredentials = offered && supportsReportedHotspot(context, endpoint)
            val requestBlock = if (freshCredentials) SpecifierPermissions.degradeBlockReason(context) else null
            val canReplaceRequest = freshCredentials && requestBlock == null
            val liveRequest = wifiJoiner
            replacingCredentials = replaceAssociation || (freshCredentials || rawKey && offered) && liveRequest != null &&
                (liveRequest.hotspotIdentity?.let { identity ->
                    val confirmsSae = CarWifiJoinPolicy.confirmsSae(identity.securityType, endpoint.wifiSecurityType,
                        !headUnitProfile.usesBmwCtrlRecovery && liveRequest.transitionSaeSubmitted &&
                            liveRequest.currentNetwork?.let(liveRequest::deliveryOf)?.attempt == attempt)
                    !identity.matchesRequest(endpoint.ssid, endpoint.passphrase, endpoint.wifiSecurityType, associated = confirmsSae)
                } == true ||
                    lincoln && endpoint.bluetoothHotspot?.peer?.let { !liveRequest.wasStartedFor(attempt, it) } == true ||
                    liveRequest.currentNetwork?.let { !matchesCurrentAp(it) } == true)
            if (rawKey && offered && !freshCredentials) {
                log("WIFI-JOIN: attempt=$attempt phase=preflight result=raw_wpa_key_unsupported")
                reportFailure("系统不支持车机的 WPA2 原始密钥，保留现有连接")
                if (replacingCredentials || reuse == null && !protectedSameAssociation) rawRejectionHandler()?.invoke()
                return null
            }
            if (reuseOnly && (!freshCredentials || replacingCredentials || endpoints?.canResumeCredentials(endpoint) != true)) {
                reportWait("cache_not_ready")
                return null
            }
            if (replacingCredentials && !canReplaceRequest) {
                requestBlock?.let(reportFailure)
                rawRejectionHandler()?.invoke()
                return null
            }
            liveRequest?.let { request ->
                val association = request.currentNetwork
                if (association != null && request.ownsLiveRequest(association)) {
                    val confirmedSame = association == matchingAssociation
                    val sameHotspot = if (lincoln) verifiedLincolnNetwork(association, matchingAssociation)
                        else confirmedSame || !request.requiresDifferentHotspot(endpoint.ssid)
                    if (!replacingCredentials && matchesCurrentAp(association) &&
                        sameHotspot) {
                        protectedSameAssociation = true
                        // All live requests are protected, not only those parked after a stop.
                        // Missing credentials/capabilities are not evidence of a different AP.
                        if (!request.isReady(association)) {
                            reportWait("address_pending")
                            return null
                        }
                        val peer = PairingEvidence.receiverKey(currentBluetoothHotspot(attempt)?.peer) ?: wifiReceiverKey()
                        if (!adoptRetainedWifi(association, peer, confirmedSame)) return null
                        reuse = association
                    } else {
                        // Do not dismantle a working association when a new join cannot start.
                        if (reuseOnly) {
                            reportWait("address_pending")
                            return null
                        }
                        if (!canReplaceRequest) {
                            rawRejectionHandler()?.invoke()
                            return null
                        }
                        if (rawKey) {
                            reuse = null
                            protectedSameAssociation = false
                            return@let
                        }
                        if (replacingCredentials) {
                            sessionNetworkMonitor?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                            sessionNetworkMonitor = null
                        }
                        request.release(keepConnected = false)
                        releaseRetainedWifi()
                        if (wifiJoiner === request) wifiJoiner = null
                        hotspotHandoff.clear(request)
                    }
                }
            }
            if (replacingCredentials) {
                reuse = null
                protectedSameAssociation = false
                log(if (rawKey) "WIFI-JOIN: attempt=$attempt raw_wpa_key replacement=pending"
                    else "WIFI: 现场热点凭据变化，停用旧请求并重新入网")
            }
            val reuseFailure = reuse?.let { candidate ->
                try {
                    val caps = cm.getNetworkCapabilities(candidate)
                    when {
                        caps == null -> CarWifiFailure.CAPABILITIES_UNAVAILABLE
                        !matchesCurrentAp(candidate, caps) -> CarWifiFailure.AP_MISMATCH
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> CarWifiFailure.NOT_WIFI
                        !CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(candidate)) -> CarWifiFailure.NO_USABLE_ADDRESS
                        else -> null
                    }
                } catch (error: RuntimeException) {
                    log("WIFI-BIND: attempt=$attempt handle=${candidate.networkHandle} phase=verify exception=${error.javaClass.simpleName}")
                    CarWifiFailure.CHECK_EXCEPTION
                }
            }
            if (reuse != null && reuseFailure != null) {
                log("WIFI-BIND: attempt=$attempt handle=${reuse.networkHandle} source=reused_network phase=verify result=${reuseFailure.code}")
            }
            if (reuse != null && reuseFailure == null) {
                // Keep a specifier request owning this network alive; retire callbacks for other links.
                val unrelated = wifiJoiner?.ownsBinding(reuse) == false && wifiJoiner?.ownsLiveRequest(reuse) == false
                if (unrelated && !rawKey) {
                    if (wifiJoiner?.release() != null) return null
                    wifiJoiner?.let(hotspotHandoff::clear)
                    wifiJoiner = null
                }
                val bindTrace = "WIFI-BIND: attempt=$attempt handle=${reuse.networkHandle} source=reused_network"
                if (lincoln && !verifiedLincolnNetwork(reuse, matchingAssociation)) {
                    log("$bindTrace phase=verify result=receiver_proof_missing")
                    reportFailure(CarWifiFailure.UNVERIFIED_NETWORK.message)
                    return null
                }
                log("$bindTrace phase=verify result=ok")
                val delivery = liveRequest?.deliveryOf(reuse)
                fun applyReuse(): CarWifiFailure? = try {
                    when {
                        cm.boundNetworkForProcess == reuse -> { log("$bindTrace phase=bind result=already_bound"); null }
                        cm.bindProcessToNetwork(reuse) -> { log("$bindTrace phase=bind result=ok"); null }
                        else -> CarWifiFailure.BIND_REFUSED
                    }
                } catch (error: RuntimeException) {
                    log("$bindTrace phase=bind exception=${error.javaClass.simpleName}")
                    CarWifiFailure.BIND_EXCEPTION
                }
                fun bindReuse(): CarWifiFailure? {
                    if (rawBinding == null) return applyReuse()
                    if (credentialsSuperseded()) return CarWifiFailure.UNVERIFIED_NETWORK
                    if (wifiJoiner !== liveRequest || liveRequest?.deliveryOf(reuse) != delivery)
                        return CarWifiFailure.UNVERIFIED_NETWORK
                    return rawBinding.bind(reuse, ::applyReuse, rawBindingOwner(attempt, ::awaitRecheck), { invalidateRawRoute(context) }) {
                        acceptRawBinding(requireHotspot = false, ownsDelivery = {
                            wifiJoiner === liveRequest && liveRequest?.deliveryOf(reuse) == delivery
                        }) {
                            if (unrelated) wifiJoiner = null
                        }
                    }
                }
                val bindFailure = bindReuse()
                if (bindFailure != null) {
                    log("$bindTrace phase=bind result=${bindFailure.code}")
                    val recovery = recoverBind(reuse, bindFailure, bindDeadline, matchingAssociation, delivery, ::bindReuse)
                    replacingExpired = recovery == WifiBindRecovery.Result.EXPIRED && delivery != null &&
                        !pairedManualBmw && !reuseOnly && !afterCachedJoin &&
                        headUnitProfile.protocolProfileId != HeadUnitProfiles.BMW_ID85.id &&
                        lockedRecoveryAttempt == null && canReplaceRequest && wifiJoiner === liveRequest &&
                        !credentialsSuperseded() && endpoint.canRequestHotspot(requestHotspot()) &&
                        ctrlAdvertiser?.let(::invitationPending) != true &&
                        liveRequest.hotspotIdentity?.matchesRecoveryRequest(endpoint.ssid, endpoint.passphrase,
                            endpoint.wifiSecurityType, endpoint.bluetoothHotspot?.bssid) == true &&
                        SystemClock.uptimeMillis() < bindDeadline && liveRequest.releaseExpired(delivery)
                    if (replacingExpired) {
                        log("$bindTrace expired_request=true action=replace_once")
                        protectedSameAssociation = false
                        hotspotHandoff.clear(requireNotNull(liveRequest))
                        wifiJoiner = null
                        if (rawKey && boundNetwork == reuse) clearSessionWifiBinding(context)
                    } else if (recovery != WifiBindRecovery.Result.BOUND) {
                        reportBindingFailure(bindFailure)
                        if (rawKey && delivery != null && !credentialsSuperseded() &&
                            recheckRedeliveredWifi(context, liveRequest, reuse, delivery)) awaitRecheck()
                        pendingExtraWifiWake?.takeIf { it.wake.network == reuse }?.let(::releaseExtraWifiWake)
                        return null
                    }
                }
                if (!replacingExpired) {
                    if (unrelated && rawKey && liveRequest != null) retireReplacedWifi(liveRequest)
                    if (retryTarget != null && endpoint.bluetoothHotspot?.peer.equals(retryTarget.peer, true))
                        wifiReceiverMac = retryTarget.peer
                    boundNetwork = reuse
                    commitExtraWifiWakeOnBind(context, attempt, reuse,
                        endpoint.bluetoothHotspot?.peer ?: bmwInvitationPeer(attempt) ?: knownWifiReceiver(endpoint.ssid) ?: wifiReceiverMac,
                        verifiedHandoff = true)
                    unverifiedInvitationNetwork = null
                    joinedNetwork = reuse
                    joinedSsid = endpoint.ssid?.takeIf { it.isNotBlank() } ?: joinedSsid
                    bindWifiRfcomm(attempt, reuse, endpoint)
                    watchSessionNetwork(context, reuse, endpoint.hotspotIdentity(),
                        verifiedCredentialHotspot = endpoint.bluetoothHotspot?.takeIf { freshCredentials })
                    log("WIFI-REUSE: attempt=$attempt 已核实网络 #$reuse，复用现有车机 Wi-Fi，不重新入网")
                    return reuse
                }
            }
            if (protectedSameAssociation) {
                log("WIFI: 同热点网络属性暂未就绪，保留原请求，等待下一次核验")
                reportWait("address_pending")
                reportFailure(reuseFailure?.message ?: "系统网络属性尚未就绪，保留已建立的车机热点连接")
                return null
            }
            // This live report already shared the submitted request. Only a later report may start another.
            if (reuseOnly) {
                reportWait("cache_not_ready")
                return null
            }
            if (!endpoint.canRequestHotspot(requestHotspot())) {
                reuseFailure?.message?.let(reportFailure)
                return null
            }
            val preserve = rawKey && !replacingExpired && (wifiJoiner != null || boundNetwork != null)
            transitionInbox = endpoints?.takeIf {
                CarHotspotReconnect.allowsSaeRetry(headUnitProfile, android.os.Build.VERSION.SDK_INT,
                    endpoint, requestHotspot(), recovery = pairedManualBmw || lockedRecoveryAttempt != null,
                    replacement = replacingCredentials || replacingExpired || preserve)
            }
            rejectReplacement = if (preserve) rawRejectionHandler() else null
            // Preserve the listener's binding while a verified ctrl ACK is still being published.
            if ((!replacingCredentials || rawKey) && ctrlAdvertiser?.let(::invitationPending) == true) {
                reportWait(if (transitionInbox != null) "transition_ctrl_pending" else "ctrl_pending")
                rejectReplacement?.invoke()
                return null
            }
            val retainedBinding = boundNetwork
            if (preserve && endpoints?.repeatsFailedRawJoin(endpoint, wifiJoiner, retainedBinding?.networkHandle,
                    retainedBinding?.let { wifiJoiner?.deliveryOf(it) }) == true) {
                rejectReplacement?.invoke()
                log("WIFI-JOIN: attempt=$attempt raw_wpa_key replacement=duplicate preserved=${handoff.preservedRequest}")
                return null
            }
            if (!preserve) {
                if (wifiJoiner?.release() != null) return null
                val previousNetwork = boundNetwork
                // release() may have yielded to a new ACK. Retire the old listener atomically
                // with the last check, using the same lock order as cached Wi-Fi submission.
                if (!replacingCredentials && previousNetwork != null) {
                    synchronized(ctrlNetworkLock) {
                        ctrlAdvertiser?.let { advertiser ->
                            synchronized(advertiser) {
                                if (invitationPending(advertiser)) {
                                    reportWait(if (transitionInbox != null) "transition_ctrl_pending" else "ctrl_pending")
                                    return null
                                }
                                boundNetwork = null
                            }
                        }
                    }
                }
                // A local-only migration deliberately disconnects the old system AP. Its old loss
                // callback must not cancel the new request as if the user had left the car.
                sessionNetworkMonitor?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                sessionNetworkMonitor = null
                wifiJoiner?.let(hotspotHandoff::clear)
                wifiJoiner = null
                if (previousNetwork != null && cm.boundNetworkForProcess == previousNetwork)
                    runCatching { cm.bindProcessToNetwork(null) }
                boundNetwork = null
                joinedNetwork = null
                joinedSsid = null
            }
            ensureCurrent()
            joiner = createWifiJoiner(context, credentials, endpoint.bluetoothHotspot?.peer?.takeIf { lincoln }) {
                !associationPendingAfterScan && !invitationPendingAfterScan && ownsJoin(it) &&
                    endpoint.canRequestHotspot(requestHotspot()) && !credentialsSuperseded()
            }
            if (transitionInbox != null) transitionRequest = joiner
            if (preserve) {
                handoff.stage(wifiJoiner, boundNetwork, joiner)
                rawReplacement = handoff
            } else wifiJoiner = joiner
        } finally { autoConnectChanges.unlock() }
        val staged = handoff.candidate === joiner
        val ssid = endpoint.ssid
        val psk = endpoint.passphrase
        fun transitionChanged() = transitionInbox?.transitionChanged(endpoint, joiner.transitionSaeSubmitted) == true
        val originalAdvertiser = ctrlAdvertiser
        var channelTrial: WifiChannelHistory.Trial? = null
        var recoveredScanPeer: String? = null
        var matchingAfterScan: Network? = null
        var joinDeadline: Long? = bindDeadline.takeIf { replacingExpired }
        var unsupportedRaw = false
        val network = if (!ssid.isNullOrBlank() && psk != null) {
            val hotspot = requestHotspot()?.takeIf { endpoint.canRequestHotspot(it) }
            val bmwPolicy = preferSuccessfulBmwAp()
            val preferSuccessfulAp = bmwPolicy && hotspot != null
            val channel = endpoint.wifiChannel
            val learnedScan = bmwPolicy && hotspot != null && channel != null &&
                SettingsStore.fullScanChannel(hotspot.peer, ssid) == channel
            if (bmwPolicy) {
                autoConnectChanges.lock()
                try {
                    ensureCurrent()
                    if (!ownsJoin(joiner)) throw CancellationException("网络租约已更换")
                    if (hotspot != null && channel != null && WifiChannelHistory.eligible(
                            bmwPolicy, android.os.Build.VERSION.SDK_INT, channel,
                            reconnect = pairedManualBmw || afterCachedJoin, learned = learnedScan, explicitAp = hotspot.bssid != null
                        ) && !SettingsStore.isCarPaired(hotspot.peer) && !credentialsSuperseded() &&
                        endpoints?.joinChannelChanged(endpoint) != true) {
                        channelTrial = wifiChannelHistory.begin(attempt, hotspot, channel, endpoint.wifiSecurityType,
                            psk, SystemClock.elapsedRealtime())
                    } else wifiChannelHistory.skip(attempt)
                } finally { autoConnectChanges.unlock() }
                if (channelTrial?.fullScan == true) log("WIFI-JOIN: attempt=$attempt channel=$channel full_scan_preferred=1 reason=two_failed_joins")
            }
            val gate = CarHotspotReconnect.LiveJoinGate(replacingCredentials && !staged,
                allowStation = !replacingCredentials && hotspot != null && (!lincoln || hotspot.bssid != null),
                singleSubmission = replacingExpired)
            val allowSae = transitionInbox != null
            fun transitionCurrent(): Boolean {
                if (transitionInbox == null) return true
                if (originalAdvertiser?.hasUnresolvedOrPublishedInvite == true) invitationPendingAfterScan = true
                return !invitationPendingAfterScan && ctrlAdvertiser === originalAdvertiser &&
                    joinJob?.isActive != false && !userDisconnectRequested && pendingPause.get()?.attempt != attempt &&
                    selectionAtJoin == projectionTargetEpoch.captureCarSelection() && !transitionChanged()
            }
            fun submitLive(sae: Boolean, request: () -> Unit): Boolean {
                val advertiser = ctrlAdvertiser
                fun stationBusy(): Boolean {
                    if (!allowSae) return systemStationMatchesHotspot(context, ssid, hotspot?.bssid)
                    val station = wifiStationInfo(context)
                    val networks = runCatching {
                        cm.allNetworks.mapNotNull { network ->
                            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                            val info = caps.transportInfo as? android.net.wifi.WifiInfo
                            CarWifiJoinPolicy.StationNetwork(info?.ssid,
                                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                        }
                    }.getOrDefault(emptyList())
                    val busy = CarWifiJoinPolicy.protectTransitionStation(ssid, station?.ssid, station?.supplicantState, sae, networks)
                    if (busy) log("WIFI-JOIN: attempt=$attempt transition=hold sae_retry=$sae " +
                        "supplicant=${station?.supplicantState} ssid_visible=${CarWifiPolicy.visibleSsid(station?.ssid) != null} " +
                        "wifi_handles=${networks.size}")
                    return busy
                }
                // Query Android outside both monitors. A ctrl ACK or new 0x4301
                // arriving during that lookup must win the final admission.
                val busy = if (allowSae) stationBusy() else null
                fun submit() = gate.submit(
                    stationMatches = { busy ?: stationBusy() },
                    verifiedInvite = { advertiser != null && (invitationPending(advertiser) ||
                        allowSae && advertiser.hasUnresolvedOrPublishedInvite) },
                    current = { ctrlAdvertiser === advertiser && ownsJoin(joiner) &&
                        endpoint.canRequestHotspot(requestHotspot()) && !credentialsSuperseded() &&
                        transitionCurrent() },
                    request = request)
                val submitted = when {
                    transitionInbox != null && advertiser != null -> transitionInbox.submitTransition(advertiser, endpoint, submit = ::submit)
                    transitionInbox != null -> false
                    advertiser == null -> submit()
                    else -> synchronized(advertiser) { submit() }
                }
                invitationPendingAfterScan = invitationPendingAfterScan || gate.invitationPending
                associationPendingAfterScan = gate.stationPending
                if (submitted) {
                    if (staged) handoff.noteSubmitted(joiner)
                    submittedBeforeInvitation = pairedManualBmw
                }
                return submitted
            }
            push(link = LinkState.Negotiating("连接车机局域网，首次请确认系统提示"))
            log("WIFI: 加入车机热点，方式=HyperCar 专用局域网（最多60s）；其它 App 保留系统互联网")
            if (allowSae) joinDeadline = bindDeadline
            else if (preferSuccessfulAp && !replacingExpired) joinDeadline = SystemClock.uptimeMillis() + WifiJoiner.SPECIFIER_WAIT_MS
            suspend fun requestNetwork() = joiner.joinCarHotspotSilently(ssid, psk,
                deadlineMillis = joinDeadline,
                guardEverySubmission = true, singleSubmission = replacingExpired,
                securityType = endpoint.wifiSecurityType, channel = endpoint.wifiChannel,
                advertisedBssid = hotspot?.bssid,
                rememberedBssid = SettingsStore.carHotspotBssid(
                    currentBluetoothHotspot(attempt)?.peer ?: sessionReceiverMac ?: wifiReceiverMac ?: SettingsStore.targetCarMac, ssid),
                preferSuccessfulAp = preferSuccessfulAp,
                preferFullScan = learnedScan || channelTrial?.fullScan == true,
                channelTrial = channelTrial,
                retryMissingAp = hotspot != null && headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id,
                successfulAp = if (preferSuccessfulAp) SettingsStore.carHotspotAp(hotspot?.peer, ssid) else null,
                channelCurrent = { transitionCurrent() && endpoints?.joinChannelChanged(endpoint) != true },
                associationInProgress = {
                    hotspot != null && endpoint.canRequestHotspot(requestHotspot()) &&
                        hotspotAssociation(context, hotspot, includeJoining = true).associated
                },
                alreadyAssociated = {
                    ensureCurrent()
                    if (replacingCredentials) null
                    else {
                        val association = awaitBluetoothHotspotNetwork(context, endpoint, attempt) { !credentialsSuperseded() }
                        matchingAfterScan = association.network
                        associationPendingAfterScan = association.associated && association.network == null
                        association.network
                    }
                },
                verifiedFallback = { allowShell ->
                    ensureCurrent()
                    if (replacingCredentials) null else reusableCarNetwork(context, endpoint, allowShell = allowShell)
                },
                submitRequest = { submitLive(false, it) },
                submitSaeRequest = if (allowSae) { request -> submitLive(true, request) } else null,
                credentialsCurrent = { !credentialsSuperseded() }) {
                ensureCurrent()
                latestDeviceIdentifier()
            }
            val result = if (!allowSae) requestNetwork() else
                VerifiedWifiWait.withinDeadline(bindDeadline, SystemClock::uptimeMillis, ::requestNetwork) ?: run {
                    log("WIFI-JOIN: attempt=$attempt transition=deadline remaining_ms=0 delivered=${joiner.currentNetwork != null}")
                    WifiJoiner.JoinResult.Failed
                }
            if (joiner.transitionSaeSubmitted) onSaeSubmitted()
            when (result) {
                is WifiJoiner.JoinResult.Joined -> {
                    if (result.recoveredByFullScan) recoveredScanPeer = hotspot?.peer
                    markDegradedFirstConnectIfNeeded()
                    result.network
                }
                else -> {
                    val rejected = result === WifiJoiner.JoinResult.RawRejected
                    // requestNetwork can throw before submit() returns. Unlike a
                    // failed preflight this is a real attempt against this lease.
                    if (staged && rejected) handoff.noteSubmitted(joiner)
                    unsupportedRaw = rawKey && (result === WifiJoiner.JoinResult.Unsupported || rejected)
                    log("WIFI-JOIN: attempt=$attempt unsupported_raw=$unsupportedRaw staged=$staged " +
                        "platform_rejected=$rejected failure=${joiner.lastFailureReason ?: "unavailable"}")
                    null
                }
            }
        } else null
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        ensureCurrent()
        suspend fun recheckNetwork(): Network? {
            if (lincoln || associationPendingAfterScan || transitionInbox != null) {
                matchingAfterScan = awaitBluetoothHotspotNetwork(context, endpoint, attempt) {
                    !credentialsSuperseded() && !transitionChanged()
                }.network
                if (transitionChanged()) return null
            }
            return matchingAfterScan ?: reusableCarNetwork(context, endpoint, explain = true,
                allowShell = joinDeadline == null || joinDeadline - SystemClock.uptimeMillis() > 3_000L)
        }
        val candidate = network ?: when {
            replacingCredentials || staged || unsupportedRaw || credentialsSuperseded() -> null
            transitionInbox != null -> VerifiedWifiWait.recheckStation(bindDeadline, SystemClock::uptimeMillis,
                current = { ownsJoin(joiner) && endpoint.canRequestHotspot(requestHotspot()) &&
                    !credentialsSuperseded() && !transitionChanged() }, wait = ::recheckNetwork) {
                val hotspot = requestHotspot() ?: return@recheckStation null
                val snapshot = hotspotAssociation(context, hotspot, snapshotOnly = true)
                val ready = snapshot.network?.takeIf { CarWifiPolicy.hasUsableAddress(cm.getLinkProperties(it)) }
                matchingAfterScan = ready
                associationPendingAfterScan = snapshot.associated && ready == null
                log("WIFI-JOIN: attempt=$attempt transition=deadline_snapshot associated=${snapshot.associated} ready=${ready != null}")
                ready
            }
            joinDeadline == null -> recheckNetwork()
            else -> withTimeoutOrNull(joinDeadline - SystemClock.uptimeMillis()) { recheckNetwork() }
        }
        // Runs under autoConnectChanges. A newer onAvailable may win while
        // Android checks the first target. Revalidate that delivery once,
        // without re-entering the request or address-wait paths.
        suspend fun verifyCandidate(first: Boolean): Network? {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            ensureCurrent()
            if (!ownsJoin(joiner)) throw CancellationException("网络租约已更换")
            if (credentialsSuperseded() || transitionChanged()) {
                if (transitionInbox != null) reportWait("transition_changed")
                channelTrial?.let { wifiChannelHistory.finish(it, false, SystemClock.elapsedRealtime()) }
                log("WIFI-BIND: attempt=$attempt handle=${candidate?.networkHandle} phase=verify result=credentials_superseded")
                if (transitionInbox != null) {
                    if (joiner.retireIfUndelivered()) wifiJoiner = null
                } else if (!staged) {
                    wifiJoiner = null
                    joiner.release(keepConnected = false)
                }
                return null
            }
            val transitionTarget = when {
                transitionInbox == null -> null
                !first -> joiner.settleTransition(null, null)
                else -> joiner.settleTransition(candidate, matchingAfterScan?.takeIf { it == candidate })
            }
            val effective = if (transitionInbox != null) transitionTarget?.network else candidate
            fun conflictingCtrl(): Boolean = ctrlAdvertiser !== originalAdvertiser ||
                originalAdvertiser?.hasUnresolvedOrPublishedInvite == true &&
                (effective == null || !originalAdvertiser.blocksAvailabilityOn(effective))
            channelTrial?.let { trial ->
                val failedBoth = effective == null && joiner.channelFallbackFailed &&
                    endpoints?.joinChannelChanged(endpoint) != true && !invitationPendingAfterScan && !associationPendingAfterScan
                wifiChannelHistory.finish(trial, failedBoth, SystemClock.elapsedRealtime())?.let { misses ->
                    log("WIFI-JOIN: attempt=$attempt channel_fallback_failed=$failedBoth consecutive_misses=$misses")
                }
            }
            val candidateDelivery = if (staged) effective?.let(joiner::deliveryOf) else null
            val capabilityCheck = effective?.let { runCatching { cm.getNetworkCapabilities(it) } }
            val capabilities = capabilityCheck?.getOrNull()
            val stationConflict = transitionInbox != null && (
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
                    CarWifiPolicy.visibleSsid((capabilities?.transportInfo as? android.net.wifi.WifiInfo)?.ssid)
                        ?.let { it != ssid } == true)
            val apMatches = effective == null || !stationConflict && matchesCurrentAp(effective, capabilities)
            val profileMatches = !lincoln || effective == null || !apMatches ||
                capabilities != null && verifiedLincolnNetwork(effective, matchingAfterScan)
            val source = when {
                effective == null -> "none"
                effective == network -> "join_result"
                effective == matchingAfterScan -> "observed_association"
                else -> "verified_fallback"
            }
            val verificationFailure = when {
                effective == null -> null
                capabilityCheck?.isFailure == true -> CarWifiFailure.CHECK_EXCEPTION
                capabilities == null -> CarWifiFailure.CAPABILITIES_UNAVAILABLE
                !apMatches -> CarWifiFailure.AP_MISMATCH
                !profileMatches -> CarWifiFailure.UNVERIFIED_NETWORK
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> CarWifiFailure.NOT_WIFI
                else -> null
            }
            val verificationResult = when {
                effective == null -> "no_candidate"
                verificationFailure == CarWifiFailure.UNVERIFIED_NETWORK -> "receiver_proof_missing"
                capabilityCheck?.isFailure == true -> "android_exception exception=${capabilityCheck.exceptionOrNull()?.javaClass?.simpleName}"
                else -> verificationFailure?.code ?: "ok"
            }
            log("WIFI-BIND: attempt=$attempt handle=${effective?.networkHandle} source=$source phase=verify result=$verificationResult")
            if (effective == null) {
                joiner.lastFailureReason?.let(reportFailure)
                joiner.lastRequestWaitStage?.let(reportWait)
                if (associationPendingAfterScan) reportWait("association_pending")
                when {
                    transitionChanged() -> reportWait("transition_changed")
                    transitionInbox != null && (invitationPendingAfterScan ||
                        ctrlAdvertiser?.hasUnresolvedOrPublishedInvite == true) -> reportWait("transition_ctrl_pending")
                    invitationPendingAfterScan -> reportWait(if (submittedBeforeInvitation) "ctrl_after_submit" else "ctrl_pending")
                }
            }
            verificationFailure?.let(::reportBindingFailure)
            suspend fun bindJoined(network: Network): Boolean {
                val delivery = if (transitionTarget != null) transitionTarget.delivery else joiner.deliveryOf(network)
                fun applyBinding(): CarWifiFailure? {
                    var reason = CarWifiFailure.BIND_REFUSED
                    if (joiner.bindProcess(network, verifiedSystemHotspot = network == matchingAfterScan,
                            attempt = attempt, transitionTarget = transitionTarget, onFailure = { reason = it })) return null
                    return reason
                }
                fun ownsDelivery() = ownsJoin(joiner) && joiner.deliveryOf(network) == delivery &&
                    (!replacingCredentials || delivery != null) && (!staged || candidateDelivery == delivery)
                fun bind(): CarWifiFailure? {
                    if (transitionInbox != null) {
                        if (transitionTarget == null || originalAdvertiser == null) return CarWifiFailure.UNVERIFIED_NETWORK
                        fun current() = joinJob?.isActive != false && !userDisconnectRequested &&
                            pendingPause.get()?.attempt != attempt && selectionAtJoin == projectionTargetEpoch.captureCarSelection() &&
                            endpoint.canRequestHotspot(requestHotspot()) && !credentialsSuperseded() && !conflictingCtrl()
                        if (!current() || transitionChanged()) return CarWifiFailure.UNVERIFIED_NETWORK
                        // A lost or replaced delivery cannot publish, but must undo
                        // its provisional process route until a successor owns it.
                        val binding = RawKeyBinding<Network>({ cm.boundNetworkForProcess },
                            { joiner.restoreTransitionRoute(transitionTarget, it) }) {
                            log("WIFI-BIND: attempt=$attempt phase=transition_rollback result=$it")
                        }
                        return binding.bind(network, ::applyBinding, {
                            ownsJoin(joiner) && connectionAttemptId == attempt && joiner.ownsTransitionRoute(transitionTarget)
                        }) {
                            transitionInbox.submitTransition(originalAdvertiser, endpoint, joiner.transitionSaeSubmitted) {
                                current() && joiner.commitTransition(transitionTarget)
                            }
                        }
                    }
                    if (rawBinding == null) return applyBinding()
                    if (!ownsDelivery() || credentialsSuperseded() || ctrlAdvertiser?.let(::invitationPending) == true)
                        return CarWifiFailure.UNVERIFIED_NETWORK
                    var previous: WifiJoiner? = null
                    val failure = rawBinding.bind(network, ::applyBinding, rawBindingOwner(attempt, ::awaitRecheck), { invalidateRawRoute(context) }) {
                        acceptRawBinding(requireHotspot = true, ownsDelivery = ::ownsDelivery) {
                            if (staged) {
                                previous = handoff.commit(joiner)
                                wifiJoiner = joiner
                            }
                        }
                    }
                    previous?.let(::retireReplacedWifi)
                    if (failure == null && staged && delivery != null) wifiLosses.redelivered(network) {
                        wifiJoiner === joiner && joiner.deliveryOf(network) == delivery
                    }
                    return failure
                }
                val reason = bind() ?: return true
                val result = recoverBind(network, reason, joinDeadline ?: bindDeadline, matchingAfterScan, delivery, ::bind)
                if (result == WifiBindRecovery.Result.BOUND) return true
                reportBindingFailure(reason)
                return false
            }
            if (effective == null || capabilities == null || verificationFailure != null || !bindJoined(effective)) {
                if (transitionInbox != null) {
                    // Never release a successor because the previous AP failed
                    // validation. Even a redelivery with the same netId is new.
                    val changed = credentialsSuperseded() || transitionChanged()
                    val ctrl = conflictingCtrl()
                    val token = transitionTarget?.delivery
                    if (!changed && !ctrl && token != null && capabilities != null && (!apMatches || !profileMatches))
                        joiner.releaseExpired(token, unbind = false)
                    val retired = joiner.retireIfUndelivered()
                    if (retired && wifiJoiner === joiner) wifiJoiner = null
                    when {
                        changed -> reportWait("transition_changed")
                        ctrl -> reportWait("transition_ctrl_pending")
                        !retired && (transitionTarget == null || !joiner.currentTarget(transitionTarget)) -> {
                            if (first) {
                                log("WIFI-BIND: attempt=$attempt transition=redelivered action=verify_once")
                                return verifyCandidate(false)
                            }
                            awaitRecheck()
                        }
                        !retired -> {
                            joinedNetwork = joiner.currentNetwork
                            joinedSsid = ssid
                        }
                    }
                    log("WIFI-BIND: attempt=$attempt transition=not_committed retained=${!retired} changed=$changed ctrl=$ctrl")
                    return null
                }
                if (staged) {
                    rejectReplacement?.invoke()
                    log("WIFI-JOIN: attempt=$attempt raw_wpa_key replacement=cancelled previous_intact=${handoff.preservedRequest}")
                    return null
                }
                pendingExtraWifiWake?.takeIf { it.wake.network == effective }?.let(::releaseExtraWifiWake)
                val association = if (rawKey && (credentialsSuperseded() || effective?.let(joiner::ownsBinding) == true)) {
                    joiner.releaseWithoutUnbinding()
                    null
                } else joiner.release(keepConnected = apMatches && profileMatches)
                if (association != null) {
                    joinedNetwork = association
                    joinedSsid = ssid
                    log("WIFI: 本轮业务入网未完成，保留系统已建立的车机热点连接")
                } else if (wifiJoiner === joiner) wifiJoiner = null
                log("WIFI: 本轮车机热点入网或绑定未完成")
                return null
            }
            if (staged) log("WIFI-JOIN: attempt=$attempt raw_wpa_key replacement=bound")
            if (retryTarget != null && requestHotspot()?.peer.equals(retryTarget.peer, true))
                wifiReceiverMac = retryTarget.peer
            boundNetwork = effective
            commitExtraWifiWakeOnBind(context, attempt, effective,
                endpoint.bluetoothHotspot?.peer ?: bmwInvitationPeer(attempt) ?: knownWifiReceiver(ssid) ?: wifiReceiverMac,
                verifiedHandoff = true)
            joinedSsid = ssid
            joinedNetwork = effective
            bindWifiRfcomm(attempt, effective, endpoint)
            val hotspot = requestHotspot()
            if (hotspot != null && hotspot.peer == recoveredScanPeer && hotspot.ssid == ssid && endpoint.wifiChannel != null &&
                endpoints?.joinChannelChanged(endpoint) != true && joiner.ownsLiveRequest(effective)) {
                SettingsStore.rememberFullScanChannel(hotspot.peer, hotspot.ssid, endpoint.wifiChannel)
                log("WIFI-JOIN: full_scan_learned=1 channel=${endpoint.wifiChannel} verified_bound=true")
            }
            watchSessionNetwork(context, effective, credentials,
                verifiedCredentialHotspot = hotspot?.takeIf(endpoint::canRequestHotspot))
            if (ssid != null && psk != null && hotspot != null && CarHotspotReconnect.canRemember(
                    psk, freshHotspot = endpoint.canRequestHotspot(hotspot),
                    ownedRequest = joiner.ownsHotspot(effective, ssid, psk),
                    localOnly = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    desktop = isDesktopHotspotPeer(headUnitProfile.id, hotspot.peer),
                )) {
                pendingCarHotspot.set(PendingCarHotspot(attempt, hotspot.peer, effective, CarHotspotReconnect.Credentials(ssid, psk, endpoint.wifiSecurityType)))
            }
            log("WIFI +${stageMs()}ms ✓ 已绑定车机网络：${describeNetwork(context, effective)}")
            return effective
        }
        return autoConnectChanges.withLock { verifyCandidate(first = true) }
    }

    private fun CarPlayEndpoint.hotspotIdentity(): CarWifiRequestIdentity? {
        val name = ssid?.takeIf { it.isNotBlank() } ?: return null
        val password = passphrase ?: return null
        return CarWifiRequestIdentity(name, password, wifiSecurityType, bluetoothHotspot?.bssid)
    }

    private fun bindWifiRfcomm(attempt: Long, network: Network, endpoint: CarPlayEndpoint) {
        val losses = wifiLosses
        val source = endpoint.sourceGeneration ?: return
        if (losses.attempt == attempt && source.rfcommRegistration > 0L && source.isCurrent)
            losses.bindRfcomm(network, source.rfcommRegistration, source::isFirstPairTargetCurrent)
    }

    // Capture under autoConnectChanges. A reconnect may adopt the same Android Network
    // and even the same request. Credential updates alone do not transfer ownership.
    private fun rawBindingOwner(attempt: Long, onReplacement: () -> Unit = {}): () -> Boolean {
        val session = wifiLosses
        val request = wifiJoiner
        val binding = boundNetwork
        return {
            val active = wifiJoiner
            val network = boundNetwork
            val sameSession = session.attempt == attempt && wifiLosses === session
            val sameOwner = active === request && network == binding
            // Do not escalate this rejected candidate to fail(), which would
            // disconnect a replacement already published within this attempt.
            if (sameSession && !sameOwner && (network != null || active != null && active !== request)) onReplacement()
            sameSession && sameOwner
        }
    }

    private fun createWifiJoiner(context: Context, credentials: CarWifiRequestIdentity?, requestReceiver: String? = null,
        maySubmitRequest: (WifiJoiner) -> Boolean): WifiJoiner {
        lateinit var joiner: WifiJoiner
        fun onLoss(attempt: Long, network: Network, endOldRfcomm: RfcommClose?, lossCurrent: () -> Boolean, unbind: () -> Unit) {
            fun current() = attempt == connectionAttemptId && wifiJoiner === joiner && !joiner.ownsLiveRequest(network)
            val lost = credentials?.forRecovery(joiner.transitionSaeSubmitted)
            val recovering = recoverActivationWifiLoss(lost, endOldRfcomm) { current() && lossCurrent() }
            scope.launch {
                autoConnectChanges.lock()
                try {
                    // A delayed callback can outlive a replacement bind, even on
                    // the same netId. Serialize unbinding with commit and rollback.
                    if (wifiJoiner !== joiner || !lossCurrent() || joiner.ownsLiveRequest(network)) return@launch
                    if (attempt == connectionAttemptId && boundNetwork == network) {
                        try { unbind() } catch (error: RuntimeException) {
                            log("WIFI-LOSS: attempt=$attempt unbind=${error.javaClass.simpleName}")
                        }
                    }
                    if (recovering) return@launch
                    if (wifiRecoveryLease.isRetained(joiner)) {
                        if (joiner.release() == null) {
                            releaseRetainedWifi()
                            log("WIFI-LEASE: 待机中的局域网请求已丢失，释放旧租约")
                        }
                        return@launch
                    }
                    if (attempt != connectionAttemptId) return@launch
                    if (!lossCurrent()) return@launch
                    if (releaseLostProvisionalHotspot(context, network, joiner)) return@launch
                    if (!canStopAfterWifiLoss(lost, ::current)) {
                        log("WIFI: 旧入网请求丢失，保留本轮现场凭据更新")
                        return@launch
                    }
                    if (joiner.release() != null) return@launch
                    if (sessionLive.get()) {
                        log("WIFI: 本轮局域网请求已丢失；回调本身不判定热点关闭或断链发起方")
                        disconnect(userInitiated = false, expectedAttempt = attempt, endOldRfcomm = endOldRfcomm,
                            reason = "车机局域网请求丢失", lossNetwork = network,
                            stillCurrent = { commitWifiLoss(lost, endOldRfcomm, ::current) })
                    }
                } finally { autoConnectChanges.unlock() }
            }
        }
        joiner = WifiJoiner(context, connectionAttemptId, diagnostic = ::log, maySubmitRequest = { maySubmitRequest(joiner) },
            requestReceiver = requestReceiver,
            sessionBound = { network -> wifiJoiner === joiner && boundNetwork == network },
            onLossObserved = { attempt, network, observedUptime ->
                if (wifiJoiner === joiner) {
                    val losses = wifiLosses
                    if (losses.attempt == attempt) noteNetworkEvent(losses, network, NetworkEvent.SPECIFIER_LOST)
                    noteBmwWifiLoss(attempt, network, observedUptime, engineCallbacks.diagnosticOwner(), "specifier")
                }
            }) { attempt, network, lossCurrent, unbind ->
            val losses = wifiLosses
            if (wifiJoiner !== joiner || !lossCurrent()) return@WifiJoiner
            val sockets = sessionSockets
            val lease = sockets?.takeIf { it.network == network }
            val cutoff = if (losses.attempt == attempt)
                iap2?.captureWifiClose(if (lease != null) lease.rfcommRegistration else losses.boundRfcomm(network)) else null
            verifyStreamingWifiLoss(context, losses, network, {
                wifiJoiner === joiner && connectionAttemptId == attempt && lossCurrent() && !joiner.ownsLiveRequest(network)
            }) {
                if (wifiJoiner === joiner && lossCurrent() && !joiner.ownsLiveRequest(network)) {
                    val endOldRfcomm = losses.takeIf { it === wifiLosses && it.attempt == attempt }?.let {
                        fun current() = wifiJoiner === joiner && lossCurrent()
                        recordWifiLoss(it, network, ::current)
                        if (current() && boundNetwork == network && sessionSockets === lease) lease?.noteTransportEnded()
                        it.first(network, ::current) { cutoff }
                    }
                    onLoss(attempt, network, endOldRfcomm, lossCurrent, unbind)
                }
            }
        }
        return joiner
    }

    private fun systemStationMatchesHotspot(context: Context, ssid: String, bssid: String? = null): Boolean {
        val info = wifiStationInfo(context) ?: return false
        if (!CarWifiApMemory.matchesAdvertised(bssid, info.bssid)) return false
        return CarWifiPolicy.connectedStationSsid(info.ssid, info.supplicantState) == ssid ||
            CarWifiPolicy.joiningStationSsid(info.ssid, info.supplicantState) == ssid
    }

    private suspend fun restoreCarHotspot(
        context: Context,
        acl: CarHotspotReconnect.AclTrigger.Edge?,
        pairedManualBmw: Boolean,
        cachedJoin: CarHotspotReconnect.CachedJoin,
        savedAutojoin: Boolean,
        advertiser: CarPlayCtrlAdvertiser,
        restoreBlockReason: () -> String?,
        reportSkip: (String) -> Unit,
        latestCredentials: () -> CarPlayEndpoint?,
        onBound: ((Network, WifiJoiner) -> Unit)?,
        onRetained: () -> Unit,
        submitRequest: (() -> Boolean, () -> Unit) -> Boolean,
    ) {
        val receiver = cachedJoin.receiver
        val credentials = cachedJoin.credentials
        val rawKey = RawWpaKey.matches(credentials.passphrase)
        if (rawKey && !WifiJoiner.canRequestHotspot(credentials.ssid, credentials.passphrase, credentials.securityType)) {
            reportSkip("raw_wpa_key_unsupported")
            return
        }
        val bmwRecovery = headUnitProfile.usesBmwCtrlRecovery
        val hotspot = BluetoothHotspot.fromPeer(receiver, credentials.ssid) ?: return
        val ctrlRevision = advertiser.networkProofRevision()
        fun current() = restoreBlockReason() == null
        suspend fun systemAssociationPresent() = hotspotAssociation(context, hotspot, includeJoining = true).associated

        restoreBlockReason()?.let { reportSkip(it); return }
        val systemWait = CarHotspotReconnect.systemAutojoinWaitMillis(acl, SystemClock.elapsedRealtime(), savedAutojoin)
        if (systemWait > 0) log("CAR-WIFI-RESUME: 系统已保存该热点并开启自动加入，优先等待系统，最多 ${systemWait}ms")
        if (acl != null && io.github.hypercar.net.VerifiedWifiWait.await(systemWait, SystemClock::elapsedRealtime, ::current) {
                Unit.takeIf { systemAssociationPresent() }
            } != null) {
            reportSkip("system_association_in_progress")
            return
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) { reportSkip("connectivity_manager_unavailable"); return }
        val identity = CarWifiRequestIdentity(credentials.ssid, credentials.passphrase, credentials.securityType)
        val joiner = createWifiJoiner(context, identity) { hotspotHandoff.isJoining(it) && restoreBlockReason() == null }
        // The app's request is local-only. Positive STA evidence on another network
        // can therefore supersede it even after Android has accepted the submission.
        fun systemJoined(beforeSubmit: Boolean): Boolean {
            if (acl == null && !pairedManualBmw) return false
            val reportedBssid = latestCredentials()?.bluetoothHotspot?.bssid
            if ((!cachedJoin.submitted || beforeSubmit) &&
                systemStationMatchesHotspot(context, credentials.ssid, reportedBssid)) return true
            val active = cm.activeNetwork
            val requested = joiner.currentNetwork
            // A live specifier callback can expose the BSSID even when getNetworkCapabilities
            // redacts it. Only this request may vouch for its own link.
            val localAp = requested?.takeIf { joiner.ownsHotspot(it, credentials.ssid, credentials.passphrase) &&
                joiner.isReady(it) }?.let { local ->
                val caps = cm.getNetworkCapabilities(local) ?: return@let null
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@let null
                val info = caps.transportInfo as? android.net.wifi.WifiInfo
                CarWifiPolicy.verifiedAp(credentials.ssid, info?.ssid, info?.bssid, null,
                    joiner.observedApFor(local)?.bssid)
            }
            return wifiNetworks(context).any { network ->
                val caps = cm.getNetworkCapabilities(network)
                val info = caps?.transportInfo as? android.net.wifi.WifiInfo
                network != requested && caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (!cachedJoin.submitted || network == active || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) &&
                    CarWifiPolicy.visibleSsid(info?.ssid) == credentials.ssid &&
                    CarWifiApMemory.matchesAdvertised(reportedBssid, info?.bssid) &&
                    (localAp == null || localAp != CarWifiApMemory.normalize(info?.bssid))
            }
        }
        var yieldedToSystem = false
        fun stillNeedsNetwork(beforeSubmit: Boolean = false): Boolean {
            if (!yieldedToSystem && systemJoined(beforeSubmit)) yieldedToSystem = true
            return !yieldedToSystem
        }
        val (history, cacheBinding) = autoConnectChanges.withLock {
            synchronized(ctrlNetworkLock) {
                synchronized(advertiser) {
                    val history = iap2WifiHistory.forReceiver(receiver)
                    val binding = synchronized(iap2EndpointChanges) {
                        val block = restoreBlockReason()
                        if (block != null) { reportSkip(block); return }
                        if (!hotspotHandoff.begin(joiner, receiver)) { reportSkip("cache_request_in_progress"); return }
                        history.beginCacheBinding(credentials.ssid, credentials.passphrase)
                    }
                    try {
                        if (boundNetwork != null && !rawKey) {
                            clearSessionWifiBinding(context)
                            log("CAR-WIFI-RESUME: 结束普通 Wi-Fi 上的临时广播，尝试已配对热点")
                        }
                    } catch (failure: Throwable) {
                        history.finishCacheBinding(binding, bound = false)
                        hotspotHandoff.finishJoining(joiner)
                        throw failure
                    }
                    history to binding
                }
            }
        }
        val restoreWaitMs = 12_000L
        val restoreDeadline = SystemClock.uptimeMillis() + restoreWaitMs
        fun acceptsLiveAp(network: Network): Boolean? {
            if (!bmwRecovery && !rawKey) return true
            val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
            if (CarWifiPolicy.visibleSsid(info?.ssid)?.let { it != credentials.ssid } == true) return false
            val report = latestCredentials() ?: return true
            val observed = CarWifiApMemory.normalize(info?.bssid) ?: joiner.observedApFor(network)?.bssid
            if (cachedJoin.matchesAssociatedAp(report, observed)) return true
            return false.takeIf { observed != null || !cachedJoin.canReuse(report) }
        }
        try {
            val aclAgeMs = acl?.let { SystemClock.elapsedRealtime() - it.observedAt }
            log("CAR-WIFI-RESUME: 尝试重新接入已配对车机的专用 Wi-Fi aclAgeMs=${aclAgeMs ?: "manual"}")
            val preferSuccessfulAp = preferSuccessfulBmwAp()
            val result = withTimeoutOrNull((restoreDeadline - SystemClock.uptimeMillis()).coerceAtLeast(0)) {
                joiner.joinCarHotspotSilently(credentials.ssid, credentials.passphrase,
                    securityType = credentials.securityType,
                    guardEverySubmission = true,
                    credentialsCurrent = { stillNeedsNetwork() && current() },
                    rememberedBssid = SettingsStore.carHotspotBssid(receiver, credentials.ssid),
                    preferSuccessfulAp = preferSuccessfulAp,
                    successfulAp = if (preferSuccessfulAp) SettingsStore.carHotspotAp(receiver, credentials.ssid) else null,
                    joinWaitMs = if (preferSuccessfulAp) restoreWaitMs else WifiJoiner.SPECIFIER_WAIT_MS,
                    deadlineMillis = restoreDeadline.takeIf { preferSuccessfulAp },
                    associationInProgress = { current() && systemAssociationPresent() },
                    mayStartRequest = {
                        if (!yieldedToSystem && (acl != null || pairedManualBmw) && systemAssociationPresent()) yieldedToSystem = true
                        !yieldedToSystem
                    },
                    submitRequest = { request -> submitRequest({ stillNeedsNetwork(beforeSubmit = true) }, request) },
                    onRequestSubmitted = cachedJoin::markSubmitted)
            }
            val network = (result as? WifiJoiner.JoinResult.Joined)?.network
            if (network == null) {
                if (pairedManualBmw) {
                    log("BMW-RESUME: attempt=${advertiser.attemptId} stage=cache_end submitted=${cachedJoin.submitted} " +
                        "system=$yieldedToSystem ctrl=${advertiser.hasUnresolvedOrPublishedInvite} " +
                        "result=${if (result == null) "timeout" else joiner.lastRequestWaitStage ?: "not_bound"}")
                }
                reportSkip(restoreBlockReason() ?: when {
                    yieldedToSystem -> "system_association_in_progress"
                    result == null -> "join_timeout"
                    else -> "join_failed"
                })
                return
            }
            // A late report can add its exact AP to an SSID-only request. Let the
            // delivered callback publish its AP proof within the original join budget.
            if (VerifiedWifiWait.awaitRetained(restoreDeadline, SystemClock::uptimeMillis,
                    current = { current() && stillNeedsNetwork() && joiner.ownsLiveRequest(network) }) {
                    acceptsLiveAp(network)
                } != true) {
                reportSkip(restoreBlockReason() ?: if (yieldedToSystem) "system_association_in_progress" else "live_ap_unverified")
                return
            }
            autoConnectChanges.lock()
            try {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val cacheJob = kotlinx.coroutines.currentCoroutineContext()[Job]
                fun cacheBlock(): String? = restoreBlockReason() ?: when {
                    !stillNeedsNetwork() -> "system_association_in_progress"
                    acceptsLiveAp(network) != true -> "live_ap_unverified"
                    !joiner.ownsHotspot(network, credentials.ssid, credentials.passphrase) -> "request_ownership_lost"
                    cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false ->
                        "not_local_only"
                    else -> null
                }
                fun publishCache() {
                    history.finishCacheBinding(cacheBinding, bound = true)
                    val ctrlBinding = if (headUnitProfile.usesBmwCtrlRecovery) {
                        val info = cm.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
                        val bssid = joiner.hotspotIdentityFor(network)?.bssid ?: joiner.observedApFor(network)?.bssid
                            ?: CarWifiApMemory.normalize(info?.bssid)
                        CarHotspotReconnect.Handoff.CtrlBinding(joiner, network, receiver, credentials.ssid, bssid, ctrlRevision)
                    } else null
                    hotspotHandoff.bind(joiner, network, ctrlBinding)
                    wifiJoiner = joiner
                    wifiReceiverMac = receiver
                    sessionWifiSsid = credentials.ssid
                    joinedSsid = credentials.ssid
                    joinedNetwork = network
                    boundNetwork = network
                    if (ctrlBinding != null)
                        recoveryApProof.set(RecoveryApProof(advertiser, network, receiver, ctrlBinding.bssid))
                }
                val block = if (!rawKey) synchronized(iap2EndpointChanges) {
                    cacheBlock() ?: if (joiner.bindProcess(network)) { publishCache(); null } else "bind_failed"
                } else {
                    val delivery = joiner.deliveryOf(network)
                    var rejected = synchronized(iap2EndpointChanges) { cacheBlock() }
                    if (rejected != null || delivery == null) rejected ?: "request_ownership_lost"
                    else {
                        val binding = RawKeyBinding<Network>({ cm.boundNetworkForProcess }, { cm.bindProcessToNetwork(it) }) {
                            log("CAR-WIFI-RESUME: phase=raw_key_rollback result=$it")
                        }
                        val failure = binding.bind(network, {
                            var reason = CarWifiFailure.BIND_REFUSED
                            if (joiner.bindProcess(network, onFailure = { reason = it })) null else reason
                        }, rawBindingOwner(advertiser.attemptId), { invalidateRawRoute(context) }) {
                            synchronized(iap2EndpointChanges) {
                                rejected = cacheBlock()
                                if (rejected != null || cacheJob?.isActive == false || pendingPause.get()?.attempt == advertiser.attemptId ||
                                    !hotspotHandoff.isJoining(joiner) ||
                                    joiner.deliveryOf(network) != delivery) false
                                else { publishCache(); true }
                            }
                        }
                        if (failure == null) null else rejected ?: failure.code
                    }
                }
                if (block != null) { reportSkip(block); return }
                CarProfileGuard.noteCar(receiver)
                commitExtraWifiWakeOnBind(context, advertiser.attemptId, network, receiver, verifiedHandoff = true)
                watchSessionNetwork(context, network, identity)
                onBound?.invoke(network, joiner)
                val submitted = if (headUnitProfile.usesBmwCtrlRecovery) publishCachedBmwCtrl(context, advertiser)
                    else advertiser.ensureForNetwork(credentials.ssid, network = network, verifiedRevision = ctrlRevision,
                        verifiedReceiver = receiver)
                log("CAR-WIFI-RESUME: 已接入专用 Wi-Fi，ctrl_submitted=$submitted")
            } finally { autoConnectChanges.unlock() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("CAR-WIFI-RESUME: 入网异常（${error.javaClass.simpleName}），继续等待车机")
        } finally {
            history.finishCacheBinding(cacheBinding, bound = false)
            withContext(NonCancellable) {
                val release = autoConnectChanges.withLock {
                    if (!hotspotHandoff.isJoining(joiner)) return@withLock false
                    val retained = synchronized(iap2EndpointChanges) {
                        val block = restoreBlockReason()
                        val liveCredentials = latestCredentials()
                        val network = joiner.currentNetwork
                        val peer = PairingEvidence.receiverKey(receiver)
                        if (rawKey && network != null && joiner.ownsBinding(network) ||
                            yieldedToSystem || !preferSuccessfulBmwAp() || wifiJoiner != null || boundNetwork != null ||
                            block != null && block != "fresh_credentials" && block != "ctrl_invitation_pending" ||
                            liveCredentials?.let { !credentials.matchesLiveReport(receiver, it) ||
                                bmwRecovery && (network == null || acceptsLiveAp(network) != true) } == true ||
                            block == "fresh_credentials" && liveCredentials == null ||
                            network == null || peer == null || !joiner.ownsHotspot(network, credentials.ssid, credentials.passphrase)
                        ) false else {
                            wifiJoiner = joiner
                            if (!joiner.ownsLiveRequest(network)) {
                                wifiJoiner = null
                                false
                            } else {
                                joinedNetwork = network
                                joinedSsid = credentials.ssid
                                wifiReceiverMac = receiver
                                wifiRecoveryLease.retain(joiner, peer, addressDeadline = restoreDeadline)
                                true
                            }
                        }
                    }
                    if (retained) {
                        hotspotHandoff.finishJoining(joiner)
                        log("CAR-WIFI-RESUME: 保留已交付的同车热点请求，等待地址或现场凭据")
                        onRetained()
                    }
                    !retained
                }
                if (release) try {
                    if (rawKey) joiner.releaseWithoutUnbinding() else joiner.release(keepConnected = false)
                } finally {
                    hotspotHandoff.finishJoining(joiner)
                }
            }
        }
    }

    /** Live network diagnostics; no saved credentials. */
    private fun describeNetwork(context: Context, network: Network): String = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val lp = cm?.getLinkProperties(network)
        val caps = cm?.getNetworkCapabilities(network)
        val v4 = lp?.linkAddresses?.filter { it.address is java.net.Inet4Address }
            ?.joinToString(",") { "${it.address.hostAddress}/${it.prefixLength}" }
        val v6 = lp?.linkAddresses?.count { it.address is java.net.Inet6Address } ?: 0
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress
        val dns = lp?.dnsServers?.mapNotNull { it.hostAddress }?.joinToString(",")
        "if=${lp?.interfaceName ?: "?"} ipv4=[${v4 ?: "-"}] ipv6=${v6} gw=${gw ?: "-"} dns=[${dns ?: "-"}]" +
            " ssid=${(caps?.transportInfo as? android.net.wifi.WifiInfo)?.ssid ?: "?"}" +
            " validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false}" +
            " internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false}"
    }.getOrElse { "网络属性读取失败（${it.message}）" }

    /** 兜底：拿当前默认网络（连上车机热点但静默路径失败时，Android 可能仍选蜂窝）。 */

    /**
     * 「网关兜底」：iAP2 没给出可连的 AirPlay 地址时，按当前档案选择车机 Wi-Fi 网关端口。
     *
     * 两种场景都要覆盖：
     *  - **已拿到 0x5703、也已入网**，但车机没下发 0x4301（真车等 ctrl 邀请超时/邀请失败）——
     *    车机的 AirPlay 接收端通常就在热点网内以 7000 端口提供 RTSP 控制面；
     *  - **一个凭据都没拿到**，但用户手动连了车机热点。
     * 失败不比现状更差：照旧报错退出（只多花几次 2.5s 超时）。端口 7000 是 AirPlay 惯例值。
     */
    private fun gatewayFallbackEndpoint(
        context: Context,
        seen: CarPlayEndpoint?,
    ): CarPlayEndpoint? {
        if (seen?.sourceIsCurrent == false || headUnitProfile.requireAirplayActivation || hotspotHandoff.discoveryToken() == null) return null
        val gateway = wifiGateway(context) ?: return null
        val firstPort = headUnitProfile.gatewayPorts(GATEWAY_FALLBACK_PORT).first()
        log(
            "SESSION: 车机未给可用 AirPlay 地址" +
                (if (seen?.ssid.isNullOrEmpty()) "" else "（已拿到热点凭据 ssid=${seen?.ssid}）") +
                "——尝试网关兜底 $gateway:$firstPort",
        )
        return CarPlayEndpoint(
            ssid = seen?.ssid,
            passphrase = seen?.passphrase,
            airPlayPort = firstPort,
            deviceIdentifier = seen?.deviceIdentifier,
            publicKeyHex = seen?.publicKeyHex,
            sourceVersion = seen?.sourceVersion,
            ipAddresses = listOf(gateway),
            gateway = gateway,
            sourceGeneration = seen?.sourceGeneration,
            wifiSecurityType = seen?.wifiSecurityType,
            wifiChannel = seen?.wifiChannel,
        )
    }

    /** 当前所有 Wi-Fi 网络里第一个「有默认路由」的网关地址（IPv4 优先）。 */
    private fun wifiGateway(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching {
            cm.allNetworks
                .asSequence()
                .filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                .mapNotNull { network -> cm.getLinkProperties(network)?.routes?.firstOrNull { it.isDefaultRoute }?.gateway }
                .mapNotNull { it.hostAddress }
                .firstOrNull { it.contains('.') && !it.contains(':') }
        }.getOrNull()
    }

    /**
     * 当前连接的 Wi-Fi SSID。
     *
     * 先读 `WifiManager.connectionInfo.ssid`（零成本，5s 一次的轮询不能每次都起 shell 进程）；
     * 缺定位权限时它会返回 `<unknown ssid>`（HyperOS 常见），此时退回 Shizuku 的
     * `cmd wifi status`（与 WifiJoiner 同源的解析，一直可读）。
     */
    private fun wifiStationInfo(context: Context): android.net.wifi.WifiInfo? = runCatching {
        context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo
    }.getOrNull()

    private fun wifiSsidFromApi(context: Context): String? = wifiStationInfo(context)?.let {
        CarWifiPolicy.connectedStationSsid(it.ssid, it.supplicantState)
    }

    /** A shell query can straddle a handover. Its station name must still refer to the same sole Wi-Fi. */
    private suspend fun singleNetworkSsid(context: Context, network: Network, allowShell: Boolean): String? {
        val ssid = currentWifiSsid(context, allowShell = allowShell) ?: return null
        return ssid.takeIf { !preferSuccessfulBmwAp() || wifiNetworks(context).singleOrNull() == network }
    }

    private suspend fun currentWifiSsid(context: Context, station: android.net.wifi.WifiInfo? = wifiStationInfo(context),
        allowShell: Boolean = true): String? {
        if (CarWifiPolicy.isStationJoining(station?.supplicantState)) return null
        CarWifiPolicy.connectedStationSsid(station?.ssid, station?.supplicantState)?.let { return it }
        if (!allowShell || !ShizukuTools.isReady) return null
        if (preferSuccessfulBmwAp()) {
            val attempt = connectionAttemptId
            val request = wifiJoiner
            return ShizukuTools.readWifi { connectionAttemptId == attempt && wifiJoiner === request }
                ?.let(CarWifiApMemory::singleConnectedSsid)
        }
        val out = runCatching { ShizukuTools.exec("cmd wifi status", 3_000) }.getOrNull()?.out
        val match = out?.let { Regex("connected\\s+to\\s+\"([^\"]*)\"").find(it) }
        return match?.groupValues?.get(1)?.ifBlank { null }
    }

    /**
     * **静默网关试探**：把当前 Wi-Fi 的默认网关当成车机热点，试一次 `网关:7000`（AirPlay 控制面）。
     *
     * 为什么需要（用户 2026-10-24 要求；cardeck PR #19 在凯迪拉克 CT5 上的同款兜底）：
     * 新协议车机（GM/Cinemo、BMW iD9 同族）声明会发 0x4301，但可能晚发或等前置条件，
     * 车主手动把手机连上「全新CT5」后其实就能直连——cardeck 那边是弹窗确认，本仓按
     * 「直接静默试一次」处理：成功即当端点继续，失败就继续等 0x4301（不影响保活）。
     *
     * 只在「等待期间出现新 SSID」或「该 SSID 正是 iAP2 给的车机热点」时各试一次：
     * 手机上原本就有的 WiFi（家里/公司，可能有 Apple TV 占着 7000）不会被误当车机。
     *
     * @return 试探成功时的合成端点（`airPlayPort=7000`、ip=网关）；失败返回 null
     */
    /** Bounded discovery on the bound receiver network; invitations always take priority. */
    private suspend fun discoverAirplayOnLocalSubnet(context: Context, ssid: String): CarPlayEndpoint? {
        val network = boundNetwork ?: return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        val local = lp.linkAddresses.firstOrNull { it.address is java.net.Inet4Address &&
            !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress } ?: return null
        val address = local.address.hostAddress ?: return null
        if (local.prefixLength !in 16..30) {
            log("DISCOVERY: prefix=/${local.prefixLength} 不在有界 IPv4 扫描范围内，继续等邀请")
            return null
        }
        val plan = AirplaySubnetPlan(address, local.prefixLength)
        val neighbors = runCatching {
            plan.arpPeers(java.io.File("/proc/net/arp").readLines(), lp.interfaceName)
        }.getOrElse { error ->
            log("DISCOVERY: ARP 邻居表不可用 ${error.javaClass.simpleName}，继续使用有界地址枚举")
            emptyList()
        }
        val common = plan.commonHosts(neighbors)
        val ports = headUnitProfile.fallbackAirplayPorts.filter { it in 1..65535 }.distinct().ifEmpty { listOf(7000) }
        val started = SystemClock.elapsedRealtime()
        log("DISCOVERY: network=#$network interface=${lp.interfaceName} self=$address/${local.prefixLength} " +
            "neighbors=${neighbors.size} common=${common.size} ports=$ports limit=$TOTAL_SWEEP_MAX")
        probeHostsForAirplay(network, common, ports)?.let { hit ->
            log("DISCOVERY: source=common target=${hit.first}:${hit.second} elapsed=${SystemClock.elapsedRealtime() - started}ms；仅端口可达，尚未授权")
            return endpointFor(ssid, hit.first, hit.second)
        }
        if (!sessionLive.get() || boundNetwork != network || ctrlAdvertiser?.lastInvitePeerIp != null ||
            lateAirplayEndpoint.get()?.sourceIsCurrent == true) return null
        val full = plan.remainingHosts(common.toSet(), TOTAL_SWEEP_MAX)
        log("DISCOVERY: source=prefix remaining=${full.size} ports=$ports；逐地址保留全部候选端口，正常邀请优先")
        probeHostsForAirplay(network, full, ports)?.let { hit ->
            log("DISCOVERY: source=prefix target=${hit.first}:${hit.second} elapsed=${SystemClock.elapsedRealtime() - started}ms；仅端口可达，尚未授权")
            return endpointFor(ssid, hit.first, hit.second)
        }
        log("DISCOVERY: 未得到可用候选或已被邀请/换网中止，elapsed=${SystemClock.elapsedRealtime() - started}ms")
        return null
    }

    /** 扫描命中后合成端点（后续 pair-verify 会确认它到底是不是 AirPlay 接收端）。 */
    private fun endpointFor(ssid: String, host: String, port: Int) = CarPlayEndpoint(
        ssid = ssid,
        passphrase = null,
        airPlayPort = port,
        deviceIdentifier = null,
        publicKeyHex = null,
        sourceVersion = null,
        ipAddresses = listOf(host),
        gateway = host,
    )

    /** Every socket is pinned to this network; stop between probes on invite, cancellation or network change. */
    private suspend fun probeHostsForAirplay(network: Network, hosts: List<String>, ports: List<Int>): Pair<String, Int>? {
        val attempt = connectionAttemptId
        val tried = java.util.concurrent.atomic.AtomicLong()
        val bindFailures = java.util.concurrent.atomic.AtomicLong()
        fun stop() = !sessionLive.get() || connectionAttemptId != attempt || boundNetwork != network ||
            ctrlAdvertiser?.lastInvitePeerIp != null || lateAirplayEndpoint.get()?.sourceIsCurrent == true
        try {
            return AirplaySubnetProbe.find(hosts, ports, PROBE_CHUNK_SIZE,
                shouldStop = ::stop,
                probe = { host, port ->
                    tried.incrementAndGet()
                    var bound = false
                    runCatching { Socket().use { socket ->
                        network.bindSocket(socket)
                        bound = true
                        socket.connect(InetSocketAddress(host, port), FULL_SWEEP_TIMEOUT_MILLIS.toInt())
                    } }.onFailure { if (!bound) bindFailures.incrementAndGet() }.isSuccess
                },
            )
        } finally {
            log("DISCOVERY-PROBE: attempt=$attempt network=#$network hosts=${hosts.size} ports=$ports " +
                "socket_attempts=${tried.get()} bind_failures=${bindFailures.get()} interrupted=${stop()}")
        }
    }

    private suspend fun probeGatewayAsCarHotspot(
        context: Context,
        ssid: String,
        attempt: Long,
    ): CarPlayEndpoint? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val discovery = hotspotHandoff.discoveryToken() ?: return null
        val previous = boundNetwork
        val request = wifiJoiner
        val knownAssociation = knownWifiNetwork(context, ssid)
        for (network in previous?.let { listOf(it) } ?: wifiNetworks(context)) {
            if (!io.github.hypercar.net.CarWifiPolicy.canReuse(cm.getNetworkCapabilities(network),
                    wifiJoiner?.ownsLiveRequest(network) == true || network == knownAssociation)) continue
            val gateway =
                cm.getLinkProperties(network)
                    ?.routes
                    ?.firstOrNull { it.isDefaultRoute }
                    ?.gateway
                    ?.hostAddress
                    ?: continue
            if (!gateway.contains('.') || gateway.contains(':') || gateway == "0.0.0.0") continue
            val reachable =
                runCatching {
                    // A slow probe must never roll the whole process back over a
                    // newer Wi-Fi binding. Route just this socket until it succeeds.
                    network.socketFactory.createSocket().use { socket ->
                        socket.connect(
                            java.net.InetSocketAddress(gateway, GATEWAY_FALLBACK_PORT),
                            GATEWAY_PROBE_TIMEOUT_MILLIS.toInt(),
                        )
                    }
                }.isSuccess
            if (reachable) {
                autoConnectChanges.withLock {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!sessionLive.get() || attempt != connectionAttemptId || userDisconnectRequested ||
                        !hotspotHandoff.canCommitDiscovery(discovery) || wifiJoiner !== request ||
                        boundNetwork != previous) return null
                    if (!runCatching { cm.boundNetworkForProcess == network || cm.bindProcessToNetwork(network) }
                            .getOrDefault(false)) return null
                    boundNetwork = network
                }
                log("WIFI: ✓ \"$ssid\" 的网关 $gateway:$GATEWAY_FALLBACK_PORT 可连——直接当车机热点继续（不等 0x4301）")
                return CarPlayEndpoint(
                    ssid = ssid,
                    passphrase = null,
                    airPlayPort = GATEWAY_FALLBACK_PORT,
                    deviceIdentifier = null,
                    publicKeyHex = null,
                    sourceVersion = null,
                    ipAddresses = listOf(gateway),
                    gateway = gateway,
                )
            }
            log("WIFI: \"$ssid\" 的网关 $gateway:$GATEWAY_FALLBACK_PORT 无响应——继续等车机 0x4301")
        }
        return null
    }

    private fun verifyBoundAirplayEndpoint(context: Context, endpoint: CarPlayEndpoint, network: Network?): CarPlayEndpoint? {
        if (!endpoint.sourceIsCurrent) return null
        if (headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID &&
            (network == null || network != boundNetwork || ctrlAdvertiser?.hasNetworkProof(network) != true)) return null
        val advertisedAp = endpoint.bluetoothHotspot?.bssid
        if (!endpoint.requiresBoundAirplayRoute && advertisedAp == null) return endpoint
        if (network == null || boundNetwork != network) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        if (!matchesAdvertisedAp(network, advertisedAp, caps.transportInfo as? android.net.wifi.WifiInfo)) return null
        if (!endpoint.requiresBoundAirplayRoute) return endpoint
        val link = cm.getLinkProperties(network) ?: return null
        val ssid = joinedSsid.takeIf { joinedNetwork == network }
        val request = wifiJoiner
        val ownsCredentials = request?.ownsHotspot(network, endpoint.ssid, endpoint.passphrase) == true
        if (endpoint.passphrase != null && request?.ownsLiveRequest(network) == true && !ownsCredentials) return null
        return endpoint.verifiedAirplayEndpoint(ssid, network.networkHandle, retiredSsidAirplayAddresses.get(), ownsCredentials) { host ->
            onAirplayLink(link, host)
        }
    }

    private fun onAirplayLink(link: android.net.LinkProperties, host: String): Boolean {
        val address = runCatching { android.net.InetAddresses.parseNumericAddress(host.substringBefore('%')) }.getOrNull()
        return address != null && !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress &&
            link.linkAddresses.none { it.address == address } && link.routes.any {
                it.destination.prefixLength > 0 && !it.hasGateway() && it.destination.contains(address)
            }
    }

    private fun verifyDualStackService(context: Context, network: Network, service: AirplayServiceProbe.Endpoint,
                                       chery: Boolean = false): DualStackAirplayService? {
        if (service.dualStackAddresses.isEmpty() || boundNetwork != network || wifiLosses.observedNetworkLoss(network)) return null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val link = cm.getLinkProperties(network) ?: return null
        val retired = retiredSsidAirplayAddresses.get()
        return DualStackAirplayService.verified(service, network.networkHandle, chery) {
            it.substringBefore('%') !in retired && onAirplayLink(link, it)
        }
    }

    private fun recordLateAirplayEndpoint(context: Context, coordinator: Iap2Coordinator, attempt: Long, endpoint: CarPlayEndpoint) {
        if (attempt != connectionAttemptId || !sessionLive.get() || iap2 !== coordinator) return
        val verified = verifyBoundAirplayEndpoint(context, endpoint, boundNetwork) ?: return
        if (verified.airPlayPort in 1..65535 && pickHost(verified) != null) {
            // The verified address list may be a copy. Keep the exact FIFO entry as the
            // cleanup boundary; lateAirplayTarget revalidates it on the current WLAN.
            endpoint.whileSourceCurrent { lateAirplayEndpoint.set(endpoint) }
        }
    }

    private fun invalidateRememberedEndpoint(ssid: String?, target: AirplayTarget) {
        val saved = SettingsStore.lastAirplayEndpoint
        val remembered = RememberedAirplayEndpoint.parse(saved, ssid)
        if (remembered == (target.host to target.port) && SettingsStore.lastAirplayEndpoint == saved) {
            SettingsStore.lastAirplayEndpoint = ""
            log("ENDPOINT: 连接失败，失效当前车机缓存 $target；配对身份保留")
        }
    }

    private fun rememberAirplayEndpoint(ssid: String?, target: AirplayTarget) {
        RememberedAirplayEndpoint.format(target, ssid)?.let { SettingsStore.lastAirplayEndpoint = it }
    }

    /** Fresh discovery is bound to this exact session's Network; never falls back to cellular. */
    private fun matchesAirplayService(endpoint: AirplayServiceProbe.Endpoint): Boolean =
        io.github.hypercar.headunit.ReceiverCompatibility.matchesAirplayService(headUnitProfile.id,
            io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(iap2?.activePeerAddress), endpoint.instance, endpoint.model)

    private fun verifiedRouteInvitation(advertiser: CarPlayCtrlAdvertiser, network: Network): CtrlInvitation<Network>? =
        advertiser.pendingInvitationRoute(network)?.let { usableCtrlInvitation(advertiser, it) }
            ?: usableCtrlInvitation(advertiser)

    /** Both the TCP completion and native transfer checks retire their unclaimed FD before calling here. */
    private fun replacementEndpoint(
        context: Context, advertiser: CarPlayCtrlAdvertiser, network: Network, selection: Long,
        discovery: LegacyWifiAirplayFallback<Network>, endpoint: CarPlayEndpoint, route: AirplayTarget,
        fromCache: Boolean, discoveryCurrent: (() -> Boolean)?, routeInvitation: () -> CtrlInvitation<Network>?,
        cheryDiscovery: AudiCachedDiscovery<Network>?, endpoints: CarHotspotReconnect.EndpointInbox,
        receiver: String?,
        previous: LegacyWifiAirplayFallback.PortRedial<Network>? = null,
        bindingCurrent: (() -> Boolean)? = null,
    ): SelectedEndpoint? {
        val losses = wifiLosses
        fun report() = if (cheryDiscovery != null) endpoints.handoffReport(route, lateAirplayEndpoint.get())
            else lateAirplayEndpoint.get()
        val replacement = if (previous != null) previous.successor(report() ?: return null, losses) ?: return null
            else discovery.reservePortRedial(network, selection, route, routeInvitation(), fromCache,
                cheryDiscovery) ?: return null
        fun current(invite: CtrlInvitation<Network>?, snapshot: CarPlayEndpoint? = report()): Boolean {
            if (network != boundNetwork || projectionTargetEpoch.captureCarSelection() != selection ||
                !route.allowsNetwork(network.networkHandle) || !route.sourceIsCurrent) return false
            if (fromCache) {
                if (wifiLosses.observedNetworkLoss(network) || !cachedHotspotMatchesTarget()) return false
            } else if (discoveryCurrent?.invoke() != true) return false
            if (invite != null && !replacement.matchesPeer(invite.host)) return false
            return replacement.confirms(lateAirplayTarget(context, network, snapshot, invite?.host,
                preferredRoute = route, chery = cheryDiscovery != null))
        }
        fun admit(target: AirplayTarget): Boolean {
            if (cheryDiscovery == null) return synchronized(advertiser) {
                synchronized(iap2EndpointChanges) {
                    val invite = routeInvitation()
                    current(invite) && replacement.confirms(target) && replacement.begin(invite, report(),
                        if (fromCache) advertiser.acknowledgedForRedial(network, target.host) else emptyList())
                }
            }
            return discovery.admitVerifiedRedial(advertiser, iap2EndpointChanges, ::report,
                verify = { current(routeInvitation(), it) }) { used ->
                val invite = routeInvitation()
                if (losses !== wifiLosses || network != boundNetwork || ctrlAdvertiser !== advertiser ||
                    userDisconnectRequested || projectionTargetEpoch.captureCarSelection() != selection ||
                    bindingCurrent?.invoke() != true || !replacement.confirms(target) ||
                    cheryDiscovery.committedFor(network, target) == null ||
                    (invite != null && !replacement.matchesPeer(invite.host))) return@admitVerifiedRedial false
                fun start() = replacement.beginAuthenticated(losses, invite, used,
                    advertiser.acknowledgedForRedial(network, replacement::matchesPeer),
                    advertiser.redialBoundary(network, replacement::matchesPeer))
                if (previous == null) start() else discovery.admitSuccessor(previous, replacement, used, ::start)
            }
        }
        val base = if (fromCache) lateAirplayEndpoint.get() ?: return null else endpoint
        if (!current(routeInvitation()) || fromCache && base.sourceGeneration !== route.sourceGeneration) return null
        val redirected = base.copy(airPlayPort = route.port, ipAddresses = listOf(route.host), gateway = null,
            sourceGeneration = route.sourceGeneration)
        if (previous != null) log("CHERY-MDNS: 收到新的同端口 0x4301，合并本轮 ctrl 邀请，仅连接一次 port=${route.port}")
        else log("ENDPOINT: 交接前收到同一车机的新端口 ${route.port}，已关闭旧连接，本轮只拨一次新端口 cache=$fromCache")
        return SelectedEndpoint(redirected, discoveryNetwork = network, discoveryCurrent = { current(routeInvitation()) },
            verifiedReceiver = when {
                fromCache -> null
                cheryDiscovery != null -> receiver
                else -> endpoint.bluetoothHotspot?.peer
            },
            admitDiscoveryDial = ::admit, singleDiscoveryDial = true, portRedial = replacement, fromCache = fromCache)
    }

    private fun lateAirplayTarget(context: Context, network: Network, endpoint: CarPlayEndpoint?, invitedHost: String?,
                                  preferredRoute: AirplayTarget? = null, chery: Boolean = false): AirplayTarget? {
        val verified = endpoint?.let { verifyBoundAirplayEndpoint(context, it, network) } ?: return null
        return verified.reportedAirplayTarget(network.networkHandle, invitedHost, preferredRoute, chery)
    }

    private fun sameControlAddress(first: String, second: String): Boolean =
        first == second || io.github.hypercar.net.EndpointScope.sameAddressOnNetwork(first, second)

    /** A Wi-Fi-only dial can match an existing pin, but only current Bluetooth credentials can seed it. */
    private fun canLearnM2ProEndpoint(
        context: Context, attempt: Long, sockets: SessionSocketLease<Network>, receiver: String,
        target: AirplayTarget, report: CarPlayEndpoint?, invite: CtrlInvitation<Network>?,
    ): Boolean {
        val network = sockets.network
        val hotspot = currentBluetoothHotspot(attempt) ?: return false
        val source = report?.sourceGeneration ?: return false
        if (!source.isCurrent || source.rfcommRegistration <= 0 ||
            wifiLosses.boundRfcomm(network) != source.rfcommRegistration ||
            !receiver.equals(hotspot.peer, true) || !report.canRequestHotspot(hotspot) ||
            joinedNetwork != network || joinedSsid != hotspot.ssid ||
            wifiJoiner?.ownsHotspot(network, report.ssid, report.passphrase) != true) return false
        val caps = context.getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network)
        if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false) return false
        val route = verifyBoundAirplayEndpoint(context, report, network)
        val matchesReport = route?.let {
            it.airPlayPort == target.port && it.ipAddresses.any { ip -> sameControlAddress(ip, target.host) }
        } == true
        val matchesInvite = invite?.isOn(network) == true &&
            sameControlAddress(invite.host, target.host)
        return matchesReport || matchesInvite
    }

    private suspend fun connectAirplayEndpoint(
        context: Context,
        sockets: SessionSocketLease<Network>,
        initial: List<AirplayTarget>,
        advertiser: CarPlayCtrlAdvertiser,
        invitation: CtrlInvitation<Network>?,
        fromCache: Boolean,
        checkDiscoveryRoute: ((AirplayTarget) -> Unit)?,
        admitDiscoveryDial: ((AirplayTarget) -> Boolean)?,
        singleDiscoveryDial: Boolean,
        skipAttemptedPort: (AirplayTarget, () -> CtrlInvitation<Network>?) -> Boolean,
        checkBeforeDial: () -> Unit,
    ): AirplayEndpointConnector.Connected<Int>? {
        val attempt = connectionAttemptId
        val ssid = joinedSsid.takeIf { singleDiscoveryDial && joinedNetwork == sockets.network } ?: currentWifiSsid(context)
        val coordinator = iap2
        val profile = headUnitProfile.id
        val peer = coordinator?.activePeerAddress
        val mhi2q = profile == HeadUnitProfiles.AUDI_MHI2Q_ID
        val first = initial.firstOrNull()
        val hints = AirplayEndpointHints(first?.takeIf { it.verifiedNetworkHandle == null && it.sourceGeneration == null }?.port ?: 7000)
        if (first?.verifiedNetworkHandle != null || first?.sourceGeneration != null) {
            initial.distinctBy { it.host }.forEach(hints::advertised)
        }
        var tries = 0
        var failed: AirplayTarget? = null
        fun ownsDial() = connectionAttemptId == attempt && sessionLive.get() &&
            sessionSockets === sockets && boundNetwork == sockets.network && ctrlAdvertiser === advertiser &&
            iap2 === coordinator && headUnitProfile.id == profile &&
            (peer == null || coordinator?.activePeerAddress?.equals(peer, ignoreCase = true) != false)
        fun queryCurrent() = ownsDial() && sockets.isActive
        val connector = AirplayEndpointConnector(
            current = {
                val current = ownsDial()
                if (current) checkBeforeDial()
                current
            },
            now = { SystemClock.elapsedRealtime() },
            open = { target: AirplayTarget ->
                tries++
                openControlFd(context, sockets, target.host, target.port,
                    invitation?.host ?: advertiser.lastInvitation?.host,
                    if (tries == 1) CONTROL_CONNECT_TIMEOUT_MILLIS.toInt() else AIRPLAY_CONNECT_RETRY_TIMEOUT_MILLIS.toInt()) {
                    checkBeforeDial()
                    if (checkDiscoveryRoute != null) {
                        checkDiscoveryRoute(target)
                        checkBeforeDial()
                    }
                    if (!target.sourceIsCurrent) throw AirplayEndpointChanged()
                    if (admitDiscoveryDial?.invoke(target) == false) throw AirplayEndpointChanged()
                }.also { if (it == null) failed = target }
            },
            close = { fd: Int -> runCatching { ParcelFileDescriptor.adoptFd(fd).close() }; Unit },
            invalidate = { target -> invalidateRememberedEndpoint(ssid, target) },
            updates = { connected ->
                val preferred = hints.preferredRoute(connected, fromCache)
                val next = if (preferred != null && (fromCache || invitation == null)) verifiedRouteInvitation(advertiser, sockets.network)
                    else usableCtrlInvitation(advertiser, invitation)
                val unconfirmed = next?.host?.takeIf { connected == null && preferred == null }
                val report = lateAirplayEndpoint.reportForAirplayDial(fromCache, unconfirmed, failed)
                val late = lateAirplayTarget(context, sockets.network, report, next?.host, preferredRoute = preferred)
                    ?.takeUnless { skipAttemptedPort(it) { next } }
                val newInvite = if (invitation == null) next?.let {
                    hints.invitation(it, it.host, connected, portlessRoute = if (mhi2q) connected ?: first else null)
                } else null
                when {
                    late != null -> { log("ENDPOINT: 本轮 iAP2 更新 → $late"); listOf(hints.advertised(late)) }
                    newInvite != null && next != null -> {
                        val target = newInvite
                        log("ENDPOINT: 新 ctrl 邀请 host=${next.host} → $target dualStack=${target.confirmsDualStackInvite(next.host)}")
                        listOf(target)
                    }
                    else -> emptyList()
                }
            },
            discover = discover@{ remaining ->
                val timeout = minOf(1_500L, remaining)
                val invitedHost = usableCtrlInvitation(advertiser, invitation)?.host
                val failedInvite = invitedHost?.takeIf { host -> !fromCache && ':' in host &&
                    failed?.let { sameControlAddress(it.host, host) } == true }
                // Leave Audi's proactive discovery budget alone unless a real IPv6 invitation failed.
                if (profile == "audi_mib3" && failedInvite == null) return@discover emptyList()
                val identity = io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(coordinator?.activePeerAddress ?: peer)
                log("ENDPOINT: 旧目标暂不可用，在网络 #${sockets.network} 重新查询 _airplay._tcp（最多 ${timeout}ms）")
                val fresh = AirplayServiceProbe(context, ::log).browse(sockets.network, timeout, strictNetwork = true,
                    startQuery = ::queryCurrent, continueQuery = ::queryCurrent) { endpoint ->
                    (invitedHost == null || endpoint.addresses.any { address ->
                        io.github.hypercar.net.EndpointScope.sameAddressOnNetwork(address, invitedHost)
                    }) &&
                        io.github.hypercar.headunit.ReceiverCompatibility.matchesAirplayService(profile, identity, endpoint.instance, endpoint.model)
                }
                if (!queryCurrent()) return@discover emptyList()
                if (fresh != null) {
                    log("ENDPOINT: 重新发现 → ${fresh.host}:${fresh.port}（${fresh.instance}）")
                    val handle = sockets.network.networkHandle
                    val proof = if (fromCache) null else verifyDualStackService(context, sockets.network, fresh)
                    if (failedInvite != null) {
                        val retries = hints.retryAfterIpv6Failure(failed, failedInvite, handle, proof)
                        if (retries.isNotEmpty()) {
                            log("ENDPOINT: IPv6 失败，优先回退同一服务 IPv4 network=#${sockets.network} " +
                                "invite=$failedInvite target=${retries.first()} instance=${fresh.instance} srv=${fresh.targetHost}")
                            return@discover retries
                        }
                        log("ENDPOINT: 未核实同网双栈地址，保留 IPv6 network=#${sockets.network} " +
                            "failed=$failed srv=${fresh.targetHost}:${fresh.port} addresses=${fresh.addresses} " +
                            "sameResponder=${fresh.dualStackAddresses.isNotEmpty()}")
                    }
                    if (profile == "audi_mib3") return@discover emptyList()
                    val addresses = if (invitedHost == null) fresh.addresses else listOf(invitedHost)
                    addresses.map { address -> hints.advertised(AirplayTarget(address, fresh.port, handle,
                        dualStack = proof?.takeIf { it.ipv4 == address })) }
                } else {
                    log("ENDPOINT: 无新服务，保留 ctrl 广播与 iAP2，限时等待新端点/服务启动")
                    emptyList()
                }
            },
            pause = { delay(400) },
            networkHandle = sockets.network.networkHandle,
            allowTarget = { target -> singleDiscoveryDial ||
                !skipAttemptedPort(target) { usableCtrlInvitation(advertiser, invitation) } },
        )
        if (singleDiscoveryDial) return connector.connectOnce(initial.single())
        val recoveryRoute = lateAirplayTarget(context, sockets.network, retainedAirplayAddress(),
            usableCtrlInvitation(advertiser, invitation)?.host)
        return connector.connect(listOfNotNull(recoveryRoute) + initial, AIRPLAY_CONNECT_WINDOW_MILLIS, fromCache, oncePerRoute = mhi2q)
    }

    /** 本轮控制连接与后续媒体连接共用固定 Network，不轮询其他 Wi-Fi/默认网络。 */
    private suspend fun openControlFd(
        context: Context,
        sockets: SessionSocketLease<Network>,
        host: String,
        port: Int,
        invitedHost: String?,
        timeoutMillis: Int = CONTROL_CONNECT_TIMEOUT_MILLIS.toInt(),
        beforeConnect: () -> Unit = {},
    ): Int? {
        var acquiredFd: Int? = null
        try {
            return withContext(Dispatchers.IO) {
                val startedAt = SystemClock.elapsedRealtime()
                var local = "unknown"
                try {
                    val fd = openTcpFd(sockets, host, port, timeoutMillis, beforeConnect) { local = it }
                    acquiredFd = fd
                    log("NET +${stageMs()}ms ✓ $host:$port 已连通（固定网络 #${sockets.network}，耗时 ${SystemClock.elapsedRealtime()-startedAt}ms，fd=$fd）invite=$invitedHost local=$local")
                    fd
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("NET: 控制 socket 失败 network=#${sockets.network} $host:$port invite=$invitedHost local=$local ${error.javaClass.simpleName}: ${error.message}；${describeNetwork(context, sockets.network)}")
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            // withContext may discard a detached fd when cancellation races its return.
            acquiredFd?.let { runCatching { ParcelFileDescriptor.adoptFd(it).close() } }
            throw cancelled
        }
    }

    /** 手机当前挂着的 Wi-Fi 网络（很可能就是用户手动连上的车机热点）。 */
    private fun wifiNetworks(context: Context): List<Network> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return runCatching {
            cm.allNetworks.filter { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(emptyList())
    }

    // ---------------------------------------------------------------- socket 供给（移交 Rust）


    /** 按蓝牙 MAC 核对系统配对，缺 BLUETOOTH_CONNECT 时返回 null。 */
    @android.annotation.SuppressLint("MissingPermission")
    private fun bondedDeviceOf(mac: String): BluetoothDevice? = runCatching {
        android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            ?.bondedDevices
            ?.firstOrNull { it.address.equals(mac, ignoreCase = true) }
    }.getOrNull()

    @android.annotation.SuppressLint("MissingPermission")
    private fun bondedNameOf(mac: String): String? = runCatching { bondedDeviceOf(mac)?.name }.getOrNull()

    private fun isDesktopHotspotPeer(profileId: String, mac: String): Boolean {
        val peer = io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(mac) ?: bondedNameOf(mac)
        return io.github.hypercar.headunit.ReceiverCompatibility.isDesktopReceiver(profileId, peer)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun manualCachedHotspotTarget(context: Context, profileId: String): String? {
        val explicit = sessionTargetCar()
        if (!explicit.isNullOrBlank()) return explicit
        val bonded = runCatching {
            android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                ?.bondedDevices
                ?.mapNotNull { it.address }
                ?.toSet()
        }.getOrNull().orEmpty()
        if (bonded.isEmpty()) return null
        val candidates = SettingsStore.pairedCars.mapNotNullTo(mutableSetOf()) { record ->
            val peer = record.substringBefore('|')
            peer.takeIf {
                bonded.any { b -> b.equals(peer, ignoreCase = true) } &&
                    !isDesktopHotspotPeer(profileId, peer) &&
                    PairingEvidence.read(context.filesDir, peer).mayDropProfiles
            }
        }
        return CarHotspotReconnect.resolveManualTarget(
            explicitTarget = null,
            activePeer = iap2?.activePeerAddress,
            currentAclReceiver = cachedHotspotAcl.currentReceiver(SystemClock.elapsedRealtime()),
            pairedCandidates = candidates,
        )
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun carHotspotCacheBlockReason(context: Context, profileId: String, receiver: String): String? {
        CarHotspotPhasePolicy.cacheResumeBlockReason(profileId)?.let { return it }
        val paired = SettingsStore.isCarPaired(receiver) && PairingEvidence.read(context.filesDir, receiver).mayDropProfiles
        return CarHotspotReconnect.credentialBlockReason(target = receiver, bonded = bondedDeviceOf(receiver)?.address,
            paired = paired, desktop = isDesktopHotspotPeer(profileId, receiver))
    }
    /**
     * 配对身份自愈：**文件是主、SharedPreferences 是备份**。
     *
     * 车机记住的是这条配对的 pairingId + 公钥；身份文件一旦丢失就会重新生成密钥，
     * 车机认为「新设备」→ 第二次上车连不上、只有两边删配对才能恢复（现场 2026-10-25）。
     * 这里在每次下发引擎配置前对齐两处：
     *  - 文件缺失 + 有备份 → 写回文件（**不会**重新生成，保住车机那边的配对）
     *  - 文件存在 → 更新备份（升级/换机后仍可恢复）
     */
    private fun ensurePairingIdentity(identity: PairingIdentityFiles.Location) {
        val path = identity.file
        val key = identity.backupKey
        val backup = if (key == null) SettingsStore.pairingIdentityBackup
            else SettingsStore.receiverPairingIdentityBackup(key)
        runCatching {
            if (!path.exists()) {
                if (backup.isNotBlank()) {
                    path.writeText(backup)
                    log("PAIR: 身份文件缺失——已用备份恢复（车机侧配对保持有效）")
                }
            }
            if (path.exists()) {
                val text = path.readText().trim()
                if (text.isNotBlank() && text != backup) {
                    if (key == null) SettingsStore.pairingIdentityBackup = text
                    else SettingsStore.saveReceiverPairingIdentityBackup(key, text)
                    log("PAIR: 已备份配对身份到设置（换机/清缓存后可恢复）")
                }
                val pairingId = text.substringBefore(' ')
                if (pairingId.isNotBlank()) log("PAIR: 当前身份 pairingId=$pairingId")
            }
        }.onFailure { log("PAIR: 身份自愈失败 - ${it.message}") }
    }


    /**
     * 解析 AirPlay 端点地址：**链路本地 IPv6（fe80::）必须带 scope** 才能连。
     *
     * 不带 scope 时 Android 直接回 `EINVAL`——连接包根本发不出去（2026-10-25 23:58 现场：
     * DiPlay 的 0x4301 只给 fe80::db93:…，控制端口每个尝试都是 2ms 内 EINVAL）。
     * 补 `%wlan0` 后控制通道能通，但**事件通道/数据通道**同样走这里，所以必须集中在一处。
     * 依次尝试 %wlan0 / %wlan1 / %ap0 / %wlan2，再枚举本机所有非回环网卡名。
     */
    private fun resolveEndpoint(host: String, port: Int, network: Network? = null): java.net.InetSocketAddress {
        val raw = host.trim()
        val linkLocal = io.github.hypercar.net.EndpointScope.isLinkLocal(raw)
        if (network != null) {
            val cm = appContext()?.getSystemService(ConnectivityManager::class.java)
            val scoped = io.github.hypercar.net.EndpointScope.onNetwork(raw,
                if (linkLocal && !raw.contains('%')) cm?.getLinkProperties(network)?.interfaceName else null)
            return java.net.InetSocketAddress(network.getAllByName(scoped).first(), port)
        }
        if (!linkLocal || raw.contains('%')) {
            return java.net.InetSocketAddress(raw, port)
        }
        val names = buildList {
            add("wlan0"); add("wlan1"); add("ap0"); add("wlan2")
            runCatching {
                java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.filter { it.isUp && !it.isLoopback }
                    ?.forEach { add(it.name) }
            }
        }.distinct()
        for (name in names) {
            val addr = runCatching { java.net.InetAddress.getByName("$raw%$name") }.getOrNull()
            if (addr != null) return java.net.InetSocketAddress(addr, port)
        }
        return java.net.InetSocketAddress(raw, port)
    }

    @Volatile private var sessionSockets: SessionSocketLease<Network>? = null

    private fun openTcpFd(sockets: SessionSocketLease<Network>, host: String, port: Int, timeout: Int,
        beforeConnect: () -> Unit = {}, observeLocal: ((String) -> Unit)? = null): Int =
        sockets.open(
            create = { Socket() },
            bind = { network, socket -> network.bindSocket(socket) },
            connect = {
                it.tcpNoDelay = true
                val target = resolveEndpoint(host, port, sockets.network)
                beforeConnect()
                try {
                    it.connect(target, timeout.coerceAtLeast(1_000))
                } finally {
                    if (observeLocal != null) runCatching { it.localSocketAddress?.toString()?.let(observeLocal) }
                }
            },
            handoff = { socket ->
                val fd = ParcelFileDescriptor.fromSocket(socket).detachFd()
                fd
            },
        )

    private fun pairingRecoveryAllowed(
        recovery: ReceiverKeyRecovery, receiver: String, current: CarPlayEndpoint, network: Network,
        target: AirplayTarget, handoff: AirplayHandoff, begin: Boolean, wifiId: Long, bluetoothOnly: Boolean,
    ): Boolean {
        val coordinator = iap2 ?: return false
        val ssid = current.ssid ?: return false
        if (joinedNetwork != network || joinedSsid != ssid || unverifiedInvitationNetwork == network ||
            !current.canRequestHotspot(currentBluetoothHotspot(connectionAttemptId)) ||
            (wifiId == 0L && !coordinator.isSessionActive) || !target.sourceIsCurrent) return false
        val cm = appContext()?.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        val visible = CarWifiPolicy.visibleSsid(info?.ssid)
        val joiner = wifiJoiner
        val owns = joiner?.ownsHotspot(network, ssid, current.passphrase) == true
        if (visible != null && visible != ssid || !owns && (visible == null || joiner?.ownsLiveRequest(network) == true) ||
            !matchesAdvertisedAp(network, current.bluetoothHotspot?.bssid, info)) return false
        val link = cm.getLinkProperties(network) ?: return false
        // NBT Evo can advertise itself as DNS with an unspecified default gateway.
        val hosts = link.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway } + link.dnsServers
        val direct = hosts.any { sameControlAddress(it.hostAddress ?: return@any false, target.host) }
        val route = handoff.confirmsDiscovery(target, network.networkHandle)
        val bluetoothRoute = recovery.matchesBluetoothRoute(current, target, network.networkHandle, owns)
        if (bluetoothOnly && (begin || wifiId != 0L || !bluetoothRoute)) return false
        val wifiKey = if (wifiId == 0L) null else io.github.hypercar.iap2.WifiIap2Bridge.verifiedMfiKey(wifiId)
        val knownPeer = knownWifiReceiver(ssid)
        val bonded = bondedDeviceOf(receiver) != null
        if (begin || bluetoothOnly) mediaLog.offer("PAIR: recovery route direct=$direct discovery=$route bluetoothRoute=$bluetoothRoute " +
            "ownsHotspot=$owns bonded=$bonded knownPeer=${receiver.equals(knownPeer, true)}")
        return recovery.allow(begin, current, coordinator.activeRegistration, coordinator.activePeerAddress,
            knownPeer, bonded, direct || route || bluetoothRoute, wifiId, wifiKey,
            if (wifiId > 0L) coordinator.endedRegistration else null)
    }

    private fun socketProvider(sockets: SessionSocketLease<Network>, pending: () -> Boolean,
        recovery: (Boolean, Long, Boolean) -> Boolean) = object : RustCoreBridge.SocketProvider {
        override fun pairingRecoveryPending() = runCatching(pending).getOrDefault(false)

        override fun pairingRecoveryAllowed(begin: Boolean, wifiIapId: Long): Boolean =
            runCatching { recovery(begin, wifiIapId, false) }.getOrDefault(false)

        override fun pairingRecoveryBluetooth(): Boolean =
            runCatching { recovery(false, 0L, true) }.getOrDefault(false)

        override fun bindTimingFd(fd: Int): Boolean = runCatching {
            sockets.open(
                create = { ParcelFileDescriptor.fromFd(fd) },
                bind = { network, duplicate -> network.bindSocket(duplicate.fileDescriptor) },
                connect = {},
                handoff = { true },
            )
        }.onFailure { log("TIMING: bind to network=#${sockets.network} failed: ${it.message}") }.getOrDefault(false)

        override fun openTcpFd(host: String, port: Int, timeoutMs: Int): Int = runCatching {
            openTcpFd(sockets, host, port, timeoutMs)
        }.onFailure { socketFailure(sockets, "TCP", host, port, it) }.getOrElse { -1 }

        override fun openUdpFd(host: String, port: Int): Int = runCatching {
            sockets.open(
                create = { DatagramSocket(null as java.net.SocketAddress?) },
                bind = { network, socket -> network.bindSocket(socket) },
                connect = {
                    if (port == 0) it.bind(java.net.InetSocketAddress(0))
                    else it.connect(resolveEndpoint(host, port, sockets.network))
                },
                handoff = { udp ->
                    val fd = ParcelFileDescriptor.fromDatagramSocket(udp).detachFd()
                    fd
                },
            )
        }.onFailure { socketFailure(sockets, "UDP", host, port, it) }.getOrElse { -1 }
    }

    private fun socketFailure(sockets: SessionSocketLease<Network>, type: String, host: String, port: Int, error: Throwable) {
        log("NET: $type socket 失败 network=#${sockets.network} $host:$port ${error.javaClass.simpleName}: ${error.message}")
    }

    // ---------------------------------------------------------------- Rust 回调

    private var lastAudioPlaying = false
    private val closedPipelineGeneration = java.util.concurrent.atomic.AtomicLong(0)

    private val rustListener = object : RustCoreBridge.EventListener {
        private var activationGeneration = 0L
        private var activationKey = ""
        private var activationReports = 0
        override fun onPipeline(json: String) { acceptPipeline(json, null) }
        @Synchronized fun acceptPipeline(json: String, bmwHandoff: BmwHandoffDiagnostics?,
            hud: io.github.hypercar.core.HudGuidanceStatus? = null): io.github.hypercar.core.PipelineDiagnostics? {
            val parsed = io.github.hypercar.core.PipelineDiagnostics.parse(json) ?: return null
            val annotated = bmwHandoff?.annotate(parsed) ?: parsed
            val next = if (hud != null && annotated.active) annotated.copy(hudGuidance = hud) else annotated
            if (!sessionLive.get() || proactiveActivation.get()?.rejected == true) return null
            if (next.writtenFrames > 0 && next.videoChannelReady && next.recordAccepted &&
                next.videoStream == "READY" && next.generation > closedPipelineGeneration.get() &&
                next.generation >= _snapshots.value.pipeline.generation) {
                reconnectBudget.videoReady(retryReceiver(), SystemClock.elapsedRealtime())
                connectionDiagnostics.mark(connectionAttemptId, ConnectionDiagnostics.Stage.FIRST_VIDEO_FRAME)
                fallbackToRemember?.let { identity ->
                    fallbackToRemember = null
                    if (SettingsStore.savedPhoneMac.remember(identity.settingsRevision, identity.address, identity.source))
                        log("BT: 已将成功推流的稳定手机标识保存到高级设置")
                }
            }
            _snapshots.update { s ->
                if ((s.link !is LinkState.Negotiating && s.link !is LinkState.Connected) ||
                    next.generation <= closedPipelineGeneration.get() || !next.canReplace(s.pipeline)) s
                else s.withPipeline(next)
            }
            if (_snapshots.value.pipeline == next) {
                next.videoTcpEvidence?.let { connectionDiagnostics.videoSample(connectionAttemptId, engineCallbacks.current(), it) }
                // Bounded observation only: no retry, ownership claim or success inference.
                val key = "${next.activationLabel}/${next.wifiIap2}/${next.audioReady}"
                if (activationGeneration != next.generation) {
                    activationGeneration = next.generation; activationKey = ""; activationReports = 0
                }
                if (key != activationKey && activationReports < 16) {
                    activationKey = key; activationReports++
                    if (bmwHandoff?.window != null && next.wifiIap2 in listOf("WAIT_PEER_LONG", "READY_TRANSPORT")) {
                        log("BMW-HANDOFF: attempt=$connectionAttemptId core=${next.generation} ${bmwHandoff.summary(next)}")
                    }
                    log("ACTIVATION-GAP: attempt=$connectionAttemptId core=${next.generation} " +
                        "stage=${next.activationLabel} wifi_iap2=${next.wifiIap2} " +
                        "audio_setup=${next.audioReady} requestUI=${next.uiRequests}; " +
                        "Wi-Fi iAP2 observed independently; receiver presentation unconfirmed")
                    connectionDiagnostics.report().lastOrNull()?.let { log(it) }
                }
                return next
            }
            return null
        }
        override fun onState(state: String, detail: String) {
            // Only the listener installed at control-socket handoff owns a network and can end it.
            if (state == "ended" || state == "failed") {
                log("CORE: 忽略未绑定引擎的退出 state=$state detail=$detail")
                return
            }
            onEngineState(state, detail, engineCallbacks.current(), wifiLosses, sessionSockets)
        }

        fun onEngineState(state: String, detail: String, callbackOwner: Long, losses: WifiLossSnapshots<Network>,
                          sockets: SessionSocketLease<Network>?, assessmentPeer: String? = null) {
            if (state == "call_audio_stopping") {
                val token = detail.substringBefore(' ').toLongOrNull() ?: return
                val offer = detail.substringAfter(" offer=", "").toLongOrNull() ?: return
                scope.launch {
                    val status = io.github.hypercar.spike.SpikeShell.awaitCallAudioOfferStatus(token, offer)
                    if (status != null) log("CALL-AUDIO: stop endpoint token=$token offer=$offer $status")
                }
                return
            }
            if (wifiLosses !== losses) return
            if (!sessionLive.get() && state in setOf("activation", "negotiating", "connected", "failed", "ended")) return
            val engineNetwork = sockets?.network
            if ((state == "failed" || state == "ended") && sessionSockets === sockets &&
                engineCallbacks.isCurrent(callbackOwner)) sockets?.noteTransportEnded()
            val activation = proactiveActivation.get()
            if (state in setOf("failed", "ended", "error") && activation?.interceptTerminal(detail) == true) {
                if (sessionSockets === sockets && engineCallbacks.isCurrent(callbackOwner)) sockets?.noteTransportEnded()
                log("CORE: [$state] $detail")
                closedPipelineGeneration.accumulateAndGet(_snapshots.value.pipeline.generation, ::maxOf)
                _snapshots.update { s -> s.withPipeline(s.pipeline.copy(active = false, activationFailure = s.pipeline.activationFailure ?: detail)) }
                return
            }
            if (activation?.rejected == true && state != "stopping") return
            // The native terminal and both Android callbacks can arrive in any order. Only a
            // terminal that will actually tear down this engine participates in the snapshot.
            val endOldRfcomm = if (state == "failed" || state == "ended") {
                val endedSockets = checkNotNull(sockets)
                noteNetworkEvent(losses, endedSockets.network, NetworkEvent.TRANSPORT_END, callbackOwner)
                losses.first(endedSockets.network) { iap2?.captureWifiClose(endedSockets.rfcommRegistration) }
            } else null
            log("CORE: [$state] $detail")
            if (state in setOf("ended", "failed", "error", "stopping")) {
                MusicBridge.logRecentMusicClick(connectionAttemptId, callbackOwner, state)
                closedPipelineGeneration.accumulateAndGet(_snapshots.value.pipeline.generation, ::maxOf)
                _snapshots.update { s -> s.withPipeline(s.pipeline.copy(active = false)) }
            }
            if (state == "ended" || state == "error") {
                val network = engineNetwork
                appContext()?.let { context ->
                    if (network != null) log("NET-END: network=#$network reason=$detail；${describeNetwork(context, network)}")
                }
            }
            when (state) {
                "call_audio_armed" -> {
                    if (!sessionLive.get() || !sessionCallAudioEnabled) return
                    val context = appContext() ?: return
                    val token = detail.substringBefore(' ').toLongOrNull() ?: return
                    val rate = detail.substringAfter(' ').toIntOrNull() ?: return
                    val receiver = sessionReceiverMac
                    val attempt = connectionAttemptId
                    log("CALL-AUDIO: armed source=$sessionCarSource rate=$rate missing_control_mute=auto")
                    val hfpTrace = hfpTimeline.forEngine(callbackOwner)
                    scope.launch {
                        fun current() = sessionLive.get() && engineCallbacks.isCurrent(callbackOwner) &&
                            connectionAttemptId == attempt && sessionSockets === sockets &&
                            receiver.equals(sessionReceiverMac, ignoreCase = true)
                        val watchCarPlus = carPlusWechat && sessionCarSource == "carwith" &&
                            carWithEntries.provider(attempt) == CarWithSourceProvider.Oppo
                        val wechat = if ((sessionSelfCallAudio || watchCarPlus) && current())
                            WechatCallOffers.arm(token, watchCarPlus, ::current) else null
                        try {
                            CarWithCallAudio.monitor(context, token, rate, ::current, receiver, muteCompat = true,
                                watchWechat = wechat != null && watchCarPlus,
                                onOfferLink = { offer, call, knownHfpReturn -> hfpTrace?.linkOffer(token, offer, call, knownHfpReturn) }) { line ->
                                hfpTrace?.bridgeLine(line, token)
                                log(line)
                            }
                        } finally { wechat?.close() }
                    }
                }
                "activation" -> {
                    val stage = runCatching { ConnectionDiagnostics.Stage.valueOf(detail) }.getOrNull() ?: return
                    connectionDiagnostics.mark(connectionAttemptId, stage)
                    log("ACTIVATION: attempt=$connectionAttemptId core=${_snapshots.value.pipeline.generation} stage=$stage")
                    if (stage == ConnectionDiagnostics.Stage.VIDEO_CHANNEL_READY) activation?.videoReady()
                }
                "negotiating" -> {
                    SettingsStore.receiverViewport = null
                    SettingsStore.receiverMaxFps = null
                    io.github.hypercar.carui.CarDisplayLayout.state.value = null
                    io.github.hypercar.carui.CarDisplayLayout.viewAreaChoices.value = null
                    push(link = LinkState.Negotiating(detail))
                }
                "connected" -> {
                    val mac = synchronized(targetCarChanges) {
                        if (!sessionLive.get() || !engineCallbacks.isCurrent(callbackOwner) || sockets !== sessionSockets ||
                            !cachedHotspotMatchesTarget() || sockets?.acceptRecord() == false) return
                        if (sockets != null) {
                            // RECORD accepted. Only the RFCOMM registration bound to this engine's
                            // route can outlive the first-pair target selection.
                            sockets.rfcommRegistration?.let { iap2?.completeFirstPair(it) }
                        }
                        sessionHadLink = true
                        sessionReceiverMac ?: iap2?.activePeerAddress ?: aclCarMac ?: SettingsStore.targetCarMac
                    }
                    activation?.connected()
                    engineCallbacks.setProjection(callbackOwner, true)
                    sessionIdentity?.let { ensurePairingIdentity(it) }
                    val diagnosticId = connectionAttemptId
                    if (engineCallbacks.projectionOwner.value == callbackOwner && currentProjectionAudioDiagnosticScope() == null) {
                        projectionAudioDiagnosticScope = io.github.hypercar.carui.CapturePcmDiagnosticWindow.Scope(
                            diagnosticId, callbackOwner, sessionCarSource, System.nanoTime())
                    }
                    connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.CONTROL_READY)
                    connectionDiagnostics.report().lastOrNull()?.let { log(it) }
                    MusicBridge.onCarConnected(callbackOwner, diagnosticId, sessionCarSource) {
                        engineCallbacks.isCurrent(callbackOwner)
                    }
                    appContext()?.let { io.github.hypercar.carui.MusicNotificationListener.sync(it, forceLog = true) }
                    streaming = true
                    // AirPlay 控制与媒体通道已就绪，暂停经典蓝牙出站 iAP2 拨号，避免投屏期间循环握手干扰车机。
                    iap2?.pauseOutboundForWifi()
                    val receiverName = knownReceiverName(
                        mac, SettingsStore.targetCarMac, SettingsStore.targetCarName,
                        io.github.hypercar.iap2.Iap2Peer.address, io.github.hypercar.iap2.Iap2Peer.name, mac?.let(::bondedNameOf),
                    )
                    val carName = receiverName ?: headUnitProfile.label
                    val fallbackProfileId = headUnitProfile.id.takeIf { receiverName == null }
                    // 配对成功过 → 记一笔（设置页「目标车机」列表给它打「已配对」标记）。
                    // 蓝牙已配对 ≠ CarPlay 配对过：只有会话真正激活（RECORD 完成）才算。
                    runCatching {
                        // Prefer the identity used by this engine; SSID history can refer to another receiver.
                        if (mac.isNullOrBlank()) {
                            log(
                                "PAIR: ⚠ 会话成功但拿不到车机 MAC（ACL / iAP2 对端 / 目标车机都为空）" +
                                    "——本次不写「已配对」标记",
                            )
                        } else {
                            // A standby RFCOMM can be admitted before the profile guard starts.
                            // Protect that first ACL before publishing successful pairing to callbacks.
                            if (headUnitProfile.id == HeadUnitProfiles.HONDA_HFT1_ID && !SettingsStore.isCarPaired(mac)) {
                                CarProfileGuard.protectHondaFirstPair(mac, fromRecord = true)
                            }
                            SettingsStore.markCarPaired(mac, carName, fallbackProfileId)
                            sessionPhoneIdentity?.takeIf { it.first == diagnosticId && it.second.equals(mac, true) &&
                                it.second.equals(sessionReceiverMac, true) }?.let { (_, receiver, identity) ->
                                if (iap2?.rememberConfirmedPhoneIdentity(receiver, identity) == true) {
                                    ctrlDiscoveryTrace.enqueue("BMW-IDENTITY: attempt=$diagnosticId stage=confirmed peer=$receiver " +
                                        "address=${identity.address} source=${identity.source} " +
                                        "controllerMatched=${SettingsStore.confirmedId85PhoneIdentity(receiver)?.controllerMatched == true}")
                                }
                            }
                            val candidate = pendingCarHotspot.getAndSet(null)
                            val context = appContext()
                            if (context != null && candidate != null && candidate.attempt == diagnosticId &&
                                candidate.network == sessionSockets?.network && candidate.receiver.equals(mac, true)) {
                                scope.launch {
                                    autoConnectChanges.lock()
                                    try {
                                        if (connectionAttemptId == candidate.attempt && SettingsStore.isCarPaired(mac) &&
                                            PairingEvidence.read(context.filesDir, mac).mayDropProfiles) {
                                            runCatching { CarHotspotReconnect.save(context, mac, candidate.credentials) }
                                                .onFailure { log("CAR-WIFI-RESUME: 缓存保存失败（${it.javaClass.simpleName}）") }
                                        }
                                    } finally { autoConnectChanges.unlock() }
                                }
                            }
                            val rememberedSsid = sessionWifiSsid ?: joinedSsid.takeIf {
                                !headUnitProfile.usesBmwCtrlRecovery ||
                                    (joinedNetwork != null && joinedNetwork == sessionSockets?.network)
                            }
                            if (!rememberedSsid.isNullOrBlank()) {
                                SettingsStore.rememberCarNetwork(rememberedSsid, mac)
                                val network = sessionSockets?.network
                                if (context != null && network != null) scope.launch {
                                    rememberSuccessfulHotspotAp(context, mac, rememberedSsid, network, diagnosticId, callbackOwner)
                                }
                            }
                            val from = when {
                                mac.equals(iap2?.activePeerAddress, true) -> "当前 iAP2 对端"
                                mac.equals(sessionReceiverMac, true) -> "本轮凭证身份"
                                mac.equals(aclCarMac, true) -> "ACL 广播"
                                else -> "目标车机设置"
                            }
                            log(
                                "PAIR: 已记录配对车机 $carName（$mac，来源=$from）" +
                                    "——「目标车机」列表会标「已配对」",
                            )
                        }
                    }
                    push(
                        link = LinkState.Connected(
                            carName = carName,
                            sinceMillis = System.currentTimeMillis(),
                            fallbackProfileId = fallbackProfileId,
                        ),
                    )
                    // The source service already receives and caches independently.
                    val ctx = appContext()
                    if (ctx != null && carWithInstrumentMapAllowed) {
                        io.github.hypercar.core.CarWithInstrumentMap.refresh()
                    }
                    if (ctx != null && carLifeLinkTripAllowed) {
                        io.github.hypercar.navigation.AmapLinkProbe.start(ctx)
                    }
                    if (ctx != null && !sessionCarLifeMode) {
                        val connection = _snapshots.value.link as? LinkState.Connected ?: return
                        sessionUiJob?.cancel()
                        sessionUiJob = scope.launch {
                            // Shell display admission and UI redraws must not wait behind a
                            // delivered engine callback that may itself be waiting for the UI.
                            fun current() = isActive && sessionLive.get() && streaming && connectionAttemptId == diagnosticId &&
                                engineCallbacks.isCurrent(callbackOwner)
                            fun reportStartup(issue: HomeStartIssue?) {
                                _snapshots.update {
                                    if (current()) it.withHomeStartIssue(diagnosticId, connection, issue) else it
                                }
                            }
                            fun publishVideoStatus(encoding: VideoEncodingSelection?, unavailable: Boolean) {
                                val peer = assessmentPeer ?: return
                                _snapshots.update {
                                    if (it.connectionAttemptId == diagnosticId && current()) {
                                        it.copy(videoSourceStatus = VideoSourceStatus("car_ui", peer, encoding, unavailable))
                                    } else it
                                }
                            }
                            if (!current()) return@launch
                            val result = runCatching { CarUiCaster.start(ctx, diagnosticId, ::reportStartup, ::current) }
                            val error = result.exceptionOrNull()
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            if (!current()) return@launch
                            if (error !is HomeStartFailure) {
                                // An encoder rejection after a successful rebind has its own capability warning.
                                reportStartup(if (CarUiCaster.running || error is CarUiCaster.EncoderFallbackExhausted)
                                    null else HomeStartIssue.DISPLAY)
                            }
                            publishVideoStatus(CarUiCaster.videoEncoding.takeIf { result.isSuccess && CarUiCaster.running },
                                error is CarUiCaster.EncoderFallbackExhausted)
                            log("CARUI: ${result.getOrElse { "启动失败: ${it.javaClass.simpleName}: ${it.message}" }}")
                            if (CarUiCaster.running) {
                                connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.UI_STARTED)
                                io.github.hypercar.navigation.AmapLinkProbe.start(ctx)
                                CarUiCaster.monitor(ctx, diagnosticId, callbackOwner, ::current, ::publishVideoStatus)
                            }
                        }
                    }
                }
                "failed" -> {
                    MusicBridge.onCarDisconnected(callbackOwner)
                    // Negotiation failures are intercepted above. A failure after video
                    // became ready must not rebuild the native session on the old endpoint.
                    log("SESSION: 媒体会话失败，不重拨旧 RTSP 端点；等待车机重新邀请：$detail")
                    fail(detail, expectedAttempt = losses.attempt, allowReconnect = false,
                        expectedEngine = callbackOwner, endOldRfcomm = endOldRfcomm, lossNetwork = engineNetwork)
                }
                "ended" -> {
                    MusicBridge.onCarDisconnected(callbackOwner)
                    disconnect(userInitiated = false, expectedAttempt = losses.attempt,
                        expectedEngine = callbackOwner, reason = detail, endOldRfcomm = endOldRfcomm, lossNetwork = engineNetwork)
                }
                "stopping" -> { /* runDisconnect 内处理 */ }
            }
        }

        override fun onLog(line: String) {
            if (line.startsWith("AUDIO-RESOURCE:")) {
                log("$line ${MusicBridge.audioListenerSnapshot}")
            } else {
                log(line)
            }
        }

        override fun onQueuedMediaDiagnostic(line: String, eventWallMs: Long) {
            mediaLog.tryOffer(line, eventWallMs)
        }

        override fun onCarWithReopenForEngine(attempt: Long, startup: Boolean, ticket: Long, hintOwner: Long) {
            // Source retries span media activations. Only the hint belongs to this engine.
            scope.launch {
                try {
                    if (!CarLifeSourcePolicy.shouldReopen(sessionCarSource, startup)) return@launch
                    val ctx = appContext() ?: return@launch
                    fun current() = sessionLive.get() && connectionAttemptId == attempt && sessionCarLifeMode &&
                        RustCoreBridge.nativeCarWithReopenCurrent(attempt, ticket)
                    if (!current()) return@launch
                    var submitted = false
                    fun admit() = current() && (submitted ||
                        RustCoreBridge.nativeCarWithSubmitReopen(attempt, ticket).also { submitted = it })
                    if (sessionSystemCarLife) {
                        if (!admit()) return@launch
                        if (startup && RustCoreBridge.nativeSystemListenerRefused(attempt, ticket)) {
                            if (carWithEntries.systemReconnect(attempt, SystemClock.elapsedRealtime())) {
                                recoverSystemListener(ctx, attempt, ticket)
                            }
                            return@launch
                        }
                        if (!current()) return@launch
                    }
                    val reason = when {
                        startup && sessionSystemCarLife -> "仍在等待系统 CarLife+ 首帧"
                        startup -> "恢复源端启动"
                        else -> "收到车机显示尺寸或帧率声明"
                    }
                    log("CARWITH-START: $reason，处理本机车联入口 attempt=$attempt")
                    val result = if (sessionSystemCarLife) {
                        if (startup && current()) engineCallbacks.deliver(hintOwner) {
                            _snapshots.update { it.withCarLifeRefusal(attempt, sessionCarSource) }
                        }
                        waitForSystemCarLife(ctx, attempt)
                    } else launchCarWith(ctx, attempt, canStart = ::admit)
                    log("CARWITH-START: attempt=$attempt $result")
                } finally {
                    RustCoreBridge.nativeCarWithFinishReopen(attempt, ticket)
                }
            }
        }

        override fun onForceKeyFrame() {
            io.github.hypercar.carui.CarUiCaster.requestKeyFrame()
        }

        override fun onViewAreaChoices(revision: Long, uuid: String, targets: IntArray) {
            io.github.hypercar.carui.CarDisplayLayout.viewAreaChoices.value =
                if (sessionLive.get() && !sessionCarLifeMode && targets.isNotEmpty())
                    io.github.hypercar.carui.CarDisplayLayout.ViewAreaChoices(revision, uuid, targets.toList())
                else null
        }

        override fun onDisplayLayout(width: Int, height: Int, viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int,
                                     safeX: Int, safeY: Int, safeWidth: Int, safeHeight: Int, drawOutside: Boolean,
                                     statusBarEdge: Int, rightHandDrive: Boolean, allowsFocus: Boolean) {
            if (!sessionCarLifeMode) io.github.hypercar.carui.CarReceiverUi.setFocusTransferAllowed(allowsFocus)
            io.github.hypercar.carui.CarDisplayLayout.state.value = io.github.hypercar.carui.DisplayLayout(
                width, height,
                io.github.hypercar.carui.DisplayRect(viewX, viewY, viewWidth, viewHeight),
                io.github.hypercar.carui.DisplayRect(safeX, safeY, safeWidth, safeHeight), drawOutside,
                io.github.hypercar.carui.CarDockEdge.fromReceiver(statusBarEdge, rightHandDrive),
                rightHandDrive = rightHandDrive,
            )
        }

        override fun onNightMode(night: Boolean) {
            io.github.hypercar.carui.CarReceiverUi.setLegacyNight(night)
            log("CARUI: 车机日夜模式 night=$night")
        }

        override fun prepareCarWithDialer(): java.util.function.BooleanSupplier? {
            if (!sessionCarLifeMode || sessionSystemCarLife) return null
            val context = appContext() ?: return null
            return prepareIdleDialer(
                epoch = { io.github.hypercar.carui.CarCallPopup.epoch() },
                idle = {
                    io.github.hypercar.carui.CarCellularCall.readPhoneState(context) == android.telephony.TelephonyManager.CALL_STATE_IDLE &&
                        context.getSystemService(android.telecom.TelecomManager::class.java)?.isInCall == false &&
                        io.github.hypercar.carui.CarCallPopup.current(context) == null
                },
            )
        }

        override fun onReceiverUi(kind: String, payload: String) {
            io.github.hypercar.carui.CarReceiverUi.handle(kind, payload, externalSource = sessionCarLifeMode)
        }

        override fun onMediaKey(usage: Int) = prepareMediaKey(usage).invoke()

        override fun prepareMediaKey(usage: Int): () -> Unit {
            val context = appContext()
            val receipt = MusicBridge.keyReceipt(usage, context)
            val earlyResume = receipt.engine == 0L && CarMediaKeys.playbackKey(usage) && usage != 0xB1
            val attempt = connectionAttemptId
            val engine = RustCoreBridge.nativeVoiceKeyToken()
            val track = io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack()
            val cellularEpoch = io.github.hypercar.carui.CarCallPopup.epoch(includeWechat = false)
            val wechatEpoch = io.github.hypercar.carui.WechatCalls.epoch
            val phone = usage == 0xb0020 || usage == 0xb0026
            val scan = usage == 0xb3 || usage == 0xb4
            val call = if (phone && context != null) io.github.hypercar.carui.CarCallPopup.current(context) else null
            val callAction = call?.hidAction(usage)
            val deadline = android.os.SystemClock.elapsedRealtime() + 1_000L
            val current = {
                engine != 0L && sessionLive.get() && connectionAttemptId == attempt &&
                    RustCoreBridge.nativeVoiceKeyToken() == engine &&
                    (!earlyResume || (android.os.SystemClock.elapsedRealtime() - receipt.timeMs in 0 until 1_000 &&
                        io.github.hypercar.carui.CarCallPopup.epoch(includeWechat = false) == cellularEpoch &&
                        io.github.hypercar.carui.WechatCalls.epoch === wechatEpoch &&
                        io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() == track)) &&
                    (!phone || android.os.SystemClock.elapsedRealtime() <= deadline) &&
                    (!(phone || scan) || io.github.hypercar.carui.CarCallPopup.epoch(includeWechat = false) == cellularEpoch) &&
                    (!(scan || call?.wechat == true) || io.github.hypercar.carui.WechatCalls.epoch === wechatEpoch) &&
                    (!scan || io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() == track)
            }
            return action@{
                if (!current() || scan && android.os.SystemClock.elapsedRealtime() > deadline) return@action
                val consoleKey = io.github.hypercar.carui.CarConsoleKey.fromInput(usage)
                if (consoleKey != null) {
                    if (!sessionCarLifeMode) io.github.hypercar.carui.CarUiCaster.onConsoleKey(consoleKey)
                } else if (phone) {
                    if (call != null && callAction != null && context != null) call.dispatch(context, callAction, current)
                } else if (context != null) {
                    MusicBridge.onCarMediaKey(context, usage, receipt = receipt, current = current)
                }
            }
        }

        override fun onMicrophonePcm(owner: Long, token: Long, pcm: ByteArray, rate: Int, end: Boolean) {
            val attempt = connectionAttemptId
            if (!sessionLive.get() || connectionAttemptId != attempt) return
            if (owner != 0L && RustCoreBridge.nativeVoiceKeyToken() != owner) return
            appContext()?.let { context ->
                io.github.hypercar.voice.VoiceAssistantController.onCarMicrophonePcm(
                    context = context,
                    owner = owner,
                    token = token,
                    pcmBytes = pcm,
                    rate = rate,
                    end = end,
                )
            }
        }

        override fun onVoiceAssistant() {
            val attempt = connectionAttemptId
            if (!sessionLive.get()) return
            if (SettingsStore.selfVoiceAssistantMode == "amap") {
                appContext()?.let { io.github.hypercar.carui.MapController.wakeAmapVoice(it) }
                return
            }
            io.github.hypercar.carui.CarVoiceAssistant.wake {
                sessionLive.get() && connectionAttemptId == attempt
            }
        }

        override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {
            if (audioPlaying != lastAudioPlaying) {
                lastAudioPlaying = audioPlaying
                log("AUDIO: playing=$audioPlaying ducking=$ducking")
            }
            // 用 update（CAS）而不是读-改-写：每秒一次，与 log() 的读-改-写并发会吞掉日志行。
            _snapshots.update { s ->
                s.withMediaStats(
                    video = s.video.copy(fps = fps, frames = frames, kbps = kbps),
                    audio = s.audio.copy(playing = audioPlaying, ducking = ducking),
                )
            }
        }
    }

    @Volatile
    private var appCtx: android.content.Context? = null

    private val mediaKeyGateCounts = linkedMapOf<String, Long>()
    private var mediaKeyGateLastLog = 0L
    private var mediaKeyGateDetails = 0

    /** Fixed reason labels only: no report bytes, identity or media metadata. */
    @Synchronized
    private fun mediaKeyGateDiagnostic(reason: String) {
        mediaKeyGateCounts[reason] = (mediaKeyGateCounts[reason] ?: 0L) + 1
        val now = System.nanoTime() / 1_000_000L
        if (now - mediaKeyGateLastLog >= 10_000) {
            mediaKeyGateLastLog = now
            mediaKeyGateDetails = 0
            log("MEDIA-KEY-GATE: totals=$mediaKeyGateCounts")
        }
        if (mediaKeyGateDetails++ < 8) log("MEDIA-KEY-GATE: result=$reason")
    }

    /** CSM workers may outlive a UI stop; validate again on MusicBridge's dispatch thread. */
    internal fun onCarMediaSeek(position: Long, track: io.github.hypercar.iap2.Iap2NowPlayingTrack, current: () -> Boolean) {
        val attempt = connectionAttemptId
        val deadline = android.os.SystemClock.elapsedRealtime() + 1_000L
        if (!sessionLive.get() || !current()) return
        MusicBridge.seekFromCar(position, track) {
            sessionLive.get() && connectionAttemptId == attempt &&
                android.os.SystemClock.elapsedRealtime() <= deadline && current()
        }
    }

    fun onIap2MediaKey(usage: Int, wifiIap2: Boolean, receivedNanos: Long = System.nanoTime(), current: () -> Boolean): Long? {
        val attempt = connectionAttemptId
        if (!sessionLive.get()) { mediaKeyGateDiagnostic("session-not-live"); return null }
        if (!current()) { mediaKeyGateDiagnostic("transport-not-current"); return null }
        if (usage == 0xb5 || usage == 0xb6) bmwKeyWindow?.let { window ->
            if (attempt == window.attempt && receivedNanos >= window.started && engineCallbacks.isCurrent(window.owner)) {
                val changed = window.observe(wifiIap2, if (wifiIap2) io.github.hypercar.iap2.WifiIap2Bridge.trackKeys(window.owner, window.id)
                    else iap2?.trackKeys(window.peer, attempt))
                if (changed) mediaSummaryWrites.trySend(Unit)
            }
        }
        if (CarLifeSourcePolicy.nativeTrackKey(sessionCarSource, usage)) {
            val registration = if (sessionProfile?.id == HeadUnitProfiles.BMW_ID85.id) {
                engineCallbacks.trackRegistration { sessionLive.get() && connectionAttemptId == attempt && current() }
            } else null
            val token = RustCoreBridge.nativeVoiceKeyToken()
            val queued = token != 0L && sessionLive.get() && connectionAttemptId == attempt && current() &&
                RustCoreBridge.nativeSendTrackKey(token, usage, wifiIap2, receivedNanos, registration)
            mediaKeyGateDiagnostic(if (queued) "native-track-queued" else "native-track-dropped")
            // HID and iAP2 share one route decision and deduplication gate in Rust.
            return null
        }
        if (usage == 0xcf || usage == 0x100cf) {
            val token = RustCoreBridge.nativeVoiceKeyToken()
            if (token != 0L && sessionLive.get() && connectionAttemptId == attempt && current()) {
                mediaKeyGateDiagnostic("voice-forward")
                if (RustCoreBridge.nativeSendVoiceKey(token, if (usage == 0xcf) 2 else 3, wifiIap2)) return token
            } else mediaKeyGateDiagnostic(if (token == 0L) "voice-no-token" else "voice-session-changed")
            return null
        }
        val context = appContext()
        if (context == null) { mediaKeyGateDiagnostic("no-context"); return null }
        val receipt = MusicBridge.iap2Receipt(usage, context, receivedNanos)
        if (receipt == null) {
            mediaKeyGateDiagnostic("stale-track")
            return null
        }
        mediaKeyGateDiagnostic("music-queued")
        val reported = java.util.concurrent.atomic.AtomicBoolean()
        MusicBridge.onCarMediaKey(context, usage, source = if (wifiIap2) "wifi-iap2" else "bluetooth-iap2", receipt = receipt) {
            val allowed = sessionLive.get() && connectionAttemptId == attempt && current()
            if (!reported.getAndSet(true))
                mediaKeyGateDiagnostic(if (allowed) "music-thread-accepted" else "music-thread-session-changed")
            allowed
        }
        return null
    }

    /** Fallback for iAP2 AcceptCall/EndCall when Android InCallService is unbound (e.g. CarWith or notification calls). */
    internal fun handleBmwCallCommand(command: io.github.hypercar.iap2.Iap2CallCommand, receivedMs: Long,
                                      current: () -> Boolean): Boolean {
        val keys = bmwPhoneKeys ?: return false
        val key = keys.prepare(0, receivedMs, command) { bmwPhoneKeys === keys && current() } ?: return false
        key.run()
        return true
    }

    internal fun onIap2CallCommandFallback(
        context: Context,
        command: io.github.hypercar.iap2.Iap2CallCommand,
        current: () -> Boolean,
    ) {
        val attempt = connectionAttemptId
        fun live() = sessionLive.get() && connectionAttemptId == attempt && current()
        if (!live()) return
        val carWith = sessionCarSource == "carwith"
        fun target(): io.github.hypercar.carui.CarCallPopup? {
            val popup = io.github.hypercar.carui.CarCallPopup.current(context)
            if (!carWith) return popup
            return io.github.hypercar.carui.CarCallPopup.carWithTarget(popup,
                io.github.hypercar.carui.CarCellularCall.readPhoneState(context))
        }
        val call = target() ?: return
        val action = call.fallbackAction(command, carWith) ?: return
        if (carWith) {
            val usage = if (action == io.github.hypercar.carui.CarCallAction.ANSWER) 0xb0020 else 0xb0026
            val token = RustCoreBridge.nativeVoiceKeyToken()
            val queued = token != 0L && call == target() && live() &&
                RustCoreBridge.nativeSendPhoneKey(token, usage)
            log("CALL-CONTROL: fallback source=carwith action=$action queued=$queued")
            return
        }
        call.dispatch(context, action, ::live)
        log("CALL-CONTROL: fallback source=$sessionCarSource action=$action")
    }

    private fun appContext(): android.content.Context? = appCtx
    internal val applicationResources get() = appCtx?.resources

    private fun bluetoothName(device: BluetoothDevice): String? =
        try { device.name } catch (_: SecurityException) { null }

    private fun pickHost(endpoint: CarPlayEndpoint): String? = endpoint.preferredAirplayHost()

    private fun citroenReconnectRoute(
        context: Context, coordinator: Iap2Coordinator,
    ): CitroenPairedReconnect.Route<Network>? {
        val network = boundNetwork ?: return null
        val ssid = joinedSsid?.takeIf { joinedNetwork == network && it.isNotBlank() } ?: return null
        if (network == unverifiedInvitationNetwork || hotspotHandoff.discoveryToken() == null ||
            wifiLosses.observedNetworkLoss(network)) return null
        val receiver = CitroenPairedReconnect.pairedReceiver(
            ssid, SettingsStore.knownCarNetworks, sessionTargetCar(), coordinator.activePeerAddress, wifiReceiverMac,
        ) { SettingsStore.isCarPaired(it) && PairingEvidence.read(context.filesDir, it).mayDropProfiles } ?: return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val info = caps.transportInfo as? android.net.wifi.WifiInfo
        val visible = CarWifiPolicy.visibleSsid(info?.ssid)
        val actualAp = CarWifiApMemory.normalize(info?.bssid)
        val savedAp = SettingsStore.carHotspotBssid(receiver, ssid)
        val owned = wifiJoiner?.let { it.ownsLiveRequest(network) && !it.requiresDifferentHotspot(ssid) } == true
        if (visible != null && visible != ssid || !owned && visible == null && (actualAp == null || actualAp != savedAp) ||
            savedAp != null && actualAp != null && savedAp != actualAp) return null
        val gateway = cm.getLinkProperties(network)?.routes.orEmpty()
            .filter { it.isDefaultRoute }
            .mapNotNull { it.gateway as? java.net.Inet4Address }
            .mapNotNull { it.hostAddress }
            .distinct().singleOrNull() ?: return null
        return CitroenPairedReconnect.Route(network, ssid, receiver, gateway)
    }

    private suspend fun selectAuthenticatedEndpoint(
        context: Context, coordinator: Iap2Coordinator, advertiser: CarPlayCtrlAdvertiser,
        endpoints: CarHotspotReconnect.EndpointInbox,
        discovery: AudiCachedDiscovery<Network>, attempt: Long, selection: Long,
        legacy: LegacyWifiAirplayFallback<Network>? = null,
    ): SelectedEndpoint? {
        if (discovery.dialed) return null
        val network = boundNetwork ?: return null
        val losses = wifiLosses
        val monitor = sessionNetworkMonitor ?: return null
        val profile = headUnitProfile.id
        val source = coordinator.activeEndpointSource
        val listener = advertiser.readyListenerGeneration(network)
        val peer = coordinator.activePeerAddress
        val live = legacy?.binding?.takeIf { it.network == network && legacy.isCurrent(it, selection) }
        val request = wifiJoiner
        val receiver: String
        val window: AudiCachedDiscovery.Window<Network>
        val ownsNetwork: () -> Boolean
        if (live != null) {
            if (profile != HeadUnitProfiles.CHERY_H3_ID || !hasFreshWifiCredentials(live.credentials, attempt)) return null
            receiver = live.credentials.bluetoothHotspot?.peer ?: return null
            window = discovery.observeChery(attempt, live, listener, peer, source, SystemClock.elapsedRealtime()) ?: return null
            ownsNetwork = { legacy.isCurrent(live, selection) && joinedSsid == live.credentials.ssid }
        } else {
            if (request == null || hotspotHandoff.provisionalRequest(network) !== request) return null
            val join = discovery.joinFor(network, request, selection) ?: return null
            val saved = join.credentials
            receiver = join.receiver
            window = discovery.observe(profile, attempt, network, listener, join, peer, source, SystemClock.elapsedRealtime())
                ?: return null
            ownsNetwork = {
                joinedSsid == saved.ssid && hotspotHandoff.provisionalRequest(network) === request &&
                    request.ownsHotspot(network, saved.ssid, saved.passphrase) &&
                    wifiReceiverMac.equals(receiver, true) && discovery.joinFor(network, request, selection) === join
            }
        }
        if (window.searched) return null
        fun pending() = advertiser.blocksAvailabilityOn(network) || endpoints.hasPendingActivation() ||
            (live == null && endpoints.latestFreshCredentials() != null) ||
            (profile == HeadUnitProfiles.CHERY_H3_ID && advertiser.pendingInvitationRoute(network) != null)
        fun bindingCurrent() = sessionLive.get() && connectionAttemptId == attempt && !userDisconnectRequested &&
            projectionTargetEpoch.captureCarSelection() == selection && headUnitProfile.id == profile &&
            iap2 === coordinator && coordinator.activeEndpointSource === window.source && window.source.authenticatedDiscoveryLink(attempt) &&
            ctrlAdvertiser === advertiser && advertiser.readyListenerGeneration(network) == window.listener &&
            boundNetwork == network && joinedNetwork == network && sessionNetworkMonitor === monitor &&
            wifiLosses === losses && !losses.observedNetworkLoss(network) && wifiJoiner === request && ownsNetwork()
        fun current() = bindingCurrent() && discovery.allows(window, ::pending) &&
            (if (live == null) cachedHotspotMatchesTarget() else hasFreshWifiCredentials(live.credentials, attempt))
        if (!discovery.ready(window, SystemClock.elapsedRealtime()) || !current()) return null

        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val initialLink = cm.getLinkProperties(network) ?: return null
        fun hotspotHosts(link: android.net.LinkProperties? = cm.getLinkProperties(network)): Set<String> {
            if (link == null || window.chery &&
                (initialLink.interfaceName.isNullOrBlank() || link.interfaceName != initialLink.interfaceName)) return emptySet()
            val gateways = link.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway }
            return (gateways + listOfNotNull(link.dhcpServerAddress)).filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }.toSet()
        }
        val hosts = hotspotHosts(initialLink)
        if (hosts.isEmpty()) return null
        val brand = if (profile == HeadUnitProfiles.CHERY_H3_ID) "CHERY" else "AUDI"
        val tag = "$brand-MDNS: attempt=$attempt network=#$network source=${if (live == null) "paired_cache" else "live"}"
        log("$tag 蓝牙认证已完成，等待邀请已满 5 秒，查询本轮网络的 AirPlay 服务")
        var interrupted = false
        fun keepSearching() = current().also { if (!it) interrupted = true }
        val service = AirplayServiceProbe(context, ::log).browse(network, strictNetwork = true,
            startQuery = ::keepSearching, continueQuery = ::keepSearching, preserveDirectIpv4 = true,
            verifyByFamily = window.chery) {
            window.endpoint(it, hosts) != null && matchesAirplayService(it)
        }
        if (interrupted) return null
        val verified = autoConnectChanges.withLock {
            if (!current()) return null
            val candidate = service?.let { window.endpoint(it, hotspotHosts()) }
            candidate?.let { verifyBoundAirplayEndpoint(context, it, network) }
        }
        if (verified == null || service == null) {
            window.searched = true
            log("$tag 未核实车机自报端点，保留监听，等待 0x4301 或 ctrl 邀请")
            return null
        }
        if (window.chery && ':' !in service.host && service.srvResponder?.contains(':') == true) {
            log("$tag 已核实车机双栈重复应答，保留本轮 IPv4 热点自报端点 port=${service.port}")
        }
        fun routeCurrent() = window.endpoint(service, hotspotHosts()) != null && current()
        fun admit(target: AirplayTarget): Boolean {
            // A slow LinkProperties query must not block ctrl ACK admission or 0x4301 publication.
            if (target.host != service.host || target.port != service.port || target.sourceGeneration !== window.source ||
                target.verifiedNetworkHandle != network.networkHandle || !routeCurrent()) return false
            return synchronized(advertiser) {
                synchronized(iap2EndpointChanges) {
                    bindingCurrent() && discovery.admit(window, SystemClock.elapsedRealtime(), losses,
                        service.proofExpiresAtMs, ::pending)
                }
            }
        }
        if (!routeCurrent()) return null
        log("$tag 已核实车机自报端点 ${service.host}:${service.port}，仅尝试一次")
        awaitingCarInvitation = false
        return SelectedEndpoint(verified, discoveryNetwork = network, discoveryCurrent = ::routeCurrent,
            dualStack = verifyDualStackService(context, network, service, window.chery), verifiedReceiver = receiver,
            admitDiscoveryDial = ::admit, singleDiscoveryDial = true, discoveryBindingCurrent = ::bindingCurrent)
    }

    private suspend fun probeRememberedEndpoint(
        context: Context,
        coordinator: Iap2Coordinator,
    ): SelectedEndpoint? {
        val currentSsid = currentWifiSsid(context)
        val saved = SettingsStore.lastAirplayEndpoint
        val desktop = io.github.hypercar.headunit.ReceiverCompatibility.isDesktopReceiver(headUnitProfile.id,
            io.github.hypercar.iap2.Iap2Peer.softwareIdentityFor(coordinator.activePeerAddress))
        val remembered = RememberedAirplayEndpoint.parse(saved, currentSsid, desktop) ?: return null
        val (host, port) = remembered
        // Use the real control connection once, without a connect/disconnect preflight which
        // can make a single-controller receiver close its service before nativeStart.
        log("SESSION: 使用本车网络缓存 $host:$port 作为候选；实际连接失败后失效并重新发现")
        if (headUnitProfile.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID) {
            mediaLog.offer("TOYOTA-SESSION: attempt=$connectionAttemptId cached_endpoint=$host:$port")
        }
        return SelectedEndpoint.remembered(currentSsid, host, port)
    }

    /**
     * 等一个真正可用的端点（有 IP），期间把 0x5703（热点凭据）与 0x4301（AirPlay 端口/地址）
     * 两次回调合并成一份，并每 [ENDPOINT_PROGRESS_MILLIS] 报一次进度。
     *
     * 为什么不能取第一个回调：两条消息分工不同，0x5703 只有 ssid/psk（没有 IP/端口），
     * 0x4301 才带端口与车机地址，先后顺序由车机决定。WinPlay 实测 0x5703 先到、
     * 0x4301 晚 143ms（真车同理）。取首个回调 = 拿凭据那一份去要 IP，必然立刻失败。
     *
     * **拿到 0x5703 就立刻入网 + 广播 `_carplay-ctrl._tcp`**（不等 0x4301）：
     * 真车（Audi MIB3 / BMW）是「在 WiFi 上发现手机 ctrl 服务 → `GET /ctrl-int/1/connect`
     * 邀请 → 邀请成功才下发 0x4301」。若等 0x4301 才入网，两边互等，永远拿不到端点
     * （cardeck 在奥迪上实测的死锁；hypercar 旧流程同样只有 0x4301 一条来源）。
     *
     * 逐条消费 0x5703/0x4301；定时等待只消费唤醒信号。提交缓存网络邀请前检查排队中的现场凭据。
     */
    private suspend fun awaitUsableEndpoint(
        context: Context,
        coordinator: Iap2Coordinator,
        lastSeen: AtomicReference<CarPlayEndpoint?>,
        advertiser: CarPlayCtrlAdvertiser,
        endpointWait: EndpointWait,
        hasInvitationWifiFailure: Boolean,
        waitingIdentityHint: () -> String?,
        manual: Boolean,
        endpoints: CarHotspotReconnect.EndpointInbox,
        joinHints: AtomicReference<CarPlayEndpoint?>,
        lastRequestedCredentials: AtomicReference<CarWifiRequestIdentity?>,
        audiDiscovery: AudiBoundDiscovery<Network>,
        legacyWifiDiscovery: LegacyWifiAirplayFallback<Network>,
        citroenReconnect: CitroenPairedReconnect<Network>?,
        manualBmw: BmwManualReconnect?,
        caff: CaffAttempt,
        cachedHotspotTrigger: () -> CarHotspotReconnect.RestoreAttempt.Trigger?,
        submitCachedHotspot: (CarHotspotReconnect.RestoreAttempt.Trigger, () -> Unit) -> Boolean,
    ): SelectedEndpoint? = withTimeoutOrNull(ENDPOINT_TIMEOUT_MILLIS) {
        val diagnosticId = connectionAttemptId
        val discoveryProfile = headUnitProfile.id
        val discoveryTarget = projectionTargetEpoch.captureCarSelection()
        val chery = discoveryProfile == HeadUnitProfiles.CHERY_H3_ID
        val audiMib3 = discoveryProfile == HeadUnitProfiles.AUDI_MIB3.id
        val invitationOnly = !endpointWait.allowProbes
        // Audi's bound discovery also accepts its receiver's alternate service names.
        val allowLegacyWifiDiscovery = !invitationOnly && !headUnitProfile.requireFreshCtrlInvite && !audiMib3
        val lincoln = headUnitProfile.id == HeadUnitProfiles.LINCOLN_ID
        val bmwRecovery = headUnitProfile.usesBmwCtrlRecovery
        // A provisional hotspot alone cannot activate AirPlay. MIB3 additionally requires
        // current RFCOMM authentication and an on-link AirPlay advertisement from the AP.
        val profileRequiresActivation = headUnitProfile.requireAirplayActivation
        val observedStations = java.util.concurrent.ConcurrentHashMap<Network, android.net.wifi.WifiInfo>()
        val shellProbe = DualWifiShellProbe()
        if (!bmwRecovery) prepareInvitationNetwork(context, advertiser, observedStations, shellProbe, endpoints::hasPendingCredentials)
        val requireActivation = invitationOnly || profileRequiresActivation
        if (requireActivation) {
            awaitingCarInvitation = true
            if (KnownWifiWaitCopy.waitsForHeadUnitEndpoint(headUnitProfile.id)) {
                log(KnownWifiWaitCopy.endpointOpening())
                if (!hasInvitationWifiFailure) push(link = LinkState.Negotiating(KnownWifiWaitCopy.ENDPOINT_STEP))
            } else {
                log("SESSION: 等待本轮 ctrl 邀请或 iAP2 端点；保持蓝牙监听与 Wi-Fi 广播")
                if (!hasInvitationWifiFailure) push(link = LinkState.Negotiating("等待车机开启 CarPlay"))
            }
        }
        if (!requireActivation && manualBmw?.waiting != true && legacyWifiDiscovery.attemptedPortRedial(boundNetwork, discoveryTarget) == null &&
            !endpoints.hasPendingCredentials() && hotspotHandoff.discoveryToken() != null) {
            val remembered = probeRememberedEndpoint(context, coordinator)
            if (remembered != null && advertiser.lastInvitePeerIp == null &&
                boundNetwork?.let { advertiser.pendingInvitationRoute(it) } == null && !endpoints.hasPendingActivation()) {
                awaitingCarInvitation = false
                return@withTimeoutOrNull remembered
            }
        }

        var densoProbe: Job? = null
        fun hasFreshCredentials(endpoint: CarPlayEndpoint?): Boolean = hasFreshWifiCredentials(endpoint, diagnosticId)
        var cachedWifiReceiver: String? = null
        var cachedWifiJob: Job? = null
        val pendingManualCache = manualBmw?.let { BmwManualReconnect.PendingCache() }
        var cachedWifiJoin: CarHotspotReconnect.CachedJoin? = null
        var cacheAcl: CarHotspotReconnect.AclTrigger.Edge? = null
        var savedAutojoinForAcl: Triple<CarHotspotReconnect.AclTrigger.Edge, String, Boolean>? = null
        var lastCacheSkip: String? = null
        fun logCacheSkip(reason: String) {
            if (lastCacheSkip == reason) return
            lastCacheSkip = reason
            log("CAR-WIFI-RESUME: attempt=$diagnosticId trigger=${if (manual) "manual" else "acl"} skipped=$reason")
        }

        fun effectiveCacheTarget(): String? =
            cachedHotspotTarget() ?: if (manual) manualCachedHotspotTarget(context, headUnitProfile.id) else null

        fun endpointWifiReady(freshCredentials: Boolean): Boolean = endpoints.canUseEndpoint(
            hasCache = cachedWifiReceiver != null && cachedWifiReceiver.equals(effectiveCacheTarget(), ignoreCase = true),
            carNetworkReady = boundNetwork?.let { it != unverifiedInvitationNetwork } == true,
            freshCredentials = freshCredentials,
        )

        suspend fun acceptIap2Endpoint(endpoint: CarPlayEndpoint, arrival: CarPlayEndpoint? = null): CarPlayEndpoint? {
            if (headUnitProfile.requireFreshCtrlInvite) return null
            return autoConnectChanges.withLock {
                synchronized(iap2EndpointChanges) {
                    if (!cachedHotspotMatchesTarget() || !endpoints.accepts(endpoint) ||
                        !endpointWifiReady(freshCredentials = false)) return@withLock null
                    val verified = verifyBoundAirplayEndpoint(context, endpoint, boundNetwork) ?: return@withLock null
                    if (legacyWifiDiscovery.attemptedPortRedial(boundNetwork, discoveryTarget)?.matches(verified, arrival) == true)
                        return@withLock null
                    if (pickHost(verified) == null) return@withLock null
                    val automaticProvisionalWifi = !manual && hotspotHandoff.provisionalNetwork != null
                    if (!CarHotspotReconnect.canUseIap2Activation(
                            automaticProvisionalWifi, automaticProvisionalWifi && hasFreshCredentials(endpoint),
                        )) return@withLock null
                    boundNetwork?.let(hotspotHandoff::confirm)
                    verified
                }
            }
        }

        val networkWake = Channel<Unit>(Channel.CONFLATED)
        suspend fun scheduleCachedWifi(next: CarPlayEndpoint? = null) {
            val running = cachedWifiJob?.takeIf { it.isActive }
            if (running != null) {
                val acl = cacheAcl ?: return
                if (cachedHotspotAcl.isCurrent(acl, SystemClock.elapsedRealtime())) return
                running.cancelAndJoin()
                logCacheSkip("acl_no_longer_current")
            }
            val trigger = cachedHotspotTrigger() ?: return
            val receiver = trigger.receiver
            val acl = trigger.acl
            if (endpoints.hasPendingCredentials() || hasFreshCredentials(next) ||
                hasFreshCredentials(joinHints.get()) || hasFreshCredentials(standbyEndpoint.get())) {
                logCacheSkip("fresh_credentials")
                return
            }
            if (boundNetwork != null && boundNetwork != unverifiedInvitationNetwork) {
                logCacheSkip("existing_wifi_binding")
                return
            }
            if (wifiJoiner != null) {
                logCacheSkip("existing_wifi_request")
                return
            }
            val saved = runCatching { CarHotspotReconnect.load(context, receiver) }.getOrElse {
                logCacheSkip("cache_read_failed error=${it.javaClass.simpleName}")
                return
            }
            if (saved == null) { logCacheSkip("cache_missing"); return }
            fun cacheMatchesReceiver() = CarHotspotReconnect.cacheSsidMatchesReceiver(saved.ssid, receiver, SettingsStore.knownCarNetworks)
            if (!cacheMatchesReceiver()) { logCacheSkip("cache_ssid_has_other_receiver"); return }
            cachedWifiReceiver = receiver
            cacheAcl = acl
            val profileId = headUnitProfile.id
            val cachedJoin = CarHotspotReconnect.CachedJoin(receiver, saved)
            cachedWifiJoin = cachedJoin
            fun latestCredentials() = endpoints.latestFreshCredentials()
                ?: joinHints.get()?.takeIf(::hasFreshCredentials)
                ?: standbyEndpoint.get()?.takeIf(::hasFreshCredentials)
            cachedWifiJob = launch {
                val pairedManual = manualBmw?.accepts(receiver) == true
                if (pairedManual) manualBmw?.track(checkNotNull(coroutineContext[Job]), cachedJoin)
                if (acl == null) delay(2_000)
                fun restoreBlockReason(): String? = when {
                    !sessionLive.get() || connectionAttemptId != diagnosticId || userDisconnectRequested ||
                        ctrlAdvertiser !== advertiser -> "attempt_changed"
                    headUnitProfile.id != profileId ||
                        projectionTargetEpoch.captureCarSelection() != discoveryTarget ||
                        !(if (acl == null) effectiveCacheTarget() else cachedHotspotTarget()).equals(receiver, true) ->
                        "target_or_profile_changed"
                    acl != null && !automaticConnectionAllowed -> "automatic_disabled_or_paused"
                    acl != null && !cachedHotspotAcl.isCurrent(acl, SystemClock.elapsedRealtime()) -> "acl_no_longer_current"
                    coordinator.activePeerAddress?.equals(receiver, true) == false -> "different_active_peer"
                    !cacheMatchesReceiver() -> "cache_ssid_has_other_receiver"
                    latestCredentials()?.let { !cachedJoin.sharesSubmission(it, bmwRecovery) } == true -> "fresh_credentials"
                    advertiser.hasUnresolvedOrPublishedInvite -> "ctrl_invitation_pending"
                    !CarHotspotReconnect.canReplaceBinding(boundNetwork, unverifiedInvitationNetwork, joinedSsid, saved.ssid) ->
                        "existing_wifi_binding"
                    wifiJoiner != null -> "existing_wifi_request"
                    else -> carHotspotCacheBlockReason(context, profileId, receiver)
                }
                restoreBlockReason()?.let { logCacheSkip(it); return@launch }
                val preferLocal = acl != null && runCatching {
                    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
                    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
                    val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val info = caps.transportInfo as? android.net.wifi.WifiInfo
                    val requestable = SpecifierPermissions.isReady(context) &&
                        WifiJoiner.supportedSecurity(context, saved.securityType, saved.passphrase) != null &&
                        WifiJoiner.canRequestHotspot(saved.ssid, saved.passphrase, saved.securityType)
                    CarHotspotReconnect.preferLocalRequest(requestable,
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                        possibleCarWifi = wifi && CarWifiPolicy.handoffSourceSsid(info?.ssid, saved.ssid) == null)
                }.getOrDefault(false)
                if (preferLocal) log("CAR-WIFI-RESUME: attempt=$diagnosticId prefer_local_only=true default_validated=true")
                // Skip both the shell query and the grace period, never the live station/ctrl checks.
                val savedAutojoin = if (!preferLocal && acl != null && ShizukuTools.isReady) {
                    savedAutojoinForAcl?.takeIf { it.first === acl && it.second == saved.ssid }?.third ?: run {
                        val remaining = CarHotspotReconnect.systemAutojoinWaitMillis(acl,
                            SystemClock.elapsedRealtime(), savedAutojoin = true)
                        io.github.hypercar.spike.SpikeShell.hasSavedWifiWithAutojoin(saved.ssid, remaining)?.also {
                            savedAutojoinForAcl = Triple(acl, saved.ssid, it)
                        } ?: false
                    }
                } else false
                restoreCarHotspot(context, acl, pairedManual,
                    cachedJoin, savedAutojoin, advertiser, ::restoreBlockReason, ::logCacheSkip,
                    latestCredentials = ::latestCredentials,
                    onBound = if (!audiMib3 && !chery) null else { network, request ->
                        audiDiscovery.cached.bound(network, request, discoveryTarget, cachedJoin)
                    },
                    onRetained = { networkWake.trySend(Unit) }) { stillNeedsNetwork, request ->
                    endpoints.submitCachedWifi(advertiser, {
                        restoreBlockReason() == null && stillNeedsNetwork() &&
                            (!pairedManual || latestCredentials() == null)
                    }) {
                        cachedJoin.submitAfterAdmission({ submitCachedHotspot(trigger, it) }, request)
                    }
                }
            }
            if (manualBmw?.accepts(receiver) == true)
                cachedWifiJob?.invokeOnCompletion { endpoints.signalStateChanged() }
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val fastWatch = if (bmwRecovery && cm != null) {
            val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                private fun wake(network: Network) {
                    if (sessionLive.get() && connectionAttemptId == diagnosticId &&
                        ctrlAdvertiser === advertiser && boundNetwork.let { it == null || it == network }) networkWake.trySend(Unit)
                }
                override fun onAvailable(network: Network) = wake(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    updateWifiStation(observedStations, network, caps)
                    wake(network)
                }
                override fun onLost(network: Network) {
                    observedStations.remove(network)
                    wake(network)
                }
                override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) = wake(network)
            }
            runCatching {
                cm.registerNetworkCallback(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
            }.getOrNull()?.let { callback }
        } else null
        fun currentCitroenRoute(): CitroenPairedReconnect.Route<Network>? {
            if (citroenReconnect == null || invitationOnly || !sessionLive.get() || userDisconnectRequested ||
                connectionAttemptId != diagnosticId || headUnitProfile.id != HeadUnitProfiles.CITROEN.id ||
                projectionTargetEpoch.captureCarSelection() != discoveryTarget ||
                ctrlAdvertiser !== advertiser || iap2 !== coordinator || endpoints.hasPendingActivation() ||
                advertiser.hasUnresolvedOrPublishedInvite) return null
            return citroenReconnectRoute(context, coordinator)
        }
        suspend fun selectCitroenReconnect(candidate: CitroenPairedReconnect.Route<Network>?): SelectedEndpoint? {
            val reconnect = citroenReconnect ?: return null
            val route = reconnect.candidate(candidate, SystemClock.elapsedRealtime()) ?: return null
            fun current() = currentCitroenRoute() == route
            val mdns = AirplayServiceProbe(context, ::log).browse(route.network, timeoutMillis = 1_000,
                strictNetwork = true, startQuery = ::current) { service ->
                current() && service.addresses.any { sameControlAddress(it, route.gateway) }
            }
            if (!current()) return null
            val endpoint = CarPlayEndpoint(
                ssid = route.ssid, passphrase = null, airPlayPort = mdns?.port ?: GATEWAY_FALLBACK_PORT,
                deviceIdentifier = null, publicKeyHex = null, sourceVersion = null,
                ipAddresses = listOf(route.gateway), gateway = route.gateway, requiresBoundAirplayRoute = true,
            )
            val verified = verifyBoundAirplayEndpoint(context, endpoint, route.network) ?: return null
            if (!current()) return null
            var dialStarted = false
            fun admitDial(target: AirplayTarget): Boolean = synchronized(advertiser) {
                synchronized(iap2EndpointChanges) {
                    if (!current() || !sameControlAddress(target.host, route.gateway)) false
                    else if (dialStarted) true
                    else reconnect.beginDial(route, SystemClock.elapsedRealtime()).also { started ->
                        dialStarted = started
                    }
                }
            }
            log("CITROEN-RESUME: attempt=$diagnosticId paired gateway=${route.gateway} port=${verified.airPlayPort}")
            awaitingCarInvitation = false
            return SelectedEndpoint(verified, discoveryNetwork = route.network, discoveryCurrent = ::current,
                verifiedReceiver = route.receiver, fallbackPort = GATEWAY_FALLBACK_PORT, admitDiscoveryDial = ::admitDial)
        }
        suspend fun selectLegacyWifiDiscovery(): SelectedEndpoint? {
            if (!allowLegacyWifiDiscovery || chery) return null
            val binding = legacyWifiDiscovery.binding ?: return null
            val network = binding.network
            val credentials = binding.credentials
            val receiver = credentials.bluetoothHotspot?.peer ?: return null
            val request = wifiJoiner
            val monitor = sessionNetworkMonitor ?: return null
            val listenerGeneration = advertiser.readyListenerGeneration(network)
            val now = SystemClock.elapsedRealtime()
            legacyWifiDiscovery.observeListener(binding, listenerGeneration, now)
            if (listenerGeneration == null || !legacyWifiDiscovery.readyToBrowse(binding, now)) return null
            val box = HeadUnitProfiles.isWirelessAdapter(discoveryProfile)
            fun activationPending() = endpoints.hasPendingActivation() ||
                advertiser.blocksAvailabilityOn(network) ||
                advertiser.pendingInvitationRoute(network) != null ||
                usableCtrlInvitation(advertiser)?.isOn(network) == true
            fun scopeCurrent() = sessionLive.get() && connectionAttemptId == diagnosticId &&
                discoveryTarget == projectionTargetEpoch.captureCarSelection() && headUnitProfile.id == discoveryProfile &&
                !headUnitProfile.requireFreshCtrlInvite && iap2 === coordinator && ctrlAdvertiser === advertiser &&
                legacyWifiDiscovery.isCurrent(binding, discoveryTarget) && boundNetwork == network && joinedNetwork == network &&
                joinedSsid == credentials.ssid && sessionNetworkMonitor === monitor && wifiJoiner === request &&
                !wifiLosses.observedNetworkLoss(network) && hasFreshCredentials(credentials) &&
                advertiser.readyListenerGeneration(network) == listenerGeneration
            fun current() = scopeCurrent() && !activationPending()
            if (!current()) return null
            fun linkProperties() = context.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(network)
            val policy = LegacyWifiAirplayFallback.ResponderPolicy.forProfile(discoveryProfile)
            fun hotspotHosts(link: android.net.LinkProperties): Set<String> {
                // Some NBT Evo networks publish the receiver as DNS without a usable default gateway.
                val gateways = link.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway }
                if (box) return (gateways + link.dnsServers).filterNot { it.isAnyLocalAddress }
                    .mapNotNull { it.hostAddress }.toSet()
                return LegacyWifiAirplayFallback.hotspotHosts(gateways, link.dnsServers, link.dhcpServerAddress) {
                    onAirplayLink(link, it)
                }
            }
            fun gatewayEndpoint(): CarPlayEndpoint? {
                if (requireActivation) return null
                val gateway = linkProperties()?.routes?.asSequence()?.filter { it.isDefaultRoute && it.hasGateway() }
                    ?.mapNotNull { it.gateway as? java.net.Inet4Address }?.firstOrNull() ?: return null
                return LegacyWifiAirplayFallback.gatewayEndpoint(credentials, gateway,
                    headUnitProfile.gatewayPorts(GATEWAY_FALLBACK_PORT).first())
            }
            val initialLink = linkProperties() ?: return null
            val initialHosts = hotspotHosts(initialLink)
            val hostsKnown = initialHosts.isNotEmpty()
            if (!hostsKnown && policy == LegacyWifiAirplayFallback.ResponderPolicy.HOTSPOT_ONLY) return null
            if (!scopeCurrent() || !legacyWifiDiscovery.beginBrowse(binding, now, activationPending())) return null
            val tag = if (box) "BOX-MDNS: attempt=$diagnosticId network=#$network"
                else "LEGACY-WIFI-MDNS: attempt=$diagnosticId profile=$discoveryProfile network=#$network"
            val gateways = initialLink.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway?.hostAddress }
            val (v6, v4) = initialHosts.partition { ':' in it }
            log("$tag 0x5703 入网且邀请等待窗已过 policy=$policy gateways=$gateways dns=${initialLink.dnsServers.map { it.hostAddress }} " +
                "dhcp=${initialLink.dhcpServerAddress?.hostAddress} hosts_v4=$v4 hosts_v6=$v6")
            fun endpoint(service: AirplayServiceProbe.Endpoint, report: (String) -> Unit = {}): CarPlayEndpoint? {
                val link = linkProperties() ?: return null
                if (link.interfaceName != initialLink.interfaceName) return null
                return LegacyWifiAirplayFallback.endpoint(credentials, service, hotspotHosts(link), policy, report)
            }
            fun verify(candidate: CarPlayEndpoint) = verifyBoundAirplayEndpoint(context, candidate, network)?.singlePreferredHost()
            val reported = mutableSetOf<String>()
            fun verifiedEndpoint(service: AirplayServiceProbe.Endpoint): CarPlayEndpoint? {
                var reason = "link_changed"
                val candidate = endpoint(service) { reason = it }
                val verified = candidate?.let(::verify)
                if (reported.size < 8) {
                    if (candidate != null && verified == null) reason = "bound_route_rejected"
                    val detail = "host=${service.host} port=${service.port} srv_source=${service.srvResponder} " +
                        "direct=${service.directResponder} result=$reason"
                    if (reported.add(detail)) log("$tag $detail")
                }
                return verified
            }
            val service = AirplayServiceProbe(context, ::log).browse(network, strictNetwork = true,
                startQuery = ::current, continueQuery = ::current, directIpv4Only = box && !hostsKnown,
                preserveDirectIpv4 = box, verifyByFamily = policy == LegacyWifiAirplayFallback.ResponderPolicy.MISSING_FAMILY
            ) { verifiedEndpoint(it) != null }
            val selected = autoConnectChanges.withLock {
                if (!current()) return@withLock null
                val mdns = service?.let(::verifiedEndpoint)
                if (mdns != null) mdns to true else gatewayEndpoint()?.let(::verify)?.let { it to false }
            }
            if (selected == null || !current()) {
                val reason = when {
                    !scopeCurrent() -> "scope_changed"
                    activationPending() -> "activation_pending"
                    else -> "no_verified_endpoint"
                }
                log("$tag 未拨号 result=$reason，继续等待车机邀请或 iAP2 端点")
                return null
            }
            val (verified, viaMdns) = selected
            val selectedHost = verified.ipAddresses.single()
            val selectedPort = verified.airPlayPort
            val dial = LegacyWifiAirplayFallback.Dial()
            fun routeCurrent(): Boolean {
                if (!scopeCurrent() || !dial.allows(::activationPending)) return false
                val route = if (viaMdns) service?.let { endpoint(it) } else gatewayEndpoint()
                return route != null && route.airPlayPort == selectedPort && selectedHost in route.ipAddresses
            }
            fun admitDial(target: AirplayTarget) = synchronized(advertiser) {
                synchronized(iap2EndpointChanges) {
                    routeCurrent() && target.host == selectedHost && target.port == selectedPort &&
                        target.allowsNetwork(network.networkHandle) && dial.begin(::activationPending)
                }
            }
            val source = if (viaMdns) "mDNS" else "车机热点网关"
            log("LEGACY-WIFI-MDNS: attempt=$diagnosticId 已核实 $source ${verified.ipAddresses}:$selectedPort，只拨号一次")
            awaitingCarInvitation = false
            return SelectedEndpoint(verified, discoveryNetwork = network, discoveryCurrent = ::routeCurrent,
                dualStack = if (viaMdns && service != null) verifyDualStackService(context, network, service) else null,
                verifiedReceiver = receiver, admitDiscoveryDial = ::admitDial, singleDiscoveryDial = true)
        }
        try {
            if (bmwRecovery) prepareInvitationNetwork(context, advertiser, observedStations, shellProbe, endpoints::hasPendingCredentials)
            if (manualBmw?.waiting != true) scheduleCachedWifi()
            var usable: CarPlayEndpoint? = null
            var awaitingWifi: CarPlayEndpoint? = null
            val waitingSince = SystemClock.elapsedRealtime()
            var progressAt = waitingSince + ENDPOINT_PROGRESS_MILLIS
            var partialKey: String? = null
            var advertisedSsid: String? = null
            var pendingFreshCtrl: CarHotspotReconnect.BoundCtrlPublication<Network>? = null
            fun freshBmwCtrlRevision(publication: CarHotspotReconnect.BoundCtrlPublication<Network>): Long? {
                if (wifiLosses.observedNetworkLoss(publication.network) ||
                    !publication.isCurrent(boundNetwork, currentBluetoothHotspot(diagnosticId))) return null
                return endpoints.ctrlRevisionFor(publication.credentials) {
                    advertiser.revisionForBoundCredentials(publication.network, publication.credentialRevision)
                }
            }
            fun publishFreshBmwCtrl(publication: CarHotspotReconnect.BoundCtrlPublication<Network>, revision: Long): Boolean {
                val hotspot = publication.credentials.bluetoothHotspot ?: return false
                return advertiser.ensureForNetwork(hotspot.ssid, network = publication.network,
                    verifiedRevision = revision, verifiedReceiver = hotspot.peer,
                    proofStillCurrent = {
                        publication.isCurrent(boundNetwork, currentBluetoothHotspot(diagnosticId)) &&
                            advertiser.revisionForBoundCredentials(publication.network, publication.credentialRevision) == revision &&
                            bmwCtrlPublicationRouteCurrent(context, advertiser, publication.network, hotspot.ssid,
                                hotspot.peer, hotspot.bssid)
                    })
            }
            var selectedInvite: CtrlInvitation<Network>? = null
            var inviteFallbackPort: Int? = null
            suspend fun selectCtrlEndpoint(): CarPlayEndpoint? {
                val invite = autoConnectChanges.withLock {
                    val current = usableCtrlInvitation(advertiser) ?: return@withLock null
                    if (legacyWifiDiscovery.attemptedPortRedial(boundNetwork, discoveryTarget)?.invitation === current)
                        return@withLock null
                    endpoints.whenCredentialsDrained { current.takeIf { it.isOn(boundNetwork) } }
                } ?: return null
                selectedInvite = invite
                val base = lastSeen.get()?.takeIf { it.sourceIsCurrent }
                log("SESSION: ✓ 车机已邀请（${invite.host}）——用它当 AirPlay 端点")
                if (bmwRecovery && invite.verifiedReceiver != null &&
                    !coordinator.isSessionActive && coordinator.sessionStartCount <= roundSessionBaseline) {
                    log("BMW-RESUME: attempt=$diagnosticId stage=wifi_only_invite peer=${invite.verifiedReceiver} network=#${invite.network}")
                }
                val ports = headUnitProfile.invitationPorts(base?.takeIf {
                    headUnitProfile.id == HeadUnitProfiles.AUDI_MHI2Q_ID && !it.fromInvite && !it.proactive &&
                        it.ipAddresses.any { address -> sameControlAddress(address, invite.host) }
                }?.airPlayPort)
                inviteFallbackPort = ports.getOrNull(1)
                return CarPlayEndpoint(
                    ssid = joinedSsid ?: base?.ssid,
                    passphrase = null,
                    airPlayPort = ports.first(),
                    deviceIdentifier = base?.deviceIdentifier,
                    publicKeyHex = base?.publicKeyHex,
                    sourceVersion = base?.sourceVersion,
                    ipAddresses = listOf(invite.host),
                    gateway = invite.host,
                    fromInvite = true,
                )
            }
            // 静默网关试探：只在「等待期间出现新 WiFi」或「当前 WiFi 正是 iAP2 给的车机热点」
            // 时各试一次（每个 SSID 一次），避免对家里已有的 WiFi（可能有 Apple TV 占着 7000）误连。
            var observedSsid: String? = null
            val probedSsid = HashSet<String>()
            // 网段主动扫描也只在「当前 SSID 就是车机热点」且还没扫过时做一次
            val localScanned = HashSet<String>()
            while (usable == null) {
                if (coordinator.isListening) connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.BLUETOOTH_LISTENING)
                if (coordinator.isSessionActive) connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.IAP2_STARTED)
                if (boundNetwork != null) connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.WIFI_BOUND)
                val arrived = endpoints.receive(ENDPOINT_TICK_MILLIS, networkWake.takeIf { fastWatch != null })
                val sharedReport = pendingManualCache?.takeReady(endpoints)
                val incoming = arrived ?: sharedReport
                if (incoming == null && manualBmw?.waiting == true && advertiser.observedInvitation() != null) {
                    usable = selectCtrlEndpoint()
                    if (usable != null) continue
                }
                val verify = manualBmw?.verification(endpoints, incoming)
                val held = verify ?: manualBmw?.takeAfterCtrl(endpoints, incoming) { manualCtrlPending(advertiser, it) }
                if (manualBmw?.awaitingCtrl == true) continue
                val next = if (verify != null && incoming == null) {
                    // Network callbacks may precede DHCP. Do not enter another association
                    // wait or submit a new request while the system finishes connecting.
                    val hotspot = verify.report.bluetoothHotspot ?: continue
                    val network = hotspotAssociation(context, hotspot, manualStations = observedStations).network
                    if (network != null && CarWifiPolicy.hasUsableAddress(cm?.getLinkProperties(network)) &&
                        endpoints.canResumeCredentials(verify.report)) {
                        log("BMW-RESUME: attempt=$diagnosticId stage=verify_system network=#$network reuseOnly=true")
                        verify.report
                    } else null // Keep the existing saved-network and dual-STA discovery paths active.
                } else incoming ?: held?.report
                if (verify == null) scheduleCachedWifi(next)
                if (arrived != null) {
                    connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.IAP2_PARAMETERS,
                        "wifiCredentials=${!arrived.ssid.isNullOrBlank()} endpoint=${arrived.ipAddresses.isNotEmpty()}")
                }
                if (next == null) {
                    if (bmwRecovery && advertiser.observedInvitation() != null) {
                        usable = selectCtrlEndpoint()
                        if (usable != null) continue
                    }
                    val retry = pendingFreshCtrl
                    val revision = retry?.let(::freshBmwCtrlRevision)
                    if (retry == null || revision == null) {
                        pendingFreshCtrl = null
                        // Manual connection can start before the remembered hotspot appears.
                        prepareInvitationNetwork(context, advertiser, observedStations, shellProbe, endpoints::hasPendingCredentials)
                    } else if (publishFreshBmwCtrl(retry, revision)) {
                        if (advertisedSsid != retry.credentials.ssid)
                            log("BMW-RESUME: attempt=$diagnosticId stage=ctrl_publish_retry network=#${retry.network}")
                        advertisedSsid = retry.credentials.ssid
                    }
                    // ① 车机已经来邀请过（GET /ctrl-int/1/connect）→ 直接用邀请方 IP 当端点。
                    //    BMW MGU-55 实测：清单里声明「0x4301 不发」，等它是死等；而邀请一旦
                    //    到达，TCP 对端地址就是车机在热点网段上的地址，AirPlay 控制面在 7000。
                    usable = selectCtrlEndpoint()
                    if (usable != null) continue
                    val deferred = awaitingWifi?.let { acceptIap2Endpoint(it) }
                        ?: retainedAirplayAddress()?.let { acceptIap2Endpoint(it) }
                    if (deferred != null) {
                        lastSeen.set(deferred)
                        usable = deferred
                        continue
                    }
                    // A verified paired Citroën can connect to its gateway without an mDNS answer.
                    val pairedCitroenRoute = currentCitroenRoute()
                    selectCitroenReconnect(pairedCitroenRoute)?.let { return@withTimeoutOrNull it }
                    if (pairedCitroenRoute == null)
                        selectLegacyWifiDiscovery()?.let { return@withTimeoutOrNull it }
                    if (endpoints.hasPendingCredentials()) continue
                    if (((audiMib3 && !profileRequiresActivation) || chery) &&
                        endpointWait != EndpointWait.INVITATION_ONLY &&
                        audiDiscovery.binding == null && !headUnitProfile.requireFreshCtrlInvite) {
                        selectAuthenticatedEndpoint(context, coordinator, advertiser, endpoints, audiDiscovery.cached,
                            diagnosticId, discoveryTarget, legacyWifiDiscovery.takeIf { chery })?.let { return@withTimeoutOrNull it }
                    }
                    val audiBinding = audiDiscovery.bindingFor(boundNetwork, endpointWait, profileRequiresActivation)
                    if (audiBinding != null) {
                        val network = audiBinding.network
                        val credentials = audiBinding.credentials
                        val request = wifiJoiner
                        val monitor = sessionNetworkMonitor
                        fun bindingCurrent() = sessionLive.get() && connectionAttemptId == diagnosticId &&
                            projectionTargetEpoch.captureCarSelection() == discoveryTarget &&
                            headUnitProfile.id == HeadUnitProfiles.AUDI_MIB3.id && iap2 === coordinator && ctrlAdvertiser === advertiser &&
                            audiDiscovery.isCurrent(audiBinding) && boundNetwork == network && joinedNetwork == network &&
                            monitor != null && sessionNetworkMonitor === monitor &&
                            !wifiLosses.observedNetworkLoss(network) &&
                            wifiJoiner === request && joinedSsid == credentials.ssid &&
                            hasFreshCredentials(credentials) && !endpoints.hasPendingActivation()
                        fun current() = bindingCurrent() && !advertiser.hasUnresolvedOrPublishedInvite
                        if (current() && audiDiscovery.mayProbe(audiBinding)) {
                            log("AUDI-MDNS: attempt=$diagnosticId network=#$network，使用已核实的本轮热点发现 AirPlay")
                            val service = audiDiscovery.query(audiBinding, ::current) { start ->
                                AirplayServiceProbe(context, ::log).browse(network, strictNetwork = true, startQuery = start) {
                                    current() && matchesAirplayService(it)
                                }
                            }
                            val discovered = if (service == null) null else credentials.copy(
                                airPlayPort = service.port, ipAddresses = service.addresses, gateway = null,
                                requiresBoundAirplayRoute = true,
                                airplayRouteBinding = io.github.hypercar.iap2.AirplayRouteBinding(),
                            )
                            val verified = autoConnectChanges.withLock {
                                discovered?.takeIf { current() }?.let { verifyBoundAirplayEndpoint(context, it, network) }
                            }
                            if (verified != null && current()) {
                                log("AUDI-MDNS: attempt=$diagnosticId network=#$network 已核实 AirPlay ${verified.ipAddresses}:${verified.airPlayPort}")
                                val proof = service?.let { verifyDualStackService(context, network, it) }
                                val dial = AudiBoundDiscovery.Dial(AirplayTarget(
                                    requireNotNull(verified.preferredAirplayHost()), verified.airPlayPort,
                                    network.networkHandle, verified.sourceGeneration, proof))
                                fun stillSelected(): Boolean {
                                    if (!bindingCurrent()) return false
                                    if (!advertiser.hasUnresolvedOrPublishedInvite) return true
                                    return dial.allowsCtrl(verifiedRouteInvitation(advertiser, network)?.host)
                                }
                                awaitingCarInvitation = false
                                return@withTimeoutOrNull SelectedEndpoint(verified, discoveryNetwork = network,
                                    discoveryCurrent = ::stillSelected, dualStack = proof, admitDiscoveryDial = dial::begin)
                            }
                            log("AUDI-MDNS: attempt=$diagnosticId 没有可提交的端点，继续等待 0x4301 或 ctrl 邀请")
                            continue
                        }
                    }
                    // ① 静默网关试探：手机刚连上（或本来就该连）车机热点时，不用等 0x4301——
                    //    车机的 AirPlay 控制面通常就在热点网关的 7000 端口。
                    // Avoid a connect-and-close probe on MHI2Q. Let ctrl/iAP2 and mDNS precede the real gateway dial.
                    val ssid = if (!legacyWifiDiscovery.ownsDiscoveryWindow && headUnitProfile.id != "audi_mib3" &&
                        headUnitProfile.id != HeadUnitProfiles.AUDI_MHI2Q_ID &&
                        !requireActivation && cachedWifiJob?.isActive != true &&
                        hotspotHandoff.discoveryToken() != null) currentWifiSsid(context) else null
                    if (!ssid.isNullOrBlank() && ssid !in probedSsid) {
                        val changed = observedSsid != null && observedSsid != ssid
                        val isCarHotspot = ssid == lastSeen.get()?.ssid || knownWifiReceiver(ssid) != null
                        if (changed || isCarHotspot) {
                            probedSsid.add(ssid)
                            log("WIFI: 检测到 Wi-Fi \"$ssid\"——静默试一次「把网关当车机热点」（:7000）")
                            val probed = probeGatewayAsCarHotspot(context, ssid, diagnosticId)
                            if (probed != null) {
                                usable = probed.copy(proactive = profileRequiresActivation)
                                continue
                            }
                            // 邀请可能在 cmd wifi / 网关探测期间到达，避免错过后再花十余秒扫 /20。
                            if (advertiser.lastInvitePeerIp != null) continue
                            // 网关拿不到（宝马 DIRECT 热点 gw=0.0.0.0）时，改在网段里主动找 —— 这是唯一出路
                            if (isCarHotspot && localScanned.add(ssid)) {
                                // 先试 mDNS（车机若广播 _airplay._tcp，这一步就能定端点，比扫网段快）
                                val mdnsHere = runCatching {
                                    AirplayServiceProbe(context, ::log).browse(boundNetwork, accept = ::matchesAirplayService)
                                }.getOrNull()
                                if (advertiser.lastInvitePeerIp != null) continue
                                if (mdnsHere != null) {
                                    log("MDNS: ✓ 等待期间直接查到 _airplay._tcp → ${mdnsHere.host}:${mdnsHere.port}")
                                    usable = CarPlayEndpoint(
                                        ssid = ssid,
                                        passphrase = null,
                                        airPlayPort = mdnsHere.port,
                                        deviceIdentifier = null,
                                        publicKeyHex = null,
                                        sourceVersion = null,
                                        ipAddresses = mdnsHere.addresses,
                                        gateway = mdnsHere.host,
                                        proactive = profileRequiresActivation,
                                    )
                                    continue
                                }
                                val found = discoverAirplayOnLocalSubnet(context, ssid)
                                if (advertiser.lastInvitePeerIp != null) continue
                                if (found != null) {
                                    usable = found.copy(proactive = profileRequiresActivation)
                                    continue
                                }
                            }
                        }
                    }
                    if (ssid != null) observedSsid = ssid
                    val now = SystemClock.elapsedRealtime()
                    if (now >= progressAt) {
                        progressAt = now + ENDPOINT_PROGRESS_MILLIS
                        val acl = connectionDiagnostics.aclObservation(diagnosticId, aclDiagnosticPeer(coordinator))
                        val counterScope = if (headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id) " accept_counts_scope=listener_generation" else ""
                        log("BT-HEALTH: attempt=$diagnosticId ${coordinator.diagnosticSummary()}$counterScope acl=$acl")
                        log("CTRL-DIAG: attempt=$diagnosticId ${advertiser.diagnosticSummary()}")
                        connectionDiagnostics.report().lastOrNull()?.let { log(it) }
                        val seen = lastSeen.get()
                        val waited = (now - waitingSince) / 1000
                        // 区分「车机根本没连进来」与「连进来了但没给凭据」——前者是车机
                        // 侧的问题（iDrive 里没把本机当 CarPlay 手机），后者才是协议问题。
                        if (requireActivation) {
                            val wifiBound = wifiReceiverMac != null && boundNetwork != null
                            val sessionsThisRound = KnownWifiWaitCopy.sessionsThisRound(
                                coordinator.sessionStartCount, roundSessionBaseline)
                            val waitingForCarIap2 = KnownWifiWaitCopy.awaitingHeadUnitIap2(
                                wifiBound, coordinator.sessionStartCount, roundSessionBaseline,
                                ReconnectDiscoverability.firstWindowOver())
                            val network = boundNetwork
                            val previousLink = _snapshots.value.link
                            if (discoveryProfile == HeadUnitProfiles.BMW_ID85.id && previousLink is LinkState.Negotiating &&
                                !previousLink.mfiRejected && !hasInvitationWifiFailure) {
                                val suggest = !wifiBound && seen == null && sessionsThisRound == 0 &&
                                    coordinator.sessionStartCount == caff.baseline &&
                                    caff.suggestNewDevice() && !coordinator.isSessionActive &&
                                    coordinator.sessionStartCount == roundSessionBaseline &&
                                    !advertiser.hasUnresolvedOrPublishedInvite && !hasAirPlayTransport
                                val next = KnownWifiWaitCopy.bmwPairingStep(previousLink.step, suggest)
                                if (next != previousLink.step) {
                                    _snapshots.update { snapshot ->
                                        if (snapshot.connectionAttemptId == diagnosticId && snapshot.link == previousLink &&
                                            snapshot.receiverPairingRecovery == null)
                                            snapshot.copy(link = previousLink.copy(step = next))
                                        else snapshot
                                    }
                                    log("BT-CAFF#$diagnosticId: first_pair_hint=$suggest waited_s=$waited")
                                }
                            }
                            val identityHint = if (!hasInvitationWifiFailure && headUnitProfile.id == HeadUnitProfiles.BMW_ID85.id &&
                                sessionsThisRound > 0 && network != null && advertiser.listeningOn(network) &&
                                connectionDiagnostics.isWaitingForCtrlTcp(diagnosticId)) waitingIdentityHint() else null
                            if (identityHint != null && previousLink != LinkState.Negotiating(identityHint)) {
                                push(link = LinkState.Negotiating(identityHint))
                                log("SESSION: ctrl 未收到 TCP，$identityHint")
                            } else if (identityHint == null && previousLink is LinkState.Negotiating &&
                                KnownWifiWaitCopy.isIdentityHint(previousLink.step)) {
                                push(link = LinkState.Negotiating("等待车机开启 CarPlay"))
                            }
                            if (wifiBound) {
                                val step = KnownWifiWaitCopy.boundNegotiatingStep(
                                    headUnitProfile.id, waitingForCarIap2)
                                val current = _snapshots.value.link
                                if (step != null && !hasInvitationWifiFailure) {
                                    if (current !is LinkState.Negotiating || current.step != step) {
                                        push(link = LinkState.Negotiating(step))
                                    }
                                } else if (current is LinkState.Negotiating &&
                                    current.step == KnownWifiWaitCopy.HERO) {
                                    push(link = LinkState.Negotiating("等待车机开启 CarPlay"))
                                }
                                log(KnownWifiWaitCopy.boundProgress(
                                    headUnitProfile.id, waited, sessionsThisRound, waitingForCarIap2))
                            } else {
                                val current = _snapshots.value.link
                                if (current is LinkState.Negotiating && current.step == KnownWifiWaitCopy.HERO) {
                                    push(link = LinkState.Negotiating("等待车机开启 CarPlay"))
                                }
                                log(
                                    "SESSION: 等待本轮车机邀请/0x4301，已等 ${waited}s；" +
                                        "蓝牙会话次数=${coordinator.sessionStartCount} 当前候选含热点名称=${!seen?.ssid.isNullOrBlank()}，保持广播与监听",
                                )
                            }
                        } else if (seen == null) {
                            log(KnownWifiWaitCopy.missingEndpointProgress(
                                waited, acl, coordinator.isSessionActive,
                                KnownWifiWaitCopy.sessionsThisRound(coordinator.sessionStartCount, roundSessionBaseline),
                            ))
                        } else {
                            log(
                                "SESSION: 仍在等车机地址（ssid=${seen.ssid ?: "-"} port=${seen.airPlayPort} " +
                                    "ips=${seen.ipAddresses}，已等 ${waited}s）",
                            )
                        }
                    }
                    continue
                }
                val previous = held?.report ?: lastSeen.get()
                val combined = if (incoming == null) next else mergeEndpoint(previous, next)
                val newest = endpoints.newestCredentials(combined)
                // The inbox still owns this newer report. Consume it once instead of submitting
                // from the look-ahead and then retrying the identical queued report on failure.
                if (manualBmw?.queuedReplacement(combined, newest) == true) {
                    lastSeen.set(combined)
                    continue
                }
                val merged = if (newest === combined || combined.ssid != null && combined.ssid != newest.ssid) newest
                    else mergeEndpoint(combined, newest)
                if (!merged.sourceIsCurrent) continue
                lastSeen.set(merged)
                val freshCredentials = hasFreshCredentials(merged)
                val pairedManual = freshCredentials && manualBmw?.accepts(merged.bluetoothHotspot?.peer) == true
                val reportSource = if (merged.legacyWifiConfiguration) "0x5703" else "0x4301"
                val pendingCache = cachedWifiJob?.takeIf { if (pairedManual) !it.isCompleted else it.isActive }
                val followsCachedJoin = freshCredentials && cachedWifiJoin?.sharesSubmission(merged, bmwRecovery) == true
                if (pairedManual && pendingManualCache?.defer(pendingCache, cachedWifiJoin, merged) == true) {
                    log("BMW-RESUME: attempt=$diagnosticId stage=share_cache source=$reportSource listen=true")
                    continue
                }
                if (freshCredentials && pendingCache != null) {
                    if (followsCachedJoin && !pairedManual) {
                        log("CAR-WIFI-RESUME: 0x5703 确认同一热点，等待已提交的入网请求")
                        pendingCache.join()
                    } else {
                        logCacheSkip(if (followsCachedJoin) "cache_unavailable" else "fresh_credentials")
                        pendingCache.cancelAndJoin()
                    }
                    if (endpoints.shouldRetryJoin(merged, checkJoinChannel = preferSuccessfulBmwAp())) continue
                }
                val reuseOnly = verify != null || manualBmw?.verificationOnly(merged) == true ||
                    (held?.reuseOnly == true && manualBmw?.reuseOnly(null, held.report, merged) == true) ||
                    (followsCachedJoin && manualBmw?.reuseOnly(arrived, sharedReport, merged) == true)
                if (pairedManual && manualCtrlPending(advertiser, merged)) {
                    manualBmw?.deferForCtrl(merged, reuseOnly)
                    log("BMW-RESUME: attempt=$diagnosticId stage=ctrl_pending source=$reportSource shared=$reuseOnly")
                    usable = selectCtrlEndpoint()
                    continue
                }
                if (followsCachedJoin || pairedManual) {
                    usable = selectCtrlEndpoint()
                    if (usable != null) {
                        if (pairedManual) manualBmw?.deferForCtrl(merged, reuseOnly)
                        continue
                    }
                }
                if (!endpointWifiReady(freshCredentials)) {
                    if (awaitingWifi == null && pickHost(merged) != null) {
                        log("CAR-WIFI-RESUME: 已收到 AirPlay 地址，等待车机 Wi-Fi 或本轮热点凭据")
                    }
                    awaitingWifi = merged
                    continue
                }
                awaitingWifi = null
                // 0x5703 只给 ssid/psk：先入网 + 广播，车机才可能邀请并下发 0x4301
                val previousRequest = lastRequestedCredentials.get()
                val replaceAssociation = freshCredentials &&
                    previousRequest?.requiresCredentialUpdate(merged.ssid, merged.passphrase,
                        requestedSecurity = merged.wifiSecurityType.takeIf { lincoln }) == true
                val changedAp = freshCredentials && merged.bluetoothHotspot?.let { hotspot ->
                    val advertised = hotspot.bssid
                    val network = boundNetwork
                    if (network == null) previousRequest?.bssid != advertised
                    else {
                        val wifiInfo = context.getSystemService(ConnectivityManager::class.java)
                            ?.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
                        matchesAdvertisedAp(network, advertised, wifiInfo).not()
                    }
                } == true
                val changedCredentials = replaceAssociation || freshCredentials &&
                    (changedAp || previousRequest?.requiresCredentialUpdate(merged.ssid, merged.passphrase, merged.wifiSecurityType,
                        associated = wifiJoiner?.currentNetwork != null) == true ||
                        wifiJoiner?.requiresCredentialUpdate(merged.ssid, merged.passphrase, merged.wifiSecurityType) == true)
                val audiRebind = audiMib3 && freshCredentials &&
                    audiDiscovery.needsRebind(boundNetwork, merged, endpointWait)
                val legacyWifiRebind = allowLegacyWifiDiscovery && freshCredentials &&
                    legacyWifiDiscovery.needsBinding(boundNetwork, merged, discoveryTarget)
                val proofRequired = bmwRecovery || lincoln
                val refreshCtrl = proofRequired && freshCredentials &&
                    boundNetwork?.let { !advertiser.hasNetworkProof(it) } == true
                if (!merged.ssid.isNullOrBlank() &&
                    (merged.ssid != advertisedSsid || changedCredentials || audiRebind || legacyWifiRebind || refreshCtrl)) {
                    pendingFreshCtrl = null
                    val ctrlRevision = if (proofRequired) endpoints.ctrlRevisionFor(merged, advertiser::networkProofRevision) else 0L
                    // The last request may have been cancelled before Android withdrew its association.
                    val rawRequest = freshCredentials && merged.passphrase?.let(RawWpaKey::matches) == true
                    val pendingRequest = if (!lincoln && freshCredentials && !rawRequest && merged.passphrase != null)
                        merged.hotspotIdentity()?.also { lastRequestedCredentials.set(it) } else null
                    log("SESSION: 已收到车机热点参数——先核实入网，再广播 _carplay-ctrl")
                    val joinStarted = SystemClock.elapsedRealtime()
                    val wifiJoin = joinAndBind(context, merged, endpoints = endpoints, replaceAssociation = replaceAssociation,
                        afterCachedJoin = followsCachedJoin, pairedManualBmw = pairedManual, reuseOnly = reuseOnly,
                        manualStations = observedStations) {
                        // Never borrow a hint from another SSID/credentials or an older attempt.
                        joinHints.get()?.takeIf { it.ssid == merged.ssid && RawWpaKey.same(it.passphrase, merged.passphrase) }
                            ?.deviceIdentifier ?: merged.deviceIdentifier
                    }
                    val network = wifiJoin.network
                    if (network == null || !merged.sourceIsCurrent) {
                        if (wifiJoin.transitionChanged || wifiJoin.transitionCtrlPending) {
                            // An unfulfilled request is not a lease to replace. A
                            // successor must still pass the live station/ctrl gates.
                            if (pendingRequest != null && boundNetwork == null && wifiJoiner?.currentNetwork == null)
                                lastRequestedCredentials.compareAndSet(pendingRequest, null)
                            advertisedSsid = null
                            if (wifiJoin.transitionCtrlPending) usable = selectCtrlEndpoint()
                            log("WIFI-JOIN: attempt=$diagnosticId yield=${wifiJoin.waitStage} retry_old=false")
                            continue
                        }
                        if (wifiJoin.awaitingRedeliveryCheck) {
                            lastSeen.compareAndSet(merged, null)
                            awaitingWifi = null
                            advertisedSsid = null
                            continue
                        }
                        // An ACK can start between the discovery check and final Wi-Fi admission.
                        if (pairedManual && wifiJoin.waitStage == "ctrl_pending" && hasFreshCredentials(merged)) {
                            manualBmw?.deferForCtrl(merged, reuseOnly)
                            usable = selectCtrlEndpoint()
                            continue
                        }
                        if (followsCachedJoin || pairedManual) {
                            usable = selectCtrlEndpoint()
                            if (usable != null) continue
                        }
                        val retry = endpoints.shouldRetryJoin(merged, checkJoinChannel = preferSuccessfulBmwAp(),
                            saeSubmitted = wifiJoin.saeSubmitted)
                        val wait = pairedManual && !retry && manualBmw?.waitAfter(merged, hasFreshCredentials(merged), wifiJoin.waitStage) == true
                        if (pairedManual) {
                            log("WIFI-JOIN-ABORT: attempt=$diagnosticId source=$reportSource stage=${wifiJoin.waitStage ?: "other"} " +
                                "cached=$followsCachedJoin shared=$reuseOnly retry=$retry wait=$wait waitMs=${SystemClock.elapsedRealtime() - joinStarted}")
                        }
                        if (retry) {
                            log("CAR-WIFI-RESUME: 入网期间热点参数失效，等待本轮有效热点凭据")
                            continue
                        }
                        if (wait) {
                            // Keep the same inbox, ctrl listener and one-shot cache claim. A route alone
                            // must not inherit this failed request and submit it again.
                            lastSeen.compareAndSet(merged, null)
                            awaitingWifi = merged.takeIf { pickHost(it) != null }
                            advertisedSsid = null
                            connectionDiagnostics.mark(diagnosticId, ConnectionDiagnostics.Stage.WAITING_INVITATION,
                                "manual_wifi_${wifiJoin.waitStage}")
                            push(link = LinkState.Negotiating(BmwManualReconnect.WAIT_STEP))
                            continue
                        }
                        if (wifiJoin.preservedRequest) {
                            // Never use the rejected candidate's address or AP hint on the previous binding.
                            lastSeen.compareAndSet(merged, null)
                            awaitingWifi = null
                            usable = selectCtrlEndpoint()
                            continue
                        }
                        throw IllegalStateException(wifiJoin.failureMessage("车机热点入网失败", "没有匹配本车的有效网络"))
                    }
                    manualBmw?.bound()
                    connectionDiagnostics.mark(connectionAttemptId, ConnectionDiagnostics.Stage.WIFI_BOUND)
                    if (lincoln && freshCredentials || rawRequest) lastRequestedCredentials.set(merged.hotspotIdentity())
                    val ctrlReceiver = if (lincoln) merged.bluetoothHotspot?.peer
                        else if (bmwRecovery) merged.bluetoothHotspot?.peer ?: advertiser.verifiedReceiverOn(network)
                            ?: knownWifiReceiver(merged.ssid) else null
                    val submitted = if (bmwRecovery && freshCredentials && ctrlRevision != null) {
                        val publication = CarHotspotReconnect.BoundCtrlPublication(merged, network, ctrlRevision)
                        val revision = freshBmwCtrlRevision(publication)
                        if (revision != null) {
                            // Keep this report until we leave the wait loop. Registration can fail asynchronously.
                            pendingFreshCtrl = publication
                            publishFreshBmwCtrl(publication, revision)
                        } else false
                    } else if (!proofRequired || ctrlRevision != null && ctrlReceiver != null && !wifiLosses.observedNetworkLoss(network)) {
                        advertiser.ensureForNetwork(merged.ssid, network = network, verifiedRevision = ctrlRevision,
                            verifiedReceiver = ctrlReceiver)
                    } else false
                    if (!proofRequired || submitted) advertisedSsid = merged.ssid
                    if (freshCredentials && allowLegacyWifiDiscovery) {
                        legacyWifiDiscovery.bind(network, merged, discoveryTarget)
                        if (!chery) legacyWifiDiscovery.binding?.let {
                            legacyWifiDiscovery.observeListener(it, advertiser.readyListenerGeneration(network), SystemClock.elapsedRealtime())
                        }
                    }
                    if (freshCredentials) audiDiscovery.bind(headUnitProfile.id, network, merged)
                    val hotspot = merged.bluetoothHotspot
                    if (!legacyWifiDiscovery.ownsDiscoveryWindow && headUnitProfile.id != "audi_mib3" &&
                        densoProbe == null && !invitationOnly && merged.densoOutbackWifi &&
                        hotspot != null && merged.canRequestHotspot(currentBluetoothHotspot(diagnosticId)) &&
                        !advertiser.hasUnresolvedOrPublishedInvite) {
                        densoProbe = launch {
                            // Give the freshly advertised ctrl listener an invitation window first.
                            fun mayProbe() = sessionLive.get() && connectionAttemptId == diagnosticId &&
                                iap2 === coordinator && boundNetwork == network && ctrlAdvertiser === advertiser &&
                                currentBluetoothHotspot(diagnosticId) == hotspot && !advertiser.hasUnresolvedOrPublishedInvite
                            try {
                                delay(2_000)
                                val result = io.github.hypercar.net.DensoOutbackProbe.probe(::mayProbe, {
                                    val manager = context.getSystemService(ConnectivityManager::class.java)
                                    AirplayServiceProbe(context, ::log).browse(network, strictNetwork = true) { candidate ->
                                        val address = runCatching {
                                            android.net.InetAddresses.parseNumericAddress(candidate.host.substringBefore('%'))
                                        }.getOrNull()
                                        val link = manager?.getLinkProperties(network)
                                        mayProbe() && address != null && !address.isAnyLocalAddress &&
                                            !address.isLoopbackAddress && !address.isMulticastAddress && link != null &&
                                            link.linkAddresses.none { it.address == address } &&
                                            link.routes.any { it.destination.prefixLength > 0 &&
                                                !it.hasGateway() && it.destination.contains(address) }
                                    }
                                }) { endpoint ->
                                    io.github.hypercar.net.DensoOutbackProbe.requestInfo(
                                        endpoint, { network.socketFactory.createSocket() }, ::mayProbe)
                                }
                                log("DENSO-OUTBACK: attempt=$diagnosticId network=#$network GET /info $result")
                            } catch (cancelled: CancellationException) {
                                log("DENSO-OUTBACK: attempt=$diagnosticId network=#$network probe cancelled; invitation or wait ended")
                                throw cancelled
                            } catch (error: Exception) {
                                log("DENSO-OUTBACK: attempt=$diagnosticId network=#$network probe failed ${error.javaClass.simpleName}: ${error.message}")
                            }
                        }
                    }
                }
                // Only fresh coordinator callbacks reach here; cached/scanned endpoints
                // are gated separately during fallback. A fresh 0x4301 is also a receiver invitation.
                val resolved = acceptIap2Endpoint(merged, arrived)
                if (resolved != null) {
                    lastSeen.set(resolved)
                    usable = resolved
                    continue
                }
                if (freshCredentials && bmwRecovery) {
                    // Credentials were drained and the bound route rechecked. Consume an early
                    // ACK without waiting for the next poll or for a second invitation.
                    usable = selectCtrlEndpoint()
                    if (usable != null) continue
                }
                if (merged.requiresBoundAirplayRoute && merged.ipAddresses.isNotEmpty()) awaitingWifi = merged
                val key = "${merged.ssid}/${merged.airPlayPort}"
                if (key != partialKey) {
                    partialKey = key
                    log(
                        "SESSION: 端点缺 IP（0x5703 只给热点凭据 ssid=${merged.ssid ?: "-"}）" +
                            "——继续等 0x4301 的 AirPlay 地址",
                    )
                }
            }
            log("SESSION: 端点就绪 ips=${usable?.ipAddresses} port=${usable?.airPlayPort}")
            // 上面 while (usable == null) 循环退出时 usable 已被智能转换为非空，
            // 原来的 if (usable != null) 恒真，直接置位即可。
            awaitingCarInvitation = false
            val selected = checkNotNull(usable)
            if (chery) {
                val previous = legacyWifiDiscovery.attemptedPortRedial(boundNetwork, discoveryTarget)
                if (previous != null && selected.ipAddresses.any(previous::matchesPeer)) {
                    val network = previous.network
                    val route = previous.route
                    val window = audiDiscovery.cached.committedFor(network, route)
                    val report = endpoints.handoffReport(route, lateAirplayEndpoint.get())
                    if (window != null && previous.acceptsFresh(report)) {
                        val receiver = window.join?.receiver ?: window.live?.credentials?.bluetoothHotspot?.peer
                        fun current() = sessionLive.get() && connectionAttemptId == diagnosticId && iap2 === coordinator &&
                            coordinator.activeEndpointSource === window.source && ctrlAdvertiser === advertiser &&
                            advertiser.readyListenerGeneration(network) == window.listener && joinedNetwork == network &&
                            !wifiLosses.observedNetworkLoss(network) && cachedHotspotMatchesTarget()
                        return@withTimeoutOrNull replacementEndpoint(context, advertiser, network, discoveryTarget,
                            legacyWifiDiscovery, checkNotNull(report), route, false, ::current,
                            { verifiedRouteInvitation(advertiser, network) }, audiDiscovery.cached, endpoints, receiver, previous,
                            bindingCurrent = ::current)
                    }
                }
            }
            SelectedEndpoint(selected, selectedInvite, fallbackPort = inviteFallbackPort.takeIf { selected.fromInvite })
        } finally {
            fastWatch?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
            networkWake.close()
            cachedWifiJob?.cancel()
            densoProbe?.cancel()
        }
    }

    /** 合并两次端点回调：0x5703 给热点凭据、0x4301 给端口与地址，字段各自补齐。 */
    private fun mergeEndpoint(previous: CarPlayEndpoint?, incoming: CarPlayEndpoint): CarPlayEndpoint {
        // Keep Wi-Fi credentials and route evidence tied to their source when combining reports.
        // A report from a newer logical link never inherits fields queued by its predecessor.
        val old = previous?.takeIf { it.sourceIsCurrent }
        if (old == null || old.ssid != null && incoming.ssid != null && old.ssid != incoming.ssid) return incoming
        if (old.sourceGeneration != null && incoming.sourceGeneration != null &&
            old.sourceGeneration !== incoming.sourceGeneration) return incoming
        if (old.changesHotspotCredentials(incoming)) return incoming
        val updatesRoute = incoming.ipAddresses.isNotEmpty() || incoming.airPlayPort > 0 || incoming.gateway != null
        val combineRoute = !updatesRoute || (!incoming.requiresBoundAirplayRoute && !old.requiresBoundAirplayRoute)
        return incoming.copy(
            bluetoothHotspot = incoming.bluetoothHotspot ?: old.bluetoothHotspot?.takeIf { incoming.ssid == null },
            ssid = incoming.ssid ?: old.ssid,
            passphrase = incoming.passphrase ?: old.passphrase,
            wifiSecurityType = incoming.wifiSecurityType ?: old.wifiSecurityType,
            wifiChannel = incoming.wifiChannel ?: old.wifiChannel,
            airPlayPort = if (combineRoute && incoming.airPlayPort <= 0) old.airPlayPort else incoming.airPlayPort,
            deviceIdentifier = incoming.deviceIdentifier ?: old.deviceIdentifier,
            publicKeyHex = incoming.publicKeyHex ?: old.publicKeyHex,
            sourceVersion = incoming.sourceVersion ?: old.sourceVersion,
            ipAddresses = if (combineRoute) incoming.ipAddresses.ifEmpty { old.ipAddresses } else incoming.ipAddresses,
            gateway = incoming.gateway ?: old.gateway.takeIf { combineRoute },
            requiresBoundAirplayRoute = if (updatesRoute) incoming.requiresBoundAirplayRoute else old.requiresBoundAirplayRoute,
            requiresMatchingAirplayCredentials = if (updatesRoute) incoming.requiresMatchingAirplayCredentials
                else old.requiresMatchingAirplayCredentials,
            airplayRouteBinding = if (updatesRoute) incoming.airplayRouteBinding else old.airplayRouteBinding,
            replayedWifiConfiguration = if (updatesRoute) incoming.replayedWifiConfiguration else old.replayedWifiConfiguration,
            sourceGeneration = incoming.sourceGeneration ?: old.sourceGeneration,
        )
    }

    private fun fail(reason: String, expectedAttempt: Long = connectionAttemptId, allowReconnect: Boolean = true,
                     expectedEngine: Long? = null, endOldRfcomm: RfcommClose? = iap2?.captureSessionClose(),
                     lossNetwork: Network? = null) {
        scope.launch {
            autoConnectChanges.lock()
            try {
                if (expectedEngine != null && !engineCallbacks.isCurrent(expectedEngine)) return@launch
                if (expectedAttempt != connectionAttemptId ||
                    !engineCallbacks.endConnection { sessionLive.compareAndSet(true, false) }) return@launch
                prepareEndpointHandoff(endOldRfcomm)
                carWithEntries.retire(expectedAttempt)
                val wifiLost = confirmedBmwWifiLoss(lossNetwork)
                val wifiRetry = sessionWifiRetryTarget ?: if (wifiLost && sessionHadLink) captureWifiRetryTarget() else null
                val receiver = retryReceiver()
                val hadLink = sessionHadLink
                sessionSockets?.invalidate()
                val pending = connectJob
                connectJob = null
                pending?.cancel()
                withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { pending?.join() }
                closedPipelineGeneration.accumulateAndGet(_snapshots.value.pipeline.generation, ::maxOf)
                _snapshots.update { it.withPipeline(it.pipeline.copy(active = false)) }
                finishDiagnostic("FAILED", reason)
                if (sessionProfile?.id == HeadUnitProfiles.TOYOTA_WILDLANDER_ID) {
                    mediaLog.offer("TOYOTA-SESSION: attempt=$expectedAttempt engine=${engineCallbacks.current()} " +
                        "stop_origin=failure reason=$reason")
                }
                log("SESSION 失败: $reason")
                releaseSessionResources(endOldRfcomm, AutomaticConnectionPolicy.keepListeningAfterStop(standbyEnabled, automaticPauseRemaining > 0))
                _snapshots.update { it.clearVideoAssessment().copy(link = LinkState.Failed(reason)) }
                if (if (wifiLost) wifiRetry != null else allowReconnect)
                    scheduleAutoReconnect("失败: $reason", hadLink, receiver, wifiRetry)
                if (SettingsStore.autoConnect) scheduleStandbyAfterCleanup()
            } finally { autoConnectChanges.unlock() }
        }
    }

    private fun scheduleStandbyAfterCleanup() {
        val previous = connectJob
        scope.launch {
            withTimeoutOrNull(JOIN_TIMEOUT_MILLIS) { previous?.join() }
            autoConnectChanges.lock()
            try { if (keepIdleIdentity) startIdentityOnly() else startStandbyListening() }
            finally { autoConnectChanges.unlock() }
        }
    }

    private fun push(link: LinkState? = null) {
        _snapshots.update { s ->
            s.copy(
                connectionAttemptId = connectionAttemptId,
                link = link ?: s.link,
                receiverPairingRecovery = s.receiverPairingRecovery?.takeIf {
                    it.attempt == connectionAttemptId && link !is LinkState.Connected
                },
                shizukuReady = ShizukuTools.isReady,
                degradedPermissionGranted = degradedPermissionGranted(),
                degradedLocationOn = degradedLocationOn(),
                degradedFirstConnectDone = SettingsStore.degradedFirstConnectDone,
            )
        }
    }

    // ---------------------------------------------------------------- 降级模式引导

    /**
     * 系统侧状态变化后刷新快照（Shizuku 授权成功、从系统设置返回等）。
     * 与连接流程无关，只重算 shizukuReady / 降级预检等派生字段。
     */
    fun refreshSystemState() {
        push()
    }

    internal fun clearVideoAssessment() {
        _snapshots.update { it.clearVideoAssessment() }
    }

    /** 专属局域网请求所需的权限；有 Shizuku 时也需要。 */
    private fun degradedPermissionGranted(): Boolean {
        val ctx = appCtx ?: return true
        return runCatching { SpecifierPermissions.isGranted(ctx) }.getOrDefault(false)
    }

    /** 系统定位服务是否开启（仅 12/12L 相关；13+ 用 NEARBY_WIFI_DEVICES，恒 true）。 */
    private fun degradedLocationOn(): Boolean {
        val ctx = appCtx ?: return true
        return runCatching { SpecifierPermissions.isLocationEnabled(ctx) }.getOrDefault(true)
    }

    /**
     * 由 UI 调：发起降级模式所需的运行时权限申请。
     * 走标准 ActivityResult 由 Activity 侧发起（这里只决定申请哪些权限）。
     */
    fun degradedPermissionsToRequest(): Array<String> = SpecifierPermissions.requiredPermissions()

    /** 权限申请结果回调（UI 侧 ActivityResult 后调用），刷新快照让引导卡消失。 */
    fun onDegradedPermissionResult() {
        log("PERM: 权限申请结果 refreshed（granted=${degradedPermissionGranted()}）")
        push()
    }

    /**
     * 降级模式连接前预检：权限缺失/定位服务关闭时**提前失败**并给出可操作原因，
     * 而不是等 WifiNetworkSpecifier 的 requestNetwork 静默 onUnavailable 才懵。
     */
    private fun precheckDegradedMode(context: Context): Boolean {
        val reason = SpecifierPermissions.degradeBlockReason(context)
        if (reason != null) {
            fail(reason)
            return false
        }
        return true
    }

    /** 降级模式成功连上车机热点后：标记首连已完成（系统确认框已批准，后续静默）。 */
    private fun markDegradedFirstConnectIfNeeded() {
        if (!SettingsStore.degradedFirstConnectDone) {
            SettingsStore.degradedFirstConnectDone = true
            log("PERM: ✓ 车机局域网首连完成；系统可复用本次授权，授权失效时仍需确认")
            push()
        }
    }

    /** Called from UI, Bluetooth, binder and native threads. Only enqueue here. */
    fun log(line: String) {
        when {
            appCtx == null -> AsyncLogcat.i("HyperCar", line)
            MediaDiagnosticLog.queuesAuthenticationLine(line) -> authenticationLog.offer(line)
            MediaDiagnosticLog.queuesInputLine(line) -> mediaLog.offer(line)
            else -> logs.enqueue(line)
        }
    }

    private fun restoreDiskLogTail() {
        val tail = diskLogs.history().takeLast(DISK_LOG_TAIL_LINES)
        if (tail.isEmpty()) return
        _snapshots.update { s ->
            if (logs.clearId != 0L) return@update s
            val header = "===== 上次运行（进程重启/崩溃前）最后 ${tail.size} 行 ====="
            s.appendLogs(listOf(header) + tail)
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // The process may die before the consumer runs. Never depend on its disk lock here.
            runCatching {
                kotlinx.coroutines.runBlocking { withTimeoutOrNull(300) { logs.flush() } }
            }
            runCatching {
                val snapshot = logs.crashSnapshot()
                diskLogs.saveCrash(thread, error, snapshot.errors, snapshot.clearId)
            }.onFailure { runCatching { diskLogs.saveCrash(thread, error, clearId = logs.clearId) } }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /**
     * 抓上一次运行的崩溃线索（只有 Shizuku 就绪时能读 logcat）。
     *
     * Rust 侧 panic 会经 `nativeInitLogger` 装的 panic hook 打到 logcat（tag HyperCar-Core），
     * 系统崩溃记录在 crash 缓冲区，原生 abort 的证据（`Fatal signal`/`Abort message`）在
     * DEBUG/libc 里。抓回来写进日志后，不用 adb 也能看到「谁崩的、崩在哪」。
     *
     * 注意别用 `logcat -d -t 600` 这种「全量尾巴」：这台机器 logcat 每秒上千行，
     * 600 行只覆盖半秒，崩溃那一瞬很容易被冲掉（2026-10-23 20:44 就是这样漏掉的）。
     * 改成按 tag 精确抓、窗口放大，并只留真正像崩溃的行。指纹文件去重。
     */
    private suspend fun captureCrashArtifacts(epoch: Long) {
        if (!ShizukuTools.isReady || !logRecording || epoch != logs.epoch) return
        val dump = runCatching {
            ShizukuTools.exec(
                "logcat -d -s HyperCar-Core:V -t 600; " +
                    "logcat -b crash -d -t 150; " +
                    "logcat -d -t 5000 -s DEBUG:V libc:V",
                8_000,
            )
        }.getOrNull() ?: return
        val interesting = listOf(
            "PANIC",
            "panicked at",
            "Fatal signal",
            "Abort message",
            "libhypercar_core",
            "tombstone",
            "Process: io.github.hypercar",
            "ANR in io.github.hypercar",
        )
        val lines = (dump.out + "\n" + dump.err)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && interesting.any { key -> it.contains(key) } }
            .distinct()
            .toList()
            .takeLast(40)
        if (lines.isEmpty()) return
        val dir = appCtx?.filesDir ?: return
        val marker = java.io.File(dir, "crash-capture.txt")
        val fingerprint = lines.joinToString("\n").hashCode().toString()
        if (runCatching { marker.readText() }.getOrNull() == fingerprint) return
        runCatching { marker.writeText(fingerprint) }
        logs.enqueue("CRASH: 上一次运行的崩溃线索（${lines.size} 行）", expectedEpoch = epoch)
        lines.forEach { logs.enqueue("CRASH| $it", expectedEpoch = epoch) }
    }

    /** 调试日志记录开关（持久化到 SettingsStore；关闭不丢既有内容）。 */
    val logRecording: Boolean get() = logs.recording

    internal fun diagnosticLogEpoch(): Long? = logs.epoch.takeIf { logRecording }

    internal fun logDiagnostic(line: String, epoch: Long) {
        logs.enqueue(line, expectedEpoch = epoch)
    }

    fun setLogRecording(enabled: Boolean) {
        val starting = enabled && !logRecording
        logs.setRecording(enabled)
        MfiCertificateExports.current.recording = enabled
        SettingsStore.debugLogEnabled = enabled
        _snapshots.update { it.copy(logRecording = enabled) }
        log("LOG: 日志记录已${if (enabled) "开启" else "暂停"}")
        if (starting && sessionCarSource == "car_ui" && sessionLive.get()) {
            val epoch = diagnosticLogEpoch() ?: return
            val engine = engineCallbacks.projectionOwner.value ?: return
            val snapshot = _snapshots.value
            val summary = snapshot.homeRecordingSummary(connectionAttemptId, engine,
                CarUiCaster.running, CarUiCaster.currentDisplayId) ?: return
            if (engineCallbacks.projectionOwner.value == engine && _snapshots.value.link === snapshot.link &&
                sessionLive.get() && connectionAttemptId == snapshot.connectionAttemptId) logDiagnostic(summary, epoch)
        }
    }

    /**
     * 导出日志到 `下载/HyperCar/`（MediaStore，免存储权限，文件管理器/微信可见）。
     * 完成后路径写进快照 [SessionSnapshot.lastExportPath] 并落一条日志（诊断页最上方可见）。
     * 必须在后台线程调用（内部已切 IO）。
     */
    fun exportLogs() = exportLogs(emptyList())

    internal fun exportLogs(certificates: List<MfiCertificateExports.Sample>) {
        val clearId = logs.clearId
        val epoch = logs.epoch
        val attachments = certificates.intersect(MfiCertificateExports.current.snapshot().toSet()).toList()
        fun note(message: String) {
            logs.enqueue(message, expectedEpoch = epoch, expectedClearId = clearId)
        }
        scope.launch {
            if (logRecording && epoch == logs.epoch) {
                io.github.hypercar.spike.SpikeShell.flushCallAudioDiagnosticsForExport {
                    logs.enqueue(it, expectedEpoch = epoch)
                }
                if (epoch == logs.epoch) RustCoreBridge.nativeFlushMediaDiagnosticsForExport()
            }
            if (clearId != logs.clearId) return@launch
            val history = logs.exportSnapshot(clearId) {
                runCatching { diskLogs.export() }.getOrElse {
                    note("LOG: 读取保留历史失败 ${it.message}，回退当前环形日志")
                    diskLogs.fallback(_snapshots.value.recentLogs)
                }.ifEmpty { _snapshots.value.recentLogs }
            } ?: return@launch
            val (report, liveMedia) = connectionDiagnostics.exportSnapshot()
            val previousMedia = withContext(Dispatchers.IO) {
                runCatching { if (diskLogs.resetPending) emptyList() else mediaSummaryStore?.previous(liveMedia).orEmpty() }
                    .getOrElse {
                        note("LOG: 读取已保存媒体摘要失败 ${it.message}")
                        emptyList()
                    }
            }
            if (history.isEmpty() && report.isEmpty() && previousMedia.isEmpty() && attachments.isEmpty()) {
                note("LOG: 无日志可导出")
                return@launch
            }
            if (clearId != logs.clearId) return@launch
            val result = writeDownloadsFile(history, report, previousMedia, attachments, clearId)
            if (clearId != logs.clearId) return@launch
            result.onSuccess { path ->
                _snapshots.update { if (clearId == logs.clearId) it.copy(lastExportPath = path) else it }
                note("LOG: ✓ 日志已导出 $path（${history.size} 行）")
            }.onFailure { e ->
                note("LOG: 导出失败 - ${e.message}")
            }
        }
    }

    internal fun formatExportLogText(
        stamp: String,
        appVersion: String,
        systemSummary: String,
        logs: List<String>,
        report: List<String> = emptyList(),
        previousMedia: List<String> = emptyList(),
        certificates: List<MfiCertificateExports.Sample> = emptyList(),
    ): String = buildString {
        appendLine("# HyperCar 调试日志  导出于 $stamp")
        appendLine("# 应用 $appVersion")
        appendLine("# 设备 $systemSummary")
        appendLine("# 说明：以下时间戳为本机时间；保留的落盘日志（含上一份轮转，读取失败时回退当前日志）共 ${logs.size} 行")
        appendLine("# 连接摘要：CONTROL_READY=控制就绪；VIDEO_WRITING=已有视频写出；均不代表车机已进入桌面或实际出声")
        appendLine("# bluetooth_steps 按本轮最后观察时间排序，阶段=次数@距开始毫秒。FIRST_TX 表示本机首次写出，FIRST_RX 表示首次收到数据。")
        appendLine("# ACTIVATION-GAP/PIPELINE.activation_gaps 分别核对邀请、iAP2、资源、主屏及媒体；Wi-Fi iAP2 未就绪是独立观察，不强制套用所有接收端")
        report.forEach { appendLine("# ${redactIap2Log(it)}") }
        previousMedia.forEach { appendLine("# SAVED_MEDIA ${redactIap2Log(it)}") }
        appendLine()
        logs.forEach { appendLine(redactIap2Log(it)) }
        certificates.forEach { it.appendTo(this) }
    }

    /** 写 `Download/HyperCar/hypercar-log-<时间戳>.txt`；Android 10+ 走 MediaStore 免权限。 */
    private fun writeDownloadsFile(logs: List<String>, report: List<String>, previousMedia: List<String>,
                                   certificates: List<MfiCertificateExports.Sample>, clearId: Long): Result<String> = runCatching {
        val ctx = requireNotNull(appCtx) { "Repo 未初始化" }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val name = "hypercar-log-$stamp.txt"
        val text = formatExportLogText(
            stamp = stamp,
            appVersion = DeviceInfo.appVersion(ctx),
            systemSummary = DeviceInfo.systemSummary(),
            logs = logs,
            report = report,
            previousMedia = previousMedia,
            certificates = certificates,
        )
        check(clearId == this.logs.clearId) { "日志已清空" }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/HyperCar")
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = requireNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)) {
            "MediaStore 插入失败"
        }
        this.logs.publishExport(
            clearId,
            write = {
                resolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    ?: error("输出流打开失败")
            },
            publish = {
                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) > 0) { "发布导出文件失败" }
            },
            discard = { resolver.delete(uri, null, null) },
        )
        "/storage/emulated/0/Download/HyperCar/$name"
    }

    // ---------------------------------------------------------------- 常量
    // 注意：本类是 standalone object，**不能**用 companion object（Kotlin 不允许
    // 「companion 声明在 object 里」），常量直接作为 object 成员即可。

    /**
     * 等车机 iAP2 端点的上限。
     *
     * **5 分钟**（cardeck 0.1.14 / PR #19 定谳）：0x4301 是「活事件」，新协议车机
     * （GM/Cinemo、BMW iD9 同族）声明会发但可能**晚发或等前置条件**——
     * 奥迪 MMI 9310 实测晚 2 分 35 秒、凯迪拉克 CT5 更久；旧实现 8s 拆链时这两类车
     * 永远等不到（拆链还会把车机侧的等待计时反复清零）。窗口内链路保持、每 15s 报进度。
     */
    private const val ENDPOINT_TIMEOUT_MILLIS = 300_000L
    private const val WIFI_RETRY_INVITATION_MS = 60_000L
    private const val WIFI_LOSS_CREDENTIAL_WAIT_MILLIS = 12_000L

    /** 同一次 ACL 事件会被 receiver 与 service 各转交一次：这段时间内只记一行。 */
    private const val ACL_EVENT_LOG_DEDUPE_MILLIS = 1_500L

    /** 等端点期间的进度日志间隔（车机不开 iAP2 窗口时不至于静默 5 分钟）。 */
    private const val ENDPOINT_PROGRESS_MILLIS = 15_000L

    /**
     * 等端点时的轮询粒度。**1s**：车机 ctrl 邀请到「车机拆 RFCOMM」只有 ~20s 窗口
     * （2026-10-25 车友日志：邀请 10:52:55 → 链路 10:53:16 关），而邀请之前是 5s 一跳，
     * 实测白等了 3.1s 才把邀请变成端点。1s 一跳最坏损失 1s；SSID 读取是零成本 API
     * （不查 shell），进度日志仍按 [TICKS_PER_PROGRESS] × 1s = 15s 打一条。
     */
    private const val ENDPOINT_TICK_MILLIS = 1_000L

    /** 网关兜底端口（AirPlay 控制面惯例值）与静默试探的单次连接超时。 */
    private const val GATEWAY_FALLBACK_PORT = 7000
    private const val GATEWAY_PROBE_TIMEOUT_MILLIS = 1_200L
    /** 全段扫描的并发块大小：一次最多同时建这么多 socket（太多会被 fd 上限/AP 客户端表打回）。 */
    private const val PROBE_CHUNK_SIZE = 128
    /** 全段扫描单个地址的超时：没人应答的地址多数会立刻 EHOSTUNREACH，超时只是兜底。 */
    private const val FULL_SWEEP_TIMEOUT_MILLIS = 150L
    /** 全段扫描地址总数上限（/20 = 4094，留点余量；更宽的网段也不会扫爆）。 */
    private const val TOTAL_SWEEP_MAX = 8192

    /** 停止时等在途连接协程退出的上限（超过就先拆，连接侧另有 sessionLive 兜底）。 */
    private const val JOIN_TIMEOUT_MILLIS = 5_000L

    /** 掉线自动重连：退避序列（ms）与最大连续尝试次数。 */

    /** 单个候选网络上连 AirPlay 控制端口的超时（多网络轮试，单次不能给太久）。 */
    private const val CONTROL_CONNECT_TIMEOUT_MILLIS = 2_500L

    /** 连 AirPlay 控制端口的重试窗口（接收端常在 invite 之后才开端口，一轮失败不能当死）。 */
    private const val AIRPLAY_CONNECT_WINDOW_MILLIS = 8_000L

    /** 重试轮里的单次连接超时（比首轮短，避免窗口被几轮超时吃光）。 */
    private const val AIRPLAY_CONNECT_RETRY_TIMEOUT_MILLIS = 1_200L

    private fun recordDisplaySize(width: Int, height: Int, maxFps: Int, key: String?) {
        val declaredMaxFps = maxFps.takeIf { it > 0 }
        SettingsStore.receiverMaxFps = declaredMaxFps
        SettingsStore.receiverViewport = (width to height).takeIf { width >= 320 && height >= 240 }
        if (sessionLive.get() && width in 320..8192 && height in 240..8192) {
            if (key != null) SettingsStore.rememberCarWithDisplay(key, width, height, declaredMaxFps)
            log("CARWITH-SIZE: receiver=${width}x$height max_fps=${declaredMaxFps ?: "undeclared"} canvas_cache=${if (key != null) "saved" else "no_session_identity"}")
        }
    }

    private fun systemCanvasSelection(attempt: Long, profile: String): Pair<String, RustCoreBridge.CarWithCanvasValidator>? {
        val coordinator = iap2
        val bluetoothRound = coordinator?.sessionStartCount
        val activePeer = coordinator?.activePeerAddress
        val hotspot = currentBluetoothHotspot(attempt)
        val selectedPeer = SettingsStore.targetCarMac
        val wake = connectionDiagnostics.currentAclWakePeer(attempt)
        val hotspotKey = CarLifeSourcePolicy.systemCanvasKey(profile, activePeer, hotspot?.peer, selectedPeer, null)
        val key = hotspotKey ?: CarLifeSourcePolicy.systemCanvasKey(profile, activePeer, null, selectedPeer, wake)
            ?: return null
        val invalidated = AtomicBoolean(false)
        fun current() = sessionLive.get() && connectionAttemptId == attempt &&
            carWithEntries.current(attempt) && sessionSystemCarLife
        return key to RustCoreBridge.CarWithCanvasValidator {
            if (invalidated.get()) return@CarWithCanvasValidator false
            val now = iap2
            val round = now?.sessionStartCount
            val peer = now?.activePeerAddress
            val sameRound = now === coordinator && round == bluetoothRound
            val target = SettingsStore.targetCarMac
            val currentKey = when {
                !current() -> null
                hotspotKey != null && sameRound && currentBluetoothHotspot(attempt) == hotspot ->
                    CarLifeSourcePolicy.systemCanvasKey(profile, peer, hotspot?.peer, target, null)
                hotspotKey == null && (sameRound || peer.equals(wake, true)) &&
                    connectionDiagnostics.currentAclWakePeer(attempt) == wake ->
                    CarLifeSourcePolicy.systemCanvasKey(profile, peer, null, target, wake)
                else -> null
            }
            if (currentKey != key || iap2 !== now || now?.sessionStartCount != round ||
                !peer.equals(now?.activePeerAddress, true) || !target.equals(SettingsStore.targetCarMac, true) || !current()) {
                invalidated.set(true)
            }
            !invalidated.get()
        }
    }

    private fun prepareCarWithSource(context: Context, diagnosticId: Long, deviceMac: String, wakePeer: String?): Boolean {
        fun current() = sessionLive.get() && connectionAttemptId == diagnosticId && carWithEntries.current(diagnosticId)
        if (!current()) return false
        // Known-Wi-Fi wakes run before resumeKnownCarNetwork populates wifiReceiverMac.
        val profile = headUnitProfile.protocolProfileId
        val systemCarLife = sessionSystemCarLife
        val provider = carWithEntries.provider(diagnosticId)
        if (carWithEntries.mapOwner(diagnosticId, sessionInstrumentMapEnabled) != null) {
            io.github.hypercar.core.CarWithInstrumentMap.refresh()
        }
        val config = org.json.JSONObject(SettingsStore.engineConfigJson("127.0.0.1", 0, deviceMac, "",
            receiverBluetoothMac = if (systemCarLife) wakePeer ?: SettingsStore.targetCarMac else null,
            carWithSource = true, headUnitProfile = headUnitProfile,
            xiaomiCarWith = sessionCarSource == "carwith" && provider == CarWithSourceProvider.Xiaomi,
            systemCarLifeSource = systemCarLife, systemCarLifeCallAudio = sessionCallAudioEnabled,
            carPlusCallAudio = sessionCallAudioEnabled))
        val systemSelection = if (systemCarLife) systemCanvasSelection(diagnosticId, profile) else null
        fun outbackPrewarmPeer(): String? {
            val selected = SettingsStore.targetCarMac
            val live = iap2?.activePeerAddress ?: connectionDiagnostics.currentAclWakePeer(diagnosticId)
            if (live != null) return live.takeIf { selected == null || selected.equals(it, true) }
            if (selected != null) return selected
            val ssid = wifiSsidFromApi(context)
            return if (ssid != null && knownWifiNetwork(context, ssid, requireVisibleSsid = true) != null) {
                KnownCarNetworkPolicy.receiver(ssid, SettingsStore.knownCarNetworks, null)
                    ?.takeIf { it.equals(knownWifiReceiver(ssid), true) }
            } else null
        }
        val outbackPeer = if (!systemCarLife) outbackPrewarmPeer()?.takeIf {
            io.github.hypercar.iap2.Iap2Peer.isDensoOutback(it) ||
                SettingsStore.carWithDisplay(PairingEvidence.canvasKey("denso_outback", it)) != null
        } else null
        val outbackKey = if (!systemCarLife) {
            PairingEvidence.canvasKey("denso_outback", outbackPeer)
        } else null
        val candidateKey = if (systemCarLife) {
            systemSelection?.first
        } else {
            outbackKey ?: PairingEvidence.canvasKey(profile, iap2?.activePeerAddress,
                wakePeer, wifiReceiverMac, aclCarMac, SettingsStore.targetCarMac)
                ?: if (profile in setOf("bmw_id85", "bmw_id9")) {
                    PairingEvidence.canvasKey(profile, knownWifiReceiver(wifiSsidFromApi(context)))
                } else null
        }
        val candidate = PairingEvidence.cachedDisplay(candidateKey, SettingsStore::carWithDisplay)
        val manualSize = SettingsStore.videoWidth to SettingsStore.videoHeight
        val outbackManualSize = outbackKey != null &&
            manualSize != (SettingsStore.DEFAULT_VIDEO_WIDTH to SettingsStore.DEFAULT_VIDEO_HEIGHT)
        val guarded = systemCarLife || outbackKey != null
        val outbackValidator = outbackKey?.let {
            RustCoreBridge.CarWithCanvasValidator { current() && outbackPeer.equals(outbackPrewarmPeer(), true) }
        }
        val validator = (systemSelection?.second ?: outbackValidator)?.takeIf { it.isCurrent() }
        val key = candidateKey?.takeIf { !guarded || validator != null }
        val cached = candidate.takeIf { key != null && !outbackManualSize }
        val (width, height) = if (guarded) manualSize else CarLifeSourcePolicy.prewarmSize(false, cached, manualSize)
        val guardedCache = cached.takeIf { guarded }
        val cachedMaxFps = cached?.maxFps?.takeUnless { guarded }
        val systemEngine = if (systemCarLife) StartupRequirements.systemCarLifePackage(context) else null
        val samsungAudio = systemCarLife && CarLifeSourcePolicy.samsungAudioDiagnostics(sessionCarSource, android.os.Build.MANUFACTURER)
        val honor = systemCarLife && CarLifeSourcePolicy.recoverHonorFirstFrame(sessionCarSource, headUnitProfile,
            android.os.Build.MANUFACTURER, systemEngine)
        if (systemCarLife) {
            connectionDiagnostics.systemCarLifeSource(diagnosticId, systemEngine)
            if (samsungAudio) log("SYSTEM-CARLIFE: attempt=$diagnosticId samsung_audio_trace=true external_entry=unverified")
            log("CARLIFE-SOURCE: attempt=$diagnosticId source=$sessionCarSource engine=${systemEngine ?: "unknown"} " +
                "profile=${headUnitProfile.id} first_sync_reset=${headUnitProfile.id == HeadUnitProfiles.BMW_ID9.id} honor_hint=$honor")
        }
        carWithEntries.configureHonor(diagnosticId, honor)
        carWithEntries.configureTrackKeys(diagnosticId, systemEngine)
        config.put("width", width).put("height", height)
            .put("carwith_cached_canvas", cached != null && !guarded)
            .put("samsung_carlife_diagnostics", samsungAudio)
            .put("carwith_cached_max_fps", cachedMaxFps)
            .put("carlife_receiver_theme", CarLifeSourcePolicy.receiverTheme(sessionCarSource, provider))
            .put("carwith_recover_missing_first_frame", if (systemCarLife) honor
                else CarLifeSourcePolicy.recoverMissingFirstFrame(sessionCarSource, headUnitProfile, provider))
            .put("denso_outback_hint", outbackKey != null && validator != null)
            .put("carwith_navigation_enabled", carWithHudNavigationAllowed)
        if (!current()) return false
        val prepared = RustCoreBridge.nativePrepareCarWith(config.toString(), diagnosticId,
            guardedCache?.width ?: 0, guardedCache?.height ?: 0, validator.takeIf { guardedCache != null })
        val cachedFpsStatus = if (systemCarLife && cached?.maxFps != null) "ignored(system-auto)" else cachedMaxFps?.toString() ?: "unknown"
        val cacheStatus = when { cached != null -> "hit"; key != null -> "miss"; else -> "no_identity" }
        val canvasSource = when {
            guardedCache != null -> "receiver_cache_candidate(${guardedCache.width}x${guardedCache.height}),manual_fallback"
            cached != null -> "receiver_cache"
            systemCarLife || outbackKey != null -> "manual"
            else -> "default"
        }
        log("CARWITH: 源端预热画布 ${width}x$height cached_max_fps=$cachedFpsStatus canvas_cache=$cacheStatus canvas_source=$canvasSource")
        if (!prepared) return false
        if (!current()) {
            RustCoreBridge.nativeStopCarWith(diagnosticId)
            return false
        }
        return true
    }

    private fun startCarWithSource(context: Context, diagnosticId: Long) {
        fun current() = sessionLive.get() && connectionAttemptId == diagnosticId && carWithEntries.current(diagnosticId)
        if (!current() || !carWithEntries.claimInitialLaunch(diagnosticId)) return
        carWithEntries.monitorHonor(diagnosticId) {
            scope.launch {
                launch {
                    guardHonorStartup({ error ->
                        if (current()) log("CARLIFE-HONOR: attempt=$diagnosticId startup=unknown reason=${error.javaClass.simpleName}")
                    }) {
                        HonorStartupDiagnostics.observe(context, diagnosticId, _snapshots, ::current, ::log)
                    }
                }
                try {
                    observeVoiceInputs(context, diagnosticId, ::current, mediaLog::offer)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current()) log("CARLIFE-VOICE: attempt=$diagnosticId unavailable=${error.javaClass.simpleName}")
                }
            }
        }
        val systemCarLife = sessionSystemCarLife
        val provider = carWithEntries.provider(diagnosticId)
        sessionUiJob?.cancel()
        sessionUiJob = scope.launch {
            try {
                if (!current()) return@launch
                val launchTime: Long
                val result = try {
                    CarUiCaster.releaseForCarWith()
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!current()) return@launch
                    log("CARWITH: 本轮车机 /info 显示协商已完成，启动源端 attempt=$diagnosticId")
                    launchTime = System.currentTimeMillis()
                    if (systemCarLife) waitForSystemCarLife(context, diagnosticId)
                    else launchCarWith(context, diagnosticId, canStart = {
                        current() && RustCoreBridge.nativeCarWithNeedsInitialEntry(diagnosticId)
                    })
                } finally {
                    if (current()) RustCoreBridge.nativeCarWithInitialLaunchFinished(diagnosticId)
                }
                if (!current()) return@launch
                var checkJovi = false
                val version = runCatching {
                    val pkg = if (systemCarLife) StartupRequirements.systemCarLifePackage(context) else provider?.packageName
                    if (systemCarLife) {
                        val installed=StartupRequirements.SYSTEM_CARLIFE_PACKAGES.mapNotNull { candidate ->
                            runCatching { context.packageManager.getPackageInfo(candidate,0).let { info ->
                                "$candidate=${info.versionName}/${info.longVersionCode}"
                            } }.getOrNull()
                        }.joinToString(",").ifBlank { "unknown" }
                        val host = CarLifeShortcutHost.detect(context)
                        if (host == CarLifeShortcutHost.Jovi) {
                            val engines = StartupRequirements.SYSTEM_CARLIFE_PACKAGES.filter { name ->
                                runCatching { context.packageManager.getApplicationInfo(name, 0).enabled }.getOrDefault(false)
                            }
                            checkJovi = JoviStartupDiagnostics.candidate(systemCarLife, host, engines)
                        }
                        val manager = HonorCarLifeShortcut.available(context)?.let {
                            if (it.activityName == null) "action" else "component"
                        } ?: "unavailable"
                        val baidu = StartupRequirements.launcher(context, HonorCarLifeShortcut.BAIDU) != null
                        log("CARLIFE-ENGINES: attempt=$diagnosticId host=$host candidate=$pkg " +
                            "honor_manager=$manager baidu_launcher=$baidu installed_packages=[$installed]; " +
                            "active protocol requires CMD; see CARLIFE-PROTOCOL")
                    }
                    pkg?.let { context.packageManager.getPackageInfo(it, 0).let { info -> "${info.versionName}/${info.longVersionCode}" } } ?: "unknown"
                }.getOrDefault("unknown")
                log("CARWITH-START: attempt=$diagnosticId version=$version $result")
                kotlinx.coroutines.delay(6_000)
                if (current()) CarWithStartupDiagnostics.collect(launchTime, provider, checkJovi) { evidence ->
                    if (current()) log("CARWITH-START: attempt=$diagnosticId $evidence")
                }
                if (checkJovi && current()) {
                    JoviStartupDiagnostics.observe(context, diagnosticId, _snapshots, ::current, ::log)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (current()) log("CARWITH: 源端准备失败：${error.message}")
            } finally {
                if (!current()) RustCoreBridge.nativeStopCarWith(diagnosticId)
            }
        }
    }

    /** 重启时从落盘日志带回环形缓冲的行数（够覆盖崩溃前的一段现场）。 */
    private const val DISK_LOG_TAIL_LINES = 400

    /**
     * CarWith 模式入口（2026-11-03）。
     *
     * 用**普通 intent** 打开 CarWith 已导出的 `CarlifeAdbActivity`（名字里有 Adb，但普通应用
     * 就能启动，不需要 adb 客户端，也不需要系统签名/root）。CarWith 会自己建显示与编码器，
     * 并在本机开 CarLife 端口（7240/8240/9240/9340）；Rust 引擎随即主动拨号接管。
     *
     * 每轮固定使用启动时选定的小米或 OPPO 入口。
     */

    private fun recoverSystemListener(ctx: Context, attempt: Long, ticket: Long) {
        fun pending() = sessionLive.get() && connectionAttemptId == attempt && sessionSystemCarLife &&
            carWithEntries.systemReconnect(attempt, SystemClock.elapsedRealtime()) &&
            RustCoreBridge.nativeSystemListenerRefused(attempt, ticket)
        mediaLog.offer("SYSTEM-CARLIFE: attempt=$attempt 7240 still refused after 8s on reconnect")
        val submitted = try {
            carWithEntries.retrySystemManager(attempt, ::pending) {
                val page = systemCarLifeManagerRoute { it.isAvailable(ctx) }?.resolve(ctx)
                if (page == null) {
                    if (pending()) log("SYSTEM-CARLIFE: attempt=$attempt manager unavailable, keep dialing 7240")
                    null
                } else {
                    {
                        ctx.startActivity(page)
                        if (page.component?.packageName == samsungCarLifePage.packageName) {
                            log("SYSTEM-CARLIFE: attempt=$attempt automatic_entry=samsung_wireless submitted=true")
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            false
        }
        if (submitted || pending()) {
            log("SYSTEM-CARLIFE: attempt=$attempt 7240 managerIntentSubmitted=$submitted, keep dialing")
        }
    }

    /** A system engine owns its WLAN waiting page; relaunching it can close live ports. */
    private fun waitForSystemCarLife(ctx: Context, attempt: Long): String {
        if (!carWithEntries.current(attempt) || !sessionLive.get() || connectionAttemptId != attempt) return "已跳过过期车联守候"
        val detected=StartupRequirements.systemCarLifePackage(ctx) != null
        val message="请在手机车联中打开 CarLife+ 的无线连接并开始连接，保持页面等待，HyperCar 会自动接入。"
        log("SYSTEM-CARLIFE: attempt=$attempt package_detected=$detected $message")
        return message
    }

    internal suspend fun launchCarWith(
        ctx: Context,
        attempt: Long,
        entries: CarWithEntryGate = carWithEntries,
        canStart: () -> Boolean = { true },
    ): String {
        val provider = entries.provider(attempt) ?: return "本轮没有可启动的 CarWith 或 Car+ 入口"
        if (!StartupRequirements.canLaunchCarWith(ctx, provider)) return "${provider.label} 启动入口已不可用"
        // Do not probe 7240 with a disposable client: it consumes a real CarLife connection.
        val comp = provider.component
        var shellStatus = "Shizuku 未就绪"
        val launched = entries.launch(attempt, shell = {
            if (!ShizukuTools.isReady) return@launch false
            val result = runCatching { ShizukuTools.exec("am start -n $comp", 8_000) { entries.current(attempt) && canStart() } }.getOrNull()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            shellStatus = result?.let { "am start exit=${it.code} unconfirmed=${it.unconfirmed} out=${it.out.take(320)} err=${it.err.take(240)}" }
                ?: "am start 未取得结果"
            // Already dispatched. An uncertain result must not start a second activity over it.
            result?.let { it.ok || it.unconfirmed } == true
        }, fallback = {
            shellStatus += runCatching {
                ctx.startActivity(android.content.Intent().setComponent(
                    android.content.ComponentName(provider.packageName, provider.activityName))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                "；startActivity($comp) 已调用"
            }.getOrElse { "；startActivity($comp) 失败 ${it.javaClass.simpleName}" }
        }, canFallback = canStart)
        return if (launched) shellStatus else "已跳过过期 CarWith 启动 attempt=$attempt"
    }
}
