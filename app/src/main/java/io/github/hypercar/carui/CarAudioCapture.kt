package io.github.hypercar.carui

import android.content.Context
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.media.AudioManager
import android.telephony.TelephonyManager
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.IPlaybackMediaRefreshAdmission
import io.github.hypercar.spike.SpikeShell
import java.io.DataInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Owned by the capture lock. A new native engine may reuse this capture session. */
internal class CarAudioCaptureRecovery {
    private var splitFailed = false

    fun preferSplit(nativeOutput: Boolean): Boolean = nativeOutput && !splitFailed

    fun onReaderExit(wanted: Boolean, wasSplit: Boolean): Boolean {
        if (!wanted || !wasSplit || splitFailed) return false
        splitFailed = true
        return true
    }

    fun onCaptureStopped(resetRecovery: Boolean) {
        if (resetRecovery) splitFailed = false
    }
}

/** Mutually exclusive MEDIA / map-app playback capture; never records a microphone. */
object CarAudioCapture {
    private class Pump(
        val generation: Long,
        val inputs: Array<ParcelFileDescriptor>,
        val owner: Binder,
        val context: Context,
        val split: Boolean,
        val timedMedia: Boolean,
        val externalSink: ((ShortArray, Int, Int, Long) -> Unit)?,
    ) {
        val live = AtomicBoolean(true)
        var navigation: NavigationPcmGate? = null
        var mediaFrames = 0
        var mediaHadSignal = false
        var callMonitor: Job? = null
        var wechatMonitor: Job? = null
        @Volatile var monitorEpoch = 0L
        @Volatile var mediaSignalRevision = 0L
    }
    private var pump: Pump? = null
    private var captureGeneration = 0L
    private var wanted = false
    private val recovery = CarAudioCaptureRecovery()
    private val captureMonitor = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var navigationCapturePath = 0

    /** 0 while unavailable, 1 for a system mix, 2 for an active map-UID capture. */
    internal fun navigationCapturePath(): Int = navigationCapturePath

    @Synchronized
    fun start(context: Context, externalSink: ((ShortArray, Int, Int, Long) -> Unit)? = null) {
        if (externalSink == null && HyperCarRepo.corsairNativeAudio()) {
            stop()
            HyperCarRepo.log("CORSAIR: native music/navigation route, projection capture disabled")
            MusicBridge.onCarAudioReady()
            return
        }
        wanted = true
        pump?.let {
            if (it.externalSink !== externalSink) {
                retireLocked(it)
                recovery.onCaptureStopped(resetRecovery = true)
                startLocked(context.applicationContext, recovery.preferSplit(externalSink == null), externalSink)
                return
            }
            // A new native engine has no previous TTS INIT, even if the shell
            // capture survived a control reconnection. Begin a fresh audio segment.
            it.navigation?.let { navigation ->
                navigation.reset()
                RustCoreBridge.nativeResetNavigationAudio()
            }
            startCallMonitorLocked(it)
            if (externalSink == null) MusicBridge.onCarAudioReady()
            return
        }
        startLocked(context.applicationContext, recovery.preferSplit(externalSink == null), externalSink)
    }

