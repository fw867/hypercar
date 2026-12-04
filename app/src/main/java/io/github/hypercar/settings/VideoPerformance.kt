package io.github.hypercar.settings

data class VideoReceiverTarget(
    val source: String,
    val width: Int,
    val height: Int,
    val maxFps: Int?,
    val peer: String? = null,
    val hevcAllowed: Boolean? = null,
) {
    internal fun applyTo(request: VideoEncodingPlan): VideoEncodingPlan =
        VideoEncodingPlan.fit(width, height, request.fps).copy(fps = request.fps).withReceiverMaxFps(maxFps)
}

data class VideoEncodingSelection(
    val requested: VideoEncodingPlan,
    val selected: VideoEncodingPlan,
    val mode: VideoEncoderMode,
    val configuredFps: Int,
    val realtimeGuaranteed: Boolean,
) {
    internal fun performance(receiver: VideoReceiverTarget?): VideoPerformance =
        VideoPerformance.forEncoder(receiver?.applyTo(requested.copy(fps = configuredFps)) ?: requested,
            selected, mode, realtimeGuaranteed)
}

/** Actual producer status within one connection, scoped to the receiving car. */
data class VideoSourceStatus(
    val source: String,
    val peer: String,
    val encoding: VideoEncodingSelection? = null,
    val unavailable: Boolean = false,
) {
    internal fun performance(receiver: VideoReceiverTarget): VideoPerformance? =
        if (unavailable) VideoPerformance.CANNOT_START else encoding?.performance(receiver)
}

enum class VideoPerformance(val label: String) {
    SMOOTH("流畅"),
    STUTTER_WHILE_INTERACTING("操作时卡顿"),
    VERY_CHOPPY("非常卡顿"),
    CANNOT_START("无法启动");

    companion object {
        internal fun forEncoder(request: VideoEncodingPlan, actual: VideoEncodingPlan, mode: VideoEncoderMode,
            realtimeGuaranteed: Boolean = true,
        ): VideoPerformance {
            if (mode == VideoEncoderMode.SOFTWARE_ONLY || !realtimeGuaranteed) return VERY_CHOPPY
            if (actual.width == request.width && actual.height == request.height && actual.fps >= request.fps) return SMOOTH
            val pixels = actual.width.toLong() * actual.height
            val requestedPixels = request.width.toLong() * request.height
            return if (pixels * 2 >= requestedPixels && actual.fps >= request.fps.coerceAtMost(30)) {
                STUTTER_WHILE_INTERACTING
            } else VERY_CHOPPY
        }

    }
}
