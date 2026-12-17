package io.github.hypercar.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAudioOutputTest {
    @Test
    fun wavEncodeDecodeRoundtripPreservesPcm() {
        val original = shortArrayOf(0, 1200, -1200, 16000, -16000, 32767, -32768, 42)
        val wav = VoiceAudioOutput.encodeWav(original, sampleRate = 16_000, channels = 1)
        val decoded = VoiceAudioOutput.decodeWav(wav)
        assertNotNull(decoded)
        assertEquals(16_000, decoded!!.sampleRate)
        assertEquals(1, decoded.channels)
        assertArrayEquals(original, decoded.samples)
    }

    @Test
    fun toMono16kResamplesFrom48kBytes() {
        // 48 kHz mono (3:1 downsample) -> 16 kHz mono
        val samples48k = ShortArray(480) { 3000 }
        val bytes = ByteArray(samples48k.size * 2)
        for (i in samples48k.indices) {
            val v = samples48k[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        val mono16k = VoiceAudioOutput.toMono16k(bytes, sampleRate = 48_000)
        assertEquals(160, mono16k.size)
        assertEquals(3000, mono16k[10].toInt())
    }

    @Test
    fun rmsEndpointDetectorStopsAfterTrailingSilence() {
        val detector = RmsEndpointDetector(speechRmsThreshold = 0.02f, silenceStopMs = 400L)
        val loudFrame = ShortArray(1600) { 6000 } // 100ms speech
        val quietFrame = ShortArray(1600) { 10 }  // 100ms silence

        detector.feed(loudFrame)
        assertTrue(detector.speechDetected)
        assertFalse(detector.shouldStop)

        repeat(3) {
            detector.feed(quietFrame)
            assertFalse(detector.shouldStop)
        }
        detector.feed(quietFrame) // 400ms total trailing silence
        assertTrue(detector.shouldStop)
    }

    @Test
    fun normalizeLoudnessBoostsQuietTtsWithoutClipping() {
        val quiet = ShortArray(1600) { i -> if (i % 2 == 0) 2000 else -2000 }
        val boosted = VoiceAudioOutput.normalizeLoudness(quiet)
        val peak = boosted.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Expected boosted peak > 6000, got $peak", peak > 6000)
        assertTrue("Expected boosted peak <= 32767, got $peak", peak <= 32767)
    }
}
