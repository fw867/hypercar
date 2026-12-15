package io.github.hypercar.webcast

/**
 * 把裸 Opus 包封装成一段**自包含**的 Ogg Opus 文件（供浏览器 `decodeAudioData` 解码）。
 *
 * 为什么每段都自带 OpusHead/OpusTags：浏览器侧只能拿到一个个独立分片，
 * `decodeAudioData` 要求输入是"完整文件"。所以每个分片 = BOS 页(OpusHead)
 * + 注释页(OpusTags) + 音频页。开销约 120 字节/分片，可接受。
 *
 * 纯 JVM 实现（不 import android.*），可单测。
 */
internal class OggOpusWriter(
    private val serial: Int = SERIAL,
    private val vendor: String = "HyperCar",
) {
    /** 写出一段完整的 Ogg Opus 流；[packets] 为该分片的裸 Opus 包。 */
    fun build(packets: List<ByteArray>, granule: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var seq = 0
        out.write(page(headerType = BOS, granule = 0, sequence = seq++, packets = listOf(opusHead())))
        out.write(page(headerType = 0, granule = 0, sequence = seq++, packets = listOf(opusTags())))
        out.write(page(headerType = EOS, granule = granule, sequence = seq, packets = packets))
        return out.toByteArray()
    }

    /** OpusHead：19 字节，48kHz 立体声、无预跳过、无增益。 */
    fun opusHead(): ByteArray {
        val b = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
        b[8] = 1 // version
        b[9] = 2 // channel count
        // pre-skip (10..11) = 0
        // input sample rate (12..15) = 48000 LE
        b[12] = 0x80.toByte(); b[13] = 0xBB.toByte(); b[14] = 0x00; b[15] = 0x00
        // output gain (16..17) = 0；mapping family (18) = 0
        return b
    }

    private fun opusTags(): ByteArray {
        val v = vendor.toByteArray(Charsets.UTF_8)
        val b = ByteArray(8 + 4 + v.size + 4)
        "OpusTags".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
        writeLe32(b, 8, v.size)
        v.copyInto(b, 12)
        writeLe32(b, 12 + v.size, 0) // user comment list length = 0
        return b
    }

    private fun page(headerType: Int, granule: Long, sequence: Int, packets: List<ByteArray>): ByteArray {
        // 分段表：每个包按 255 字节切片，末尾补 0 段（长度正好是 255 的倍数时也需要）
        val lacing = java.io.ByteArrayOutputStream()
        val payload = java.io.ByteArrayOutputStream()
        for (packet in packets) {
            var offset = 0
            while (packet.size - offset >= 255) {
                lacing.write(255)
                payload.write(packet, offset, 255)
                offset += 255
            }
            lacing.write(packet.size - offset)
            payload.write(packet, offset, packet.size - offset)
        }
        val segs = lacing.toByteArray()
        require(segs.size <= 255) { "单页分段数超过 255（${segs.size}），需要分页" }
        val body = payload.toByteArray()
        val header = ByteArray(27 + segs.size)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        header[4] = 0 // version
        header[5] = headerType.toByte()
        writeLe64(header, 6, granule)
        writeLe32(header, 14, serial)
        writeLe32(header, 18, sequence)
        // 22..25 checksum 先填 0，最后算
        header[26] = segs.size.toByte()
        segs.copyInto(header, 27)
        val page = ByteArray(header.size + body.size)
        header.copyInto(page, 0)
        body.copyInto(page, header.size)
        val crc = crc32(page)
        writeLe32(page, 22, crc)
        return page
    }

    private fun crc32(data: ByteArray): Int {
        var crc = 0
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return crc
    }

    private fun writeLe32(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v ushr 8) and 0xFF).toByte()
        b[at + 2] = ((v ushr 16) and 0xFF).toByte()
        b[at + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun writeLe64(b: ByteArray, at: Int, v: Long) {
        for (i in 0 until 8) b[at + i] = ((v ushr (8 * i)) and 0xFF).toByte()
    }

    companion object {
        /** 每段分片用同一个 serial（各段独立成流，互不影响）。 */
        private const val SERIAL = 0x48794348
        private const val BOS = 0x02
        private const val EOS = 0x04
    }
}
