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

internal fun CarVoiceIntent?.allowsMusicResume() = when (this) {
    CarVoiceIntent.MusicPause, CarVoiceIntent.MusicPlay, is CarVoiceIntent.MusicSearch,
    is CarVoiceIntent.CallContact, is CarVoiceIntent.CallNumber, CarVoiceIntent.AnswerCall -> false
    else -> true
}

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

// Confined to the controller lock. The request exists before native SETUP starts.
internal class VoiceCapture {
    private var sequence = 0L
    private var owner = 0L
    var token = 0L
        private set

    fun begin(owner: Long): Long {
        this.owner = owner
        token = ++sequence
        return token
    }

    fun accepts(owner: Long, token: Long) = token != 0L && this.owner == owner && this.token == token

    fun clear() {
        owner = 0L
        token = 0L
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
    private val capture = VoiceCapture()
    private var pcmChunks = ArrayList<ShortArray>()
    private var pcmSampleCount = 0
    private var vad: VoiceEndpointDetector? = null
    private var phoneMicJob: Job? = null
    private var replyPlayback: VoiceReplyPlayback? = null
    private var turnJob: Job? = null
    private var dismissJob: Job? = null
    private var turnSerial: Long = 0L
    private var resumePausedMusic: (() -> Unit)? = null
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
        // Only an explicit physical key can start a turn from native code.
        if (token == 0L) {
            if (!end && pcmBytes.isEmpty() && rate == 0) triggerFromUi(appCtx, owner)
            return
        }
        synchronized(lock) {
            if (!capture.accepts(owner, token)) return
            if (end && rate == 0 && pcmSampleCount == 0) {
                capture.clear()
                vad?.close()
                vad = null
                carMicFailedOwner = owner
                HyperCarRepo.log("VOICE: 车机麦不可用，自动回退手机麦克风 owner=$owner")
                startPhoneMicCapture(appCtx, owner)
                return
            }
            if (pcmBytes.isNotEmpty()) {
                val normalized = VoiceAudioOutput.toMono16k(pcmBytes, rate.takeIf { it > 0 } ?: SAMPLE_RATE)
                pcmChunks.add(normalized)
                pcmSampleCount += normalized.size
                vad?.feed(normalized)
                _state.value = _state.value.copy(level = min(1f, RmsEndpointDetector.computeRms(normalized) * 6.5f))
            }
            if (end || vad?.shouldStop == true || pcmSampleCount >= MAX_UTTERANCE_SAMPLES) {
                finishCarCapture(appCtx, stopNative = !end)
            }
        }
    }

    private fun finishCarCapture(context: Context, stopNative: Boolean) {
        val token = capture.token
        capture.clear()
        vad?.close()
        vad = null
        if (stopNative) runCatching { RustCoreBridge.nativeCancelMicrophone(token) }
        launchUtteranceTurn(context, activeOwner, flattenChunksLocked())
    }

