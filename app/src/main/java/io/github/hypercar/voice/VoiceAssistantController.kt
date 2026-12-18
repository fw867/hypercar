package io.github.hypercar.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import io.github.hypercar.carui.MusicBridge
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.sqrt

enum class VoiceStage { IDLE, LISTENING, RECOGNIZING, THINKING, SPEAKING, ERROR }
enum class VoiceMicSource { CAR, PHONE }

data class VoiceUiState(
    val stage: VoiceStage = VoiceStage.IDLE,
    val micSource: VoiceMicSource = VoiceMicSource.CAR,
    val level: Float = 0f,
    val transcript: String = "",
    val reply: String = "",
    val error: String = "",
) {
    val visible: Boolean get() = stage != VoiceStage.IDLE
}

/** Voice activity / end-of-speech detector consuming 16 kHz mono PCM16 frames. */
interface VoiceEndpointDetector {
    fun feed(samples16k: ShortArray)
    val speechDetected: Boolean
    val shouldStop: Boolean
    fun reset()
    fun close() {}
}

/** Lightweight energy-based fallback endpoint detector when Silero VAD model is not installed. */
class RmsEndpointDetector(
    private val speechRmsThreshold: Float = 0.012f,
    private val silenceStopMs: Long = 1_400L,
    private val initialSilenceTimeoutMs: Long = 6_000L,
) : VoiceEndpointDetector {
    private var totalSamples = 0L
    private var speechSamples = 0L
    private var trailingSilenceSamples = 0L

    override var speechDetected: Boolean = false
        private set

    override val shouldStop: Boolean
        get() {
            val totalMs = totalSamples * 1000L / 16_000L
            val silenceMs = trailingSilenceSamples * 1000L / 16_000L
            return if (speechDetected) {
                silenceMs >= silenceStopMs
            } else {
                totalMs >= initialSilenceTimeoutMs
            }
        }

    override fun feed(samples16k: ShortArray) {
        if (samples16k.isEmpty()) return
        totalSamples += samples16k.size
        val rms = computeRms(samples16k)
        if (rms >= speechRmsThreshold) {
            speechSamples += samples16k.size
            if (speechSamples >= 1_600L) speechDetected = true // >= 100ms of speech
            trailingSilenceSamples = 0L
        } else {
            trailingSilenceSamples += samples16k.size
        }
    }

    override fun reset() {
        totalSamples = 0L
        speechSamples = 0L
        trailingSilenceSamples = 0L
        speechDetected = false
    }

    companion object {
        fun computeRms(pcm: ShortArray): Float {
            if (pcm.isEmpty()) return 0f
            var sum = 0.0
            for (s in pcm) {
                val v = s.toDouble() / 32768.0
                sum += v * v
            }
            return sqrt(sum / pcm.size).toFloat()
        }
    }
}

/**
 * End-to-end voice assistant controller for the self-rendered CarUI.
 *
 * Audio input:
 * - Primary: Rust CarPlay microphone stream (type=107/100) via [onCarMicrophonePcm].
 * - Fallback: Phone [AudioRecord] when head unit does not support car mic input.
 *
 * Pipeline: VAD endpointing -> ASR (offline sherpa-onnx or cloud OpenAI-compatible) ->
 * Local automotive intent router -> Optional OpenAI-compatible LLM ->
 * TTS (system TTS or offline sherpa-onnx) -> Rust low-latency speech downlink (type=100).
 */
object VoiceAssistantController {
    private const val SAMPLE_RATE = 16_000
    private const val MAX_UTTERANCE_SAMPLES = SAMPLE_RATE * 15 // 15 s safety cap
    private const val MIN_UTTERANCE_SAMPLES = SAMPLE_RATE / 4  // 250 ms

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    @Volatile private var systemTts: SystemTtsEngine? = null

