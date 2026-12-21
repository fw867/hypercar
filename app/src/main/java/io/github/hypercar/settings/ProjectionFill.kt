package io.github.hypercar.settings

import io.github.hypercar.session.CarLifeSourcePolicy

internal enum class FillAction { IGNORE, CONFIRM, ENABLE, DISABLE }

internal fun fillAction(source: String, current: String, connected: Boolean, enable: Boolean,
                       confirmed: Boolean = false): FillAction = when {
    connected || source != current || !CarLifeSourcePolicy.isGateway(source) -> FillAction.IGNORE
    !enable -> FillAction.DISABLE
    !confirmed -> FillAction.CONFIRM
    else -> FillAction.ENABLE
}

/** Estimate the usual AVC source before connection. The live SPS and codec startup remain authoritative. */
internal fun fillTranscodeSupport(
    screen: CarWithDisplay?, fps: Int, preference: String,
    sourcePlan: (VideoEncodingPlan) -> VideoEncodingPlan = { it.fitCarWithSource() },
    support: (Boolean, VideoEncodingPlan, VideoCodec) -> HardwareVideoSupport,
): HardwareVideoSupport {
    if (screen == null) return HardwareVideoSupport.UNKNOWN
    val plan = VideoEncodingPlan.fit(screen.width, screen.height, fps).withReceiverMaxFps(screen.maxFps)
    val input = sourcePlan(plan)
    val output = plan.copy(fps = minOf(plan.fps, input.fps))
    val decoder = support(false, input, VideoCodec.H264)
    val preferred = VideoCodecPolicy.preferred(preference, screen.hevcAllowed == true)
    // Match Router's constrained AVC path. It retries HEVC only on startup failure.
    val limited = input != plan.fitCarWithSource()
    val first = if (limited) VideoCodec.H264 else preferred
    val encoder = support(true, output, first)
    val usable = if (encoder == HardwareVideoSupport.UNSUPPORTED && first != preferred) {
        support(true, output, preferred)
    } else encoder
    return minOf(decoder, usable)
}
