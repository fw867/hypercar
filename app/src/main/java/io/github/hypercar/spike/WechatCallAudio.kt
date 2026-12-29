package io.github.hypercar.spike

import android.content.Context
import android.media.*
import android.os.*
import android.system.Os
import android.system.OsConstants.*
import android.system.StructPollfd
import io.github.hypercar.session.AsyncLogcat as Log
import java.util.concurrent.atomic.AtomicBoolean

internal class WechatCallAudio(
    context: Context, private val uid: Int, private val offer: IWechatAudioOffer,
    private val enabled: () -> Boolean,
    private val carPlusToken: Long? = null,
) : AudioManager.AudioPlaybackCallback() {
    private val shell = PlaybackAudioContext(context)
    private val audio = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
        .apply { isAccessible = true }.newInstance(shell)
    private val playUid = AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
    private val recordUid = AudioRecordingConfiguration::class.java.getMethod("getClientUid")
    private val active = AudioPlaybackConfiguration::class.java.getMethod("isActive")
    private val device = AudioPlaybackConfiguration::class.java.getMethod("getAudioDeviceInfo")
    private val closed = AtomicBoolean()
    private val busy = AtomicBoolean()
    private var ringing = false
    @Volatile private var incoming = false

    private val clientPort by lazy {
        runCatching { AudioRecordingConfiguration::class.java.getMethod("getClientPortId") }.getOrNull()
    }
    private fun port(input: AudioRecordingConfiguration) =
        runCatching { clientPort?.invoke(input) as? Int }.getOrNull()?.takeIf { it > 0 }

    private val recordings = WechatRecordingGate()
    @Volatile private var routed: Pair<WechatRecordingGate.Recording, Long>? = null
    private val recorderWatch = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            observeRecording(configs)
        }
    }

    private fun wechatInput(input: AudioRecordingConfiguration) =
        input.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
            !input.isClientSilenced && recordUid.invoke(input) == uid

    private fun observeRecording(configs: List<AudioRecordingConfiguration>? = null) {
        if (!live()) return
        val input = runCatching { audio.activeRecordingConfigurations.singleOrNull(::wechatInput) }.getOrNull()
        val stopped = configs != null && runCatching { configs.none(::wechatInput) }.getOrDefault(false)
        recordings.observe(input?.clientAudioSessionId, input?.let(::port), stopped)?.let(::prepareCarPlus)
    }

    private fun sameRecording(recording: WechatRecordingGate.Recording): Boolean {
        if (!live() || !recordings.owns(recording)) return false
        val input = audio.activeRecordingConfigurations.singleOrNull(::wechatInput) ?: return false
        return recordings.matches(recording, input.clientAudioSessionId, port(input))
    }

    fun matchesCall(token: Long, attempt: Long): Boolean {
        val pair = routed ?: return false
        return token == carPlusToken && pair.second == attempt && audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
            offer.currentToken() == token && sameRecording(pair.first) && routed === pair
    }

    fun incoming(value: Boolean) {
        incoming = value
        if (value) prepare()
    }
    private fun trace(message: String) = Log.i("HyperCar", "WECHAT-AUDIO: $message")
    private fun live() = !closed.get() && enabled() && offer.asBinder().isBinderAlive
    private fun now() = SystemClock.elapsedRealtime()

    fun listen() {
        val handler = Handler(Looper.getMainLooper())
        if (carPlusToken != null) {
            // A voice recorder starts for incoming and outgoing calls, including video.
            // Read playback only during that recording, never on unrelated music callbacks.
            audio.registerAudioRecordingCallback(recorderWatch, handler)
            handler.post { observeRecording() }
        } else {
            audio.registerAudioPlaybackCallback(this, handler)
            trace("listening for WeChat ring")
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (carPlusToken != null) {
            recordings.close()
            runCatching { audio.unregisterAudioRecordingCallback(recorderWatch) }
        } else audio.unregisterAudioPlaybackCallback(this)
    }

    override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
        if (!live()) return
        val ring = runCatching { configs.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE &&
                playUid.invoke(it) == uid && active.invoke(it) == true
        } }.getOrDefault(false)
        val rising = ring && !ringing
        ringing = ring
        if (rising) prepare()
    }

    private fun prepare() {
        if (!live() || !busy.compareAndSet(false, true)) return
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val cleanup = PlaybackCaptureCleanup()
            try {
                val token = offer.currentToken()
                if (token > 0 && live() && audio.mode == AudioManager.MODE_NORMAL) start(token, cleanup)
            } catch (e: Exception) {
                Log.w("HyperCar", "WECHAT-AUDIO: stopped ${e.cause ?: e}", e)
            } finally {
                cleanup.close()
                busy.set(false)
                trace("released")
            }
        }, "hypercar-wechat").start()
    }

    // Scope both policies to WeChat. Explicit builders supply the shell attribution on Android 17.
    private fun endpoint(input: Boolean, cleanup: PlaybackCaptureCleanup): Any {
        check(Build.VERSION.SDK_INT >= 37 || carPlusToken != null && Build.VERSION.SDK_INT == 36)
        fun cls(name: String) = Class.forName("android.media.audiopolicy.$name")
        val rule = cls("AudioMixingRule")
        val rb = cls("AudioMixingRule\$Builder")
        val mix = cls("AudioMix")
        val mb = cls("AudioMix\$Builder")
        val policy = cls("AudioPolicy")
        val pb = cls("AudioPolicy\$Builder")
        val int = Int::class.javaPrimitiveType
        val builder = rb.getConstructor().newInstance()
        val add = rb.getMethod("addMixRule", int, Any::class.java)
        val attr = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java.getMethod("setForCallRedirection").invoke(attr)
        if (input) {
            AudioAttributes.Builder::class.java.getMethod("setCapturePreset", int)
                .invoke(attr, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            add.invoke(builder, rule.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null), attr.build())
        } else {
            val byUsage = rule.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            add.invoke(builder, byUsage, attr.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
            add.invoke(builder, byUsage, attr.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING).build())
        }
        add.invoke(builder, rule.getField("RULE_MATCH_UID").getInt(null), uid)
        val format = AudioFormat.Builder().setSampleRate(24000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val mixBuilder = mb.getConstructor(rule).newInstance(rb.getMethod("build").invoke(builder))
        mb.getMethod("setRouteFlags", int).invoke(mixBuilder, mix.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
        mb.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
        val endpoint = mb.getMethod("build").invoke(mixBuilder)
        val policies = pb.getConstructor(Context::class.java).newInstance(shell)
        pb.getMethod("addMix", mix).invoke(policies, endpoint)
        val registration = pb.getMethod("build").invoke(policies)
        check(AudioManager::class.java.getMethod("registerAudioPolicy", policy).invoke(audio, registration) == 0)
        cleanup.own { AudioManager::class.java.getMethod("unregisterAudioPolicy", policy).invoke(audio, registration) }
        // API 36 lacks the contextual AudioPolicy factory overloads.
        if (Build.VERSION.SDK_INT == 36) {
            val address = mix.getMethod("getRegistration").invoke(endpoint) as String
            check(address.isNotBlank())
            val attrs = AudioAttributes.Builder()
            val type = AudioAttributes.Builder::class.java
            val tag = type.getMethod("addTag", String::class.java)
            tag.invoke(attrs, "addr=$address")
            type.getMethod("setForCallRedirection").invoke(attrs)
            if (input) {
                attrs.setUsage(AudioAttributes::class.java.getField("USAGE_VIRTUAL_SOURCE").getInt(null))
                val track = AudioTrack.Builder().setContext(shell).setAudioAttributes(attrs.build())
                    .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM).build()
                cleanup.own { track.release() }
                track.play()
                return track
            }
            type.getMethod("setInternalCapturePreset", int).invoke(attrs, MediaRecorder.AudioSource.REMOTE_SUBMIX)
            tag.invoke(attrs, AudioRecord::class.java.getField("SUBMIX_FIXED_VOLUME").get(null))
            val recorder = AudioRecord.Builder().setContext(shell).setAudioFormat(
                AudioFormat.Builder(format).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java)
                .invoke(recorder, attrs.build())
            val record = recorder.build()
            cleanup.own { record.release() }
            record.startRecording()
            return record
        }
        return if (input) {
            val track = policy.getMethod("createAudioTrackSource", mix, AudioTrack.Builder::class.java)
                .invoke(registration, endpoint, AudioTrack.Builder().setContext(shell)) as AudioTrack
            cleanup.own { track.release() }
            track.play()
            track
        } else {
            val record = policy.getMethod("createAudioRecordSink", mix, AudioRecord.Builder::class.java)
                .invoke(registration, endpoint, AudioRecord.Builder().setContext(shell)) as AudioRecord
            cleanup.own { record.release() }
            record.startRecording()
            record
        }
    }

    private fun ready(rec: AudioRecord, tr: AudioTrack, recording: WechatRecordingGate.Recording? = null): Boolean {
        val output = audio.activePlaybackConfigurations.firstOrNull {
            it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION &&
                active.invoke(it) == true && playUid.invoke(it) == uid
        } ?: return false
        val input = audio.activeRecordingConfigurations.firstOrNull {
            it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                !it.isClientSilenced && recordUid.invoke(it) == uid
        } ?: return false
        if (recording != null && !recordings.matches(recording, input.clientAudioSessionId, port(input))) return false
        fun paired(a: AudioDeviceInfo?, b: AudioDeviceInfo?) =
            a != null && b != null && a.address.isNotEmpty() && a.address == b.address &&
                a.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX && b.type == a.type
        return paired(device.invoke(output) as? AudioDeviceInfo, rec.routedDevice) &&
            paired(input.audioDevice, tr.routedDevice)
    }

    private fun prepareCarPlus(recording: WechatRecordingGate.Recording) {
        val token = carPlusToken ?: return
        Thread({
            try {
                val gate = WechatStartGate()
                while (sameRecording(recording) && offer.currentToken() == token) {
                    val mode = audio.mode
                    if (mode == AudioManager.MODE_IN_CALL) return@Thread
                    val playing = mode == AudioManager.MODE_IN_COMMUNICATION &&
                        audio.activePlaybackConfigurations.any {
                            it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION &&
                                active.invoke(it) == true && playUid.invoke(it) == uid
                        }
                    when (gate.check(now(), recording.session, playing)) {
                        WechatStartGate.Action.STOP -> return@Thread
                        WechatStartGate.Action.WAIT -> SystemClock.sleep(60)
                        WechatStartGate.Action.OPEN -> {
                            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
                            if (!pairCarPlus(token, recording, 1000)) {
                                // The first mixes are already gone. Only an unmatched pair can retry.
                                while (now() - gate.startedAt < 6500) {
                                    if (!currentCall(token, recording)) return@Thread
                                    SystemClock.sleep(100)
                                }
                                pairCarPlus(token, recording, 2500)
                            }
                            return@Thread
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("HyperCar", "WECHAT-AUDIO: Car+ stopped ${e.javaClass.simpleName}")
            } finally {
                recordings.released(recording)?.let(::prepareCarPlus)
            }
        }, "hypercar-carplus-wechat").start()
    }

    private fun currentCall(token: Long, recording: WechatRecordingGate.Recording) =
        audio.mode == AudioManager.MODE_IN_COMMUNICATION && sameRecording(recording) && offer.currentToken() == token

    // Only worker threads take this lock. A replacement listener may already
    // exist when the retiring worker is still unregistering its UID-scoped mixes.
    private fun pairCarPlus(token: Long, recording: WechatRecordingGate.Recording, timeout: Long): Boolean =
        synchronized(carPlusPolicies) { pairWhileCurrent(token, recording, timeout) }

    private fun pairWhileCurrent(token: Long, recording: WechatRecordingGate.Recording, timeout: Long): Boolean {
        val cleanup = PlaybackCaptureCleanup()
        try {
            if (!currentCall(token, recording)) return true
            val rec = endpoint(false, cleanup) as AudioRecord
            if (!currentCall(token, recording)) return true
            val tr = endpoint(true, cleanup) as AudioTrack
            val zero = ByteArray(480)
            val pcm = ByteArray(960)
            val deadline = now() + timeout
            var checkAt = 0L
            while (recordings.owns(recording) && live() && now() < deadline) {
                if (now() >= checkAt) {
                    if (!currentCall(token, recording)) return true
                    if (ready(rec, tr, recording)) {
                        if (currentCall(token, recording)) bridge(token, rec, tr, recording)
                        return true
                    }
                    checkAt = now() + 75
                }
                check(rec.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING) >= 0)
                check(tr.write(zero, 0, zero.size, AudioTrack.WRITE_NON_BLOCKING) >= 0)
                SystemClock.sleep(9)
            }
            trace("Car+ duplex unmatched timeoutMs=$timeout")
            return false
        } finally { cleanup.close() }
    }

    private fun bridge(token: Long, rec: AudioRecord, tr: AudioTrack, recording: WechatRecordingGate.Recording? = null) {
        val pair = ParcelFileDescriptor.createSocketPair()
        pair[0].use { local ->
            val id = pair[1].use { offer.offer(token, it) }
            if (id <= 0) return
            try {
                if (recording != null) {
                    if (!currentCall(token, recording)) return
                    routed = recording to id
                    if (!offer.confirmCarPlus(token, id) || !currentCall(token, recording)) return
                }
                transfer(token, local, rec, tr, recording)
            } finally {
                if (recording != null) routed = null
                runCatching { offer.ended(token, id) }
            }
        }
    }

    private fun start(token: Long, cleanup: PlaybackCaptureCleanup) {
        val rec = endpoint(false, cleanup) as AudioRecord
        val tr = endpoint(true, cleanup) as AudioTrack
        trace("pre-registered token=$token")
        val started = now()
        var deadline = started + 8_000
        var sawInvitation = false
        val zero = ByteArray(480)
        val pcm = ByteArray(960)
        var checkAt = 0L
        var communication = false
        while (live() && now() < deadline) {
            if (now() >= checkAt) {
                if (offer.currentToken() != token) return
                if (incoming) {
                    sawInvitation = true
                    deadline = started + 90_000
                } else if (sawInvitation) {
                    // WeChat may withdraw the notification before opening the two endpoints.
                    deadline = minOf(deadline, now() + 1_500)
                }
                val mode = audio.mode
                if (mode == AudioManager.MODE_IN_COMMUNICATION) {
                    communication = true
                    if (ready(rec, tr)) {
                        if (offer.currentToken() != token || !live()) return
                        bridge(token, rec, tr)
                        return
                    }
                } else if (mode != AudioManager.MODE_NORMAL || communication) return
                checkAt = now() + 75
            }
            check(rec.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING) >= 0)
            check(tr.write(zero, 0, zero.size, AudioTrack.WRITE_NON_BLOCKING) >= 0)
            SystemClock.sleep(9)
        }
        trace("no matching duplex route")
    }

    // Existing type 100 socket protocol. Never use the cellular volume or identity path.
    private fun transfer(token: Long, socket: ParcelFileDescriptor, rec: AudioRecord, tr: AudioTrack,
                         recording: WechatRecordingGate.Recording?) {
        trace("matched WeChat duplex token=$token")
        val fd = socket.fileDescriptor
        val poll = arrayOf(StructPollfd().apply { this.fd = fd; events = POLLIN.toShort() })
        val mic = WechatMicrophoneFrames()
        val downlink = WechatDownlink()
        val tx = downlink.pcm
        val deadline = now() + 4500
        var checkAt = 0L
        var report = now() + 2000
        var down = 0
        var up = 0
        var downPeak = 0
        var upPeak = 0
        var mute = true
        fun peak(bytes: ByteArray, offset: Int, len: Int): Int {
            var p = 0
            for (i in offset until offset + len step 2)
                p = maxOf(p, kotlin.math.abs((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)))
            return p
        }
        while (live() && (recording == null || recordings.owns(recording)) && (mic.started || now() < deadline)) {
            if (now() >= checkAt) {
                if (audio.mode != AudioManager.MODE_IN_COMMUNICATION || !ready(rec, tr, recording) ||
                    offer.currentToken() != token) return
                mute = audio.isMicrophoneMute
                checkAt = now() + 80
            }
            if (Os.poll(poll, 3) > 0) {
                if (poll[0].revents.toInt() and (POLLHUP or POLLERR or POLLNVAL) != 0) break
                if (mic.buffer.hasRemaining() && Os.read(fd, mic.buffer) <= 0) break
            }
            if (recording != null && !recordings.owns(recording)) return
            mic.drain(mute) { bytes, pos, count ->
                if (recording != null && !recordings.owns(recording)) return@drain 0
                val n = tr.write(bytes, pos, count, AudioTrack.WRITE_NON_BLOCKING)
                if (n > 0) {
                    up += n
                    upPeak = maxOf(upPeak, peak(bytes, pos, n))
                }
                n
            }
            val n = rec.read(tx, 2, 960, AudioRecord.READ_NON_BLOCKING)
            check(n >= 0 && n % 2 == 0)
            if (n > 0 && mic.started) {
                if (recording != null && !recordings.owns(recording)) return
                downlink.send(n) { bytes, offset, size ->
                    if (recording != null && !recordings.owns(recording)) return@send size
                    Os.sendto(fd, bytes, offset, size, MSG_DONTWAIT or MSG_NOSIGNAL, null, 0)
                }
                down += n
                downPeak = maxOf(downPeak, peak(tx, 2, n))
            }
            if (now() >= report) {
                trace("token=$token downBytes=$down peak=$downPeak upBytes=$up peak=$upPeak")
                report = now() + 3000
            }
        }
    }

    private companion object {
        val carPlusPolicies = Any()
        const val MSG_DONTWAIT = 0x40
        const val MSG_NOSIGNAL = 0x4000
    }
}
