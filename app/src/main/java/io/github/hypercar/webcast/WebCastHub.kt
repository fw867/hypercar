package io.github.hypercar.webcast

import io.github.hypercar.settings.VideoCodec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 浏览器投屏的粘合层：把「自绘 UI 的编码帧」送进浏览器。
 *
 * 数据流：SpikeCaster 的 independentOutput → [Fmp4Muxer] → [WebCastServer] → 浏览器 MSE。
 *
 * 为什么不直接复用 CarPlay 的 Rust 管线：
 * 那条链路把帧写成 AirPlay 视频流，浏览器解码不了；fMP4 是浏览器唯一零依赖能吃的容器。
 *
 * 线程模型：编码器回调在 MediaCodec 的 Handler 线程，WebSocket 发送在 server 自己的线程。
 * [Fmp4Muxer] 不是线程安全的，所以这里用 [frameLock] 串行化；发送本身交给 server 的队列。
 */
internal class WebCastHub(private val monotonicNanos: () -> Long = System::nanoTime) {

    /** 浏览器端拿到的视频只支持 H.264（MSE 对 HEVC 支持太差）。 */
    private val SUPPORTED_CODEC = VideoCodec.H264

    private val frameLock = Any()

    /**
     * 同一分片最多攒多久。
     *
     * 1s 一片（100–900KB）在弱网/热点下 TCP 突发大、音频被头阻塞；切成 150–300ms 小片后
     * 单帧小很多、音频能插队，丢片代价也小。到点后等下一帧到达、用它的 PTS 精确收尾再封片。
     */
    private val FRAGMENT_MAX_HOLD_MS = 150L

    /**
     * 静止尾帧兜底：编码器停止出帧（低帧率界面/静止画面）超过这么久没新帧，就把 pending 吐出；
     * 否则最后一帧会滞留在 muxer 里，浏览器停在倒数第二帧。
     * 取值大于常见低帧率间隔（2fps=500ms），避免正常慢帧被切成近似时长。
     */
    private val FRAGMENT_IDLE_FLUSH_MS = 800L
    private val FLUSHER_POLL_MS = 100L
    private val flusherRunning = AtomicBoolean(false)
    @Volatile private var flusherThread: Thread? = null

    @Volatile private var server: WebCastServer? = null
    @Volatile private var muxer: Fmp4Muxer? = null
    @Volatile private var lastInit: ByteArray? = null

    /** 诊断：收到/发送/丢弃。 */
    private val framesIn = AtomicLong()
    private val bytesOut = AtomicLong()
    val receivedFrames: Long get() = framesIn.get()
    val sentBytes: Long get() = bytesOut.get()
    val droppedFrames: Long get() = server?.droppedFrames ?: 0L

    /** 累计「队列积压切流」次数（链路停顿信号；不含新客户端等关键帧时的丢帧）。 */
    val cutEvents: Long get() = server?.cutEvents ?: 0L

    /** 服务端累计「写阻塞 ≥200ms」事件数（链路停顿信号，自适应用）。 */
    val writeStallEvents: Long get() = server?.writeStallEvents ?: 0L
    val clientCount: Int get() = server?.clientCount ?: 0

    private val started = AtomicBoolean(false)

    /** Hub 自己的日志（关键帧请求等）；由 start() 注入，方便 WebCastHubTest 无 Android 依赖地断言。 */
    @Volatile private var hubLog: ((String) -> Unit)? = null