    private var activeOwner: Long = 0L
    private var carMicFailedOwner: Long = 0L
    private var activeToken: Long = 0L
    private var finalizedToken: Long = 0L
    private var activeMicSource: VoiceMicSource = VoiceMicSource.CAR
    private var pcmChunks = ArrayList<ShortArray>()
    private var pcmSampleCount = 0
    private var vad: VoiceEndpointDetector? = null
    private var phoneMicJob: Job? = null
    private var turnJob: Job? = null
    private var dismissJob: Job? = null
    private var turnSerial: Long = 0L
    private var pausedMusicForVoice: Boolean = false
    private var focusAppContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null

    /** Called by [HyperCarRepo] when Rust delivers a car microphone PCM frame or end signal. */
    fun onCarMicrophonePcm(
        context: Context,
        owner: Long,
        token: Long,
        pcmBytes: ByteArray,
        rate: Int,
        end: Boolean,
    ) {
        val appCtx = context.applicationContext
        if (token == 0L && end) {
            synchronized(lock) { carMicFailedOwner = owner }
            HyperCarRepo.log("VOICE: 车机麦不可用，自动回退手机麦克风 owner=$owner")
            startPhoneMicCapture(appCtx, owner)
            return
        }

        val normalized = if (pcmBytes.isNotEmpty()) {
            VoiceAudioOutput.toMono16k(pcmBytes, rate.takeIf { it > 0 } ?: SAMPLE_RATE)
        } else {
            ShortArray(0)
        }
        var samplesToProcess: ShortArray? = null
        var cancelCarMic = false
        var shouldStartNew = false

        synchronized(lock) {
            if (token != activeToken && !end) {
                if (token == finalizedToken) return
                shouldStartNew = true
                activeOwner = owner
                activeToken = token
                activeMicSource = VoiceMicSource.CAR
                pcmChunks.clear()
                pcmSampleCount = 0
                vad?.close()
                vad = RmsEndpointDetector()
                HyperCarRepo.log("VOICE: 开始车机麦录音 token=$token rate=$rate")
            }

            if (token != activeToken) return

            if (normalized.isNotEmpty() && token != finalizedToken) {
                pcmChunks.add(normalized)
                pcmSampleCount += normalized.size
                vad?.feed(normalized)
                val rms = RmsEndpointDetector.computeRms(normalized)
                val level = min(1f, rms * 6.5f)
                _state.value = VoiceUiState(
                    stage = VoiceStage.LISTENING,
                    micSource = VoiceMicSource.CAR,
                    level = level,
                )
                if (vad?.shouldStop == true || pcmSampleCount >= MAX_UTTERANCE_SAMPLES) {
                    cancelCarMic = true
                    finalizedToken = token
                    samplesToProcess = flattenChunksLocked()
                }
            }

            if (end) {
                if (token != finalizedToken) {
                    finalizedToken = token
                    samplesToProcess = flattenChunksLocked()
                }
                activeToken = 0L
                vad?.close()
                vad = null
            }
        }

        if (shouldStartNew) {
            cancelTurnOnly()
            acquireVoiceAudioFocus(appCtx)
            _state.value = VoiceUiState(stage = VoiceStage.LISTENING, micSource = VoiceMicSource.CAR)
        }
        if (cancelCarMic) {
            runCatching { RustCoreBridge.nativeCancelMicrophone(token) }
        }
        samplesToProcess?.let { samples ->
            launchUtteranceTurn(appCtx, owner, samples)
        }
    }

