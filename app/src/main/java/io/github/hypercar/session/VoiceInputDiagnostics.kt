package io.github.hypercar.session

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicBoolean

/** Android can redact device details and client identity. Don't infer an app from a source ID. */
internal class VoiceInputTimeline(private val attempt: Long) {
    private var lastInputs: List<String>? = null
    private var lastAssistant: Boolean? = null

    fun inputs(now: Long, devices: List<String>): String? {
        val snapshot = devices.sorted()
        if (snapshot == lastInputs) return null
        val event = when {
            lastInputs == null -> "snapshot"
            snapshot.isEmpty() -> "stop"
            lastInputs.isNullOrEmpty() -> "start"
            else -> "change"
        }
        lastInputs = snapshot
        return "CARLIFE-VOICE: attempt=$attempt bootMs=$now recording=$event active=${snapshot.size} " +
            "inputs=${snapshot.take(6)} owner=unknown"
    }

    fun assistantUsage(now: Long, active: Boolean): String? {
        if (lastAssistant == active) return null
        lastAssistant = active
        return "CARLIFE-VOICE: attempt=$attempt bootMs=$now androidAssistantUsage=$active mediaContent=unknown"
    }
}

private fun AudioRecordingConfiguration.inputDescription(): String {
    val device = when (val type = runCatching { audioDevice?.type }.getOrNull()) {
        null, AudioDeviceInfo.TYPE_UNKNOWN -> "unknown"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtInMic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "btSco"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "bleHeadset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wiredHeadset"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remoteSubmix"
        else -> "type$type"
    }
    return "$device/source=$audioSource/clientSource=$clientAudioSource/silenced=$isClientSilenced"
}

/** System-wide observations only. No recorder, polling or changes to audio routing. */
internal suspend fun observeVoiceInputs(
    context: Context, attempt: Long, current: () -> Boolean, log: (String) -> Unit,
) {
    if (!current()) return
    val audio = context.getSystemService(AudioManager::class.java) ?: return
    val thread = HandlerThread("CarLifeVoiceObserver").apply { start() }
    val handler = Handler(thread.looper)
    val timeline = VoiceInputTimeline(attempt)
    val closed = AtomicBoolean()
    fun live() = !closed.get() && current()
    fun emit(line: String?) { if (line != null && live()) log(line) }
    fun unavailable(kind: String) = emit("CARLIFE-VOICE: attempt=$attempt $kind=unavailable")
    val recording = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            if (!live()) return
            val now = SystemClock.elapsedRealtime()
            emit(timeline.inputs(now, configs.map { runCatching { it.inputDescription() }.getOrDefault("unknown") }))
        }
    }
    val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            if (!live()) return
            val now = SystemClock.elapsedRealtime()
            val active = configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANT }
            emit(timeline.assistantUsage(now, active))
        }
    }
    try {
        val input = runCatching { audio.registerAudioRecordingCallback(recording, handler) }.isSuccess
        val output = runCatching { audio.registerAudioPlaybackCallback(playback, handler) }.isSuccess
        handler.post {
            if (!live()) return@post
            if (!input || runCatching { recording.onRecordingConfigChanged(audio.activeRecordingConfigurations) }.isFailure)
                unavailable("recording")
            if (!output || runCatching { playback.onPlaybackConfigChanged(audio.activePlaybackConfigurations) }.isFailure)
                unavailable("assistantUsage")
        }
        if ((input || output) && live()) awaitCancellation()
    } finally {
        closed.set(true)
        runCatching { audio.unregisterAudioRecordingCallback(recording) }
        runCatching { audio.unregisterAudioPlaybackCallback(playback) }
        thread.quitSafely()
    }
}
