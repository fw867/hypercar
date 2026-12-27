package io.github.hypercar.autowake

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE as DEVICE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK as PLAYBACK
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE as MIC
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal object ProjectionForegroundPolicy {
    fun acknowledgeStart(alreadyForeground: Boolean, stopCommand: Boolean, promote: (Int) -> Boolean): Boolean =
        alreadyForeground || stopCommand || promote(DEVICE)

    fun types(microphone: Boolean, playback: Boolean): List<Int> = buildList {
        if (microphone && playback) add(DEVICE or MIC or PLAYBACK)
        if (playback) add(DEVICE or PLAYBACK)
        if (microphone) add(DEVICE or MIC)
        add(DEVICE)
    }
}

internal object ProjectionHeartbeat {
    data class Clock(val elapsedMs: Long, val uptimeMs: Long)
    data class Gap(val elapsedMs: Long, val uptimeMs: Long) {
        val suspendMs get() = (elapsedMs - uptimeMs).coerceAtLeast(0)
    }

    fun gap(before: Clock, now: Clock): Gap? =
        Gap(now.elapsedMs - before.elapsedMs, now.uptimeMs - before.uptimeMs).takeIf { it.elapsedMs >= 1_200L }

    class Session(
        val engine: Long,
        private val logEpoch: () -> Long?,
        private val enqueue: (String, Long) -> Unit,
        private val onObserved: (Session, String, Long, Long) -> Unit = { _, _, _, _ -> },
        private val clock: () -> Clock = { Clock(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis()) },
    ) {
        val main = Monitor("main")
        val worker = Monitor("worker")
        val diagnostics = ProjectionDiagnostics()

        // Capture the tail before cancelling the jobs. A blocked dispatcher may only
        // run its finally block after another projection has already started.
        fun finish() {
            main.sample(ending = true)
            worker.sample(ending = true)
        }

        inner class Monitor(private val scheduler: String) {
            private var previousEpoch = logEpoch()
            private var previous = clock()
            private var finished = false

            suspend fun watch(current: () -> Boolean) {
                try {
                    while (true) {
                        delay(500)
                        if (!current()) return
                        sample(ending = false)
                    }
                } finally {
                    sample(ending = true)
                }
            }

            @Synchronized
            internal fun sample(ending: Boolean) {
                if (finished) return
                finished = ending
                val epoch = logEpoch()
                val now = clock()
                val interval = if (epoch != null && previousEpoch == epoch) gap(previous, now) else null
                previousEpoch = epoch
                previous = now
                if (epoch == null || interval == null) return
                // A delayed heartbeat is evidence of a scheduling gap, not proof of OS freezing.
                val phase = if (ending) "tail" else "observed"
                enqueue("FREEZE: engine=$engine scheduler=$scheduler evidence=heartbeat_gap phase=$phase " +
                    "elapsed_ms=${now.elapsedMs} elapsed_gap_ms=${interval.elapsedMs} " +
                    "uptime_gap_ms=${interval.uptimeMs} suspend_ms=${interval.suspendMs}", epoch)
                if (!ending) onObserved(this@Session, scheduler, now.elapsedMs, epoch)
            }
        }
    }
}

/** One conflated IO consumer per projection. No timer and no reads on either heartbeat. */
internal class ProjectionDiagnostics {
    class Event(val reason: String, val at: Long, val epoch: Long)
    private val requests = Channel<Event>(Channel.CONFLATED)
    @Volatile var track: AudioTrack? = null
    private var previousHead: Long? = null
    private var previousAt = 0L
    private var previousEpoch: Long? = null

    fun request(reason: String, at: Long, epoch: Long?) {
        if (epoch != null) requests.trySend(Event(reason, at, epoch))
    }

    suspend fun collect(current: (Long) -> Boolean, read: (Event) -> String, emit: (String, Long) -> Unit) {
        var lastGap: Event? = null
        for (event in requests) {
            if (!current(event.epoch)) continue
            // A process stall generally delays both heartbeats. Both original FREEZE
            // records are preserved, but one set of Binder and /proc reads suffices.
            if (event.reason == "main" || event.reason == "worker") {
                val last = lastGap
                if (last != null && last.epoch == event.epoch && event.at - last.at < 1_000L) continue
                lastGap = event
            }
            // A vendor diagnostic read must never cancel the sibling playback keeper.
            val state = try {
                read(event)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                continue
            }
            if (current(event.epoch)) emit(state, event.epoch)
        }
    }

    fun keeperState(epoch: Long, at: Long): String {
        val active = track ?: return "keeper=absent"
        return runCatching {
            val state = when (active.playState) {
                AudioTrack.PLAYSTATE_PLAYING -> "playing"
                AudioTrack.PLAYSTATE_PAUSED -> "paused"
                AudioTrack.PLAYSTATE_STOPPED -> "stopped"
                else -> "unknown"
            }
            val head = active.playbackHeadPosition
            if (track !== active) "keeper=released" else "keeper=$state " + progress(epoch, at, head)
        }.getOrDefault("keeper=unreadable")
    }

    // Android exposes an unsigned 32-bit frame counter. Report movement only;
    // a stationary head in a post-stall sample is not evidence to restart audio.
    internal fun progress(epoch: Long, at: Long, position: Int): String {
        val head = position.toLong() and 0xffff_ffffL
        val before = previousHead?.takeIf { previousEpoch == epoch && previousAt < at }
        val delta = before?.let { (head - it) and 0xffff_ffffL }?.takeIf { it <= Int.MAX_VALUE }
        val interval = if (before != null) at - previousAt else null
        previousEpoch = epoch
        previousAt = at
        previousHead = head
        return "keeperHead=$head keeperDeltaFrames=${delta ?: "NA"} keeperIntervalMs=${interval ?: "NA"}"
    }
}

/** A static loop maintains one active track without a writer thread or a media session. */
internal object ProjectionPlayback {
    private const val SAMPLE_RATE = 48_000
    private const val LOOP_FRAMES = SAMPLE_RATE / 10
    // A destroyed Service may still be in native track release while its replacement starts.
    private val trackSlots = Semaphore(2)

    suspend fun withTrackSlot(block: suspend () -> Unit) = trackSlots.withPermit { block() }

    suspend fun releaseAfterForeground(restoreForeground: suspend () -> Unit, releaseTrack: () -> Unit) {
        try {
            restoreForeground()
        } finally {
            releaseTrack()
        }
    }

    fun start(current: () -> Boolean): AudioTrack? {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .setBufferSizeInBytes(LOOP_FRAMES * Short.SIZE_BYTES)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            check(track.setVolume(0f) == AudioTrack.SUCCESS) { "setVolume" }
            check(track.write(ShortArray(LOOP_FRAMES), 0, LOOP_FRAMES) == LOOP_FRAMES) { "write" }
            check(track.state == AudioTrack.STATE_INITIALIZED && track.setLoopPoints(0, LOOP_FRAMES, -1) == AudioTrack.SUCCESS) {
                "setLoopPoints"
            }
            if (!current()) {
                track.release()
                return null
            }
            track.play()
            check(track.playState == AudioTrack.PLAYSTATE_PLAYING) { "play" }
            return track
        } catch (error: Exception) {
            runCatching { track.release() }
            throw error
        }
    }
}