    /** Triggered by CarUI on-screen voice button. */
    fun triggerFromUi(context: Context, owner: Long = RustCoreBridge.nativeVoiceKeyToken()) {
        val appCtx = context.applicationContext
        val current = _state.value
        if (current.stage == VoiceStage.LISTENING) {
            // Stop listening early and process what we have.
            var carTokenToCancel = 0L
            var phoneJobToCancel: Job? = null
            synchronized(lock) {
                if (activeMicSource == VoiceMicSource.CAR && activeToken != 0L) {
                    carTokenToCancel = activeToken
                } else {
                    phoneJobToCancel = phoneMicJob
                }
            }
            if (carTokenToCancel != 0L) {
                runCatching { RustCoreBridge.nativeCancelMicrophone(carTokenToCancel) }
            } else if (phoneJobToCancel != null) {
                phoneJobToCancel.cancel()
            } else {
                cancel()
            }
            return
        }

        // Barge-in if currently speaking / thinking / recognizing
        if (current.stage != VoiceStage.IDLE) {
            cancelTurnOnly()
        }

        val skipCarMic = synchronized(lock) { owner != 0L && owner == carMicFailedOwner }
        if (owner != 0L && SettingsStore.carVoiceRecognition && !skipCarMic) {
            val requested = runCatching { RustCoreBridge.nativeToggleSelfVoice(owner) }.getOrDefault(false)
            if (requested) {
                HyperCarRepo.log("VOICE: 屏幕触发车机麦语音 owner=$owner")
                synchronized(lock) {
                    activeOwner = owner
                    activeMicSource = VoiceMicSource.CAR
                }
                acquireVoiceAudioFocus(appCtx)
                _state.value = VoiceUiState(stage = VoiceStage.LISTENING, micSource = VoiceMicSource.CAR)
                return
            }
        }
        HyperCarRepo.log("VOICE: 屏幕触发手机麦兜底 owner=$owner skipCarMic=$skipCarMic")
        startPhoneMicCapture(appCtx, owner)
    }

