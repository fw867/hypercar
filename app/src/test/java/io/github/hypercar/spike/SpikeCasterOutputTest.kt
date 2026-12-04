package io.github.hypercar.spike

import io.github.hypercar.settings.VideoCodec
import io.github.hypercar.settings.VideoCodecPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class SpikeCasterOutputTest {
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
