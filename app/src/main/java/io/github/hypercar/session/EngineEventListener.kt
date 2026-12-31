package io.github.hypercar.session

import io.github.hypercar.core.RustCoreBridge

// A request for the phone UI is not permission to answer or end a call.
internal fun prepareIdleDialer(epoch: () -> Any, idle: () -> Boolean): java.util.function.BooleanSupplier? {
    val initial = epoch()
    val guard = java.util.function.BooleanSupplier {
        runCatching { epoch() == initial && idle() && epoch() == initial }.getOrDefault(false)
    }
    return guard.takeIf { it.asBoolean }
}

/** Rust retains this exact delegate for the engine and all its child tasks. */
internal class EngineEventListener(
    private val gate: EngineCallbackGate,
    private val owner: Long,
    private val target: RustCoreBridge.EventListener,
) : RustCoreBridge.EventListener {
    private val ignoredStates = java.util.concurrent.atomic.AtomicInteger()
    private fun deliver(action: () -> Unit) { gate.deliver(owner, action) }
    override fun onM2ProAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) {
        if (gate.projectionOwner.value == owner) target.onM2ProAudio(tts, rate, channels, pcm)
    }
    override fun onState(state: String, detail: String) {
        if (state == "call_audio_stopping") {
            target.onState(state, detail) // Read-only endpoint diagnostics carry their own token and offer.
            return
        }
        val delivered = gate.deliver(owner) {
            when (state) {
                // Screen activation milestones can repeat when a connected receiver grants the screen again.
                "negotiating", "failed", "ended", "error", "stopping" -> gate.setProjection(owner, false)
            }
            target.onState(state, detail)
        }
        if (!delivered && ignoredStates.incrementAndGet() <= 8)
            target.onLog("CORE-CALLBACK: 忽略旧引擎状态 owner=$owner current=${gate.current()} state=$state")
    }
    override fun onLog(line: String) = target.onLog(line) // Keep old cleanup diagnostics.
    override fun onQueuedMediaDiagnostic(line: String, eventWallMs: Long) =
        target.onQueuedMediaDiagnostic(line, eventWallMs)
    // A source ticket survives engine replacement, but its UI hint belongs to the issuing engine.
    override fun onCarWithReopen(attempt: Long, startup: Boolean, ticket: Long) =
        target.onCarWithReopenForEngine(attempt, startup, ticket, owner)
    override fun onPipeline(json: String) = deliver { target.onPipeline(json) }
    // The journal checks the captured attempt and engine, including during late teardown.
    override fun onEventChannel(rtsp: Long, uptime: Long, cause: String, videoTcp: String) =
        target.onEventChannel(rtsp, uptime, cause, videoTcp)
    override fun onCarWithNavigation(token: Long, json: String) = deliver { target.onCarWithNavigation(token, json) }
    override fun onCarLifeMedia(json: String, artwork: ByteArray?) = deliver { target.onCarLifeMedia(json, artwork) }
    override fun onCarLifeStatus(status: Int) = deliver { target.onCarLifeStatus(status) }
    override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) =
        deliver { target.onStats(fps, frames, kbps, audioPlaying, ducking) }
    override fun onNightMode(night: Boolean) = deliver { target.onNightMode(night) }
    override fun prepareCarWithDialer(): java.util.function.BooleanSupplier? {
        if (!gate.isCurrent(owner)) return null
        val guard = target.prepareCarWithDialer() ?: return null
        return java.util.function.BooleanSupplier { gate.isCurrent(owner) && guard.asBoolean && gate.isCurrent(owner) }
    }
    override fun onReceiverUi(kind: String, payload: String) = deliver { target.onReceiverUi(kind, payload) }
    override fun onMediaKey(usage: Int) {
        prepareMediaKeyInput(usage).run()
    }
    override fun prepareBmwPhoneKey(usage: Int, receivedMs: Long): Runnable? {
        if (!gate.isCurrent(owner)) return null
        val action = target.prepareBmwPhoneKey(usage, receivedMs) ?: return null
        return Runnable { if (gate.isCurrent(owner)) action.run() }
    }

    override fun prepareSamsungTrack(usage: Int, receivedNs: Long, ticket: Long,
                                     registration: java.util.function.BooleanSupplier?): Runnable? {
        if (!gate.isCurrent(owner)) return null
        val action = target.prepareSamsungTrack(usage, receivedNs, ticket, registration) ?: return null
        return Runnable { if (gate.isCurrent(owner) && registration?.asBoolean != false) action.run() }
    }
    override fun prepareMediaKeyInput(usage: Int): Runnable {
        val action = target.prepareMediaKey(usage)
        return Runnable { deliver(action) }
    }
    // Native holds its modes lock. The target orders this event with pause/retirement on the
    // separate audio lock and rechecks owner there; never wait for general callback delivery here.
    override fun onReceiverAudioTake(taken: Boolean) {
        if (gate.isCurrent(owner)) target.onReceiverAudioTake(taken)
    }
    override fun onVoiceAssistant() = deliver { target.onVoiceAssistant() }
    override fun onMicrophonePcm(owner: Long, token: Long, pcm: ByteArray, rate: Int, end: Boolean) {
        // End carries its own capture token; it must still close the old capture.
        if (end) target.onMicrophonePcm(owner, token, pcm, rate, end)
        else deliver { target.onMicrophonePcm(owner, token, pcm, rate, end) }
    }
    override fun onForceKeyFrame() = deliver { target.onForceKeyFrame() }
    override fun onVideoCapabilities(hevcAllowed: Boolean) = deliver { target.onVideoCapabilities(hevcAllowed) }
    override fun onDisplaySize(width: Int, height: Int, maxFps: Int) = deliver { target.onDisplaySize(width, height, maxFps) }
    override fun onViewAreaChoices(revision: Long, uuid: String, targets: IntArray) =
        deliver { target.onViewAreaChoices(revision, uuid, targets) }
    override fun onDisplayLayout(width: Int, height: Int, viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int,
        safeX: Int, safeY: Int, safeWidth: Int, safeHeight: Int, drawOutside: Boolean,
        statusBarEdge: Int, rightHandDrive: Boolean, allowsFocus: Boolean) = deliver {
        target.onDisplayLayout(width, height, viewX, viewY, viewWidth, viewHeight,
            safeX, safeY, safeWidth, safeHeight, drawOutside, statusBarEdge, rightHandDrive, allowsFocus)
    }
    override fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean) =
        deliver { target.onIap2Start(id, deviceId, deviceName, profileId, bmwTracks) }
    override fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
        receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean, replyGeneration: Long): Boolean {
        var accepted = false
        deliver {
            accepted = target.onIap2Ingress(id, ticket, bytes, writtenSynAck, receivedAtMillis,
                eventChannel, standalone, replyGeneration)
        }
        return accepted
    }
    override fun acquireHudIap2Write(id: Long, generation: Long, ticket: Long): Long =
        if (gate.isCurrent(owner)) target.acquireHudIap2Write(id, generation, ticket) else 0L

    override fun canStartIap2Write(id: Long, generation: Long, ticket: Long): Boolean =
        gate.isCurrent(owner) && target.canStartIap2Write(id, generation, ticket)
    override fun onIap2ScreenSetupAccepted(id: Long) = deliver { target.onIap2ScreenSetupAccepted(id) }
    // Stop is already scoped by the Wi-Fi iAP2 ID. Retire the old worker even while waiting.
    override fun onIap2Stop(id: Long) = target.onIap2Stop(id)
}
