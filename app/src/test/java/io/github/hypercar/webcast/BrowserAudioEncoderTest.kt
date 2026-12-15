package io.github.hypercar.webcast

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 音频编码能力协商的纯 JVM 单测（不触碰 MediaCodec）：
 * 「浏览器解不了/设备缺编码器」的不可用集合必须能随会话/浏览器复位，否则一次 audioFail 会永久退回 PCM。
 */
class BrowserAudioEncoderTest {
    private val opus96 = BrowserAudioEncoder.AudioMode.OPUS_96
    private val flac = BrowserAudioEncoder.AudioMode.FLAC
    private val pcm = BrowserAudioEncoder.AudioMode.PCM

    @Test
    fun unavailableCodecFallsBackToPcmUntilReset() {
        val encoder = BrowserAudioEncoder()
        assertEquals(opus96, encoder.resolve(opus96))
        encoder.markUnavailable(opus96.codecId)
        assertEquals(pcm, encoder.resolve(opus96))
        encoder.resetCapabilities()
        assertEquals("复位后应重新按当前浏览器能力解析", opus96, encoder.resolve(opus96))
    }

    @Test
    fun releaseAlsoClearsUnavailableCapabilities() {
        val encoder = BrowserAudioEncoder()
        encoder.markUnavailable(flac.codecId)
        assertEquals(pcm, encoder.resolve(flac))
        encoder.release()
        assertEquals("release 后不应残留上一会话的不可用记录", flac, encoder.resolve(flac))
    }

    @Test
    fun pcmAlwaysResolvesToPcm() {
        val encoder = BrowserAudioEncoder()
        encoder.markUnavailable(pcm.codecId)
        assertEquals(pcm, encoder.resolve(pcm))
    }
}
