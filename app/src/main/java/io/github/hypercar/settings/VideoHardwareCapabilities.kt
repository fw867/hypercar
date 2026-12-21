package io.github.hypercar.settings

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/** General preflight only. Each actual producer still validates its real size/rate and configure/start. */
internal class VideoHardwareCapabilities(
    readCodecs: () -> Array<MediaCodecInfo> = { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos },
) {
    private val codecInfos by lazy { runCatching(readCodecs).getOrNull() }
    private val hardwareCodecs by lazy {
        codecInfos.orEmpty().filter { it.isHardwareAccelerated && !it.isSoftwareOnly }
    }
    private val hardwareCapabilities by lazy {
        hardwareCodecs.flatMap { info -> VideoCodec.entries.mapNotNull { codec ->
            if (info.supportedTypes.none { it.equals(codec.mime, ignoreCase = true) }) return@mapNotNull null
            val caps = runCatching { info.getCapabilitiesForType(codec.mime) }.getOrNull() ?: return@mapNotNull null
            if (info.isEncoder && MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) return@mapNotNull null
            if (codec == VideoCodec.HEVC && caps.profileLevels.none { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }) {
                return@mapNotNull null
            }
            (info.isEncoder to codec) to caps.videoCapabilities
        } }.groupBy({ it.first }, { it.second })
    }

    val hevcEncoderAvailable: Boolean get() = hardwareCapabilities.containsKey(true to VideoCodec.HEVC)

    fun encoderSupport(plan: VideoEncodingPlan, codec: VideoCodec): Set<HardwareVideoSupport> =
        hardwareSupport(true, codec, plan).toSet()

    fun projectionFillSupport(source: String, display: CarWithDisplay?): HardwareVideoSupport {
        if (display == null || codecInfos == null) return HardwareVideoSupport.UNKNOWN
        val preference = VideoCodecPolicy.forHardware(SettingsStore.videoCodec, hevcEncoderAvailable)
        return fillTranscodeSupport(display, SettingsStore.videoFps, preference, {
            if (source == "carwith") carWithSourcePlan(it) else it.fitCarWithSource()
        }) { encode, plan, codec ->
            val format = transcodeFormat(encode, codec.mime, plan.width, plan.height, plan.fps)
            hardwareCodecs.filter { info ->
                info.isEncoder == encode && info.supportedTypes.any { it.equals(codec.mime, ignoreCase = true) }
            }.maxOfOrNull { info ->
                runCatching { transcodeSupport(info, codec.mime, format, plan.fps) }
                    .getOrDefault(HardwareVideoSupport.UNKNOWN)
            } ?: HardwareVideoSupport.UNSUPPORTED
        }
    }

    fun estimatePerformance(source: String, plan: VideoEncodingPlan, preferred: VideoCodec): VideoPerformance? {
        val codecs = codecInfos ?: return null
        return when (source) {
            "car_ui" -> {
                val attempt = plan.encoderAttempts(preferred, ::encoderSupport).firstOrNull { attempt ->
                    val candidate = attempt.plan
                    attempt.mode == VideoEncoderMode.HARDWARE_ONLY ||
                    codecs.any { info -> info.isEncoder && info.isSoftwareOnly && runCatching {
                        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in caps.colorFormats &&
                            caps.videoCapabilities.areSizeAndRateSupported(candidate.width, candidate.height, candidate.fps.toDouble())
                    }.getOrDefault(false) }
                } ?: return VideoPerformance.CANNOT_START
                VideoPerformance.forEncoder(plan, attempt.plan, attempt.mode,
                    realtimeGuaranteed = attempt.support == HardwareVideoSupport.GUARANTEED)
            }
            "carwith" -> {
                val nativeSource = plan.fitCarWithSource()
                val source = carWithSourcePlan(plan)
                val outputGrade = if (source == nativeSource && maxOf(plan.width, plan.height) > 2560 &&
                    VideoCodecPolicy.candidates(preferred).none { HardwareVideoSupport.GUARANTEED in encoderSupport(plan, it) }) {
                    VideoPerformance.STUTTER_WHILE_INTERACTING
                } else VideoPerformance.SMOOTH
                val sourceGrade = if (avcPairSupport(source) == HardwareVideoSupport.GUARANTEED) {
                    VideoPerformance.forEncoder(nativeSource, source, VideoEncoderMode.HARDWARE_ONLY)
                } else VideoPerformance.VERY_CHOPPY
                maxOf(sourceGrade, outputGrade)
            }
            "system_carlife" -> when {
                supportsAvcPair(plan.width, plan.height, plan.fps) -> VideoPerformance.SMOOTH
                supportsAvcPair(plan.width, plan.height, plan.fps.coerceAtMost(30)) ->
                    VideoPerformance.STUTTER_WHILE_INTERACTING
                else -> VideoPerformance.VERY_CHOPPY
            }
            else -> null
        }
    }

    fun carWithSourcePlan(plan: VideoEncodingPlan): VideoEncodingPlan = plan.carWithSourcePlan(::avcPairSupport)

    private fun supportsAvcPair(width: Int, height: Int, fps: Int): Boolean =
        avcPairSupport(VideoEncodingPlan(width, height, fps, 160)) == HardwareVideoSupport.GUARANTEED

    private fun avcPairSupport(plan: VideoEncodingPlan): HardwareVideoSupport = minOf(
        hardwareSupport(true, VideoCodec.H264, plan).maxOrNull() ?: HardwareVideoSupport.UNSUPPORTED,
        hardwareSupport(false, VideoCodec.H264, plan).maxOrNull() ?: HardwareVideoSupport.UNSUPPORTED,
    )

    // Conservative prewarm fallback before CarWith receives a cached or live viewport.
    val carWithProvisionalSourceMaxEdge: Int? by lazy {
        carWithProvisionalSourceMaxEdge(::avcPairSupport)
    }

    private fun hardwareSupport(encode: Boolean, codec: VideoCodec, plan: VideoEncodingPlan): Sequence<HardwareVideoSupport> =
        hardwareCapabilities[encode to codec].orEmpty().asSequence().map { capability ->
            realtimeSupport(capability, plan.width, plan.height, plan.fps)
        }

    companion object {
        val shared = VideoHardwareCapabilities()

        // A temporary codec service failure must not pin a later forced-fill session
        // to the previous budget. Other producers keep their existing cached probe.
        fun forProjection(forceFill: Boolean) = if (forceFill) VideoHardwareCapabilities() else shared

        // Keep the settings preflight and actual MediaCodec configuration in sync.
        fun transcodeFormat(encode: Boolean, mime: String, width: Int, height: Int, fps: Int): MediaFormat =
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (encode) {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain else MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_BIT_RATE, (width.toLong() * height * fps / 12).coerceIn(4_000_000, 24_000_000).toInt())
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                } else {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

        fun transcodeSupport(info: MediaCodecInfo, mime: String, format: MediaFormat, fps: Int): HardwareVideoSupport {
            val caps = info.getCapabilitiesForType(mime)
            if ((info.isEncoder && MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) ||
                !caps.isFormatSupported(format)) return HardwareVideoSupport.UNSUPPORTED
            return queryRealtimeSupport(caps.videoCapabilities, format.getInteger(MediaFormat.KEY_WIDTH),
                format.getInteger(MediaFormat.KEY_HEIGHT), fps)
        }

        fun realtimeSupport(video: MediaCodecInfo.VideoCapabilities, width: Int, height: Int, fps: Int): HardwareVideoSupport =
            runCatching { queryRealtimeSupport(video, width, height, fps) }.getOrDefault(HardwareVideoSupport.UNSUPPORTED)

        private fun queryRealtimeSupport(video: MediaCodecInfo.VideoCapabilities, width: Int, height: Int, fps: Int): HardwareVideoSupport {
            if (!video.areSizeAndRateSupported(width, height, fps.toDouble())) return HardwareVideoSupport.UNSUPPORTED
            val target = MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, fps)
            return HardwareVideoSupport.fromPerformancePoints(video.supportedPerformancePoints) { it.covers(target) }
        }
    }
}