    @SuppressLint("MissingPermission")
    private fun startPhoneMicCapture(context: Context, owner: Long) {
        cancelTurnOnly()
        acquireVoiceAudioFocus(context)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            showErrorAndDismiss("未授予麦克风权限，请在手机设置中开启录音权限")
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(SAMPLE_RATE / 5 * 2)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
        }.getOrNull()
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            showErrorAndDismiss("手机麦克风初始化失败")
            return
        }

        synchronized(lock) {
            activeOwner = owner
            activeToken = 0L
            activeMicSource = VoiceMicSource.PHONE
            pcmChunks.clear()
            pcmSampleCount = 0
        }

        _state.value = VoiceUiState(stage = VoiceStage.LISTENING, micSource = VoiceMicSource.PHONE)
        val detector = RmsEndpointDetector()
        phoneMicJob = scope.launch {
            val frame = ShortArray(320) // 20ms @ 16kHz
            try {
                recorder.startRecording()
                while (isActive) {
                    val read = recorder.read(frame, 0, frame.size)
                    if (read <= 0) break
                    val chunk = if (read == frame.size) frame.copyOf() else frame.copyOf(read)
                    synchronized(lock) {
                        pcmChunks.add(chunk)
                        pcmSampleCount += chunk.size
                    }
                    detector.feed(chunk)
                    val level = min(1f, RmsEndpointDetector.computeRms(chunk) * 6.5f)
                    _state.value = VoiceUiState(
                        stage = VoiceStage.LISTENING,
                        micSource = VoiceMicSource.PHONE,
                        level = level,
                    )
                    if (detector.shouldStop || pcmSampleCount >= MAX_UTTERANCE_SAMPLES) break
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                detector.close()
            }
            val samples = synchronized(lock) { flattenChunksLocked() }
            if (samples.size >= MIN_UTTERANCE_SAMPLES) {
                launchUtteranceTurn(context, owner, samples)
            } else {
                releaseVoiceAudioFocus(resumeMusic = true)
                _state.value = VoiceUiState()
            }
        }
    }

    private fun launchUtteranceTurn(context: Context, owner: Long, samples16k: ShortArray) {
        if (samples16k.size < MIN_UTTERANCE_SAMPLES) {
            _state.value = VoiceUiState()
            return
        }
        dismissJob?.cancel()
        val mySerial = synchronized(lock) { ++turnSerial }
        fun isCurrent(): Boolean = synchronized(lock) { turnSerial == mySerial }

        turnJob?.cancel()
        turnJob = scope.launch {
            executeUtteranceTurn(
                samples16k = samples16k,
                isCurrent = ::isCurrent,
                transcribe = { runAsr(context, it) },
                executeIntent = { CarVoiceActionExecutor.execute(context, it) },
                askLlm = { transcript ->
                    val llmBase = SettingsStore.voiceLlmBaseUrl.trim()
                    val llmKey = SettingsStore.voiceLlmApiKey.trim()
                    val llmModel = SettingsStore.voiceLlmModel.trim()
                    if (llmBase.isNotBlank() && llmModel.isNotBlank() &&
                        (llmKey.isNotBlank() || OpenAiChatClient.isLocalEndpoint(llmBase))
                    ) {
                        _state.value = _state.value.copy(stage = VoiceStage.THINKING)
                        runCatching {
                            OpenAiChatClient.ask(
                                baseUrl = llmBase,
                                apiKey = llmKey,
                                model = llmModel,
                                userText = transcript,
                            )
                        }
                    } else {
                        null
                    }
                },
                synthesizeTts = { runTts(context, it) },
                playTts = { pcm ->
                    if (owner != 0L) {
                        VoiceAudioOutput.play(owner, pcm) { isActive && isCurrent() }
                    }
                },
                releaseFocus = { resumeMusic -> releaseVoiceAudioFocus(resumeMusic = resumeMusic) },
                scheduleDismiss = ::scheduleDismiss,
                showError = ::showErrorAndDismiss,
                log = HyperCarRepo::log,
            )
        }
    }

    internal suspend fun executeUtteranceTurn(
        samples16k: ShortArray,
        isCurrent: () -> Boolean,
        transcribe: suspend (ShortArray) -> Result<String>,
        executeIntent: suspend (CarVoiceIntent) -> VoiceActionResult,
        askLlm: suspend (String) -> Result<LlmVoiceReply>?,
        synthesizeTts: suspend (String) -> VoicePcm?,
        playTts: suspend (VoicePcm) -> Unit,
        releaseFocus: (resumeMusic: Boolean) -> Unit,
        scheduleDismiss: (Long) -> Unit,
        showError: (String) -> Unit,
        log: (String) -> Unit = HyperCarRepo::log,
    ) {
        try {
            val rms = RmsEndpointDetector.computeRms(samples16k)
            val durationMs = samples16k.size * 1000L / SAMPLE_RATE
            log("VOICE-ASR: start durationMs=$durationMs rms=${"%.4f".format(java.util.Locale.US, rms)}")
            _state.value = _state.value.copy(stage = VoiceStage.RECOGNIZING, level = 0f, error = "")
            val asrStartedAt = System.nanoTime()
            val asrResult = transcribe(samples16k)
            val asrElapsedMs = ((System.nanoTime() - asrStartedAt) / 1_000_000L).coerceAtLeast(0L)
            if (!isCurrent()) return
            val transcript = asrResult.getOrElse { err ->
                log("VOICE-ASR: 失败 ${describeVoiceErrorForLog(err, asrElapsedMs)}")
                showError(userFacingVoiceError(err, "语音识别失败"))
                return
            }.trim()
            if (transcript.isBlank()) {
                log("VOICE-ASR: empty elapsedMs=$asrElapsedMs")
                showError("未识别到语音内容")
                return
            }
            log("VOICE-ASR: ok elapsedMs=$asrElapsedMs")
            _state.value = _state.value.copy(transcript = transcript)

            // 1. Local intent router first
            val localIntent = CarVoiceIntentRouter.parse(transcript)
            var resolvedIntent: CarVoiceIntent? = localIntent.takeIf { it !is CarVoiceIntent.Unknown }
            val spokenReply = if (localIntent !is CarVoiceIntent.Unknown) {
                val res = executeIntent(localIntent)
                log("VOICE-INTENT: local=${localIntent.javaClass.simpleName} handled=${res.handled}")
                res.spokenReply
            } else {
                // 2. Optional cloud LLM fallback
                val llmStartedAt = System.nanoTime()
                val llmResult = askLlm(transcript)
                val llmElapsedMs = ((System.nanoTime() - llmStartedAt) / 1_000_000L).coerceAtLeast(0L)
                if (!isCurrent()) return
                if (llmResult != null) {
                    when (val reply = llmResult.getOrNull()) {
                        is LlmVoiceReply.Action -> {
                            resolvedIntent = reply.intent
                            val res = executeIntent(reply.intent)
                            log("VOICE-INTENT: llm=${reply.intent.javaClass.simpleName} handled=${res.handled} elapsedMs=$llmElapsedMs")
                            reply.speakText?.takeIf { it.isNotBlank() } ?: res.spokenReply
                        }
                        is LlmVoiceReply.Speak -> {
                            log("VOICE-LLM: ok kind=speak elapsedMs=$llmElapsedMs")
                            reply.text
                        }
                        null -> {
                            log("VOICE-LLM: 失败 ${describeVoiceErrorForLog(llmResult.exceptionOrNull(), llmElapsedMs)}")
                            "网络请求失败，请检查模型配置"
                        }
                    }
                } else {
                    "我没听懂，可以说导航去某地、播放音乐或打电话"
                }
            }

            if (!isCurrent()) return
            val shouldResumeMusic = resolvedIntent !is CarVoiceIntent.MusicPause &&
                resolvedIntent !is CarVoiceIntent.MusicPlay &&
                resolvedIntent !is CarVoiceIntent.MusicSearch &&
                resolvedIntent !is CarVoiceIntent.CallContact &&
                resolvedIntent !is CarVoiceIntent.CallNumber &&
                resolvedIntent !is CarVoiceIntent.AnswerCall
            if (spokenReply.isBlank()) {
                releaseFocus(shouldResumeMusic)
                scheduleDismiss(1_500L)
                return
            }

            _state.value = _state.value.copy(stage = VoiceStage.SPEAKING, reply = spokenReply)
            val ttsPcm = synthesizeTts(spokenReply)
            if (!isCurrent()) return
            if (ttsPcm != null) {
                playTts(ttsPcm)
            }
            if (isCurrent()) {
                releaseFocus(shouldResumeMusic)
                scheduleDismiss(2_200L)
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log("VOICE: 处理异常 ${e.javaClass.simpleName}")
            if (isCurrent()) showError(userFacingVoiceError(e, "语音助手异常"))
        }
    }

    internal fun describeVoiceErrorForLog(err: Throwable?, fallbackElapsedMs: Long): String = when (err) {
        is VoiceServiceException -> "http=${err.httpCode ?: "none"} elapsedMs=${err.elapsedMs}"
        is VoiceConfigException -> "config_missing elapsedMs=$fallbackElapsedMs"
        null -> "error=unknown elapsedMs=$fallbackElapsedMs"
        else -> "error=${err.javaClass.simpleName} elapsedMs=$fallbackElapsedMs"
    }

    internal fun userFacingVoiceError(err: Throwable?, fallback: String): String = when (err) {
        is VoiceServiceException, is VoiceConfigException -> err.message?.takeIf { it.isNotBlank() } ?: fallback
        else -> fallback
    }

    private suspend fun runAsr(context: Context, samples16k: ShortArray): Result<String> {
        val baseUrl = SettingsStore.voiceCloudAsrBaseUrl.ifBlank { SettingsStore.voiceLlmBaseUrl }.trim()
        val apiKey = SettingsStore.voiceCloudAsrApiKey.ifBlank { SettingsStore.voiceLlmApiKey }.trim()
        val model = SettingsStore.voiceCloudAsrModel.trim()
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            return Result.failure(VoiceConfigException("请先在手机「设置 → 语音助手」中配置云端服务 API Key"))
        }
        val engine = OpenAiCompatibleAsr(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
        )
        return runCatching { engine.transcribe(samples16k) }
    }

    private suspend fun runTts(context: Context, text: String): VoicePcm? {
        val sys = systemTts ?: synchronized(lock) {
            systemTts ?: SystemTtsEngine(context.applicationContext).also { systemTts = it }
        }
        return runCatching { sys.synthesize(text) }.getOrNull()
    }

    private fun flattenChunksLocked(): ShortArray {
        val out = ShortArray(pcmSampleCount)
        var offset = 0
        for (chunk in pcmChunks) {
            val n = min(chunk.size, out.size - offset)
            if (n > 0) {
                chunk.copyInto(out, offset, 0, n)
                offset += n
            }
        }
        pcmChunks.clear()
        pcmSampleCount = 0
        return out
    }

    private fun acquireVoiceAudioFocus(context: Context) {
        val appCtx = context.applicationContext
        var shouldPauseMusic = false
        synchronized(lock) {
            if (focusRequest == null) {
                focusAppContext = appCtx
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                focusRequest = req
                runCatching {
                    appCtx.getSystemService(AudioManager::class.java)?.requestAudioFocus(req)
                }
            }
            if (!pausedMusicForVoice && MusicBridge.state.value.playing) {
                pausedMusicForVoice = true
                shouldPauseMusic = true
            }
        }
        if (shouldPauseMusic) {
            HyperCarRepo.log("VOICE: 语音期间暂停媒体播放以防干扰识别")
            runCatching { MusicBridge.pause() }
        }
    }

    private fun releaseVoiceAudioFocus(resumeMusic: Boolean) {
        val req: AudioFocusRequest?
        val ctx: Context?
        val shouldResume: Boolean
        synchronized(lock) {
            req = focusRequest
            ctx = focusAppContext
            focusRequest = null
            focusAppContext = null
            shouldResume = pausedMusicForVoice && resumeMusic
            pausedMusicForVoice = false
        }
        if (req != null && ctx != null) {
            runCatching {
                ctx.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req)
            }
        }
        if (shouldResume) {
            HyperCarRepo.log("VOICE: 语音结束，恢复媒体播放")
            runCatching { MusicBridge.play() }
        }
    }

    private fun showErrorAndDismiss(message: String) {
        releaseVoiceAudioFocus(resumeMusic = true)
        _state.value = _state.value.copy(stage = VoiceStage.ERROR, error = message, level = 0f)
        scheduleDismiss(3_500L)
    }

    private fun scheduleDismiss(delayMs: Long) {
        dismissJob?.cancel()
        dismissJob = scope.launch {
            delay(delayMs)
            _state.value = VoiceUiState()
        }
    }

    private fun cancelTurnOnly() {
        val ownerToStop: Long
        synchronized(lock) {
            turnSerial++
            ownerToStop = activeOwner
        }
        phoneMicJob?.cancel()
        phoneMicJob = null
        turnJob?.cancel()
        turnJob = null
        dismissJob?.cancel()
        dismissJob = null
        if (ownerToStop != 0L) {
            runCatching { RustCoreBridge.nativeStopVoiceAudio(ownerToStop) }
        }
    }

    /** Called on CarUI disconnect or user dismissal. */
    fun cancel() {
        val tokenToCancel: Long
        val ownerToStop: Long
        synchronized(lock) {
            turnSerial++
            tokenToCancel = activeToken
            ownerToStop = activeOwner
            activeToken = 0L
            finalizedToken = 0L
            carMicFailedOwner = 0L
            pcmChunks.clear()
            pcmSampleCount = 0
            vad?.close()
            vad = null
        }
        phoneMicJob?.cancel()
        phoneMicJob = null
        turnJob?.cancel()
        turnJob = null
        dismissJob?.cancel()
        dismissJob = null
        if (tokenToCancel != 0L) runCatching { RustCoreBridge.nativeCancelMicrophone(tokenToCancel) }
        if (ownerToStop != 0L) runCatching { RustCoreBridge.nativeStopVoiceAudio(ownerToStop) }
        releaseVoiceAudioFocus(resumeMusic = false)
        _state.value = VoiceUiState()
    }
}