    /** Both the steering wheel and the screen use the same cancellable request. */
    fun triggerFromUi(context: Context, owner: Long = RustCoreBridge.nativeVoiceKeyToken()) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            if (_state.value.stage == VoiceStage.LISTENING) {
                if (capture.token != 0L) {
                    finishCarCapture(appCtx, stopNative = true)
                } else {
                    phoneMicJob?.cancel()
                    launchUtteranceTurn(appCtx, activeOwner, flattenChunksLocked())
                }
                return
            }
            cancelTurnOnly()
            activeOwner = owner
            val skipCarMic = owner != 0L && owner == carMicFailedOwner
            if (owner != 0L && SettingsStore.carVoiceRecognition && !skipCarMic) {
                val token = capture.begin(owner)
                if (runCatching { RustCoreBridge.nativeStartSelfVoice(owner, token) }.getOrDefault(false)) {
                    HyperCarRepo.log("VOICE: 触发车机麦语音 owner=$owner token=$token")
                    pcmChunks.clear()
                    pcmSampleCount = 0
                    vad = RmsEndpointDetector()
                    acquireVoiceAudioFocus(appCtx)
                    _state.value = VoiceUiState(stage = VoiceStage.LISTENING, micSource = VoiceMicSource.CAR)
                    return
                }
                capture.clear()
            }
            HyperCarRepo.log("VOICE: 手机麦兜底 owner=$owner skipCarMic=$skipCarMic")
            startPhoneMicCapture(appCtx, owner)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPhoneMicCapture(context: Context, owner: Long) {
        val serial = turnSerial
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

        pcmChunks.clear()
        pcmSampleCount = 0
        _state.value = VoiceUiState(stage = VoiceStage.LISTENING, micSource = VoiceMicSource.PHONE)
        val detector = RmsEndpointDetector()
        phoneMicJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val frame = ShortArray(320) // 20ms @ 16kHz
            try {
                kotlinx.coroutines.yield()
                if (!isActive || synchronized(lock) { serial != turnSerial }) return@launch
                recorder.startRecording()
                while (isActive) {
                    val read = recorder.read(frame, 0, frame.size)
                    if (read <= 0) break
                    val chunk = if (read == frame.size) frame.copyOf() else frame.copyOf(read)
                    detector.feed(chunk)
                    val level = min(1f, RmsEndpointDetector.computeRms(chunk) * 6.5f)
                    val done = synchronized(lock) {
                        if (!isActive || serial != turnSerial) return@launch
                        pcmChunks.add(chunk)
                        pcmSampleCount += chunk.size
                        _state.value = _state.value.copy(level = level)
                        detector.shouldStop || pcmSampleCount >= MAX_UTTERANCE_SAMPLES
                    }
                    if (done) break
                }
            } catch (_: IllegalStateException) {
                HyperCarRepo.log("VOICE: 手机麦克风录音中止")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                detector.close()
            }
            synchronized(lock) {
                if (!isActive || serial != turnSerial) return@launch
                launchUtteranceTurn(context, owner, flattenChunksLocked())
            }
        }
    }

    internal fun finishShortRecording(count: Int, releaseFocus: (Boolean) -> Unit): Boolean {
        if (count >= MIN_UTTERANCE_SAMPLES) return false
        releaseFocus(true)
        _state.value = VoiceUiState()
        return true
    }

    private fun launchUtteranceTurn(context: Context, owner: Long, samples16k: ShortArray) {
        dismissJob?.cancel()
        if (finishShortRecording(samples16k.size, ::releaseVoiceAudioFocus)) return
        _state.value = _state.value.copy(stage = VoiceStage.RECOGNIZING, level = 0f)
        val mySerial = synchronized(lock) { ++turnSerial }
        fun isCurrent(): Boolean = synchronized(lock) { turnSerial == mySerial }
        fun ifCurrent(block: () -> Unit) = synchronized(lock) {
            if (turnSerial == mySerial) block()
        }

        turnJob?.cancel()
        replyPlayback?.close()
        val playback = VoiceReplyPlayback(owner)
        replyPlayback = playback
        turnJob = scope.launch {
            executeUtteranceTurn(
                samples16k = samples16k,
                isCurrent = ::isCurrent,
                transcribe = { runAsr(context, it) },
                executeIntent = { intent ->
                    // Dismissal or TTS failure must not undo a pause or start
                    // music over a call while the spoken confirmation is pending.
                    synchronized(lock) {
                        if (turnSerial != mySerial) throw kotlinx.coroutines.CancellationException()
                        if (!intent.allowsMusicResume()) resumePausedMusic = null
                    }
                    CarVoiceActionExecutor.execute(context, intent, ::isCurrent)
                },
                askLlm = { transcript ->
                    val llm = SettingsStore.voiceCloud().llm
                    val llmBase = llm.url
                    val llmKey = llm.key
                    val llmModel = llm.model
                    if (llmBase.isNotBlank() && llmModel.isNotBlank() &&
                        (llmKey.isNotBlank() || OpenAiChatClient.isLocalEndpoint(llmBase))
                    ) {
                        ifCurrent { _state.value = _state.value.copy(stage = VoiceStage.THINKING) }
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
                playTts = { pcm -> VoiceAudioOutput.play(playback, pcm) },
                releaseFocus = { resume -> ifCurrent { releaseVoiceAudioFocus(resume) } },
                scheduleDismiss = { delay -> ifCurrent { scheduleDismiss(delay) } },
                showError = { error -> ifCurrent { showErrorAndDismiss(error) } },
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
        fun publish(update: (VoiceUiState) -> VoiceUiState): Boolean = synchronized(lock) {
            if (!isCurrent()) return false
            _state.value = update(_state.value)
            true
        }
        try {
            if (!isCurrent()) return
            val rms = RmsEndpointDetector.computeRms(samples16k)
            val durationMs = samples16k.size * 1000L / SAMPLE_RATE
            log("VOICE-ASR: start durationMs=$durationMs rms=${"%.4f".format(java.util.Locale.US, rms)}")
            if (!publish { it.copy(stage = VoiceStage.RECOGNIZING, level = 0f, error = "") }) return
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
            if (!publish { it.copy(transcript = transcript) }) return

            // 1. Local intent router first
            val localIntent = CarVoiceIntentRouter.parse(transcript)
            if (!isCurrent()) return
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
            val shouldResumeMusic = resolvedIntent.allowsMusicResume()
            if (spokenReply.isBlank()) {
                releaseFocus(shouldResumeMusic)
                scheduleDismiss(1_500L)
                return
            }

            if (!publish { it.copy(stage = VoiceStage.SPEAKING, reply = spokenReply) }) return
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
        val asr = SettingsStore.voiceCloud().asr
        val baseUrl = asr.url
        val apiKey = asr.key
        val model = asr.model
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
            if (resumePausedMusic == null && MusicBridge.state.value.playing) {
                resumePausedMusic = runCatching { MusicBridge.pauseForVoice() }.getOrNull()
                if (resumePausedMusic != null) HyperCarRepo.log("VOICE: 暂停当前音乐会话")
            }
        }
    }

    private fun releaseVoiceAudioFocus(resumeMusic: Boolean) {
        val req: AudioFocusRequest?
        val ctx: Context?
        val resume: (() -> Unit)?
        synchronized(lock) {
            req = focusRequest
            ctx = focusAppContext
            focusRequest = null
            focusAppContext = null
            resume = resumePausedMusic.takeIf { resumeMusic }
            resumePausedMusic = null
        }
        if (req != null && ctx != null) {
            runCatching {
                ctx.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req)
            }
        }
        if (resume != null) runCatching(resume)
    }

    private fun showErrorAndDismiss(message: String) {
        releaseVoiceAudioFocus(resumeMusic = true)
        _state.value = _state.value.copy(stage = VoiceStage.ERROR, error = message, level = 0f)
        scheduleDismiss(3_500L)
    }

    private fun scheduleDismiss(delayMs: Long) {
        dismissJob?.cancel()
        val serial = synchronized(lock) { turnSerial }
        dismissJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (turnSerial == serial) _state.value = VoiceUiState()
            }
        }
    }

    private fun cancelTurnOnly() {
        // Both callers hold lock. Close before another turn can start on this engine.
        turnSerial++
        replyPlayback?.close()
        replyPlayback = null
        phoneMicJob?.cancel()
        phoneMicJob = null
        turnJob?.cancel()
        turnJob = null
        dismissJob?.cancel()
        dismissJob = null
    }

    /** Called on CarUI disconnect or user dismissal. */
    fun cancel(resumeMusic: Boolean = false) {
        synchronized(lock) {
            val token = capture.token
            capture.clear()
            if (token != 0L) runCatching { RustCoreBridge.nativeCancelMicrophone(token) }
            cancelTurnOnly()
            activeOwner = 0L
            carMicFailedOwner = 0L
            pcmChunks.clear()
            pcmSampleCount = 0
            vad?.close()
            vad = null
            releaseVoiceAudioFocus(resumeMusic)
            _state.value = VoiceUiState()
        }
    }
}
