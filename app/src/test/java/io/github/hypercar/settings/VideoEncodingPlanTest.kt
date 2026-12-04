package io.github.hypercar.settings

import org.junit.Assert.*
import org.junit.Test

class VideoEncodingPlanTest {
    @Test fun provisionalCarWithAllowsSixtyOnlyForAPairThatGuaranteesIt() {
        assertEquals(null, carWithProvisionalSourceMaxEdge { HardwareVideoSupport.GUARANTEED })
        assertEquals(1920, carWithProvisionalSourceMaxEdge { HardwareVideoSupport.UNKNOWN })
        assertEquals(1280, carWithProvisionalSourceMaxEdge { plan ->
            if (plan.width <= 1280) HardwareVideoSupport.UNKNOWN else HardwareVideoSupport.UNSUPPORTED
        })
    }

    @Test fun smallerRealtimeCanvasCanKeepTheRequestedFrameRate() {
        val request = VideoEncodingPlan.fit(2736, 800, 60)
        val smaller = request.encoderCandidates().first { it.width == 1920 }
        assertEquals(560, smaller.height)
        assertEquals(60, smaller.fps)
    }

    @Test fun realtimeAvcWinsWhenOnlyThePreferredHevcLacksCoverage() {
        val request = VideoEncodingPlan.fit(2736, 800)
        val attempts = request.encoderAttempts(VideoCodec.HEVC) { plan, codec ->
            setOf(when {
                plan == request && codec == VideoCodec.H264 -> HardwareVideoSupport.GUARANTEED
                plan.fps == 30 && codec == VideoCodec.HEVC -> HardwareVideoSupport.GUARANTEED
                else -> HardwareVideoSupport.UNSUPPORTED
            })
        }
        assertEquals(EncoderAttempt(request, VideoCodec.H264, VideoEncoderMode.HARDWARE_ONLY,
            HardwareVideoSupport.GUARANTEED), attempts.first())
        assertTrue(attempts.none { it.plan == request && it.codec == VideoCodec.HEVC })
    }

    @Test fun unknownHardwareKeepsASafeRateAndPrecedesSoftware() {
        val request = VideoEncodingPlan.fit(2736, 800)
        val attempts = request.encoderAttempts(VideoCodec.HEVC) { plan, codec ->
            setOf(when {
                plan.width == 1280 && codec == VideoCodec.H264 -> HardwareVideoSupport.UNKNOWN
                else -> HardwareVideoSupport.UNSUPPORTED
            })
        }
        val first = attempts.first()
        assertEquals(VideoEncoderMode.HARDWARE_ONLY, first.mode)
        assertEquals(VideoCodec.H264, first.codec)
        assertEquals(30, first.plan.fps)
        assertTrue(attempts.drop(1).all { it.mode == VideoEncoderMode.SOFTWARE_ONLY })
    }

    @Test fun emptyPerformancePointsDenyTheGuaranteeWhileMissingPointsKeepTheFallback() {
        assertEquals(HardwareVideoSupport.UNKNOWN, HardwareVideoSupport.fromPerformancePoints<Boolean>(null) { it })
        assertEquals(HardwareVideoSupport.UNGUARANTEED, HardwareVideoSupport.fromPerformancePoints(emptyList<Boolean>()) { it })
        assertEquals(HardwareVideoSupport.UNGUARANTEED, HardwareVideoSupport.fromPerformancePoints(listOf(false)) { it })
        assertEquals(HardwareVideoSupport.GUARANTEED, HardwareVideoSupport.fromPerformancePoints(listOf(false, true)) { it })
    }

    @Test fun emptyPerformancePointsStillAllowTheSmallestViableHardwareAttemptBeforeSoftware() {
        val mode = HardwareVideoSupport.fromPerformancePoints(emptyList<Boolean>()) { it }
        val request = VideoEncodingPlan.fit(2736, 800)
        val attempts = request.encoderAttempts(VideoCodec.H264) { plan, _ ->
            if (plan.width in 960..1920) setOf(mode) else emptySet()
        }
        assertEquals(EncoderAttempt(VideoEncodingPlan(960, 288, 30, 120), VideoCodec.H264,
            VideoEncoderMode.HARDWARE_ONLY, HardwareVideoSupport.UNGUARANTEED), attempts.first())
        assertTrue(attempts.drop(2).all { it.mode == VideoEncoderMode.SOFTWARE_ONLY })
    }

    @Test fun unknownHardwareComponentCanBackUpTheRatedComponentForTheSameCodecAndCanvas() {
        val request = VideoEncodingPlan.fit(1280, 720, 30)
        val attempts = request.encoderAttempts(VideoCodec.H264) { plan, _ ->
            if (plan == request) setOf(HardwareVideoSupport.UNKNOWN, HardwareVideoSupport.GUARANTEED) else emptySet()
        }
        assertEquals(listOf(HardwareVideoSupport.GUARANTEED, HardwareVideoSupport.UNKNOWN), attempts.take(2).map { it.support })
        assertTrue(attempts.take(2).all { it.plan == request && it.codec == VideoCodec.H264 })
    }

    @Test fun carWithSelectsTheLargestSupportedCanvasAtTheReceiversActualAspectRatio() {
        val request = VideoEncodingPlan.fit(2736, 800)
        val mode = request.carWithSourcePlan { plan ->
            if (plan.width <= 1920 && plan.fps <= 30) HardwareVideoSupport.GUARANTEED else HardwareVideoSupport.UNSUPPORTED
        }
        assertEquals(1920, mode.width)
        assertEquals(560, mode.height)
        assertEquals(30, mode.fps)
    }

