package io.github.hypercar.core

import io.github.hypercar.settings.VideoEncodingPlan
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.settings.SettingsStore

/**
 * Rust 核心层 JNI 桥（libhypercar_core.so）。
 *
 * 与「参考文档」的分工差异（详见 docs/NEGOTIATION-GAPS.md）：
 *  - 参考文档：Kotlin 完成 AirPlay 全部协商后把「已连通的 FD + 密钥」交给 Rust；
 *  - 本项目：协商整体下沉 Rust（/info、pair-verify、RTSP SETUP、事件通道、三条心跳），
 *    Kotlin 只负责「拿到绑定车机网络的 socket FD」并通过 [SocketProvider] 按需供给。
 *    这样协商状态机只有一份实现，秒连路径少一次跨语言往返。
 */
object RustCoreBridge {

    init {
        System.loadLibrary("hypercar_core")
        nativeInitLogger()
    }

    /**
     * socket 供给器：Rust 协商过程中需要新开「绑定车机网络」的套接字
     * （事件通道、视频 dataPort、音频 dataPort/controlPort、keepAlive 端口）。
     * Kotlin 实现必须走 carNetwork.socketFactory / carNetwork.bindSocket，
     * 保证不走手机流量；返回 Linux FD（已 detach），失败返回 -1。
     */
    interface SocketProvider {
        fun pairingRecoveryPending(): Boolean = false
        fun pairingRecoveryAllowed(begin: Boolean, wifiIapId: Long): Boolean = false
        fun pairingRecoveryBluetooth(): Boolean = false
        fun openTcpFd(host: String, port: Int, timeoutMs: Int): Int
        /** port=0 binds an ephemeral, network-scoped receive socket without connecting a peer. */
        fun openUdpFd(host: String, port: Int): Int
        /** Bind the native timing socket to this session's network. Rust retains ownership. */
        fun bindTimingFd(fd: Int): Boolean
    }

    /** Rust → Kotlin 状态/日志回调（在 Rust 工作线程调用，实现方需自行切主线程）。 */
    interface EventListener {
        /** 状态迁移：[state] 为机器码，[detail] 为人话（见 engine.rs 的 emit 调用）。 */
        fun onState(state: String, detail: String)

        fun verifyMfiSap(certificate: ByteArray, transcript: ByteArray, signature: ByteArray): Boolean =
            io.github.hypercar.iap2.Mfi3AccessoryVerifier.verifySap(certificate, transcript, signature, ::onLog)

        fun onLog(line: String)
        fun onQueuedMediaDiagnostic(line: String, eventWallMs: Long) = onLog(line)
        fun onCarWithReopen(attempt: Long, startup: Boolean, ticket: Long) =
            onCarWithReopenForEngine(attempt, startup, ticket, 0L)
        fun onCarWithReopenForEngine(attempt: Long, startup: Boolean, ticket: Long, hintOwner: Long) {}
        fun onPipeline(json: String) {}
        fun onEventChannel(rtsp: Long, uptime: Long, cause: String, videoTcp: String) {}
        fun onCarLifeMedia(json: String, artwork: ByteArray? = null) {}
        fun onCarLifeStatus(status: Int) {}
        fun onCarWithNavigation(token: Long, json: String) {
            io.github.hypercar.navigation.CarWithNavigation.receive(token, json)
        }

        /** 统计心跳（约 1s 一次）：fps/frames/kbps/音频闪避。 */
        fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean)

