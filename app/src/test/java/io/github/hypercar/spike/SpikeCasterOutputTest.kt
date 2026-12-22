package io.github.hypercar.spike

import io.github.hypercar.settings.VideoCodec
import io.github.hypercar.settings.VideoCodecPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpikeCasterOutputTest {
    @Test fun callbackAtRecoveryDeadlineProtectsCurrentOutputBeforeTheCopyCompletes() {
        val admission = VideoFrameAdmission(1)
        val previous = admission.binding
        admission.requireKeyFrame(2, earliestPresentationUs = 500)
        val active = admission.binding
        previous.observeProjectionFrame(501)
        active.observeProjectionFrame(499)
        assertFalse(admission.stillSilent(previous, 1))
        assertTrue(admission.stillSilent(active, 0))
        active.observeProjectionFrame(500)
        assertFalse(admission.stillSilent(active, 0))
        assertTrue(admission.admit(active, keyFrame = true, presentationTimeUs = 500))
        val baseline = active.observedFrames
        active.observeProjectionFrame(550)
        assertFalse(admission.stillSilent(active, baseline))
    }

    @Test fun aReusedEncoderAcceptsTheFirstKeyframeFromTheNewBinding() {
        val admission = VideoFrameAdmission(1)
        val old = admission.binding
        assertTrue(admission.admit(old, keyFrame = true, presentationTimeUs = 1))
        admission.requireKeyFrame(2)
        val rebound = admission.binding
        assertEquals(2L, rebound.engineToken)
        assertFalse(admission.admit(old, keyFrame = true, presentationTimeUs = 2))
        assertFalse(admission.admit(rebound, keyFrame = false, presentationTimeUs = 3))
        assertTrue(admission.admit(rebound, keyFrame = true, presentationTimeUs = 4))
        assertTrue(admission.admit(rebound, keyFrame = false, presentationTimeUs = 5))
    }

    @Test fun oldCallbacksCannotConsumeTheFirstKeyframeAfterReturningToTheSameEncoder() {
        val admission = VideoFrameAdmission(1)
        val outgoing = admission.binding
        admission.requireKeyFrame()
        assertFalse(admission.admit(outgoing, keyFrame = true, presentationTimeUs = 1))
        assertTrue(admission.admit(admission.binding, keyFrame = true, presentationTimeUs = 2))
    }

    @Test fun aQueuedIdrCannotTakeTheNewBindingEvenIfItsCallbackStartsLate() {
        val admission = VideoFrameAdmission(1)
        admission.requireKeyFrame(2, earliestPresentationUs = 1_000)
        val rebound = admission.binding
        assertFalse(admission.admit(rebound, keyFrame = true, presentationTimeUs = 999))
        assertTrue(admission.takeReplacementSync(rebound, keyFrame = true, presentationTimeUs = 999))
        assertFalse(admission.takeReplacementSync(rebound, keyFrame = true, presentationTimeUs = 998))
        assertFalse(admission.admit(rebound, keyFrame = false, presentationTimeUs = 1_001))
        assertTrue(admission.admit(rebound, keyFrame = true, presentationTimeUs = 1_002))
        assertTrue(admission.admit(rebound, keyFrame = false, presentationTimeUs = 1_003))
    }

    @Test fun independentSinkGetsActualCodecWhenSwitchingFromHomeToMapAndBack() {
        val homePayload = byteArrayOf(0, 1, 2)
        val mapPayload = byteArrayOf(1, 2, 3)
        val homeCodec = VideoCodec.HEVC
        val frames = mutableListOf<Triple<ByteArray, Long, VideoCodec>>()
        val sink: (ByteArray, Long, VideoCodec) -> Unit = { payload, ptsUs, codec ->
            frames += Triple(payload, ptsUs, codec)
        }
        val home = SpikeCaster(preferredCodec = homeCodec, independentOutput = sink)
        val map = SpikeCaster(preferredCodec = homeCodec, independentOutput = sink)
        val actualMapCodec = VideoCodecPolicy.start(homeCodec) {
            if (it == VideoCodec.HEVC) error("HEVC unavailable for this map canvas")
        }
        home.deliverEncodedFrame(homePayload, 1_000, homeCodec)
        map.deliverEncodedFrame(mapPayload, 2_000, actualMapCodec)
        home.deliverEncodedFrame(homePayload, 3_000, homeCodec)
        assertEquals(listOf(
            Triple(homePayload, 1_000L, VideoCodec.HEVC),
            Triple(mapPayload, 2_000L, VideoCodec.H264),
            Triple(homePayload, 3_000L, VideoCodec.HEVC),
        ), frames)
    }
}
