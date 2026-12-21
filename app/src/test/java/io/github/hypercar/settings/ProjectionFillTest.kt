package io.github.hypercar.settings

import io.github.hypercar.settings.HardwareVideoSupport.*
import org.junit.Assert.*
import org.junit.Test

class ProjectionFillTest {
    @Test fun reconnectRechecksHardwareWithoutInvalidatingOtherSources() {
        val shared = VideoHardwareCapabilities.shared
        assertSame(shared, VideoHardwareCapabilities.forProjection(false))
        assertNotSame(VideoHardwareCapabilities.forProjection(true), VideoHardwareCapabilities.forProjection(true))
        var probes = 0
        fun attempt() = VideoHardwareCapabilities {
            probes++
            if (probes == 1) error("codec service temporarily unavailable")
            emptyArray()
        }
        val plan = VideoEncodingPlan.fit(1920, 1080, 30)
        val first = attempt()
        repeat(2) { assertNull(first.estimatePerformance("carwith", plan, VideoCodec.H264)) }
        assertEquals(1, probes)
        assertEquals(VideoPerformance.VERY_CHOPPY, attempt().estimatePerformance("carwith", plan, VideoCodec.H264))
        assertEquals(2, probes)
        assertSame(shared, VideoHardwareCapabilities.forProjection(false))
    }

    @Test fun enablingRequiresConfirmationAndOnlyForTheCurrentIdleSource() {
        for (source in listOf("carwith", "system_carlife")) {
            assertEquals(FillAction.CONFIRM, fillAction(source, source, false, true))
            assertEquals(FillAction.DISABLE, fillAction(source, source, false, false))
            assertEquals(FillAction.ENABLE, fillAction(source, source, false, true, confirmed = true))
            assertEquals(FillAction.IGNORE, fillAction(source, source, true, true, confirmed = true))
        }
        assertEquals(FillAction.IGNORE, fillAction("carwith", "system_carlife", false, true, confirmed = true))
        for (source in listOf("car_ui", "browser", "yadea")) {
            assertEquals(FillAction.IGNORE, fillAction(source, source, false, true))
        }
    }

    @Test fun noDisplayOrMissingPerformancePointsIsNotProofOfInsufficientHardware() {
        assertEquals(UNKNOWN, fillTranscodeSupport(null, 60, "hevc") { _, _, _ -> error("no display") })
        assertEquals(UNKNOWN, fillTranscodeSupport(CarWithDisplay(1920, 720), 30, "h264") { _, _, _ -> UNKNOWN })
    }

    @Test fun checksTheFullOutputWithReceiverRateAndOnlyNegotiatedCodecs() {
        val screen = CarWithDisplay(2736, 800, 30, hevcAllowed = false)
        val support = { encode: Boolean, plan: VideoEncodingPlan, codec: VideoCodec ->
            assertEquals(if (encode) 2736 to 800 else 2560 to 748, plan.width to plan.height)
            assertEquals(30, plan.fps)
            if (!encode || codec == VideoCodec.HEVC) GUARANTEED else UNSUPPORTED
        }
        assertEquals(UNSUPPORTED, fillTranscodeSupport(screen, 60, "hevc", support = support))
        assertEquals(GUARANTEED, fillTranscodeSupport(screen.copy(hevcAllowed = true), 60, "hevc", support = support))
        assertEquals(UNGUARANTEED, fillTranscodeSupport(screen, 60, "h264") { _, _, _ -> UNGUARANTEED })
    }

    @Test fun limitedSourceUsesItsOwnDecodeSizeAndFrameBudgetAndTriesAvcFirst() {
        val screen = CarWithDisplay(2736, 800, 60, hevcAllowed = true)
        val limited = VideoEncodingPlan(1920, 560, 30, 160)
        for (decoder in HardwareVideoSupport.entries) {
            val result = fillTranscodeSupport(screen, 60, "hevc", { limited }) { encode, plan, codec ->
                assertEquals(30, plan.fps)
                assertEquals(VideoCodec.H264, codec)
                assertEquals(if (encode) 2736 to 800 else 1920 to 560, plan.width to plan.height)
                if (encode) GUARANTEED else decoder
            }
            assertEquals(decoder, result)
        }
    }

    @Test fun compatibleAvcDoesNotMaskInsufficientNegotiatedHevcOutput() {
        val screen = CarWithDisplay(1920, 720, 60, hevcAllowed = true)
        assertEquals(UNSUPPORTED, fillTranscodeSupport(screen, 60, "hevc") { encode, _, codec ->
            if (encode && codec == VideoCodec.HEVC) UNSUPPORTED else GUARANTEED
        })
        assertEquals(GUARANTEED, fillTranscodeSupport(screen, 60, "hevc", { it.copy(fps = 30) }) { encode, _, codec ->
            if (encode && codec == VideoCodec.H264) UNSUPPORTED else GUARANTEED
        })
    }
}
