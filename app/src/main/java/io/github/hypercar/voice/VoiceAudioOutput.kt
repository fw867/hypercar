package io.github.hypercar.voice

import io.github.hypercar.core.RustCoreBridge
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

internal data class VoicePcm(
    val samples: ShortArray,
    val sampleRate: Int,
    val channels: Int = 1,
)

// The native owner identifies an engine, which is shared across assistant turns.
// Closing a turn must be atomic with its JNI calls, including a delayed first start.
internal class VoiceReplyPlayback(
    private val owner: Long,
    private val startAudio: (Long, Int, Int) -> Boolean = RustCoreBridge::nativeStartVoiceAudio,
    private val pushAudio: (Long, ShortArray, Int, Int) -> Boolean = RustCoreBridge::nativePushVoiceAudioPcm,
    private val stopAudio: (Long) -> Boolean = RustCoreBridge::nativeStopVoiceAudio,
) {
    private var closed = false
    private var started = false

    @Synchronized fun start(rate: Int, channels: Int): Boolean {
        if (closed || started || owner <= 0L) return false
        started = startAudio(owner, rate, channels)
        return started
    }

    @Synchronized fun push(chunk: ShortArray, rate: Int, channels: Int): Boolean =
        !closed && started && pushAudio(owner, chunk, rate, channels)

    @Synchronized fun close() {
        if (closed) return
        closed = true
        if (started) stopAudio(owner)
    }
}

/**
 * 流式把合成好的语音 PCM 推给 Rust 的 `type=100` 低延迟语音下行（不支持时自动混音压低音乐）。
 */
internal object VoiceAudioOutput {
    suspend fun play(playback: VoiceReplyPlayback, pcm: VoicePcm): Boolean {
        if (pcm.samples.isEmpty()) return false
        val rate = pcm.sampleRate.coerceIn(8_000, 48_000)
        val channels = pcm.channels.coerceIn(1, 2)
        val boosted = normalizeLoudness(pcm.samples)
        currentCoroutineContext().ensureActive()
        if (!playback.start(rate, channels)) return false
        try {
            val framesPerChunk = (rate / 50).coerceAtLeast(160) // 20 ms
            val samplesPerChunk = framesPerChunk * channels
            var offset = 0
            while (offset < boosted.size && currentCoroutineContext().isActive) {
                currentCoroutineContext().ensureActive()
                val end = minOf(offset + samplesPerChunk, boosted.size)
                val chunk = boosted.copyOfRange(offset, end)
                if (!playback.push(chunk, rate, channels)) return false
                offset = end
                // 按实时节拍略快一点推流，既不挤爆队列又支持随时秒打断。
                delay(16)
            }
            // 给底层 RTP/Opus 发送缓冲区留一小段排空时间。
            if (currentCoroutineContext().isActive) delay(180)
            return true
        } finally {
            playback.close()
        }
    }

    /**
     * 对 TTS 合成结果做自动响度归一化 + 软限幅（MeloTTS / 系统 TTS 原始电平普遍偏低）。
     * 目标 RMS 约 0.24（接近车载导航播报响度），峰值平滑限制在 0.95 内防止削波失真。
     */
    internal fun normalizeLoudness(samples: ShortArray): ShortArray {
        if (samples.isEmpty()) return samples
        var sumSq = 0.0
        var activeCount = 0
        var peak = 0
        for (s in samples) {
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
            if (a > 256) { // ignore leading/trailing silence when computing speech RMS
                val n = s.toDouble() / 32768.0
                sumSq += n * n
                activeCount++
            }
        }
        if (peak < 64 || activeCount == 0) return samples
        val rms = kotlin.math.sqrt(sumSq / activeCount)
        val targetRms = 0.24
        val gain = (targetRms / rms.coerceAtLeast(0.01)).coerceIn(1.0, 5.0)
        if (gain <= 1.05) return samples
        return ShortArray(samples.size) { i ->
            val scaled = (samples[i] / 32768.0) * gain
            // Smooth soft-clipping above 0.85 so high gain never harshly distorts
            val limited = if (kotlin.math.abs(scaled) <= 0.85) {
                scaled
            } else {
                val sign = if (scaled >= 0.0) 1.0 else -1.0
                val excess = kotlin.math.abs(scaled) - 0.85
                sign * (0.85 + 0.12 * kotlin.math.tanh(excess / 0.12))
            }
            (limited * 32767.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /** 将 16-bit 单声道 PCM 封装为标准 RIFF WAV 字节数组（供云端 ASR 上传）。 */
    fun encodeWav(samples: ShortArray, sampleRate: Int = 16_000, channels: Int = 1): ByteArray {
        val dataBytes = samples.size * 2
        val byteRate = sampleRate * channels * 2
        val blockAlign = (channels * 2).toShort()
        val out = ByteArrayOutputStream(44 + dataBytes)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // AudioFormat = PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(16) // BitsPerSample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }
        out.write(header.array())
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) body.putShort(s)
        out.write(body.array())
        return out.toByteArray()
    }

    /** 解析标准 16-bit PCM WAV 文件（支持扩展 chunk）。 */
    fun decodeWav(bytes: ByteArray): VoicePcm? {
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            pos += 8
            if (size < 0 || pos + size > bytes.size) break
            when (id) {
                "fmt " -> if (size >= 16) {
                    audioFormat = buf.getShort(pos).toInt() and 0xFFFF
                    channels = buf.getShort(pos + 2).toInt() and 0xFFFF
                    sampleRate = buf.getInt(pos + 4)
                    bitsPerSample = buf.getShort(pos + 14).toInt() and 0xFFFF
                }
                "data" -> if (audioFormat == 1 && bitsPerSample == 16 && sampleRate in 8_000..48_000 && channels in 1..2) {
                    val count = size / 2
                    val samples = ShortArray(count)
                    val dataBuf = ByteBuffer.wrap(bytes, pos, count * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until count) samples[i] = dataBuf.short
                    return VoicePcm(samples, sampleRate, channels)
                }
            }
            pos += size + (size and 1)
        }
        return null
    }

    /** 任意小端 PCM16 字节数组转 ShortArray，必要时线性重采样到 16 kHz 单声道。 */
    fun toMono16k(pcmBytes: ByteArray, sampleRate: Int): ShortArray {
        val count = pcmBytes.size / 2
        if (count == 0) return ShortArray(0)
        val raw = ShortArray(count)
        val buf = ByteBuffer.wrap(pcmBytes, 0, count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) raw[i] = buf.short
        if (sampleRate == 16_000 || sampleRate <= 0) return raw
        val targetLen = ((count.toLong() * 16_000L) / sampleRate).toInt().coerceAtLeast(1)
        val out = ShortArray(targetLen)
        val step = (count - 1).toDouble() / (targetLen - 1).coerceAtLeast(1).toDouble()
        for (i in 0 until targetLen) {
            val pos = i * step
            val idx = pos.toInt().coerceIn(0, count - 1)
            val next = (idx + 1).coerceAtMost(count - 1)
            val frac = pos - idx
            out[i] = (raw[idx] * (1.0 - frac) + raw[next] * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
