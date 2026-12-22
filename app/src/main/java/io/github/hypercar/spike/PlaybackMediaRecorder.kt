package io.github.hypercar.spike

import android.media.AudioManager
import android.media.AudioRecord
import android.os.SystemClock
import io.github.hypercar.session.AsyncLogcat as Log

/** Swap only after a candidate delivers PCM. Keep the existing media pipe. */
internal class PlaybackMediaRecorder(
    initial: PlaybackCaptureInput<AudioRecord>,
    private val audio: AudioManager,
    private val replacesPolicy: Boolean,
    private val create: () -> PlaybackCaptureInput<AudioRecord>,
) {
    constructor(initial: AudioRecord, audio: AudioManager, create: () -> AudioRecord) :
        this(recordOnly(initial), audio, false, { recordOnly(create()) })

    private val recorder = PlaybackRecorderSwap(initial) { it.close() }

    private companion object {
        fun recordOnly(record: AudioRecord) = PlaybackCaptureInput(record) {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }

    fun requestRefresh(admission: IPlaybackMediaRefreshAdmission): Boolean = recorder.request {
        runCatching { audio.mode == AudioManager.MODE_NORMAL && admission.isCurrent() }.getOrDefault(false)
    }

    fun current(): AudioRecord? = recorder.current()?.record

    fun read(buffer: ByteArray): Int {
        val replaced = try {
            recorder.replace(create) { input ->
                val next = input.record
                check(next.state == AudioRecord.STATE_INITIALIZED && next.sampleRate == 48_000 && next.channelCount == 2)
                next.startRecording()
                check(next.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                val first = firstPcm(next, buffer)
                check(first != null) { "replacement produced no usable PCM" }
                first
            }
        } catch (error: Exception) {
            val target = if (replacesPolicy) "MEDIA route" else "media recorder"
            Log.w("HyperCar", "CARUI-AUDIO: post-call $target replacement failed: ${error.message}")
            null
        }
        if (replaced != null) {
            val target = if (replacesPolicy) "MEDIA route" else "media recorder"
            Log.i("HyperCar", "CARUI-AUDIO: post-call $target replaced")
            return replaced
        }
        return current()?.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING) ?: AudioRecord.ERROR_INVALID_OPERATION
    }

    private fun firstPcm(candidate: AudioRecord, buffer: ByteArray): Int? {
        val size = buffer.size
        val waitMs = if (replacesPolicy) 120L else 40L
        val deadline = SystemClock.elapsedRealtime() + waitMs
        // The old recorder stays live while the new input is primed. Bound the wait
        // and pass the first successful block to the existing pipe.
        repeat((waitMs / 5).toInt() + 1) {
            if (recorder.current() == null || SystemClock.elapsedRealtime() > deadline) return null
            val count = candidate.read(buffer, 0, size, AudioRecord.READ_NON_BLOCKING)
            if (count != 0) return count.takeIf { it in 4..size && it % 4 == 0 }
            SystemClock.sleep(5)
        }
        return null
    }

    fun close() = recorder.close()
}