    private fun startLocked(context: Context, preferSplit: Boolean, externalSink: ((ShortArray, Int, Int, Long) -> Unit)? = null) {
        val owner = Binder()
        val uid = if (preferSplit) runCatching {
            context.packageManager.getApplicationInfo("com.autonavi.minimap", 0).uid
        }.getOrNull()?.takeIf { it >= 10000 } else null
        var split = false
        var timed = false
        var watchWechat = false
        var inputs = if (uid != null) runCatching {
            val wechat = if (android.os.Build.VERSION.SDK_INT >= 37 && HyperCarRepo.selfCallsEnabled()) runCatching {
                val wx = context.packageManager.getApplicationInfo(WechatCalls.PACKAGE, 0).uid
                SpikeShell.startWechatSplitCapture(owner, uid, wx, io.github.hypercar.session.WechatCallOffers)
            }.getOrNull() else null
            watchWechat = wechat != null
            val capture = wechat ?: runCatching { SpikeShell.startTimedAudioCapture(owner, uid) }.getOrNull()
            timed = capture != null
            capture ?: SpikeShell.startSplitAudioCapture(owner, uid)
        }.onFailure { HyperCarRepo.log("CARUI-AUDIO: UID split unavailable: ${it.message}") }.getOrNull() else null
        if (inputs != null && inputs.size == 2) split = true
        else {
            inputs?.forEach { runCatching { it.close() } }
            // No partial UID policy may coexist with the legacy all-playback sink.
            runCatching { SpikeShell.stopAudioCapture() }
            if (preferSplit) HyperCarRepo.log("CARUI-AUDIO: split unavailable; fallback to one system mix, no separate navigation capture")
            val capture = runCatching { SpikeShell.startTimedAudioCapture(owner, -1) }.getOrNull()
            timed = capture != null
            inputs = capture ?: runCatching { SpikeShell.startAudioCapture(owner) }.getOrNull()?.let { arrayOf(it) }
        }
        if (inputs == null) {
            HyperCarRepo.log("CARUI-AUDIO: capture unavailable: ${runCatching { SpikeShell.audioCaptureStatus() }.getOrDefault("shell disconnected")}")
            return
        }
        val current = Pump(++captureGeneration, inputs, owner, context, split, timed, externalSink)
        current.navigation = if (split) NavigationPcmGate(object : NavigationPcmGate.Sink {
            override fun start() = synchronized(this@CarAudioCapture) {
                if (pump === current && current.live.get()) {
                    RustCoreBridge.nativeStartNavigationAudio(48000, 2)
                    HyperCarRepo.log("CARUI-NAV-AUDIO: segment start source=map-uid")
                }
            }
            override fun pcm(samples: ShortArray) = synchronized(this@CarAudioCapture) {
                if (pump === current && current.live.get()) RustCoreBridge.nativePushNavigationAudioPcm(samples, 48000, 2)
            }
            override fun stop() = synchronized(this@CarAudioCapture) {
                if (pump === current && current.live.get()) {
                    RustCoreBridge.nativeStopNavigationAudio()
                    HyperCarRepo.log("CARUI-NAV-AUDIO: segment stop; navigation tail/unduck handled by output lifecycle")
                }
            }
        }) else null
        pump = current
        if (watchWechat && split) current.wechatMonitor = captureMonitor.launch {
            WechatCalls.popup.collect { call ->
                if (current.live.get()) runCatching {
                    SpikeShell.setWechatIncoming(owner, call?.state == io.github.hypercar.iap2.Iap2CallState.RINGING)
                }
            }
        }
        navigationCapturePath = if (split) 2 else 1
        inputs.forEachIndexed { lane, descriptor ->
            Thread({ read(current, lane, descriptor) }, if (lane == 1) "hypercar-navigation-pcm" else "hypercar-media-pcm")
                .apply { isDaemon = true; start() }
        }
        startCallMonitorLocked(current)
        HyperCarRepo.log(if (split) "CARUI-AUDIO: split active media=exclude-map-uid navigation=map-uid; PCM48k stereo, disjoint policy sinks"
            else "CARUI-AUDIO: legacy system mix active PCM48k stereo; navigation included once in MEDIA")
        if (externalSink == null) MusicBridge.onCarAudioReady()
    }

    private fun startCallMonitorLocked(current: Pump) {
        if (current.externalSink != null) return
        val epoch = ++current.monitorEpoch
        current.callMonitor?.cancel()
        current.mediaFrames = 0
        current.mediaHadSignal = false
        current.callMonitor = captureMonitor.launch {
            val transitions = launch { CarCellularCall.rawStates(current.context).collect {} }
            try { watchPostCallMedia(current, epoch) } finally { transitions.cancel() }
        }
    }

