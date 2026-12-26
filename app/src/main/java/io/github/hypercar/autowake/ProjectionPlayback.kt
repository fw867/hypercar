package io.github.hypercar.autowake

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE as DEVICE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK as PLAYBACK
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE as MIC
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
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
