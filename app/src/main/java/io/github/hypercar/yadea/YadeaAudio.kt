package io.github.hypercar.yadea

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.annotation.StringRes
import io.github.hypercar.R
import io.github.hypercar.core.StatusStrings
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import io.github.hypercar.session.AsyncLogcat as Log
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.withTimeoutOrNull

/** Keep app-owned route labels separate from the exact device name reported by Android. */
internal data class YadeaRouteText(@StringRes val resource: Int, val arguments: List<Any>) {
    constructor(@StringRes resource: Int, vararg arguments: Any) : this(resource, arguments.toList())

    fun resolve(context: Context): String = resolve(StatusStrings(context::getString))

    fun resolve(strings: StatusStrings): String {
        val resolved = arguments.map { if (it is YadeaRouteText) it.resolve(strings) else it }
        return strings.getString(resource, *resolved.toTypedArray())
    }
}

internal class YadeaAudio(
    context: Context,
    private val headset: M2ProHeadset? = null,
    onRoute: (YadeaRouteText) -> Unit,
) : Closeable {
    private val app = context.applicationContext
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    // Serialize headset callbacks, writes and flushes without waiting for the UI thread.
    private val thread = headset?.let { HandlerThread("M2ProHeadset").apply { start() } }
    private val handler = Handler(thread?.looper ?: Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var recheckAt = Long.MAX_VALUE
    private var bindRetryAt = 0L
    private val routeStatus = MutableStateFlow<YadeaRouteText?>(null)
    private val routeRequest = AtomicReference(RouteRequest(null, 0))

    private val media = Lane(AudioAttributes.CONTENT_TYPE_MUSIC)
    private val speech = Lane(AudioAttributes.CONTENT_TYPE_SPEECH)
    private val routingListener = AudioRouting.OnRoutingChangedListener { output ->
        if (headset == null) wake.trySend(Unit)
        else if (media.checkRoute(output) || speech.checkRoute(output)) refreshDevices()
    }
    private fun deviceCallback(watch: M2ProHeadset.DeviceWatch?) = object : AudioDeviceCallback() {
        // The first added list is the registration snapshot, not a reconnect.
        private var initial = true
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (headset != null && watch != null) {
                if (closed.get() || !headset.watching(watch)) return
                addedDevices.forEach { if (it.isSink) headset.added(it.id, watch, initial) }
                initial = false
            }
            refreshDevices()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (headset != null && watch != null) {
                if (closed.get() || removedDevices.none { it.isSink && headset.removed(it.id, watch) }) return
                initial = false
                // Flush a real route loss immediately, even with no more PCM queued.
                media.checkCurrentRoute()
                speech.checkCurrentRoute()
            }
            refreshDevices()
        }
    }

    init {
        if (headset == null) scope.launch(Dispatchers.Main) {
            routeStatus.filterNotNull().collect { if (!closed.get()) onRoute(it) }
        }
        val dispatcher = if (thread == null) Dispatchers.IO else handler.asCoroutineDispatcher()
        scope.launch(dispatcher) { play() }.invokeOnCompletion { thread?.quitSafely() }
    }

    fun configure(tts: Boolean, rate: Int, channels: Int) {
        lane(tts).configure(Format(rate, channels).takeIf { it.valid })
        wake.trySend(Unit)
    }

    /** Rust hands off a fresh PCM16 little-endian array on each JNI callback. */
    fun offer(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) {
        // A blocked lane drops PCM. Let fresh packets trigger a bounded route recheck
        // even if Android never reports that the native player changed devices.
        if (lane(tts).offer(rate, channels, pcm) || headset != null && SystemClock.elapsedRealtime() >= recheckAt)
            wake.trySend(Unit)
    }

    fun stop(tts: Boolean) {
        lane(tts).finish()
        wake.trySend(Unit)
    }

    fun setPreferredDevice(deviceId: Int?) {
        if (closed.get()) return
        routeRequest.updateAndGet { RouteRequest(deviceId, it.revision + 1) }
        wake.trySend(Unit)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        media.configure(null)
        speech.configure(null)
        wake.close()
        scope.cancel()
    }

    private fun lane(tts: Boolean) = if (tts) speech else media

    private fun refreshDevices() {
        routeRequest.updateAndGet { it.copy(revision = it.revision + 1) }
        wake.trySend(Unit)
    }

    private fun applyHeadset(binding: M2ProHeadset.Binding) {
        media.bind(binding)
        speech.bind(binding)
    }

    private var nextHeadsetAudioCheck = 0L
    private var headsetAudioRead: Job? = null

    // Piggyback on existing route checks. Never poll while idle or block playback on Binder.
    private fun sampleHeadsetAudio(policy: M2ProHeadset, binding: M2ProHeadset.Binding) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextHeadsetAudioCheck || headsetAudioRead?.isActive == true) return
        nextHeadsetAudioCheck = now + 5_000L
        headsetAudioRead = scope.launch {
            val stream = AudioManager.STREAM_MUSIC
            val state = M2ProHeadset.SystemAudio(
                runCatching { manager.getStreamVolume(stream) }.getOrNull(),
                runCatching { manager.getStreamMaxVolume(stream) }.getOrNull(),
                runCatching { manager.isStreamMute(stream) }.getOrNull(),
                runCatching { manager.isMusicActive }.getOrNull(),
                runCatching { manager.mode }.getOrNull(),
            )
            if (!isActive) return@launch
            handler.post {
                if (!closed.get()) policy.reportSystem(binding, SystemClock.elapsedRealtime() - now, state)
            }
        }
    }

    private val proof = HeadsetProof()
    private var proofService: android.os.IBinder? = null
    private var proofDeadline = Long.MAX_VALUE

    private fun divertedCounts(revision: Int, schedule: (Runnable) -> Unit): HeadsetProof.Sample {
        val now = SystemClock.elapsedRealtime()
        val service = if (ShizukuTools.isReady) SpikeShell.userServiceBinder else null
        if (service !== proofService) {
            proofService = service
            proof.invalidate()
        }
        if (service == null) {
            if (!ShizukuTools.isReady) return HeadsetProof.Sample(null)
            if (now >= bindRetryAt) {
                bindRetryAt = now + 10_000L
                scope.launch {
                    runCatching { SpikeShell.connect(app) { !closed.get() && ShizukuTools.isReady } }
                    if (!closed.get() && SpikeShell.isConnected()) refreshDevices()
                }
            }
            return HeadsetProof.Sample(null)
        }
        return proof.sample(revision, now) { request ->
            schedule(Runnable { submitProof(request, service) })
        }.also { proofDeadline = it.deadline }
    }

    private fun submitProof(request: HeadsetProof.Request, service: android.os.IBinder) {
        if (closed.get()) return
        if (headset?.isCorsair == true) {
            if (!ShizukuTools.isReady || SpikeShell.userServiceBinder !== service) request.retired = true
            if (!proof.admit(request, routeRequest.get().revision, SystemClock.elapsedRealtime())) {
                recheckAt = 0
                wake.trySend(Unit)
                return
            }
        }
        // A sibling on IO, never a child awaited by the playback loop or its cleanup.
        scope.launch {
            val counts = runCatching { SpikeShell.divertedPlaybackCounts(strict = headset?.isCorsair == true) }.getOrNull()
            if (!isActive) return@launch
            handler.post {
                if (closed.get()) return@post
                val current = routeRequest.get().revision
                val valid = ShizukuTools.isReady && SpikeShell.userServiceBinder === service
                val accepted = proof.complete(request, current, SystemClock.elapsedRealtime(), counts.takeIf { valid })
                if (accepted || request.retired || current != request.revision) {
                    recheckAt = 0
                    wake.trySend(Unit)
                }
            }
        }
    }

    private suspend fun play() {
        var devices = emptyArray<AudioDeviceInfo>()
        var lastRevision: Int? = null
        val playback = if (headset == null) null else object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = refreshDevices()
        }
        val modeListener = if (headset?.isCorsair == true) AudioManager.OnModeChangedListener {
            if (!closed.get()) refreshDevices()
        } else null
        var noisy: BroadcastReceiver? = null
        var devicesListener: AudioDeviceCallback? = null
        fun observeDevices(watch: M2ProHeadset.DeviceWatch?) {
            val next = deviceCallback(watch)
            manager.registerAudioDeviceCallback(next, handler)
            devicesListener?.let { runCatching { manager.unregisterAudioDeviceCallback(it) } }
            devicesListener = next
        }
        fun monitor(policy: M2ProHeadset, binding: M2ProHeadset.Binding) {
            val next = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY || closed.get()) return
                    if (!policy.disconnecting(binding)) return
                    applyHeadset(policy.bind(M2ProHeadset.Routes()))
                    refreshDevices()
                }
            }
            ContextCompat.registerReceiver(app, next, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                null, handler, ContextCompat.RECEIVER_NOT_EXPORTED)
            noisy?.let { runCatching { app.unregisterReceiver(it) } }
            noisy = next
        }
        try {
            if (playback != null && headset != null) {
                val monitored = runCatching {
                    manager.registerAudioPlaybackCallback(playback, handler)
                    if (modeListener != null) manager.addOnModeChangedListener({ handler.post(it) }, modeListener)
                }.onFailure { Log.w(TAG, "Unable to monitor headset playback", it) }.isSuccess
                if (!monitored) {
                    applyHeadset(headset.bind(M2ProHeadset.Routes()))
                    return
                }
            } else {
                runCatching { observeDevices(null) }.onFailure { Log.w(TAG, "Unable to monitor audio outputs", it) }
            }
            var routes: M2ProHeadset.Routes? = null
            while (scope.isActive && !closed.get()) {
                val (requested, revision) = routeRequest.get()
                // During local replay, also catch a native route change whose playback
                // callback was missed. No timer or device polling while the worker is idle.
                if (lastRevision != revision || (headset != null && SystemClock.elapsedRealtime() >= recheckAt)) {
                    val snapshot = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
                    devices = snapshot ?: emptyArray()
                    val policy = headset
                    if (policy != null) {
                        recheckAt = Long.MAX_VALUE
                        proofDeadline = Long.MAX_VALUE
                        var afterRelease: Runnable? = null
                        val next = if (snapshot == null) M2ProHeadset.Routes() else runCatching {
                            policy.routes(manager, devices) {
                                divertedCounts(revision) { submit ->
                                    if (policy.isCorsair) afterRelease = submit else submit.run()
                                }
                            }
                        }.getOrElse {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            Log.w(TAG, "Headset route unavailable", it)
                            M2ProHeadset.Routes()
                        }
                        if (policy.isCorsair) {
                            if (!closed.get() && routeRequest.get().revision == revision) {
                                if (next.holdMedia) media.suspendReplay()
                                if (next.holdTts) speech.suspendReplay()
                            }
                            // Let queued playback changes invalidate the reservation before doing IPC.
                            afterRelease?.let { handler.post(it) }
                        }
                        if (closed.get() || routeRequest.get().revision != revision) continue
                        val old = policy.binding
                        val binding = policy.bind(next)
                        if (binding !== old) {
                            applyHeadset(binding)
                            runCatching {
                                monitor(policy, binding)
                                if (old?.watch !== binding.watch) {
                                    observeDevices(binding.watch)
                                    // Cover device changes between the snapshot and registration.
                                    refreshDevices()
                                }
                            }.onFailure {
                                Log.w(TAG, "Unable to monitor headset disconnects", it)
                                applyHeadset(policy.bind(M2ProHeadset.Routes()))
                                return
                            }
                        }
                        if (routes != next || binding !== old) policy.report(next)
                        sampleHeadsetAudio(policy, binding)
                        routes = next
                        recheckAt = minOf(proofDeadline, SystemClock.elapsedRealtime() + HeadsetProof.REFRESH_MS)
                    }
                    lastRevision = revision
                }
                val now = SystemClock.elapsedRealtime()
                val mediaId = routes?.media ?: requested
                val speechId = routes?.tts ?: requested
                val target = devices.firstOrNull { it.id == mediaId }
                val speechTarget = if (speechId == mediaId) target else devices.firstOrNull { it.id == speechId }
                if (now >= proofDeadline) continue
                val mediaDelay = if (routes?.holdMedia == true) Long.MAX_VALUE else media.pump(mediaId, target, revision, now)
                val speechDelay = if (routes?.holdTts == true) Long.MAX_VALUE else speech.pump(speechId, speechTarget, revision, now)
                if (headset == null) reportRoute(requested, target)

                val delay = minOf(mediaDelay, speechDelay,
                    if (proofDeadline == Long.MAX_VALUE) Long.MAX_VALUE else proofDeadline - now)
                if (delay == Long.MAX_VALUE) {
                    if (wake.receiveCatching().isClosed) break
                } else {
                    withTimeoutOrNull(delay) { wake.receiveCatching() }
                }
            }
        } finally {
            media.releaseTrack()
            speech.releaseTrack()
            noisy?.let { runCatching { app.unregisterReceiver(it) } }
            if (playback != null) runCatching { manager.unregisterAudioPlaybackCallback(playback) }
            if (modeListener != null) runCatching { manager.removeOnModeChangedListener(modeListener) }
            devicesListener?.let { runCatching { manager.unregisterAudioDeviceCallback(it) } }
        }
    }

    private fun reportRoute(requested: Int?, target: AudioDeviceInfo?) {
        val mediaRoute = media.describeRoute(requested, target)
        val speechRoute = speech.describeRoute(requested, target)
        routeStatus.value = when {
            mediaRoute != null && speechRoute != null && mediaRoute != speechRoute ->
                YadeaRouteText(R.string.status_audio_lanes, mediaRoute, speechRoute)
            else -> mediaRoute ?: speechRoute ?: when {
                requested == null -> YadeaRouteText(R.string.status_audio_wait, YadeaRouteText(R.string.status_audio_default))
                target == null -> YadeaRouteText(R.string.status_audio_pref, requested)
                else -> YadeaRouteText(R.string.status_audio_wait, target.label())
            }
        }
    }

    private data class RouteRequest(val deviceId: Int?, val revision: Int)

    private data class Format(val rate: Int, val channels: Int) {
        val valid get() = rate in 4_000..192_000 && channels in 1..2
        val frameBytes get() = channels * 2
        val queueBytes get() = (rate * QUEUE_MS / 1_000) * frameBytes
    }

    private class Input(val format: Format) {
        val packets = ArrayDeque<ByteArray>()
        var bytes = 0
        @Volatile var finishAt = Long.MAX_VALUE

        fun clearQueue() {
            packets.clear()
            bytes = 0
        }
    }

    private inner class Lane(private val contentType: Int) {
        // The lock covers only ingress state. Android audio calls run on the playback coroutine.
        private val lock = ReentrantLock()
        @Volatile private var input: Input? = null
        @Volatile private var binding: M2ProHeadset.Binding? = null
        private val isSpeech = contentType == AudioAttributes.CONTENT_TYPE_SPEECH
        private val levels = headset?.let { M2ProHeadsetLevels() }

        fun bind(next: M2ProHeadset.Binding) {
            val destination = next.lane(isSpeech)
            lock.withLock {
                val previous = binding
                binding = next
                // Keep the first packet while the initial device lookup is running.
                if (destination != null && (previous == null || destination === previous.lane(isSpeech))) return
                input?.clearQueue()
                input = null
            }
            releaseTrack()
            playing = null
            confirmedHeadset = null
        }

        private var playing: Input? = null
        private var track: AudioTrack? = null
        private var pending: ByteBuffer? = null
        private var appliedRevision: Int? = null
        private var routeAccepted = false
        private var confirmedHeadset: Boolean? = null
        private var writtenFrames = 0
        private var lastWriteAt = 0L
        private var retryAt = 0L

        fun configure(format: Format?) = lock.withLock {
            input?.clearQueue()
            input = if (!closed.get() && format != null) Input(format) else null
        }

        fun offer(rate: Int, channels: Int, pcm: ByteArray): Boolean {
            val before = binding
            if (before != null && before.lane(isSpeech) == null) return false
            if (closed.get() || !lock.tryLock()) return false
            try {
                if (closed.get()) return false
                if (before?.lane(isSpeech) !== binding?.lane(isSpeech)) return false
                val current = input
                if (headset != null && (current == null || current.finishAt != Long.MAX_VALUE) &&
                    pcm.all { it == 0.toByte() }) return false
                val stream = if (current != null && current.finishAt == Long.MAX_VALUE &&
                    current.format.rate == rate && current.format.channels == channels
                ) {
                    current
                } else {
                    val format = Format(rate, channels)
                    if (!format.valid) return false
                    Input(format)
                }
                val format = stream.format
                if (pcm.isEmpty() || pcm.size > format.queueBytes || pcm.size % format.frameBytes != 0) return false

                while (stream.bytes + pcm.size > format.queueBytes || stream.packets.size >= MAX_PACKETS) {
                    stream.bytes -= stream.packets.removeFirst().size
                }
                stream.packets.addLast(pcm)
                stream.bytes += pcm.size
                if (stream !== current) {
                    current?.clearQueue()
                    input = stream
                }
                return true
            } finally {
                lock.unlock()
            }
        }

        fun finish() = lock.withLock {
            val stream = input
            if (stream != null && stream.finishAt == Long.MAX_VALUE) {
                stream.finishAt = SystemClock.elapsedRealtime() + DRAIN_MS
            }
        }

        private fun discardPlaying() {
            lock.withLock {
                // Ingress may already have replaced this stream after a format change or stop.
                if (playing === input) {
                    input?.clearQueue()
                    input = null
                }
            }
            releaseTrack()
            playing = null
        }

        fun suspendReplay() {
            // The initial silent frame itself causes a playback callback. Keep that probe alive.
            if (writtenFrames > 1) discardPlaying()
        }

        fun checkCurrentRoute() { track?.let { checkRoute(it) } }

        fun checkRoute(output: AudioRouting): Boolean {
            if (output !== track || headset == null) return false
            if (writtenFrames <= 1) return true
            val requested = binding?.lane(isSpeech)?.id
            val actual = runCatching { headset.actualOutput(output) }.getOrNull()
            if (requested == null || !headset.canWrite(requested, routeAccepted, actual)) discardPlaying()
            return true
        }

        fun pump(requested: Int?, target: AudioDeviceInfo?, revision: Int, now: Long): Long {
            if (headset != null && (target == null || binding?.lane(isSpeech)?.id != target.id)) {
                discardPlaying()
                return Long.MAX_VALUE
            }
            val stream = input
            if (playing !== stream) {
                releaseTrack()
                playing = stream
                retryAt = 0L
            }
            if (stream == null) return Long.MAX_VALUE
            if (now >= stream.finishAt) {
                lock.withLock { stream.clearQueue() }
                releaseTrack()
                return Long.MAX_VALUE
            }
            if (now < retryAt) return minOf(retryAt, stream.finishAt) - now

            try {
                repeat(MAX_WRITES_PER_PASS) {
                    if (closed.get() || input !== stream) return Long.MAX_VALUE
                    val chunk = pending ?: lock.withLock {
                        stream.packets.removeFirstOrNull()?.also { stream.bytes -= it.size }
                    }?.let {
                        levels?.dequeued(it, now, stream.format.rate, stream.format.channels)
                        ByteBuffer.wrap(it).also { buffer -> pending = buffer }
                    }
                    if (chunk == null) {
                        val output = track ?: return Long.MAX_VALUE
                        if (headset != null) {
                            checkRoute(output)
                            if (track == null) return Long.MAX_VALUE
                        }
                        applyRoute(output, requested, target, revision)
                        val drained = stream.finishAt != Long.MAX_VALUE &&
                            output.playbackHeadPosition - writtenFrames >= 0
                        if (drained || now - lastWriteAt >= IDLE_RELEASE_MS) {
                            releaseTrack()
                            return Long.MAX_VALUE
                        }
                        return minOf(ROUTE_POLL_MS, stream.finishAt - now)
                    }

                    val output = track ?: createTrack(stream.format, contentType).also {
                        track = it
                        applyRoute(it, requested, target, revision)
                        it.play()
                        if (headset != null) {
                            // Start with one silent frame. A preferred device is only a request.
                            val silence = ByteArray(stream.format.frameBytes)
                            check(it.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING) == silence.size)
                            writtenFrames++
                            lastWriteAt = now
                            // Recheck native routes after starting our track, before any real PCM.
                            refreshDevices()
                            return WRITE_RETRY_MS
                        }
                        lastWriteAt = now
                    }
                    applyRoute(output, requested, target, revision)
                    if (closed.get() || input !== stream) return Long.MAX_VALUE
                    val routeType = if (headset != null) {
                        if (revision != routeRequest.get().revision) return WRITE_RETRY_MS
                        val routed = headset.actualOutput(output)
                        if (headset.awaitingRoute(routeAccepted, routed?.id, writtenFrames > 1, now - lastWriteAt)) return WRITE_RETRY_MS
                        val confirmed = headset.canWrite(checkNotNull(requested), routeAccepted, routed)
                        if (confirmedHeadset != confirmed) {
                            confirmedHeadset = confirmed
                            headset.reportTrack(contentType == AudioAttributes.CONTENT_TYPE_SPEECH, confirmed)
                        }
                        if (!confirmed) {
                            releaseTrack()
                            lock.withLock { stream.clearQueue() }
                            retryAt = now + ERROR_RETRY_MS
                            return ERROR_RETRY_MS
                        }
                        routed?.type
                    } else null
                    if (headset?.isCorsair == true && (closed.get() || input !== stream ||
                            revision != routeRequest.get().revision || SystemClock.elapsedRealtime() >= proofDeadline)) return WRITE_RETRY_MS
                    val count = output.write(chunk, chunk.remaining(), AudioTrack.WRITE_NON_BLOCKING)
                    check(count >= 0) { "AudioTrack.write=$count" }
                    levels?.let { meter ->
                        meter.written(chunk, count)
                        meter.sample(now)?.let { window ->
                            val playback = runCatching {
                                M2ProHeadset.Playback(output.playbackHeadPosition.toUInt().toLong(),
                                    writtenFrames.toUInt().toLong() + count / stream.format.frameBytes,
                                    output.bufferSizeInFrames, output.bufferCapacityInFrames, output.underrunCount)
                            }.getOrNull()
                            headset?.reportLevels(isSpeech, routeType, runCatching { output.playState }.getOrNull(), window, playback)
                        }
                    }
                    if (count == 0) {
                        check(now - lastWriteAt < IDLE_RELEASE_MS) { "AudioTrack stopped accepting PCM" }
                        return WRITE_RETRY_MS
                    }
                    writtenFrames += count / stream.format.frameBytes
                    lastWriteAt = now
                    if (!chunk.hasRemaining()) pending = null
                }
                return WRITE_RETRY_MS
            } catch (error: RuntimeException) {
                Log.w(TAG, "Unable to play Yadea PCM", error)
                releaseTrack()
                retryAt = now + ERROR_RETRY_MS
                return minOf(retryAt, stream.finishAt) - now
            }
        }

        private fun applyRoute(output: AudioTrack, requested: Int?, target: AudioDeviceInfo?, revision: Int) {
            if (appliedRevision == revision) return
            // A new headset always gets a fresh track. Re-applying the preference on
            // every playback callback can generate yet another routing callback.
            if (headset != null && appliedRevision != null) return
            appliedRevision = revision
            routeAccepted = runCatching { output.setPreferredDevice(target) }.getOrDefault(false)
            if (headset == null && requested != null && target != null && !routeAccepted) {
                runCatching { output.setPreferredDevice(null) }
            }
        }

        fun describeRoute(requested: Int?, target: AudioDeviceInfo?): YadeaRouteText? {
            val output = track ?: return null
            val actual = runCatching { output.routedDevice }.getOrNull()
            val failure = when {
                requested != null && target == null -> YadeaRouteText(R.string.status_audio_pref, requested)
                !routeAccepted -> YadeaRouteText(R.string.status_audio_request, target?.label() ?: YadeaRouteText(R.string.status_audio_default))
                actual == null -> return YadeaRouteText(R.string.status_audio_confirm, target?.label() ?: YadeaRouteText(R.string.status_audio_default))
                target != null && actual.id != target.id -> YadeaRouteText(R.string.status_audio_other, target.label())
                else -> return actual.label()
            }
            return if (actual == null) failure else YadeaRouteText(R.string.status_audio_actual, failure, actual.label())
        }

        fun releaseTrack() {
            levels?.reset()
            val output = track
            track = null
            pending = null
            appliedRevision = null
            writtenFrames = 0
            if (output != null) {
                if (headset != null) runCatching { output.setVolume(0f) }
                runCatching { output.removeOnRoutingChangedListener(routingListener) }
                runCatching { output.pause() }
                runCatching { output.flush() }
                runCatching { output.release() }
            }
        }
    }

    private fun createTrack(format: Format, contentType: Int): AudioTrack {
        val mask = if (format.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(format.rate, mask, encoding)
        check(minimum > 0) { "Unsupported PCM format $format" }
        val bufferFrames = maxOf(
            (minimum + format.frameBytes - 1) / format.frameBytes,
            format.rate * TRACK_BUFFER_MS / 1_000,
        )
        val output = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .apply {
                    if (headset == null) setContentType(contentType)
                    else {
                        setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    }
                }.build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(format.rate).setChannelMask(mask)
                .setEncoding(encoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferFrames * format.frameBytes)
            .build()
        try {
            check(output.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
            output.setStartThresholdInFrames(1)
            output.addOnRoutingChangedListener(routingListener, handler)
            return output
        } catch (error: RuntimeException) {
            runCatching { output.release() }
            throw error
        }
    }

    private fun AudioDeviceInfo.label(): YadeaRouteText = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> YadeaRouteText(R.string.status_speaker)
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> YadeaRouteText(R.string.status_earpiece)
        else -> productName.toString().trim().takeIf { it.isNotEmpty() }
            ?.let { YadeaRouteText(R.string.status_audio_device_name, it) } ?: YadeaRouteText(R.string.status_audio_out, id)
    }

    private companion object {
        const val TAG = "YadeaAudio"
        const val TRACK_BUFFER_MS = 60
        const val QUEUE_MS = 250
        const val MAX_PACKETS = 64
        const val MAX_WRITES_PER_PASS = 8
        const val WRITE_RETRY_MS = 10L
        const val ROUTE_POLL_MS = 80L
        const val DRAIN_MS = 600L
        const val IDLE_RELEASE_MS = 1_000L
        const val ERROR_RETRY_MS = 500L
    }
}
