package io.github.hypercar.webcast

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/**
 * 浏览器投屏的音频编码器：把 48 kHz 立体声 PCM 编成浏览器能直接 `decodeAudioData` 的格式。
 *
 * | 模式 | 载体 | 码率 | 用途 |
 * | --- | --- | --- | --- |
 * | [AudioMode.PCM] | 裸 int16 小端 | ~1536 kbps | 兜底（浏览器不支持 Opus/FLAC 时） |
 * | [AudioMode.FLAC] | 每段一个自包含 FLAC 文件 | ~600-900 kbps | 带宽充裕时的无损 |
 * | [AudioMode.OPUS_*] | 每段一个自包含 Ogg Opus 流 | 24~160 kbps | 高质量有损 / 低带宽 |
 *
 * 为什么用 MediaCodec 而不是引入编码库：MI 10 上有 `c2.android.opus.encoder` 和
 * `c2.android.flac.encoder`（AOSP 软件编码器），不用加依赖也不用重编 Rust。
 * 设备上缺哪种编码器就自动退回 PCM，不会没声音。
 */
internal class BrowserAudioEncoder(
    private val log: (String) -> Unit = {},
) {
    enum class AudioMode(val codecId: Int, val bitrate: Int, val label: String) {
        FLAC(CODEC_FLAC, 0, "FLAC"),
        OPUS_160(CODEC_OPUS, 160_000, "Opus 160k"),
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
    private val ogg = OggOpusWriter()
    /** Opus：攒够这么多包再出一个分片（4 × 20ms = 80ms）。 */
    private val opusPackets = ArrayList<ByteArray>()
    private var opusChunkSamples = 0

    // FLAC：喂满一个块（4096 采样）才出帧，保证 STREAMINFO 里的块大小成立
    private val flacBlockSamples = 4096
    private val flacPcm = ShortArray(flacBlockSamples * 2)
    private var flacPcmCount = 0

    private var lastPtsUs = 0L

    /** 当前实际可用的模式：设备缺编码器时降到 PCM。 */
    fun resolve(mode: AudioMode): AudioMode {
        synchronized(lock) {
            if (mode.codecId == CODEC_PCM) return AudioMode.PCM
            if (unavailable.contains(mode.codecId)) return AudioMode.PCM
            return mode
        }
    }

    /**
     * 送入一段 PCM（交织 int16），返回本次产出的分片。
     *
     * 返回空列表是正常的：Opus/FLAC 都有攒帧，没攒够不出片。
     */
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
            return when (resolved.codecId) {
                CODEC_OPUS -> encodeOpus(samples)
                CODEC_FLAC -> encodeFlac(samples)
                else -> emptyList()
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
     * 一次失败之后即使换成支持 FLAC/Opus 的浏览器也永久退回 PCM。
     */
    fun resetCapabilities() {
        synchronized(lock) { unavailable.clear() }
    }

    fun release() {
        synchronized(lock) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            runningMode = null
            pendingPcm = ByteArrayOutputStream()
            opusPackets.clear()
            flacPcmCount = 0
            unavailable.clear()
        }
    }

    // ------------------------------------------------------------------ 模式/编码器

    private fun restart(mode: AudioMode): Boolean {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runningMode = null
        pendingPcm = ByteArrayOutputStream()
        opusPackets.clear()
        opusChunkSamples = 0
        flacPcmCount = 0
        val mime = when (mode.codecId) {
            CODEC_OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            CODEC_FLAC -> MediaFormat.MIMETYPE_AUDIO_FLAC
            else -> return true
        }
        return try {
            val format = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                if (mode.codecId == CODEC_OPUS) setInteger(MediaFormat.KEY_BIT_RATE, mode.bitrate)
                if (mode.codecId == CODEC_FLAC) setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5)
            }
            val enc = MediaCodec.createEncoderByType(mime)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            codec = enc
            runningMode = mode
            if (mode.codecId == CODEC_OPUS) log("音频编码器启动：${mode.label}")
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
        pendingPcm.write(pcmBytes(samples))
        drainInput(enc)
        drainOutput(enc, CODEC_OPUS)
        if (opusPackets.size >= OPUS_PACKETS_PER_CHUNK) {
            return emitOpusChunk()
        }
        return emptyList()
    }

    private fun emitOpusChunk(): List<Chunk> {
        val packets = ArrayList(opusPackets)
        opusPackets.clear()
        val granule = opusChunkSamples.toLong()
        opusChunkSamples = 0
        if (packets.isEmpty() || granule <= 0) return emptyList()
        return listOf(Chunk(CODEC_OPUS, ogg.build(packets, granule)))
    }

    // ------------------------------------------------------------------ FLAC

    private fun encodeFlac(samples: ShortArray): List<Chunk> {
        val enc = codec ?: return emptyList()
        val out = ArrayList<Chunk>()
        var index = 0
        while (index < samples.size) {
            val room = flacPcm.size - flacPcmCount
            val take = minOf(room, samples.size - index)
            System.arraycopy(samples, index, flacPcm, flacPcmCount, take)
            flacPcmCount += take
            index += take
            if (flacPcmCount == flacPcm.size) {
                feedPcmToCodec(enc, flacPcm, flacBlockSamples)
                flacPcmCount = 0
                var guard = 0
                while (guard++ < 8) {
                    val got = drainOutputOnce(enc)
                    if (got == null) break
                    out.add(Chunk(CODEC_FLAC, FlacFile.header(sampleRate, channels) + got))
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ MediaCodec 公共

    /** 把 pendingPcm 喂进编码器输入缓冲（每次 20ms 左右，避免一次塞太满）。 */
    private fun drainInput(enc: MediaCodec) {
        while (pendingPcm.size() >= MIN_FEED_BYTES) {
            val inIndex = enc.dequeueInputBuffer(0)
            if (inIndex < 0) return
            val buf = enc.getInputBuffer(inIndex) ?: return
            val bytes = pendingPcm.toByteArray()
            val feed = minOf(bytes.size, buf.capacity())
            // 保证按帧对齐（2ch × 2B）
            val aligned = feed - (feed % (channels * 2))
            if (aligned <= 0) return
            buf.clear()
            buf.put(bytes, 0, aligned)
            enc.queueInputBuffer(inIndex, 0, aligned, lastPtsUs, 0)
            pendingPcm = ByteArrayOutputStream()
            pendingPcm.write(bytes, aligned, bytes.size - aligned)
        }
    }

    /** 读空输出队列：Opus 包攒起来，FLAC 帧直接返回。 */
    private fun drainOutput(enc: MediaCodec, codecId: Int) {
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
            if (codecId == CODEC_OPUS) {
                opusPackets.add(bytes)
                // 每个 Opus 包 20ms（960 采样@48k）
                opusChunkSamples += 960
            }
        }
    }

    private fun drainOutputOnce(enc: MediaCodec): ByteArray? {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = enc.dequeueOutputBuffer(info, 0)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return null
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (outIndex < 0) continue
            val buf = enc.getOutputBuffer(outIndex)
            if (buf == null) {
                enc.releaseOutputBuffer(outIndex, false)
                continue
            }
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (config || info.size == 0) {
                enc.releaseOutputBuffer(outIndex, false)
                continue
            }
            val bytes = ByteArray(info.size)
            buf.position(info.offset)
            buf.get(bytes)
            enc.releaseOutputBuffer(outIndex, false)
            return bytes
        }
    }

    private fun feedPcmToCodec(enc: MediaCodec, pcm: ShortArray, frames: Int) {
        var offset = 0
        val total = frames * channels
        while (offset < total) {
            val inIndex = enc.dequeueInputBuffer(5_000)
            if (inIndex < 0) return
            val buf = enc.getInputBuffer(inIndex) ?: return
            val maxShorts = minOf(buf.capacity() / 2, total - offset)
            buf.clear()
            for (i in 0 until maxShorts) {
                val v = pcm[offset + i].toInt()
                buf.put((v and 0xFF).toByte())
                buf.put(((v shr 8) and 0xFF).toByte())
            }
            enc.queueInputBuffer(inIndex, 0, maxShorts * 2, 0, 0)
            offset += maxShorts
        }
    }

    private companion object {
        const val CODEC_PCM = 0
        const val CODEC_OPUS = 1
        const val CODEC_FLAC = 2
        const val OPUS_PACKETS_PER_CHUNK = 4
        const val MIN_FEED_BYTES = 960 // 20ms 立体声 16bit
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
