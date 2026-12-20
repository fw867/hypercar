package io.github.hypercar.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal interface VoiceTtsEngine {
    suspend fun synthesize(text: String): VoicePcm?
    fun close() {}
}

/**
 * 基于 Android 系统 TextToSpeech 的零体积 TTS：
 * 合成到缓存临时 WAV → 读取 PCM16 → 立即删除，经 Rust `type=100` 语音流播报。
 */
internal class SystemTtsEngine(context: Context) : VoiceTtsEngine {
    private val appContext = context.applicationContext
    @Volatile private var engine: TextToSpeech? = null
    private val synthesis = Mutex()
    private val ready = CompletableDeferred<Boolean>()

    init {
        engine = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val tts = engine
                val locale = appContext.resources.configuration.locales[0] ?: Locale.SIMPLIFIED_CHINESE
                val lang = if (locale.language == "zh") Locale.SIMPLIFIED_CHINESE else locale
                tts?.language = lang
                ready.complete(true)
            } else {
                ready.complete(false)
            }
        }
    }

    override suspend fun synthesize(text: String): VoicePcm? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext null
        val ok = withTimeoutOrNull(4_000) { ready.await() } == true
        val tts = engine ?: return@withContext null
        if (!ok) return@withContext null

        // TextToSpeech has one listener. Retire cancelled synthesis before replacing it.
        synthesis.withLock {
            currentCoroutineContext().ensureActive()
            synthesizeFile(tts, clean)
        }
    }

    private suspend fun synthesizeFile(tts: TextToSpeech, clean: String): VoicePcm? {
        val utteranceId = "hc-tts-${UUID.randomUUID()}"
        val file = File(appContext.cacheDir, "$utteranceId.wav")
        val done = CompletableDeferred<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) {
                if (id == utteranceId) done.complete(true)
            }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) done.complete(false)
            }
            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId) done.complete(false)
            }
        })
        return try {
            val params = Bundle()
            val queued = tts.synthesizeToFile(clean, params, file, utteranceId)
            if (queued != TextToSpeech.SUCCESS) return null
            val finished = withTimeoutOrNull(12_000) { done.await() } == true
            if (!finished || !file.isFile || file.length() < 44) return null
            VoiceAudioOutput.decodeWav(file.readBytes())
        } finally {
            if (!done.isCompleted) runCatching { tts.stop() }
            runCatching { file.delete() }
        }
    }

    override fun close() {
        runCatching { engine?.stop(); engine?.shutdown() }
        engine = null
    }
}
