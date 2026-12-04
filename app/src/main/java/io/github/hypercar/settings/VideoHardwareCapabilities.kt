package io.github.hypercar.settings

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/** General preflight only. Each actual producer still validates its real size/rate and configure/start. */
internal object VideoHardwareCapabilities {
    private val codecInfos by lazy { runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrNull() }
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

    fun realtimeSupport(video: MediaCodecInfo.VideoCapabilities, width: Int, height: Int, fps: Int): HardwareVideoSupport =
        runCatching {
            if (!video.areSizeAndRateSupported(width, height, fps.toDouble())) return HardwareVideoSupport.UNSUPPORTED
            val target = MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, fps)
            HardwareVideoSupport.fromPerformancePoints(video.supportedPerformancePoints) { it.covers(target) }
        }.getOrDefault(HardwareVideoSupport.UNSUPPORTED)
}
