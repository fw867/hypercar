package io.github.hypercar.spike

import io.github.hypercar.session.AsyncLogcat
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray

/** Two complementary, address-tagged policy sinks. Never opens the global submix at address 0. */
internal class SplitPlaybackAudio {
    private class Session(val cleanup: PlaybackCaptureCleanup, val uid: Int, val owner: IBinder) {
        val live = AtomicBoolean(true)
        val bytes = AtomicLongArray(2)
        val nonzero = AtomicLongArray(2)
        var media: PlaybackMediaRecorder? = null
        var calls: WechatCallAudio? = null
    }
    private var session: Session? = null
    @Volatile var status = "split stopped"
        private set

    @Synchronized
    fun start(context: Context, owner: IBinder, navigationUid: Int, timedMedia: Boolean = false, wechat: WechatCallAudio? = null): Array<ParcelFileDescriptor>? {
        stop()
        val cleanup = PlaybackCaptureCleanup()
        val current = Session(cleanup, navigationUid, owner)
        return try {
            val (mediaRule, navigationRule) = playbackUidRules(navigationUid)
            val policy = PolicyInputFactory(context, wechat != null)
            val mediaInput = policy.open(mediaRule)
            val media = PlaybackMediaRecorder(mediaInput, policy.audio, replacesPolicy = true) {
                // Re-opening the old sink leaves the same remote output and its lost patch.
                policy.open(mediaRule)
            }
            current.media = media
            cleanup.own { media.close() }
            val nav = policy.open(navigationRule)
            cleanup.own { nav.close() }
            val records = listOf(mediaInput.record, nav.record)
            records.forEach { record ->
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "policy sink not recording" }
            }
            val pipes = records.map {
                ParcelFileDescriptor.createPipe().also { pipe -> pipe.forEach { fd -> cleanup.own { fd.close() } } }
            }
            val death = IBinder.DeathRecipient { end(current, "owner died") }
            cleanup.own { owner.unlinkToDeath(death, 0) }
            owner.linkToDeath(death, 0)
            check(owner.isBinderAlive && current.live.get()) { "capture owner no longer alive" }
            if (wechat != null) {
                current.calls = wechat
                cleanup.own { wechat.close() }
                wechat.listen()
            }
            session = current
            status = "split capturing 48000Hz stereo PCM16; MEDIA excludes UID=$navigationUid NAV includes UID=$navigationUid; policy LOOP_BACK"
            records.forEachIndexed { lane, record ->
                Thread({ read(current, lane, record, pipes[lane][1], timedMedia && lane == 0) },
                    if (lane == 0) "hypercar-media-policy" else "hypercar-nav-policy")
                    .apply { isDaemon = true; start() }
            }
            pipes.map { it[0] }.toTypedArray()
        } catch (error: Exception) {
            current.live.set(false)
            cleanup.close()
            if (session === current) session = null
            status = "split capture failed: ${error.cause?.message ?: error.message}; policy and both lanes released"
            AsyncLogcat.w("HyperCar", "CARUI-AUDIO: $status")
            null
        }
    }

    private class PolicyInputFactory(context: Context, private val redirect: Boolean) {
        private val shell = PlaybackAudioContext(context)
        val audio: AudioManager = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(shell)
        private val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        private val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        private val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        private val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        private val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        private val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        private val matchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null)
        private val loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
        private val format = AudioFormat.Builder().setSampleRate(48000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        private val contextualSink = try {
            policyClass.getMethod("createAudioRecordSink", mixClass, AudioRecord.Builder::class.java)
        } catch (_: NoSuchMethodException) { null }

        fun open(rule: PlaybackUidRule): PlaybackCaptureInput<AudioRecord> {
            val cleanup = PlaybackCaptureCleanup()
            try {
                val rb = ruleBuilderClass.getConstructor().newInstance()
                val ruleMethod = if (rule.exclude) "excludeMixRule" else "addMixRule"
                ruleBuilderClass.getMethod(ruleMethod, Int::class.javaPrimitiveType, Any::class.java)
                    .invoke(rb, matchUid, rule.uid)
                if (redirect && rule.exclude) {
                    val exclude = ruleBuilderClass.getMethod("excludeMixRule", Int::class.javaPrimitiveType, Any::class.java)
                    val byUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
                    val virtual = android.media.AudioAttributes::class.java.getField("USAGE_VIRTUAL_SOURCE").getInt(null)
                    for (usage in intArrayOf(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION,
                        android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, virtual)) {
                        val attr = android.media.AudioAttributes.Builder().setUsage(usage).build()
                        check(attr.usage == usage)
                        exclude.invoke(rb, byUsage, attr)
                    }
                }
                val mb = mixBuilderClass.getConstructor(ruleClass).newInstance(ruleBuilderClass.getMethod("build").invoke(rb))
                mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, loopBack)
                mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mb, format)
                val mix = checkNotNull(mixBuilderClass.getMethod("build").invoke(mb))
                val builder = policyBuilderClass.getConstructor(Context::class.java).newInstance(shell)
                policyBuilderClass.getMethod("addMix", mixClass).invoke(builder, mix)
                val policy = policyBuilderClass.getMethod("build").invoke(builder)
                // Register each lane separately so replacing MEDIA leaves the NAV output and sink intact.
                cleanup.own { AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(audio, policy) }
                val registered = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass).invoke(audio, policy) as Int
                check(registered == 0) { "registerAudioPolicy=$registered" }
                val sink = if (contextualSink != null) {
                    val recordBuilder = AudioRecord.Builder()
                    AudioRecord.Builder::class.java.getMethod("setContext", Context::class.java).invoke(recordBuilder, shell)
                    contextualSink.invoke(policy, mix, recordBuilder)
                } else policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix)
                val record = sink as? AudioRecord ?: error("policy sink unavailable")
                cleanup.own { record.release() }
                cleanup.own { record.stop() }
                check(record.state == AudioRecord.STATE_INITIALIZED) { "policy sink not initialized" }
                check(record.sampleRate == 48000 && record.channelCount == 2) { "policy sink format mismatch" }
                return PlaybackCaptureInput(record, cleanup::close)
            } catch (error: Exception) {
                cleanup.close()
                throw error
            }
        }
    }

    private fun read(current: Session, lane: Int, record: AudioRecord, output: ParcelFileDescriptor, timed: Boolean) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                var activeRecord = record
                val mediaReader = current.media.takeIf { lane == 0 }
                var clock = if (timed) PlaybackPcmClock(activeRecord, stream) else null
                val buffer = ByteArray(3840)
                var lastLog = SystemClock.elapsedRealtime()
                while (current.live.get()) {
                    val count = mediaReader?.read(buffer)
                        ?: activeRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (!current.live.get()) break
                    if (mediaReader != null) {
                        val media = mediaReader.current() ?: break
                        if (media !== activeRecord) {
                            activeRecord = media
                            clock = if (timed) PlaybackPcmClock(media, stream) else null
                        }
                    }
                    check(count > 0) { "policy read=$count" }
                    var nonzero = 0L
                    for (i in 0 until count - 1 step 2) if (buffer[i] != 0.toByte() || buffer[i + 1] != 0.toByte()) nonzero++
                    current.bytes.addAndGet(lane, count.toLong())
                    current.nonzero.addAndGet(lane, nonzero)
                    if (clock != null) clock.write(buffer, count) else stream.write(buffer, 0, count)
                    val now = SystemClock.elapsedRealtime()
                    if (lane == 0 && now - lastLog >= 5000) {
                        val detail = "split UID=${current.uid} MEDIA bytes=${current.bytes.get(0)} nonzero=${current.nonzero.get(0)} NAV bytes=${current.bytes.get(1)} nonzero=${current.nonzero.get(1)}; cumulative, no content"
                        synchronized(this) { if (session === current) status = detail }
                        AsyncLogcat.i("HyperCar", "CARUI-AUDIO: $detail")
                        lastLog = now
                    }
                }
            }
        } catch (error: Exception) {
            if (current.live.get()) end(current, "${if (lane == 0) "MEDIA" else "NAV"} reader failed: ${error.cause?.message ?: error.message}")
        }
    }

    @Synchronized private fun end(current: Session, reason: String) {
        if (!current.live.getAndSet(false)) return
        current.cleanup.close()
        if (session === current) {
            session = null
            status = "split stopped: $reason; both lanes and policy released"
            AsyncLogcat.i("HyperCar", "CARUI-AUDIO: $status")
        }
    }

    @Synchronized fun setWechatIncoming(owner: IBinder, incoming: Boolean) {
        session?.takeIf { it.live.get() && it.owner == owner }?.calls?.incoming(incoming)
    }

    @Synchronized fun hasActiveCapture(): Boolean = session != null

    @Synchronized fun requestMediaRefresh(owner: IBinder, admission: IPlaybackMediaRefreshAdmission): Boolean =
        session?.takeIf { it.owner == owner && it.live.get() }?.media?.requestRefresh(admission) == true

    @Synchronized fun stop() {
        session?.let { end(it, "requested") }
    }
}
