package io.github.hypercar.webcast

/**
 * 把裸 FLAC 帧封装成一段**自包含**的 FLAC 文件（供浏览器 `decodeAudioData` 解码）。
 *
 * 结构：`fLaC` + 唯一的 STREAMINFO 元数据块（34 字节）+ MediaCodec 输出的 FLAC 帧。
 * 纯 JVM 实现，可单测。
 */
internal object FlacFile {
    /**
     * @param totalSamples 总采样数；流式发送时未知，填 0（FLAC 规范允许未知）。
     * @param minBlockSize / [maxBlockSize] 与编码器实际块大小一致，见 [MediaCodec] FLAC 编码器。
     */
    fun header(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int = 16,
        totalSamples: Long = 0L,
        minBlockSize: Int = 4096,
        maxBlockSize: Int = 4096,
    ): ByteArray {
        val out = ByteArray(4 + 4 + 34)
        "fLaC".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        // 元数据块头：last-block=1 | type=0(STREAMINFO) | 长度 34
        out[4] = 0x80.toByte()
        out[5] = 0
        out[6] = 0
        out[7] = 34
        // STREAMINFO（34 字节）
        val s = 8
        out[s + 0] = ((minBlockSize ushr 8) and 0xFF).toByte()
        out[s + 1] = (minBlockSize and 0xFF).toByte()
        out[s + 2] = ((maxBlockSize ushr 8) and 0xFF).toByte()
        out[s + 3] = (maxBlockSize and 0xFF).toByte()
        // min/max frame size（各 24 位）= 0（未知）
        // sampleRate(20) | channels-1(3) | bits-1(5) | totalSamples(36) 共 64 位
        val packed: Long = ((sampleRate.toLong() and 0xFFFFF) shl 44) or
            (((channels - 1).toLong() and 0x7) shl 41) or
            (((bitsPerSample - 1).toLong() and 0x1F) shl 36) or
            (totalSamples and 0xFFFFFFFFFL)
        for (i in 0 until 8) {
            out[s + 10 + i] = ((packed ushr (56 - 8 * i)) and 0xFF).toByte()
        }
        // MD5（16 字节）保持全 0 = 未提供
        return out
    }
}