    /** 端口与资源由外部给出，Hub 只管生命周期。 */
    fun start(
        port: Int,
        assets: (String) -> ByteArray?,
        listener: WebCastServer.Listener,
        log: (String) -> Unit = {},
        access: BrowserAccess? = null,
        tls: BrowserTls? = null,
    ) {
        if (!started.compareAndSet(false, true)) {
            log("WebCast: 已在运行，忽略重复启动")
            return
        }
        audioLog = log
        hubLog = log
        // 每次启动都是一个新的投屏会话：静音状态、浏览器能力/编码不可用集合都不该从上一会话继承。
        audioSuspended = false
        audioEncoder.resetCapabilities()
        audioCodecId = -1
        audioRate = 0
        audioChannels = 0
        lastKeyframeRequestMs = 0L
        awaitingSourceKeyframe = false
        awaitingSourceSinceMs = 0L
        lastInit = null
        val nextMuxer = Fmp4Muxer(maxFragmentHoldMs = FRAGMENT_MAX_HOLD_MS)
        synchronized(frameLock) { muxer = nextMuxer }
        val nextServer = WebCastServer(port = port, assets = assets, log = log, access = access, tls = tls)
        // ping 在这里直接回 pong：心跳是传输层的事，不该让每个调用方各写一遍。
        // 用字符串判定而不是 org.json，是为了让 Hub 保持纯 JVM（可单测）。
        nextServer.setListener(object : WebCastServer.Listener {
            override fun onFirstClient() = listener.onFirstClient()
            override fun onClientJoining() {
                // registerClient 在 replayInit/加入 clients 之前回调：此时归零合成时间轴，避免旧时间轴分片先被新客户端收到。
                resetClientTimeline()
                resetClientAudioState()
            }
            override fun onClientJoined(continued: Boolean) {
                // 任意客户端注册（首个 / 接管刷新 / 宽限期重连）：
                // 1) onClientJoining 已清除旧音频和时间轴。
                // 2) 通知上层（控制器按会话是否运行决定启动/同步）；
                // 3) 新客户端在等关键帧（replayInit），源端静止时不会再有 emit → 必须在这里立刻请求 IDR；
                // 4) 补发当前音频档位，避免新页面 HUD 音频行为空。
                listener.onClientJoined(continued)
                requestKeyframeForNewClient(nextServer, continued)
                notifyAudioMode()
            }
            override fun onLastClient() = listener.onLastClient()
            override fun onText(json: String) {
                if (json.contains("\"t\":\"ping\"")) {
                    val ts = PING_TS.find(json)?.groupValues?.get(1)
                    if (ts != null) nextServer.sendText("{\"t\":\"pong\",\"ts\":$ts}")
                    return
                }
                listener.onText(json)
            }
        })
        try {
            nextServer.start()
        } catch (error: Throwable) {
            started.set(false)
            synchronized(frameLock) { muxer = null }
            throw error
        }
        server = nextServer
        log("WebCast: 监听端口 $port")
        startFlusher()
    }

