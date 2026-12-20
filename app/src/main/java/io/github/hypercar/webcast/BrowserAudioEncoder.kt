package io.github.hypercar.webcast

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/** 48 kHz 双声道。每条音频消息对应一个连续 Opus 包，浏览器不支持时回退 int16 LE。 */
internal class BrowserAudioEncoder(
    private val log: (String) -> Unit = {},
) {
    enum class AudioMode(val codecId: Int, val bitrate: Int, val label: String) {
        OPUS_96(CODEC_OPUS, 96_000, "Opus 96k"),
        OPUS_48(CODEC_OPUS, 48_000, "Opus 48k"),
        OPUS_24(CODEC_OPUS, 24_000, "Opus 24k"),
        PCM(CODEC_PCM, 0, "PCM"),
    }

    data class Chunk(val codecId: Int, val data: ByteArray)

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var runningMode: AudioMode? = null
    private var unavailable: MutableSet<Int> = HashSet()

    private val sampleRate = 48_000
    private val channels = 2

    // 输入/输出暂存
    private var pendingPcm = ByteArrayOutputStream()
    private var lastPtsUs = 0L

    /** 当前实际可用的模式：设备缺编码器时降到 PCM。 */
    fun resolve(mode: AudioMode): AudioMode {
        synchronized(lock) {
            if (mode.codecId == CODEC_PCM) return AudioMode.PCM
            if (unavailable.contains(mode.codecId)) return AudioMode.PCM
            return mode
        }
    }

    fun encode(samples: ShortArray, ptsUs: Long): List<Chunk> {
        synchronized(lock) {
            val mode = targetMode ?: return emptyList()
            val resolved = resolve(mode)
            if (resolved.codecId == CODEC_PCM) {
                return listOf(Chunk(CODEC_PCM, pcmBytes(samples)))
            }
            if (resolved != runningMode) {
                if (!restart(resolved)) {
                    // 编码器建不起来：退回 PCM，保证还有声音
                    unavailable.add(resolved.codecId)
                    log("音频编码器不可用（${resolved.label}），退回 PCM")
                    return listOf(Chunk(CODEC_PCM, pcmBytes(samples)))
                }
            }
            lastPtsUs = ptsUs
            return try {
                encodeOpus(samples)
            } catch (e: Exception) {
                // Do not let a failed or stalled device codec kill the shared capture pump.
                discardPending()
                unavailable.add(resolved.codecId)
                log("Opus unavailable: ${e.javaClass.simpleName}")
                listOf(Chunk(CODEC_PCM, pcmBytes(samples)))
            }
        }
    }

    @Volatile
    private var targetMode: AudioMode? = null

    /** 设置目标模式；若与当前编码器不同，下次 encode 会重建编码器。 */
    fun setMode(mode: AudioMode) {
        synchronized(lock) {
            targetMode = mode
        }
    }

    fun currentMode(): AudioMode? = targetMode

    /** 浏览器解不了该编码：之后解析时直接退回 PCM。 */
    fun markUnavailable(codecId: Int) {
        synchronized(lock) { unavailable.add(codecId) }
    }

    /**
     * 清空「编码不可用」记录：换浏览器/重新开启投屏后按当前浏览器能力重新协商。
     *
     * 编码器不可用（设备缺编码器）与浏览器解不了都记在 [unavailable] 里；旧实现只增不减，
     * 一次失败之后即使换成支持 Opus 的浏览器也永久退回 PCM。
     */
    fun resetCapabilities() {
        synchronized(lock) { unavailable.clear() }
    }

    fun release() = synchronized(lock) {
        discardPending()
        unavailable.clear()
    }

    fun discardPending() {
        synchronized(lock) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            runningMode = null
            pendingPcm = ByteArrayOutputStream()
        }
    }

    // ------------------------------------------------------------------ 模式/编码器

    private fun restart(mode: AudioMode): Boolean {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runningMode = null
        pendingPcm = ByteArrayOutputStream()
        val mime = when (mode.codecId) {
            CODEC_OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            else -> return true
        }
        return try {
            val format = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                setInteger(MediaFormat.KEY_BIT_RATE, mode.bitrate)
            }
            val enc = MediaCodec.createEncoderByType(mime)
            codec = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            runningMode = mode
            log("音频编码器启动：${mode.label}")
            true
        } catch (e: Exception) {
            log("音频编码器启动失败（${mode.label}）：${e.javaClass.simpleName} ${e.message}")
            runCatching { codec?.release() }
            codec = null
            runningMode = null
            false
        }
    }

    // ------------------------------------------------------------------ Opus

    private fun encodeOpus(samples: ShortArray): List<Chunk> {
        val enc = codec ?: return emptyList()
        // At most 250 ms of stereo PCM may wait for a codec input slot.
        check(pendingPcm.size() + samples.size * 2 <= sampleRate * channels * 2 / 4)
        pendingPcm.write(pcmBytes(samples))
        drainInput(enc)
        val chunks = ArrayList<Chunk>()
        drainOutput(enc, chunks)
        return chunks
    }

    // ------------------------------------------------------------------ MediaCodec 公共

    /** 把 pendingPcm 喂进编码器输入缓冲（每次 20ms 左右，避免一次塞太满）。 */
    private fun drainInput(enc: MediaCodec) {
        while (pendingPcm.size() >= MIN_FEED_BYTES) {
            val inIndex = enc.dequeueInputBuffer(0)
            if (inIndex < 0) return
            val buf = checkNotNull(enc.getInputBuffer(inIndex))
            val bytes = pendingPcm.toByteArray()
            val feed = minOf(bytes.size, buf.capacity())
            // 保证按帧对齐（2ch × 2B）
            val aligned = feed - (feed % (channels * 2))
            check(aligned > 0)
            buf.clear()
            buf.put(bytes, 0, aligned)
            enc.queueInputBuffer(inIndex, 0, aligned, lastPtsUs, 0)
            pendingPcm = ByteArrayOutputStream()
            pendingPcm.write(bytes, aligned, bytes.size - aligned)
        }
    }

    private fun drainOutput(enc: MediaCodec, chunks: MutableList<Chunk>) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = enc.dequeueOutputBuffer(info, 0)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (outIndex < 0) continue
            val buf = enc.getOutputBuffer(outIndex)
            if (buf == null) {
                enc.releaseOutputBuffer(outIndex, false)
                continue
            }
            val bytes = ByteArray(info.size)
            buf.position(info.offset)
            buf.get(bytes)
            enc.releaseOutputBuffer(outIndex, false)
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (config || bytes.isEmpty()) continue
            chunks.add(Chunk(CODEC_OPUS, bytes))
        }
    }

    private companion object {
        const val CODEC_PCM = 0
        const val CODEC_OPUS = 3 // 1 是旧版分段 Ogg，不能作为连续 Opus 解码
        const val MIN_FEED_BYTES = 960 // 5ms 立体声 16bit
        fun pcmBytes(samples: ShortArray): ByteArray {
            val bytes = ByteArray(samples.size * 2)
            var i = 0
            for (s in samples) {
                bytes[i++] = (s.toInt() and 0xFF).toByte()
                bytes[i++] = ((s.toInt() shr 8) and 0xFF).toByte()
            }
            return bytes
        }
    }
}
