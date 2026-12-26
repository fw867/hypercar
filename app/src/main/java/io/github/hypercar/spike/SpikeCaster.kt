package io.github.hypercar.spike

import android.media.MediaCodec
import android.media.MediaCodecList
import io.github.hypercar.settings.HardwareVideoSupport
import io.github.hypercar.settings.VideoCodec
import io.github.hypercar.settings.VideoCodecPolicy
import io.github.hypercar.settings.VideoEncoderMode
import io.github.hypercar.settings.VideoHardwareCapabilities
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.core.MapProjectionStatistics
import io.github.hypercar.core.RustCoreBridge

/**
 * Production D1/D2 encoder: Surface → hardware HEVC / AVC fallback → explicit-codec JNI.
 *
 * Virtual displays are owned by the shell service; this class owns only encoding resources.
 *
 * 关键细节（踩了会表现为「编码器在跑、车机还是待机卡片」）：
 *  - 首帧必须带 SPS/PPS——`screen.rs` 只有看到 SPS/PPS 才发 VideoConfig，否则丢帧；
 *    这里用 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` + 自己把 csd 拼到关键帧前面，双保险。
 *  - `nativeSetVideoSize` 只改画布宽高，不触发 VideoConfig；先调它，帧里再带 SPS。
 */
class SpikeCaster(
    private val width: Int = 1920,
    private val height: Int = 720,
    private val fps: Int = 60,
    private val bitrate: Int = 8_000_000,
    private val tag: String = "S3",
    val preferredCodec: VideoCodec = VideoCodec.H264,
    val receiverRateLimited: Boolean = false,
    private val independentOutput: ((ByteArray, Long, VideoCodec) -> Unit)? = null,
    val encoderMode: VideoEncoderMode = VideoEncoderMode.PLATFORM,
    engineToken: Long = 0L,
    private val projectionTimestamps: Boolean = false,
) {

    private val lock = Any()
    private val frameAdmission = VideoFrameAdmission(engineToken)
    internal val videoEngineToken get() = frameAdmission.binding.engineToken
    internal val videoBinding get() = frameAdmission.binding
    private var codec: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    private var thread: HandlerThread? = null

    @Volatile
    private var running = false

    /** P2：双屏切源时暂停/恢复本编码器向 Rust 推帧（编码器本身继续跑，切换时只需 requestSyncFrame）。 */
    @Volatile
    private var pushing = true

    private val csdFromConfig = java.io.ByteArrayOutputStream()
    private val csdFromFormat = java.io.ByteArrayOutputStream()

    private val outputStatistics = VideoOutputStatistics()
    @Volatile internal var mapProjectionStatistics: MapProjectionStatistics? = null
    @Volatile internal var encodedFrameCount = 0L
        private set
    @Volatile internal var firstEncodedAtMs = 0L
        private set
    @Volatile internal var firstFrameTrace: MainScreenFirstFrame? = null
        private set
    private var loggedTraceKey = false
    private data class FirstKeyLog(val trace: MainScreenFirstFrame, val ptsUs: Long, val bytes: Int, val uptimeMs: Long)
    private var lastPtsUs = 0L
    private var ptsUnitWarned = false

    private val latencies = LongArray(2048)
    private var latIdx = 0
    private val gaps = LongArray(2048)
    private var gapIdx = 0

    @Volatile var actualCodec: VideoCodec = VideoCodec.H264
        private set

    val isRunning: Boolean get() = running

    /** 编码器 InputSurface：可以由 shell UserService 拿去建屏（S3 推荐路径）。 */
    val encoderSurface: Surface? get() = inputSurface

    /** P2：切源时暂停/恢复推帧；暂停期间仍排空编码器，恢复时先请求关键帧。 */
    fun setPushing(enabled: Boolean) {
        synchronized(lock) {
            if (pushing != enabled) {
                if (!enabled) mapProjectionStatistics?.stop()
                val mapRun = if (enabled) mapProjectionStatistics?.start(videoEngineToken) else null
                outputStatistics.setActive(mapRun?.startedAtNs ?: System.nanoTime(), enabled)
                resetOutputTiming()
            }
            if (enabled && !pushing) frameAdmission.requireKeyFrame()
            pushing = enabled
        }
    }

    internal fun traceFirstFrame(trace: MainScreenFirstFrame?) = synchronized(lock) {
        firstFrameTrace = trace
        loggedTraceKey = false
    }

    internal fun rebindVideoEngine(engineToken: Long, trace: MainScreenFirstFrame?) = synchronized(lock) {
        traceFirstFrame(trace)
        // Self-rendered virtual displays and the fullscreen compositor use a monotonic
        // surface timestamp. A callback already queued by MediaCodec can start after this bind.
        val mapRun = if (pushing) mapProjectionStatistics?.start(engineToken) else null
        val rebindAtNs = mapRun?.startedAtNs ?: System.nanoTime()
        outputStatistics.start(rebindAtNs, pushing)
        resetOutputTiming()
        if (independentOutput != null) return@synchronized
        // Publish the canvas before any keyframe can enter the replacement engine.
        if (pushing) RustCoreBridge.nativeSetVideoSize(width, height, engineToken)
        frameAdmission.requireKeyFrame(engineToken, earliestPresentationUs = rebindAtNs / 1_000)
        if (pushing) requestSyncFrame()
    }

    internal fun reportVideoSize(expectedEngineToken: Long = videoEngineToken) {
        if (independentOutput == null && expectedEngineToken != 0L && videoEngineToken == expectedEngineToken) {
            RustCoreBridge.nativeSetVideoSize(width, height, expectedEngineToken)
        }
    }

    /** P2：暂停/恢复编码器（MediaCodec suspend 丢帧，不释放 InputSurface/显示）。 */
    fun setSuspended(suspended: Boolean) {
        synchronized(lock) {
            runCatching {
                codec?.setParameters(
                    Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (suspended) 1 else 0)
                    },
                )
            }
        }
    }

    /** Commit a timeout against the same binding that delivers video to the engine. */
    internal fun pauseIfSilent(expected: VideoFrameAdmission.Binding, count: Long,
                               claim: () -> Boolean): Boolean = synchronized(lock) {
        if (!running || !pushing || !frameAdmission.stillSilent(expected, count) || !claim()) return@synchronized false
        setPushing(false)
        true
    }

    // A queued recovery may wait behind an engine rebind on the same codec.
    internal fun requestProjectionSync(expected: VideoFrameAdmission.Binding): Boolean = synchronized(lock) {
        if (!running || !pushing || frameAdmission.binding !== expected) return@synchronized false
        requestSyncFrame()
        true
    }

    /** 让编码器立即产出关键帧（切源后解码器需要 IDR + SPS/PPS 重新同步）。 */
    fun requestSyncFrame() {
        synchronized(lock) {
            runCatching {
                codec?.setParameters(
                    Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) },
                )
            }
        }
    }

    /** 只启编码器，不建屏（建屏交给 shell UserService / 调用方）。 */
    fun startEncoder(): String {
        if (running) return "已经在跑"
        val requestedCodec = if (encoderMode == VideoEncoderMode.SOFTWARE_ONLY) VideoCodec.H264 else preferredCodec
        VideoCodecPolicy.start(requestedCodec) { selected ->
            try { startEncoderForCodec(selected) }
            catch (error: Exception) {
                if (selected == VideoCodec.HEVC) SpikeReport.add(tag, "HEVC 硬件编码不可用，重建 H.264: ${error.message}")
                throw error
            }
        }
        return encoderStarted()
    }

    internal fun startHardwareEncoder(selected: VideoCodec, support: HardwareVideoSupport): String {
        check(encoderMode == VideoEncoderMode.HARDWARE_ONLY)
        if (running) return "已经在跑"
        startEncoderForCodec(selected, support)
        return encoderStarted()
    }

    private fun encoderStarted(): String =
        "编码器启动：${width}x${height}@${fps} codec=$actualCodec encoder=${codec?.name} mode=$encoderMode"

    private fun startEncoderForCodec(selected: VideoCodec, support: HardwareVideoSupport? = null) {
        actualCodec = selected
        fun surfaceFormat() = MediaFormat.createVideoFormat(selected.mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            if (receiverRateLimited || independentOutput == null) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val format = surfaceFormat().apply {
            // The independent instrument sender paces output and may need to replace an
            // unsent keyframe immediately after a showUI options update.
            setInteger(MediaFormat.KEY_PROFILE, if (selected == VideoCodec.HEVC) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain else MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            // Let MediaCodec choose the level required by the native size and frame rate.
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            // 低延迟：实时优先级、无 B 帧、0 帧输入缓冲；静止 100ms 补发上一帧，
            // 避免点击后的尾帧卡在编码器 pipeline 里。
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
            if (independentOutput == null) runCatching { setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, maxOf(100_000L, (1_000_000L + fps - 1) / fps)) }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
            }
        }
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence().filter { info ->
            val matchingMode = when (encoderMode) {
                VideoEncoderMode.SOFTWARE_ONLY -> info.isSoftwareOnly
                else -> info.isHardwareAccelerated && !info.isSoftwareOnly
            }
            if (!info.isEncoder || !matchingMode ||
                info.supportedTypes.none { it.equals(selected.mime, true) }) return@filter false
            runCatching {
                val caps = info.getCapabilitiesForType(selected.mime)
                val supportsHevc = selected != VideoCodec.HEVC ||
                    (caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain } &&
                        caps.isFormatSupported(format))
                supportsHevc && caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                    if (support == null) caps.videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble())
                    else VideoHardwareCapabilities.realtimeSupport(caps.videoCapabilities, width, height, fps) == support
            }.getOrDefault(false)
        }.map { it.name }
        if (encoderMode == VideoEncoderMode.PLATFORM) {
            val name = candidates.firstOrNull()
            val encoder = when {
                name != null -> MediaCodec.createByCodecName(name)
                selected == VideoCodec.HEVC -> error("no hardware HEVC Main Surface encoder for ${width}x${height}@$fps")
                else -> MediaCodec.createEncoderByType(selected.mime)
            }
            startCodec(encoder, selected, format, ::surfaceFormat)
            return
        }
        val names = candidates.toList()
        check(names.isNotEmpty()) { "no $encoderMode ${selected.mime} Surface encoder for ${width}x${height}@$fps" }
        VideoCodecPolicy.startFirstAvailable(names) { name ->
            startCodec(MediaCodec.createByCodecName(name), selected, format, ::surfaceFormat)
        }
    }

    private fun startCodec(encoder: MediaCodec, selected: VideoCodec, format: MediaFormat, surfaceFormat: () -> MediaFormat) {
        var enc = encoder
        codec = enc
        try {
            synchronized(lock) {
                csdFromConfig.reset()
                csdFromFormat.reset()
                frameAdmission.requireKeyFrame()
            }
            try {
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (t: Exception) {
                if (selected == VideoCodec.HEVC) throw t
                val name = enc.name
                SpikeReport.add(tag, "$name ${width}x${height}@$fps rejected (${t.message}); retry fresh AVC encoder with basic Surface format")
                enc.release()
                codec = null
                enc = MediaCodec.createByCodecName(name)
                codec = enc
                enc.configure(surfaceFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surface = enc.createInputSurface()
            inputSurface = surface
            // 把编码器输入面的帧率钉到配置值：设备/虚拟屏是 90Hz 时 Compose 会按 90 出帧，
            // 不钉要么被发送端丢帧成 45fps 抖动，要么 90~110fps 压垮 AirPlay 接收端。
            runCatching {
                surface.setFrameRate(
                    fps.toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            }
            val ht = HandlerThread("hypercar-spike-enc")
            thread = ht
            ht.start()
            val handler = Handler(ht.looper)
            enc.setCallback(callback(selected), handler)
            enc.start()

            synchronized(lock) {
                codec = enc
                inputSurface = surface
                thread = ht
                outputStatistics.start(System.nanoTime(), pushing)
                running = true
            }

            // 先对齐画布，再出帧（send_config 由帧里的 SPS/PPS 触发）
            if (pushing) reportVideoSize()
            val msg = "编码器启动：${width}x${height}@${fps} ${bitrate / 1000}kbps " +
                "surface=${surface.isValid} encoder=${enc.name}"
            SpikeReport.add(tag, msg)
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    fun stop() {
        val wasRunning = running
        running = false
        val output = synchronized(lock) {
            val now = System.nanoTime()
            outputStatistics.setActive(now, false)
            outputStatistics.total(now)
        }
        val retiredCodec = codec
        codec = null
        runCatching { retiredCodec?.stop() }
        runCatching { retiredCodec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { thread?.quitSafely() }
        codec = null
        inputSurface = null
        thread = null

        if (!wasRunning) return
        SpikeReport.add(
            tag,
            "停止：frames=${output.frames} 推流时长=${"%.1f".format(output.seconds)}s 平均fps=${"%.1f".format(output.fps)} " +
                "总字节=${output.bytes} 延迟=${SpikeReport.stats(ring(latencies, latIdx))}µs " +
                "帧间隔=${SpikeReport.stats(ring(gaps, gapIdx))}µs",
        )
    }

    private fun ring(src: LongArray, idx: Int): LongArray {
        val n = minOf(idx, src.size)
        if (n <= 0) return LongArray(0)
        val out = LongArray(n)
        for (i in 0 until n) out[i] = src[(idx - n + i).mod(src.size)]
        return out
    }

    internal fun deliverEncodedFrame(payload: ByteArray, ptsUs: Long, encodedCodec: VideoCodec,
                                     trace: MainScreenFirstFrame? = null, engineToken: Long = videoEngineToken) {
        if (independentOutput != null) independentOutput.invoke(payload, ptsUs, encodedCodec)
        else {
            RustCoreBridge.nativePushVideoFrameWithCodec(payload, ptsUs, encodedCodec.wireId,
                trace?.id ?: 0L, engineToken)
        }
    }

    private fun callback(encodedCodec: VideoCodec) = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Surface 输入模式下不应出现；出现就还回去，别让编码器卡住输入队列
            runCatching { codec.getInputBuffer(index)?.clear() }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val frameBinding = frameAdmission.binding
            val mapStats = mapProjectionStatistics
            val mapRun = mapStats?.currentRun
            var firstKey: FirstKeyLog? = null
            try {
                if (codec !== this@SpikeCaster.codec) return
                if (info.size > 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (projectionTimestamps && !config) synchronized(lock) {
                        if (pushing && codec === this@SpikeCaster.codec) frameBinding.observeProjectionFrame(info.presentationTimeUs)
                    }
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null) {
                        // Account for map output before a buffer copy can straddle a session change.
                        val matchingProjectionSubmission = !config && mapStats != null && synchronized(lock) {
                            mapRun != null && codec === this@SpikeCaster.codec && pushing &&
                                mapProjectionStatistics === mapStats && mapStats.encodedFrame(mapRun, info.presentationTimeUs)
                        }
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        if (config) {
                            synchronized(lock) { csdFromConfig.write(data) }
                            SpikeReport.add(tag, "codec-config ${data.size}B")
                        } else {
                            if (encodedFrameCount == 0L) firstEncodedAtMs = SystemClock.uptimeMillis()
                            encodedFrameCount++
                            if (!pushing) return
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val prefix = if (key) synchronized(lock) {
                                when {
                                    csdFromConfig.size() > 0 -> csdFromConfig.toByteArray()
                                    csdFromFormat.size() > 0 -> csdFromFormat.toByteArray()
                                    else -> null
                                }
                            } else {
                                null
                            }
                            val payload = if (prefix != null) prefix + data else data
                            val now = System.nanoTime()
                            // Never discard encoded reference frames. Rate limiting belongs before encoding.
                            synchronized(lock) {
                                if (codec === this@SpikeCaster.codec && pushing) {
                                    if (!frameAdmission.admit(frameBinding, key, info.presentationTimeUs)) {
                                        if (frameAdmission.takeReplacementSync(frameBinding, key, info.presentationTimeUs)) {
                                            requestSyncFrame()
                                        }
                                        return@synchronized
                                    }
                                    val trace = if (key && independentOutput == null) firstFrameTrace else null
                                    if (trace != null && !loggedTraceKey) {
                                        loggedTraceKey = true
                                        firstKey = FirstKeyLog(trace, info.presentationTimeUs, payload.size, SystemClock.uptimeMillis())
                                    }
                                    deliverEncodedFrame(payload, info.presentationTimeUs, encodedCodec, trace, frameBinding.engineToken)
                                    // Codec repeats are delivered output even when no new map composition produced them.
                                    if (mapProjectionStatistics === mapStats &&
                                        (mapStats == null || mapRun != null && mapStats.currentRun === mapRun)) {
                                        onFrame(info.presentationTimeUs, payload.size, now, matchingProjectionSubmission)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                SpikeReport.add(tag, "输出帧处理异常 ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { codec.releaseOutputBuffer(index, false) }
                firstKey?.let { it.trace.log("encoder_key", "ptsUs=${it.ptsUs} bytes=${it.bytes} codec=$encodedCodec", it.uptimeMs) }
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (codec !== this@SpikeCaster.codec) return
            SpikeReport.add(tag, "outputFormat: $format")
            synchronized(lock) { csdFromFormat.reset(); csdFromConfig.reset() }
            for (name in listOf("csd-0", "csd-1")) {
                val b = format.getByteBuffer(name) ?: continue
                val dup = b.duplicate()
                dup.position(0)
                val arr = ByteArray(dup.remaining())
                dup.get(arr)
                synchronized(lock) { csdFromFormat.write(arr) }
                SpikeReport.add(tag, "format $name=${arr.size}B")
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec !== this@SpikeCaster.codec) return
            SpikeReport.add(tag, "编码器错误: ${e.diagnosticInfo}（recoverable=${e.isRecoverable}）")
        }
    }

    private fun onFrame(ptsUs: Long, size: Int, nowNs: Long, matchingProjectionSubmission: Boolean) {
        var statsLine: String? = null
        synchronized(lock) {
            if (projectionTimestamps && !outputStatistics.acceptsPresentation(ptsUs, matchingProjectionSubmission)) return
            val latUs = nowNs / 1000 - ptsUs
            latencies[latIdx++ % latencies.size] = latUs
            if (!ptsUnitWarned && latUs < -1_000_000) {
                ptsUnitWarned = true
                SpikeReport.add(tag, "⚠ 延迟为负（${latUs}µs）——PTS 单位可能不是 µs，请检查")
            }
            if (lastPtsUs > 0 && ptsUs > lastPtsUs) {
                gaps[gapIdx++ % gaps.size] = ptsUs - lastPtsUs
            }
            lastPtsUs = ptsUs
            val period = outputStatistics.record(System.nanoTime(), size)
            if (period != null) {
                val projection = if (projectionTimestamps) "engine=$videoEngineToken " else ""
                statsLine = "fps=${"%.1f".format(period.fps)} frames=${outputStatistics.frames} kbps=${period.kbps.toInt()} " +
                    "${projection}lat=${SpikeReport.stats(ring(latencies, latIdx))}µs " +
                    "gap=${SpikeReport.stats(ring(gaps, gapIdx))}µs"
            }
        }
        statsLine?.let { SpikeReport.add(tag, it) }
    }

    private fun resetOutputTiming() {
        lastPtsUs = 0L
        latIdx = 0
        gapIdx = 0
        ptsUnitWarned = false
    }
}
