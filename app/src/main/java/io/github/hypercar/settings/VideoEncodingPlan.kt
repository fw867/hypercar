package io.github.hypercar.settings

import kotlin.math.roundToInt

enum class VideoEncoderMode { PLATFORM, HARDWARE_ONLY, SOFTWARE_ONLY }

internal enum class HardwareVideoSupport {
    UNSUPPORTED, UNGUARANTEED, UNKNOWN, GUARANTEED;

    companion object {
        fun <T> fromPerformancePoints(points: List<T>?, covers: (T) -> Boolean): HardwareVideoSupport = when {
            points == null -> UNKNOWN
            points.any(covers) -> GUARANTEED
            else -> UNGUARANTEED
        }
    }
}

internal data class EncoderAttempt(
    val plan: VideoEncodingPlan,
    val codec: VideoCodec,
    val mode: VideoEncoderMode,
    val support: HardwareVideoSupport? = null,
)

internal fun carWithProvisionalSourceMaxEdge(supportFor: (VideoEncodingPlan) -> HardwareVideoSupport): Int? {
    if (supportFor(VideoEncodingPlan(1920, 1080, 60, 160)) == HardwareVideoSupport.GUARANTEED) return null
    return listOf(1920 to 1080, 1280 to 720, 960 to 540).firstOrNull { (width, height) ->
        supportFor(VideoEncodingPlan(width, height, 30, 160)) >= HardwareVideoSupport.UNKNOWN
    }?.first ?: 640
}

/** Encode the receiver viewport at native size, aligned for H.264 4:2:0. */
data class VideoEncodingPlan(val width: Int, val height: Int, val fps: Int, val densityDpi: Int) {
    val bitrate: Int get() = (width.toLong() * height * fps / 5).coerceIn(2_000_000L, 8_000_000L).toInt()

    fun withReceiverMaxFps(limit: Int?): VideoEncodingPlan =
        if (limit != null && limit in 1 until fps) copy(fps = limit) else this

    /** Keep native resolution first, then try aligned canvases with the same orientation and aspect. */
    fun encoderCandidates(): List<VideoEncodingPlan> = buildList {
        add(this@VideoEncodingPlan)
        add(copy(fps = safeFps))
        val longest = maxOf(width, height)
        for (edge in listOf(longest, 2560, 1920, 1280, 960, 640).distinct()) {
            if (edge > longest) continue
            val scale = edge.toDouble() / longest
            fun aligned(pixels: Int) = (pixels * scale / 16).roundToInt().coerceIn(1, pixels / 16) * 16
            val w = aligned(width)
            val h = aligned(height)
            if (w == width && h == height) continue
            val candidate = copy(width = w, height = h,
                densityDpi = (densityDpi * w.toDouble() / width).roundToInt().coerceAtLeast(120))
            add(candidate)
            add(candidate.copy(fps = safeFps))
        }
    }.distinct()

    internal fun encoderAttempts(preferred: VideoCodec,
        supportFor: (VideoEncodingPlan, VideoCodec) -> Set<HardwareVideoSupport>,
    ): List<EncoderAttempt> {
        val candidates = encoderCandidates()
        val codecs = VideoCodecPolicy.candidates(preferred)
        val hardware = buildList {
            for (plan in candidates) for (codec in codecs) for (support in supportFor(plan, codec)) {
                val tryHardware = when (support) {
                    HardwareVideoSupport.GUARANTEED -> true
                    HardwareVideoSupport.UNKNOWN -> plan.fps == safeFps
                    HardwareVideoSupport.UNGUARANTEED -> plan.fps == safeFps && maxOf(plan.width, plan.height) <= 1280
                    HardwareVideoSupport.UNSUPPORTED -> false
                }
                if (tryHardware) add(EncoderAttempt(plan, codec, VideoEncoderMode.HARDWARE_ONLY, support))
            }
        }.sortedWith(compareByDescending<EncoderAttempt> { it.support }.thenBy { attempt ->
            if (attempt.support == HardwareVideoSupport.UNGUARANTEED) attempt.plan.width.toLong() * attempt.plan.height else 0L
        })
        return hardware + softwareCandidates(candidates).map { EncoderAttempt(it, VideoCodec.H264, VideoEncoderMode.SOFTWARE_ONLY) }
    }

    private fun softwareCandidates(candidates: List<VideoEncodingPlan>): List<VideoEncodingPlan> =
        candidates.filter { it.fps <= 30 && maxOf(it.width, it.height) <= 1280 }

    private val safeFps: Int get() = fps.coerceAtMost(30)

    internal fun fitCarWithSource(maxEdge: Int = 2560): VideoEncodingPlan {
        val divisor = maxOf(width, height, maxEdge)
        fun scale(pixels: Int) = ((pixels.toLong() * maxEdge / divisor).toInt() and -2).coerceAtLeast(2)
        return copy(width = scale(width), height = scale(height))
    }

    internal fun carWithSourcePlan(supportFor: (VideoEncodingPlan) -> HardwareVideoSupport): VideoEncodingPlan {
        var unknown: VideoEncodingPlan? = null
        var unguaranteed: VideoEncodingPlan? = null
        for (canvas in listOf(2560, 1920, 1280, 960, 640).map { fitCarWithSource(it) }.distinct()) {
            for (candidate in listOf(canvas, canvas.copy(fps = safeFps)).distinct()) {
                when (supportFor(candidate)) {
                    HardwareVideoSupport.GUARANTEED -> return candidate
                    HardwareVideoSupport.UNKNOWN -> if (candidate.fps == safeFps && unknown == null) unknown = candidate
                    HardwareVideoSupport.UNGUARANTEED -> if (candidate.fps == safeFps && maxOf(candidate.width, candidate.height) <= 1280) {
                        unguaranteed = candidate
                    }
                    HardwareVideoSupport.UNSUPPORTED -> Unit
                }
            }
        }
        return unknown ?: unguaranteed ?: fitCarWithSource(640).copy(fps = safeFps)
    }

    companion object {
        internal const val DEFAULT_FPS = 30

        fun fit(viewportWidth: Int, viewportHeight: Int, requestedFps: Int = DEFAULT_FPS): VideoEncodingPlan {
            // Reject pathological dimensions; do not apply a software encoding pixel budget.
            val w = viewportWidth.coerceIn(320, 16384)
            val h = viewportHeight.coerceIn(240, 16384)
            val outW = w / 2 * 2
            val outH = h / 2 * 2
            val dpi = if (w.toDouble() / h > 2.5) (outW * 240.0 / 2560).roundToInt() else 160
            return VideoEncodingPlan(outW, outH, requestedFps.coerceIn(20, 60), dpi.coerceIn(120, 240))
        }
    }
}