    private suspend fun watchPostCallMedia(current: Pump, epoch: Long) {
        val audio = current.context.getSystemService(AudioManager::class.java) ?: return
        val gate = PostCallMediaRecovery()
        while (current.live.get()) {
            delay(250)
            val callEpoch = CarCellularCall.epoch
            val phone = phoneState(current.context, audio)
            val playing = if (phone == PostCallMediaRecovery.Phone.IDLE) {
                if (gate.awaitingMedia) playingMusic(audio) else advancingMusic()
            } else null
            val ticket = synchronized(this) {
                if (pump !== current || !current.live.get() || current.monitorEpoch != epoch) return
                val now = SystemClock.elapsedRealtime()
                val stablePhone = if (callEpoch === CarCellularCall.epoch) phone else PostCallMediaRecovery.Phone.OTHER
                val shouldRefresh = gate.observe(now, stablePhone, playing, current.mediaFrames, current.mediaHadSignal, callEpoch)
                current.mediaFrames = 0
                current.mediaHadSignal = false
                if (shouldRefresh) PostCallMediaRecovery.Ticket(
                    PostCallMediaRecovery.Scope(epoch, callEpoch, playing, current.mediaSignalRevision), now,
                ) else null
            } ?: continue
            // The media worker rechecks this ticket at execution and before committing a replacement.
            // The callback never takes the capture lock or changes player state.
            val admission = object : IPlaybackMediaRefreshAdmission.Stub() {
                private fun currentTicket(): Boolean = current.live.get() && ticket.allows(SystemClock.elapsedRealtime(),
                    PostCallMediaRecovery.Scope(current.monitorEpoch, CarCellularCall.epoch,
                        advancingMusic(), current.mediaSignalRevision))

                override fun isCurrent(): Boolean = currentTicket() &&
                    phoneState(current.context, audio) == PostCallMediaRecovery.Phone.IDLE &&
                    playingMusic(audio) == playing && currentTicket()
            }
            if (admission.isCurrent()) {
                val queued = runCatching { SpikeShell.requestPlaybackMediaRefresh(current.owner, admission) }.getOrDefault(false)
                HyperCarRepo.log("CARUI-AUDIO: post-call silent media capture refresh queued=$queued split=${current.split}")
            }
        }
    }

    private fun phoneState(context: Context, audio: AudioManager): PostCallMediaRecovery.Phone = runCatching {
        val state = CarCellularCall.readPhoneState(context)
        val mode = audio.mode
        when {
            state == TelephonyManager.CALL_STATE_OFFHOOK && mode == AudioManager.MODE_IN_CALL -> PostCallMediaRecovery.Phone.IN_CALL
            state == TelephonyManager.CALL_STATE_IDLE && mode == AudioManager.MODE_NORMAL -> PostCallMediaRecovery.Phone.IDLE
            else -> PostCallMediaRecovery.Phone.OTHER
        }
    }.getOrDefault(PostCallMediaRecovery.Phone.OTHER)

    private fun advancingMusic(): PostCallMediaRecovery.Player? {
        val music = MusicBridge.state.value
        val anchor = music.positionAnchor ?: return null
        val now = SystemClock.elapsedRealtime()
        if (!music.available || !music.playing || music.packageName.isBlank() || anchor.speed <= 0f ||
            anchor.updatedAtMs > now || (music.durationMs > 0 && anchor.positionAt(now, music.durationMs) >= music.durationMs)) return null
        return PostCallMediaRecovery.Player(music.packageName, music.mediaDetails.sessionRevision,
            music.mediaDetails.trackRevision, music.playbackRun)
    }

    private fun playingMusic(audio: AudioManager): PostCallMediaRecovery.Player? = runCatching {
        advancingMusic()?.takeIf {
            audio.isMusicActive && !audio.isStreamMute(AudioManager.STREAM_MUSIC) &&
                audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
        }
    }.getOrNull()