    private fun startFlusher() {
        if (!flusherRunning.compareAndSet(false, true)) return
        flusherThread = Thread({ flushLoop() }, "WebCastHub-flush").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopFlusher() {
        flusherRunning.set(false)
        flusherThread?.interrupt()
        flusherThread = null
    }

    /** 静止尾帧：muxer 里攒着样本且超过 idle 阈值没新帧 → 主动 flush 并广播。 */
    private fun flushLoop() {
        while (flusherRunning.get()) {
            try {
                Thread.sleep(FLUSHER_POLL_MS)
            } catch (e: InterruptedException) {
                return
            }
            val out = server ?: continue
            try {
                synchronized(frameLock) {
                    // 源切换后新源若静止/没有帧，onFrame 不会触发超时重试；后台线程兜底重试请求 IDR。
                    if (awaitingSourceKeyframe) retryKeyframeIfSourceSwitchStalled()
                    val sink = muxer ?: return@synchronized
                    val nowUs = System.nanoTime() / 1000L
                    if (sink.pendingIdleUs(nowUs) < FRAGMENT_IDLE_FLUSH_MS * 1000L) return@synchronized
                    val fragment = sink.flushIdle() ?: return@synchronized
                    // 兜底：极少数「还没发过 INIT 就有可分片」的路径也不能先发媒体帧。
                    sendInitIfNeeded(out, sink)
                    emit(out, fragment, sink)
                }
            } catch (t: Throwable) {
                // 单次 flush 失败不能杀掉后台线程；下一轮继续。
            }
        }
    }

    fun stop() {
        // 静音/能力状态属于会话：停止即复位（即使 stop 在未启动时被调用也保持干净）。
        audioSuspended = false
        if (!started.compareAndSet(true, false)) return
        stopFlusher()
        val current = server
        server = null
        runCatching { current?.stop() }
        synchronized(frameLock) { muxer = null }
        lastInit = null
        runCatching { audioEncoder.release() }
        audioCodecId = -1
        audioRate = 0
        audioChannels = 0
        lastKeyframeRequestMs = 0L
        awaitingSourceKeyframe = false
        awaitingSourceSinceMs = 0L
    }

    val running: Boolean get() = started.get()

    /**
     * 编码器每出一帧调用一次。
     *
     * [codec] 不是 H.264 时直接忽略——不是错误，只是当前浏览器端吃不下。
     */
    fun onFrame(data: ByteArray, ptsUs: Long, codecId: Int) {
        val out = server ?: return
        // 只吃 H.264：HEVC 在大多数车机浏览器的 MSE 里不可用，硬塞进去只会让 SourceBuffer 报错。
        if (codecId != SUPPORTED_CODEC.wireId) {
            droppedFramesByCodec++
            return
        }
        framesIn.incrementAndGet()
        synchronized(frameLock) {
            val sink = muxer ?: return
            // 视频源切换：新源先出的 P 帧不能进 muxer（既防跨源参考帧花屏/绿屏，也避免时间轴空洞）。
            if (awaitingSourceKeyframe) {
                if (!annexBHasIdr(data)) {
                    retryKeyframeIfSourceSwitchStalled()
                    return
                }
                awaitingSourceKeyframe = false
            }
            // 先 push 再查 INIT：首帧带 SPS/PPS 时，initSegment() 在 push 之前恒为 null；
            // 旧顺序会让首帧的 INIT 永远发不出去，静止尾帧 / idle flush 先发走 0x05 → 浏览器丢弃。
            // 顺序约定：INIT_old → 旧分片 →（push 解析到新 SPS/PPS 时）INIT_new → 新 IDR 分片。
            val fragment = sink.push(data, ptsUs, nowUs = System.nanoTime() / 1000L)
            if (fragment != null) emit(out, fragment, sink)
            // 首帧：这里发出 INIT；参数集变更：旧分片已发完，这里发出新 INIT（早于新 IDR 被吐出）。
            sendInitIfNeeded(out, sink)
        }
    }

    /** 只在 init 变化时下发 0x01；muxer 缓存了 init，引用比较即可（不必每次比较字节）。 */
    private fun sendInitIfNeeded(out: WebCastServer, sink: Fmp4Muxer) {
        val init = sink.initSegment() ?: return
        if (init === lastInit) return
        lastInit = init
        out.sendVideoInit(init)
    }

    /** 新客户端接入：把合成时间轴归零（新页面 MSE 从 currentTime=0 起播，分片必须从 0 计时）。 */
    private fun resetClientTimeline() {
        synchronized(frameLock) {
            muxer?.resetTimeline()
        }
    }

    /**
     * 视频源切换（首页 ↔ 全屏地图/恢复首页）：新源在 IDR 前的 P 帧在**进 muxer 之前**丢弃。
     *
     * 为什么必须在 muxer 之前丢：若先入 muxer 再由 `WebCastServer.offerMedia` 丢，合成时间轴已经为被丢分片
     * 推进了 `tfdt`，客户端会看到一个时间缺口（`buffered` 2 段 → 触发 GAP/误判链路停顿并降码率/降音频档）。
     * 在 muxer 前丢则时间轴不为这些 P 帧推进。**不**把服务端客户端置为 awaitingKeyframe：旧源 pending 的
     * 最后一个合法分片会在新源 IDR 到达时被封出并发送，服务端若在等关键帧会把它一起丢掉 → 同样造成时间轴空洞。
     */
    fun awaitKeyframe(reason: String) {
        if (server == null) return
        awaitingSourceKeyframe = true
        awaitingSourceSinceMs = System.currentTimeMillis()
        hubLog?.invoke("视频源切换（$reason）→ 等待关键帧")
    }

    /** 源切换后 800ms 仍没有 IDR：再请求一次编码器出关键帧（避免新源静止/同步帧请求丢失导致永久丢 P 帧）。 */
    private fun retryKeyframeIfSourceSwitchStalled() {
        if (System.currentTimeMillis() - awaitingSourceSinceMs < KEYFRAME_SOURCE_SWITCH_TIMEOUT_MS) return
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestMs < KEYFRAME_REQUEST_MIN_GAP_MS) return
        lastKeyframeRequestMs = now
        hubLog?.invoke("视频源切换后没有等到 IDR → 再请求编码器 IDR")
        runCatching { onNeedsKeyframe?.invoke() }
    }

