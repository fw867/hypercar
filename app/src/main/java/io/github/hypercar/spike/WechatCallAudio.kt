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

    fun incoming(value: Boolean) {
        incoming = value
        if (value) prepare()
    }
    private fun trace(message: String) = Log.i("HyperCar", "WECHAT-AUDIO: $message")
    private fun live() = !closed.get() && enabled() && offer.asBinder().isBinderAlive
    private fun now() = SystemClock.elapsedRealtime()

    fun listen() {
        audio.registerAudioPlaybackCallback(this, Handler(Looper.getMainLooper()))
        trace("listening for WeChat ring")
    }

    fun close() {
        closed.set(true)
        audio.unregisterAudioPlaybackCallback(this)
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
        if (Build.VERSION.SDK_INT < 37) error("WeChat redirection requires Android 17")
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

    private fun ready(rec: AudioRecord, tr: AudioTrack): Boolean {
        val output = audio.activePlaybackConfigurations.firstOrNull {
            it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION &&
                active.invoke(it) == true && playUid.invoke(it) == uid
        } ?: return false
        val input = audio.activeRecordingConfigurations.firstOrNull {
            it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                !it.isClientSilenced && recordUid.invoke(it) == uid
        } ?: return false
        fun paired(a: AudioDeviceInfo?, b: AudioDeviceInfo?) =
            a != null && b != null && a.address.isNotEmpty() && a.address == b.address &&
                a.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX && b.type == a.type
        return paired(device.invoke(output) as? AudioDeviceInfo, rec.routedDevice) &&
            paired(input.audioDevice, tr.routedDevice)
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
                        val pair = ParcelFileDescriptor.createSocketPair()
                        pair[0].use { local ->
                            val id = pair[1].use { offer.offer(token, it) }
                            if (id > 0) {
                                try { transfer(token, local, rec, tr) }
                                finally { runCatching { offer.ended(token, id) } }
                            }
                        }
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
    private fun transfer(token: Long, socket: ParcelFileDescriptor, rec: AudioRecord, tr: AudioTrack) {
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
        while (live() && (mic.started || now() < deadline)) {
            if (now() >= checkAt) {
                if (audio.mode != AudioManager.MODE_IN_COMMUNICATION || !ready(rec, tr) ||
                    offer.currentToken() != token) return
                mute = audio.isMicrophoneMute
                checkAt = now() + 80
            }
            if (Os.poll(poll, 3) > 0) {
                if (poll[0].revents.toInt() and (POLLHUP or POLLERR or POLLNVAL) != 0) break
                if (mic.buffer.hasRemaining() && Os.read(fd, mic.buffer) <= 0) break
            }
            mic.drain(mute) { bytes, pos, count ->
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
                downlink.send(n) { bytes, offset, size ->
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
        const val MSG_DONTWAIT = 0x40
        const val MSG_NOSIGNAL = 0x4000
    }
}