        /** 车机日夜模式（AirPlay setNightMode）：true = 夜间。 */
        fun onNightMode(night: Boolean)
        fun prepareCarWithDialer(): java.util.function.BooleanSupplier? = null
        fun onReceiverUi(kind: String, payload: String) {}
        /** Consumer media usage, or a CarConsoleKey event when the projected source is the local UI. */
        fun onMediaKey(usage: Int) {}
        fun prepareBmwPhoneKey(usage: Int, receivedMs: Long): Runnable? = null
        fun prepareSamsungTrack(usage: Int, receivedNs: Long, ticket: Long,
                                registration: java.util.function.BooleanSupplier?): Runnable? = null
        fun prepareMediaKey(usage: Int): () -> Unit = { onMediaKey(usage) }
        /** Called at native receipt, before the input queue; running the result delivers it later. */
        fun prepareMediaKeyInput(usage: Int): Runnable = prepareMediaKey(usage).let { action -> Runnable { action() } }
        fun onReceiverAudioTake(taken: Boolean) {}
        /** CarWith PCM16. An empty buffer clears the lane, except channels=1 drains TTS. */
        fun onM2ProAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) {}
        /** Voice button routed to the phone assistant only for the self-rendered source. */
        fun onVoiceAssistant() {}
        /** Authenticated type107 PCM16 mono, scoped to one capture; empty/end closes its pipe. */
        fun onMicrophonePcm(owner: Long, token: Long, pcm: ByteArray, rate: Int, end: Boolean) {}

        /** 车机 forceKeyFrame：请求编码器立刻产出 IDR。 */
        fun onForceKeyFrame() {}

        fun onVideoCapabilities(hevcAllowed: Boolean) {}

        fun onDisplaySize(width: Int, height: Int, maxFps: Int) {}
        fun onViewAreaChoices(revision: Long, uuid: String, targets: IntArray) {}
        fun onDisplayLayout(width: Int, height: Int, viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int,
                            safeX: Int, safeY: Int, safeWidth: Int, safeHeight: Int, drawOutside: Boolean,
                            statusBarEdge: Int, rightHandDrive: Boolean, allowsFocus: Boolean) {}
        fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean = false) {
            io.github.hypercar.iap2.WifiIap2Bridge.start(id, deviceId, deviceName, profileId, bmwTracks = bmwTracks)
        }
        fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long = 0,
            receivedAtMillis: Long = System.nanoTime() / 1_000_000, eventChannel: Boolean = true,
            standalone: Boolean = false, replyGeneration: Long = -1L): Boolean =
            io.github.hypercar.iap2.WifiIap2Bridge.receive(id, ticket, bytes, writtenSynAck, receivedAtMillis,
                eventChannel, standalone, replyGeneration)
        fun acquireHudIap2Write(id: Long, generation: Long, ticket: Long): Long =
            io.github.hypercar.navigation.HudSourceWrites.acquireIfCurrent {
                io.github.hypercar.iap2.WifiIap2Bridge.canStartHudWrite(id, generation, ticket)
            }
        fun releaseHudIap2Write(stamp: Long) = io.github.hypercar.navigation.HudSourceWrites.release(stamp)
        fun canStartIap2Write(id: Long, generation: Long, ticket: Long): Boolean =
            io.github.hypercar.iap2.WifiIap2Bridge.canStartLiveWrite(id, generation, ticket)
        fun onIap2ScreenSetupAccepted(id: Long) { io.github.hypercar.iap2.WifiIap2Bridge.screenSetupAccepted(id) }
        fun onIap2Stop(id: Long) { io.github.hypercar.iap2.WifiIap2Bridge.stop(id) }
    }

    /**
     * 车机 HID 触摸回调（Rust 工作线程调用，实现方需自行切主线程）。
     *
     * 坐标已换算到编码画布像素（与 VideoConfig 画布一致）。
     * 与 [EventListener] 分开注册：触摸是高频事件，且 UI 层可能在会话中途重建。
     */
    interface TouchListener {
        /** Android action with any pointer index and ordered [id, x, y] triples. */
        fun onTouchFrame(engineGeneration: Long, screenGrant: Long, canvasWidth: Int, canvasHeight: Int,
                         action: Int, pointers: IntArray)
    }

    external fun nativeTouchGrantCurrent(engineGeneration: Long, screenGrant: Long): Boolean

    // Native GlobalRefs own callback lifetimes; do not keep an unused second Kotlin cache.
    fun setListener(listener: EventListener?) = nativeSetListener(listener)
    fun setTouchListener(listener: TouchListener?) = nativeSetTouchListener(listener)

    external fun nativeInitLogger()
    external fun nativeFlushMediaDiagnosticsForExport()

    fun clusterMapAvailable(w: Int, h: Int) = ClusterMapEncoder.available(w, h)
    fun mhi2qClusterFps() = io.github.hypercar.session.HyperCarRepo.mhi2qClusterFps
    fun mhi2qZoomAttempt() = io.github.hypercar.session.HyperCarRepo.mhi2qZoomAttempt
    fun mhi2qZoom(direction: Int, attempt: Long, token: Long) =
        io.github.hypercar.carui.MapPreview.queueMhi2qZoom(direction, attempt, token)
    external fun nativeMhi2qZoomCurrent(token: Long): Boolean
    fun clusterMapCapable() = ClusterMapEncoder.capable()
    fun clusterMapObservation() = ClusterMapEncoder.mapObservation()
    fun clusterMapForegroundEntry() = ClusterMapEncoder.foregroundEntry()
    fun clusterMapHasImage(cardGeneration: Long, w: Int, h: Int) = ClusterMapEncoder.hasMapImage(cardGeneration, w, h)
    fun acquireClusterMapWrite(round: Long, requireReady: Boolean, guidance: Long): Long =
        io.github.hypercar.navigation.HudSourceWrites.tryAcquireIfCurrent {
            ClusterMapEncoder.permitFrame(round, requireReady, guidance)
        }
    /** Current route generation, or zero when navigation no longer owns a route. */
    fun projectedNavigationRouteGeneration(): Long = io.github.hypercar.navigation.NavigationSources.ownedRouteGeneration() ?: 0L
    fun projectedNavigationCapturePath(): Int = io.github.hypercar.carui.CarAudioCapture.navigationCapturePath()
    fun acquireProjectedNavigationRouteWrite(generation: Long): Long = io.github.hypercar.navigation.HudSourceWrites.tryAcquireIfCurrent {
        projectedNavigationRouteGeneration() == generation
    }
    fun releaseProjectedNavigationRouteWrite(stamp: Long) = io.github.hypercar.navigation.HudSourceWrites.release(stamp)
    fun openClusterMap(w: Int, h: Int, x: Int, y: Int, sw: Int, sh: Int, fps: Int, round: Long, cardGeneration: Long): ClusterMapEncoder? =
        ClusterMapEncoder.open(w, h, x, y, sw, sh, fps, round, cardGeneration)

    /** JNI factory belongs to the stable bridge, independent of delegated session listeners. */
    fun createCarWithTranscoder(inputHevc: Boolean, outputHevc: Boolean, width: Int, height: Int, targetWidth: Int, targetHeight: Int, fps: Int, csd: ByteArray, content: IntArray): CarWithHevcTranscoder =
        CarWithHevcTranscoder.open(inputHevc, outputHevc, width, height, targetWidth, targetHeight, fps, csd, content)

    external fun nativeSetListener(listener: EventListener?)

    external fun nativeSetTouchListener(listener: TouchListener?)

    /**
     * 启动全链路网关。
     *
     * @param configJson 引擎配置（见 rust-core/src/engine.rs 的 EngineConfig::from_json）：
     *   device_id（本机真实蓝牙 MAC）、car_ip、airplay_port、width/height/fps（屏幕推送分辨率）、
     *   identity_path（ed25519 长期身份落盘路径）、enable_audio、keep_alive_stats…
     * @param controlFd Kotlin 已 connect 到 车机 AirPlay 端口（carNetwork 绑定）的 TCP FD（已 detach）
     * @param socketProvider 后续新端口的 socket 供给
     */
    external fun nativeStart(configJson: String, controlFd: Int, socketProvider: SocketProvider): Boolean
    fun interface CarWithCanvasValidator {
        fun isCurrent(): Boolean
    }

    /** Source service survives media engine retries; owner is the connection attempt. */
    external fun nativePrepareCarWith(configJson: String, owner: Long, cachedWidth: Int, cachedHeight: Int,
                                      validator: CarWithCanvasValidator?): Boolean
    external fun nativeStopCarWith(owner: Long)
    external fun nativeCarWithInitialLaunchFinished(owner: Long)
    external fun nativeCarWithNeedsInitialEntry(owner: Long): Boolean
    external fun nativeCarWithReopenCurrent(owner: Long, ticket: Long): Boolean
    external fun nativeHonorSplash(owner: Long, ticket: Long): Long
    external fun nativeSystemListenerRefused(owner: Long, ticket: Long): Boolean
    external fun nativeCarWithSubmitReopen(owner: Long, ticket: Long): Boolean
    external fun nativeCarWithFinishReopen(owner: Long, ticket: Long)

    // JNI asks only when a cached or live receiver viewport becomes available.
    private fun resolveCarWithSourceMode(width: Int, height: Int, fps: Int): IntArray {
        val hardware = VideoHardwareCapabilities.forProjection(SettingsStore.projectionForceFill)
        val mode = hardware.carWithSourcePlan(VideoEncodingPlan(width, height, fps, 160))
        return intArrayOf(mode.width, mode.height, mode.fps)
    }

    interface YadeaSourceListener {
        fun onVideo(data: ByteArray, ptsUs: Long, codec: Int)
        fun onSourceSize(width: Int, height: Int)
        fun onSourceReset()
        fun onVideoDisconnected()
        fun onAudioFormat(tts: Boolean, rate: Int, channels: Int)
        fun onAudioStop(tts: Boolean)
        fun onAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray)
        fun onReopen(startup: Boolean)
        fun onSourceClosed()
    }

    external fun nativeStartYadeaSource(configJson: String, owner: Long, width: Int, height: Int, fps: Int,
                                        confirmed: Boolean, listener: YadeaSourceListener): Boolean
    external fun nativePackNv21(
        y: java.nio.ByteBuffer, yBase: Int,
        u: java.nio.ByteBuffer, uBase: Int,
        v: java.nio.ByteBuffer, vBase: Int,
        left: Int, top: Int, width: Int, height: Int,
        yRowStride: Int, yPixelStride: Int,
        uRowStride: Int, uPixelStride: Int,
        vRowStride: Int, vPixelStride: Int,
    ): ByteArray?
    external fun nativeYadeaTouch(owner: Long, action: Int, x: Int, y: Int): Boolean
    external fun nativeYadeaRequestKeyFrame(owner: Long)

    /** Capture the native engine generation; zero means no input receiver. */
    external fun nativeVoiceKeyToken(): Long
    // Null consumes the ticket for MediaSession. Native writes must retain the idle guard.
    external fun nativeFinishSamsungTrack(attempt: Long, ticket: Long, idle: java.util.function.BooleanSupplier?): Boolean
    external fun nativeSendTrackKey(token: Long, usage: Int, wifiIap2: Boolean, receivedNanos: Long,
                                    registration: java.util.function.BooleanSupplier?): Boolean
    external fun nativeCancelMicrophone(token: Long): Boolean
    external fun nativeStartSelfVoice(owner: Long, token: Long): Boolean
    external fun nativeStartVoiceAudio(owner: Long, rate: Int, channels: Int): Boolean
    external fun nativePushVoiceAudioPcm(owner: Long, pcm: ShortArray, rate: Int, channels: Int): Boolean
    external fun nativeStopVoiceAudio(owner: Long): Boolean
    /** iAP2 voice edges share the AirPlay requestSiri/HID state machine. */
    external fun nativeSendVoiceKey(token: Long, action: Int, wifiIap2: Boolean): Boolean
    /** CarWith-only phone control fallback (e.g. BMW ID8.5 iAP2 AcceptCall/EndCall). */
    external fun nativeSendPhoneKey(token: Long, usage: Int): Boolean

    external fun nativeStop()
    /** 主动退出：有界等待 TEARDOWN 和旧引擎资源释放，不用于网络丢失或蓝牙交接。 */
    external fun nativeStopGracefully(): Boolean
    external fun nativeMarkWifiIap2Ready(id: Long, generation: Long, ready: Boolean): Boolean
    external fun nativeWifiIap2TransportRejection(id: Long, generation: Long, seenTunnelCutoff: Long): Long
    external fun nativeWifiIap2BarrierReached(id: Long, generation: Long): Boolean
    external fun nativeWifiIap2SilentPeer(id: Long): Boolean
    external fun nativeWifiIap2TrackCurrent(id: Long, generation: Long): Boolean
    external fun nativeSetWifiIap2Phase(id: Long, phase: String)
    external fun nativeCanKeepWifiSession(): Boolean
    external fun nativeSendIap2(id: Long, generation: Long, bytes: ByteArray, hudMessageId: Int,
        hudSerial: Long, writeTicket: Long, hudFirst: Boolean, firstWriteDeadline: Long, liveFirst: Boolean,
        hudReplayRoute: Long, hudReplayComponent: Int, hudReplayManeuverIndex: Int, hudLaneRoute: Long, hudLaneGrant: Long): Boolean
    external fun nativeWifiIap2SendCapacity(id: Long, generation: Long): Int
    external fun nativeCancelWifiIap2Write(id: Long, generation: Long, ticket: Long)
    external fun nativeTakeWifiIap2Writes(id: Long, generation: Long): LongArray?
    external fun nativeFinishWifiIap2Ingress(id: Long, ticket: Long)
    external fun nativeWifiIap2IngressFence(id: Long, through: Long): Long
    external fun nativeWifiIap2DestinationCurrent(id: Long, generation: Long): Boolean
    external fun nativeWifiIap2NavigationConfirmed(id: Long, generation: Long, route: Long): Boolean
    external fun nativeWifiIap2NavigationGrant(id: Long, generation: Long, route: Long): Long
    external fun nativeWifiIap2HudReplayWritten(id: Long, route: Long, component: Int, messageId: Int, maneuverIndex: Int): Boolean
    external fun nativeWifiIap2HudWriteStarted(id: Long, generation: Long, ticket: Long): Boolean
    external fun nativePublishCarWithGps(id: Long, fields: LongArray?)
    external fun nativeWifiIap2PeerSyn(id: Long)
    external fun nativeCcncWheel(id: Long, generation: Long, gear: Int, metersPerSecond: Double, receivedAtMillis: Long)
    external fun nativeSendWifiIap2Detect(id: Long, generation: Long): Boolean

    external fun nativeOfferFocus(token: Long, x: Int, y: Int, w: Int, h: Int, heading: Int): Boolean
    external fun nativeRequestViewArea(revision: Long, uuid: String, target: Int): Boolean

    /** Request native head-unit UI without tearing down CarPlay or its audio route. */
    external fun nativeRequestHostUi(): Boolean
    /** Bounded claim for a new playback action; the core preserves receiver constraints. */
    external fun nativeRequestAudioOwnership(): Boolean
    external fun nativeNotifyMediaPlayback(playing: Boolean, stopped: Boolean, player: Long): Boolean
    external fun nativeNotifyTrackSkip(dispatchedNanos: Long): Boolean
    external fun nativeNotifyMediaBoundary(trackChanged: Boolean, player: Long, restart: Boolean): Boolean

    /** 投喂一帧 H.264（Annex B，本机 MediaCodec 编码输出）。[ptsUs] 为微秒时间戳。 */
    external fun nativePushVideoFrame(data: ByteArray, ptsUs: Long)

    /** Explicit actual codec: 0=H.264, 1=HEVC; Annex B access unit. */
    external fun nativePushVideoFrameWithCodec(data: ByteArray, ptsUs: Long, codec: Int,
                                               traceId: Long, engineToken: Long)

    /** 投喂画面新尺寸（对齐 AirPlay VideoConfig）。 */
    external fun nativeSetVideoSize(width: Int, height: Int, engineToken: Long)

    /** 投喂一包 PCM（16-bit 小端交错；本机采集的音频）。 */
    external fun nativePushAudioPcm(pcm: ShortArray, rate: Int, channels: Int, captureNanos: Long)

    /** UID-isolated navigation utterances, independent from continuous media PCM. */
    external fun nativeStartNavigationAudio(rate: Int, channels: Int)
    external fun nativeSetCarRingtone(state: Long): Boolean
    external fun nativeCallAudioArmed(token: Long): Boolean
    external fun nativeOfferCallAudio(token: Long, attempt: Long, rate: Int, socketFd: Int, muteCompat: Boolean): Boolean
    external fun nativeTryCallOutputJournalLock(fd: Int): Boolean

    /** The registered shell journal retains this shared selector until the UserService exits. */
    external fun nativeMapCallOutputSelector(fd: Int): java.nio.ByteBuffer?
    external fun nativeTakeCallAudioResult(token: Long, attempt: Long): Int
    external fun nativePushNavigationAudioPcm(pcm: ShortArray, rate: Int, channels: Int)
    external fun nativeStopNavigationAudio()
    external fun nativeResetNavigationAudio()
    external fun nativeBeginNavigationRoute()
    external fun nativeEndNavigationRoute()

    /** Rust 侧是否在运行（诊断）。 */
    external fun nativeIsRunning(): Boolean

}