    /** Hub 侧的源切换门：muxer 之前拦下新源的非 IDR 帧（避免合成时间轴出现被丢分片的空洞）。 */
    @Volatile private var awaitingSourceKeyframe = false
    @Volatile private var awaitingSourceSinceMs = 0L

    /** Annex-B 帧里是否含 IDR（NAL type 5）。只用于源切换门，不做完整解析。 */
    private fun annexBHasIdr(data: ByteArray): Boolean {
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                val type = data[i + 3].toInt() and 0x1F
                if (type == 5) return true
                i += 3
            } else {
                i++
            }
        }
        return false
    }

    /**
     * 换编码器/分辨率时调用：丢掉旧 muxer，等新 SPS 到达后重新发 init。
     *
     * 画布尺寸不用传：fMP4 的尺寸来自 SPS，muxer 自己会解析；传进来的尺寸只会变成
     * 一份没人读的字段（之前就是这样，属于死代码）。
     */
    fun reset() {
        synchronized(frameLock) {
            muxer = Fmp4Muxer(maxFragmentHoldMs = FRAGMENT_MAX_HOLD_MS)
            lastInit = null
        }
        awaitingSourceKeyframe = false
        awaitingSourceSinceMs = 0L
    }

    @Volatile
    var droppedFramesByCodec: Long = 0L
        private set

    /**
     * 音频帧：系统采集的 PCM（48 kHz / 立体声 / int16 交错）。
     *
     * 送进 [BrowserAudioEncoder] 编成浏览器能直接解的形式：
     *  - Opus（默认，24~96 kbps）→ 每包一条消息，解码器跨包复用
     *  - 裸 PCM（兜底）→ int16 小端
     * 编码器/模式变化时先发一个 0x03 格式帧（带 codecId），浏览器据此切换解码路径。
     */
    @Volatile private var audioSuspended = false

    /** 当前是否处于浏览器静音（诊断/单测用）。 */
    internal val isAudioSuspended: Boolean get() = audioSuspended

    /** 浏览器静音时停发音频（不编码、不占带宽）；取消静音后恢复。 */
    private val audioLock = Any()

    // A client may unmute before the last bytes sent before mute reach it. Echo its
    // resume number on the new format in the same ordered stream as the audio packets.
    private var audioResume = 0
    private var acceptFromNanos = 0L
    fun setAudioSuspended(suspended: Boolean, resume: Int) = synchronized(audioLock) {
        if (suspended == audioSuspended) return@synchronized
        if (suspended) {
            if (resume != audioResume) return@synchronized
            audioEncoder.discardPending()
            server?.discardQueuedAudio()
        } else {
            val next = if (audioResume == Int.MAX_VALUE) 1 else audioResume + 1
            if (resume != next) return@synchronized
            audioResume = resume
            audioCodecId = -1
            acceptFromNanos = monotonicNanos()
        }
        audioSuspended = suspended
    }

    /** 新浏览器接入：页面默认未静音、能力以当前浏览器为准（清掉上一个浏览器上报的不可用编码）。 */
    private fun resetClientAudioState() = synchronized(audioLock) {
        audioSuspended = false
        audioResume = 0
        acceptFromNanos = monotonicNanos()
        audioEncoder.release()
        audioCodecId = -1
    }

    fun onAudio(samples: ShortArray, sampleRate: Int, channels: Int, capturedNanos: Long): Unit = synchronized(audioLock) {
        val out = server ?: return
        if (audioSuspended || capturedNanos < acceptFromNanos || out.clientCount == 0) return
        if (samples.isEmpty()) return
        if (sampleRate <= 0 || channels <= 0) return
        if (sampleRate != audioRate || channels != audioChannels) {
            audioRate = sampleRate
            audioChannels = channels
            audioCodecId = -1        // 强制重发格式帧
            audioFrames.set(0)
        }
        val chunks = audioEncoder.encode(samples, SystemClockElapsed())
        for (chunk in chunks) {
            if (chunk.codecId != audioCodecId) {
                audioCodecId = chunk.codecId
                if (audioEncoder.currentMode()?.codecId != chunk.codecId) notifyAudioMode()
                out.sendAudioFormat(chunk.codecId, sampleRate, channels, audioResume)
            }
            audioFrames.incrementAndGet()
            audioBytes.addAndGet(chunk.data.size.toLong())
            out.offerAudio(chunk.data, audioResume)
        }
    }

    /** 切换音频编码档位（自适应用）。下一次 encode 生效。 */
    fun setAudioMode(mode: BrowserAudioEncoder.AudioMode) {
        audioEncoder.setMode(mode)
        notifyAudioMode()
    }

    /** 把当前音频档位告诉浏览器（HUD 的「音频」行显示）。 */
    fun notifyAudioMode() {
        val label = audioEncoder.currentMode()?.let(audioEncoder::resolve)?.label ?: "PCM"
        server?.sendText(WebCastJson.audio(label))
    }

    val audioMode: BrowserAudioEncoder.AudioMode? get() = audioEncoder.currentMode()

    /** 浏览器解不了某种音频编码时调用：把该编码标记为不可用，之后退回 PCM。 */
    fun onAudioDecodeFailed(codecId: Int, resume: Int) = synchronized(audioLock) {
        if (audioSuspended || resume != audioResume) return@synchronized
        if (codecId != audioCodecId || codecId != BrowserAudioEncoder.AudioMode.OPUS_96.codecId) return@synchronized
        audioEncoder.discardPending()
        audioEncoder.markUnavailable(codecId)
        notifyAudioMode()
        audioCodecId = -1
    }

    @Volatile private var audioRate = 0
    @Volatile private var audioChannels = 0
    @Volatile private var audioCodecId = -1
    private val audioFrames = AtomicLong()
    private val audioBytes = AtomicLong()
    private val audioEncoder = BrowserAudioEncoder { message -> audioLog?.invoke(message) }
    @Volatile private var audioLog: ((String) -> Unit)? = null
    val sentAudioBytes: Long get() = audioBytes.get()

    private fun SystemClockElapsed(): Long = System.nanoTime() / 1000L

    /**
     * 把失败原因告诉浏览器。
     *
     * 为什么要有：没有它时用户只看到黑屏，分不清「没授权 Shizuku」「端口被占」「编码器起不来」。
     * 页面在提示层里直接显示这句。
     */
    fun notifyError(message: String) {
        val out = server ?: return
        runCatching { out.sendText(WebCastJson.error(message)) }
    }

    /** 丢帧恢复/新客户端接入：需要编码器立刻给一个 IDR。由 Controller 注入（避免 Hub 直接依赖 CarUiCaster）。 */
    @Volatile var onNeedsKeyframe: (() -> Unit)? = null
    @Volatile private var lastKeyframeRequestMs = 0L

    /**
     * IDR 限流用的毫秒时钟。
     *
     * 默认 `System.currentTimeMillis()`；单测可注入假时钟，精确验证「0.5s 内抑制 / 过后放行」，
     * 不依赖真实 sleep（慢 CI 下真实时钟曾导致该测试偶发失败）。
     */
    @Volatile internal var keyframeClockMs: () -> Long = { System.currentTimeMillis() }

    /** 常规 IDR 请求（切流/缺口恢复）的最小间隔。 */
    private val KEYFRAME_REQUEST_MIN_GAP_MS = 800L

    /** 视频源切换后等待新源 IDR 的超时重试间隔。 */
    private val KEYFRAME_SOURCE_SWITCH_TIMEOUT_MS = 800L

    /**
     * 新客户端接入触发 IDR 的最小间隔。
     *
     * 比常规 800ms 更短（接管/刷新时应尽快出帧），但**不能直接清零限流**：否则持有 PIN 的客户端
     * 通过快速重连循环可以无限强制编码器出大 IDR（带宽 DoS）。0.5s 下限既保证正常接管即时响应，
     * 又把重连风暴限制在 ≤2 次/秒。
     */
    private val KEYFRAME_JOIN_MIN_GAP_MS = 500L

    /**
     * 新客户端加入：重置限流后立即请求一次 IDR。
     *
     * 关键：新客户端在 `replayInit` 后 `awaitingKeyframe=true`，而 `maybeRequestKeyframe` 原先只在
     * emit（有新分片）时调用；源端静止（全屏地图停稳）时没有 emit → 永远不请求 IDR，新页面永久等待。
     * 所以客户端注册回调里必须直接请求，不受上一次请求/切流的 800ms 限流影响。
     */
    private fun requestKeyframeForNewClient(out: WebCastServer, continued: Boolean) {
        maybeRequestKeyframe(
            out,
            reason = if (continued) "新浏览器接入（接管/刷新）" else "新浏览器接入（宽限期重连）",
            minGapMs = KEYFRAME_JOIN_MIN_GAP_MS,
        )
    }

    private fun maybeRequestKeyframe(
        out: WebCastServer,
        reason: String = "客户端缺关键帧",
        minGapMs: Long = KEYFRAME_REQUEST_MIN_GAP_MS,
    ) {
        if (!out.needsKeyframe()) return
        val now = keyframeClockMs()
        // 首次请求 lastKeyframeRequestMs=0（epoch 之前）→ now-0 远大于任何间隔，天然放行。
        if (now - lastKeyframeRequestMs < minGapMs) return
        lastKeyframeRequestMs = now
        hubLog?.invoke("$reason → 请求编码器 IDR（队列 ${out.queuedFrames()}）")
        runCatching { onNeedsKeyframe?.invoke() }
    }

    private fun emit(out: WebCastServer, fragment: ByteArray, sink: Fmp4Muxer) {
        val keyframe = sink.lastFragmentStartsWithKeyFrame
        bytesOut.addAndGet(fragment.size.toLong())
        out.offerMedia(fragment, keyframe)
        maybeRequestKeyframe(out)
    }

    private val PING_TS = Regex("\"ts\"\\s*:\\s*(\\d+)")

    /** 诊断用的一行摘要。 */
    fun diagnosticLine(): String =
        "frames=$framesIn init=${if (lastInit == null) "no" else "yes"} bytes=$bytesOut " +
            "dropped=${droppedFrames} codecDropped=$droppedFramesByCodec viewers=$clientCount " +
            "audio=${audioRate}Hz/${audioChannels}ch frames=${audioFrames.get()} bytes=${audioBytes.get()}"
}