    @Test fun carWithKeepsSixtyOnAViewportALowerTierPhoneCanEncodeAtSixty() {
        val mode = VideoEncodingPlan.fit(1440, 420, 60).carWithSourcePlan { plan ->
            if (plan.height <= 560) HardwareVideoSupport.GUARANTEED else HardwareVideoSupport.UNSUPPORTED
        }
        assertEquals(1440, mode.width)
        assertEquals(420, mode.height)
        assertEquals(60, mode.fps)
    }

    @Test fun constrainedPhoneTriesNativeThirtyThenSmallerHardwareBeforeSoftware() {
        val request = VideoEncodingPlan.fit(2736, 800, 60)
        val attempts = request.encoderAttempts(VideoCodec.H264) { plan, _ ->
            if (plan.fps == 30) setOf(HardwareVideoSupport.GUARANTEED) else emptySet()
        }
        assertEquals(request.copy(fps = 30), attempts.first().plan)
        val hard = attempts.takeWhile { it.mode == VideoEncoderMode.HARDWARE_ONLY }
        assertTrue(hard.drop(1).all { it.plan.width < request.width && it.plan.fps == 30 })
        val soft = attempts.drop(hard.size)
        assertTrue(soft.isNotEmpty())
        assertTrue(soft.all { (plan, _, mode) ->
            mode == VideoEncoderMode.SOFTWARE_ONLY && maxOf(plan.width, plan.height) <= 1280 && plan.fps == 30
        })
    }

    @Test fun capablePhoneKeepsNativeRequestedRateAndReceiverLimit() {
        val request = VideoEncodingPlan.fit(2736, 800, 60).withReceiverMaxFps(45)
        val support = { _: VideoEncodingPlan, _: VideoCodec -> setOf(HardwareVideoSupport.GUARANTEED) }
        val attempts = request.encoderAttempts(VideoCodec.H264, support)
        assertEquals(request, attempts.first().plan)
        assertEquals(request.copy(fps = 30), attempts[1].plan)
        val capped = request.withReceiverMaxFps(24)
        assertTrue(capped.encoderAttempts(VideoCodec.H264, support).all { it.plan.fps == 24 })
    }

    @Test fun receiverLimitAppliesToEveryEncoderCandidateWithoutRaisingOrReplacingUserPreference() {
        val request = VideoEncodingPlan.fit(2736, 800, 60)
        for (limit in listOf(1, 12, 24, 30, 45, 60, 120)) {
            val capped = request.withReceiverMaxFps(limit)
            assertEquals(minOf(limit, 60), capped.fps)
            assertTrue(capped.encoderCandidates().all { it.fps <= limit })
        }
        assertEquals(request, request.withReceiverMaxFps(null))
        assertEquals(request, request.withReceiverMaxFps(0))
        assertEquals(60, request.fps)
    }

    @Test fun rejectedBmwNativeModeCanFallBackToAvcSizeAndRate() {
        val requested = VideoEncodingPlan.fit(2736, 800, 60)
        val candidates = requested.encoderCandidates()
        assertEquals(requested, candidates.first())
        assertEquals(requested.copy(fps = 30), candidates[1])
        val accepted = candidates.first { it.width <= 1920 && it.fps <= 30 }
        assertEquals(1920, accepted.width)
        assertEquals(560, accepted.height)
        assertEquals(30, accepted.fps)
        assertTrue(accepted.densityDpi < requested.densityDpi)
    }

    @Test fun fallbackNeverUpscalesOrRaisesRequestedFps() {
        for (plan in listOf(VideoEncodingPlan.fit(721, 1281, 24), VideoEncodingPlan.fit(1280, 720, 30))) {
            val modes = plan.encoderCandidates()
            assertEquals(modes.distinct(), modes)
            assertTrue(modes.all { it.width <= plan.width && it.height <= plan.height && it.fps == plan.fps })
            assertTrue(modes.any { it.width < plan.width && it.height < plan.height })
        }
    }

    @Test fun bmwUltrawideUsesNativePixelsAndDefaultsToSixtyFps() {
        val plan = VideoEncodingPlan.fit(2736, 800)
        assertEquals(2736, plan.width)
        assertEquals(800, plan.height)
        assertEquals(60, plan.fps)
        val safeArea = VideoEncodingPlan.fit(2732, 794)
        assertEquals(2732, safeArea.width)
        assertEquals(794, safeArea.height)
    }

    @Test fun manualLowerFrameRateKeepsNativeResolution() {
        val defaultPlan = VideoEncodingPlan.fit(2732, 794)
        val thirtyPlan = VideoEncodingPlan.fit(2732, 794, 30)
        assertEquals(defaultPlan.width, thirtyPlan.width)
        assertEquals(defaultPlan.height, thirtyPlan.height)
        assertEquals(30, thirtyPlan.fps)
        assertEquals(60, VideoEncodingPlan.fit(2732, 794, 120).fps)
    }

    @Test fun commonAndLargeViewportsAreNotDownscaled() {
        for ((w, h) in listOf(1280 to 720, 1920 to 1080, 1920 to 720,
            2560 to 744, 2732 to 794, 3840 to 1116, 7680 to 4320, 721 to 1281)) {
            val plan = VideoEncodingPlan.fit(w, h)
            assertEquals(w / 2 * 2, plan.width)
            assertEquals(h / 2 * 2, plan.height)
            assertEquals(60, plan.fps)
        }
    }

    @Test fun smallViewportIsNotUpscaledAndLowFrameRateIsRetained() {
        val plan = VideoEncodingPlan.fit(1280, 720, 24)
        assertEquals(1280, plan.width)
        assertEquals(720, plan.height)
        assertEquals(24, plan.fps)
    }
}