    private fun read(current: Pump, lane: Int, descriptor: ParcelFileDescriptor) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        var samples = 0L
        var nonzeroSamples = 0L
        val diagnosticWindow = CapturePcmDiagnosticWindow(SystemClock.elapsedRealtime())
        val scopedMedia = lane == 0 && current.externalSink == null
        try {
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(descriptor)).use { input ->
                val bytes = ByteArray(3840)
                while (current.live.get()) {
                    val before = if (scopedMedia) HyperCarRepo.currentProjectionAudioDiagnosticScope() else null
                    // Bound an in-flight read even on devices without AudioRecord timestamps.
                    val readStarted = if (current.externalSink != null) System.nanoTime() else 0L
                    val timed = lane == 0 && current.timedMedia
                    val length = if (timed) input.readInt() else bytes.size
                    check(length in 4..bytes.size && length % 4 == 0) { "invalid capture block size=$length" }
                    val captureNanos = if (timed) input.readLong() else 0L
                    var count = 0
                    while (count < length && current.live.get()) {
                        val n = input.read(bytes, count, length - count)
                        check(n > 0) { "capture pipe closed" }
                        count += n
                    }
                    if (!current.live.get()) break
                    val pcm = ShortArray(count / 2) { i ->
                        ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
                    }
                    val after = if (scopedMedia) HyperCarRepo.currentProjectionAudioDiagnosticScope() else null
                    val receivedBootMs = SystemClock.elapsedRealtime()
                    var peak = 0
                    var squareSum = 0.0
                    var blockNonzero = 0
                    for (sample in pcm) {
                        peak = maxOf(peak, kotlin.math.abs(sample.toInt()))
                        squareSum += sample.toDouble() * sample
                        if (sample.toInt() != 0) {
                            blockNonzero++
                        }
                    }
                    samples += pcm.size
                    nonzeroSamples += blockNonzero
                    val hasSignal = blockNonzero > 0
                    synchronized(this) {
                        if (pump !== current || !current.live.get()) return
                        if (current.externalSink != null) current.externalSink.invoke(pcm, 48000, 2,
                            if (captureNanos > 0L) captureNanos else readStarted)
                        else if (lane == 1) current.navigation?.accept(pcm, SystemClock.elapsedRealtime())
                        else {
                            current.mediaFrames = (current.mediaFrames + pcm.size / 2).coerceAtMost(48_000)
                            current.mediaHadSignal = current.mediaHadSignal || hasSignal
                            if (hasSignal) current.mediaSignalRevision++
                            RustCoreBridge.nativePushAudioPcm(pcm, 48000, 2, captureNanos)
                        }
                    }
                    val window = diagnosticWindow.observe(before, after, captureNanos, receivedBootMs,
                        pcm.size, blockNonzero, peak, squareSum)
                    if (window != null) {
                        val mediaWindow = if (lane == 0) {
                            val projection = window.scope
                            " capture=${current.generation} attempt=${projection?.attempt} engine=${projection?.engine} " +
                                "source=${projection?.source} windowStartBootMs=${window.startBootMs} bootMs=$receivedBootMs " +
                                "windowSamples=${window.samples} windowNonzero=${window.nonzero} rate=48000 channels=2"
                        } else ""
                        HyperCarRepo.log("CARUI-${if (lane == 1) "NAV-AUDIO" else "AUDIO"}: samples=$samples nonzeroSamples=$nonzeroSamples peak=${window.peak} rms=${window.rms} split=${current.split} → ${if (lane == 1) "navigation PCM" else "MEDIA PCM48k stereo"}$mediaWindow")
                        if (lane == 0) HyperCarRepo.log("CARUI-AUDIO: ${runCatching { SpikeShell.audioCaptureStatus() }.getOrDefault("shell status unavailable")}")
                    }
                }
            }
        } catch (error: Exception) {
            if (current.live.get()) HyperCarRepo.log("CARUI-AUDIO: lane=$lane ended: ${error.message}")
        } finally {
            synchronized(this) {
                if (pump === current) {
                    retireLocked(current)
                    if (recovery.onReaderExit(wanted, current.split)) {
                        HyperCarRepo.log("CARUI-AUDIO: split lane lost; retire both sinks and fall back to one system mix")
                        startLocked(current.context, preferSplit = false, externalSink = current.externalSink)
                    }
                }
            }
        }
    }

    private fun retireLocked(current: Pump) {
        current.navigation?.let {
            it.close()
            RustCoreBridge.nativeResetNavigationAudio()
        }
        current.live.set(false)
        current.wechatMonitor?.cancel()
        current.callMonitor?.cancel()
        if (pump === current) {
            pump = null
            navigationCapturePath = 0
        }
        current.inputs.forEach { runCatching { it.close() } }
        runCatching { SpikeShell.stopAudioCapture() }
    }

    @Synchronized
    fun stop(resetRecovery: Boolean = true) {
        wanted = false
        pump?.let(::retireLocked)
        recovery.onCaptureStopped(resetRecovery)
        HyperCarRepo.log("CARUI-AUDIO: stopped; playback routing restored")
    }
}
