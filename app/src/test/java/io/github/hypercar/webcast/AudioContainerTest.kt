package io.github.hypercar.webcast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * 音频容器封装（Ogg Opus / FLAC）的纯逻辑单测。
 *
 * 这两段代码决定了浏览器能不能解码出声：Ogg 页长/分段表/CRC 错一位，
 * `decodeAudioData` 就直接抛错，而真机上很难看出是哪一位。所以这里逐字段校验。
 */
class AudioContainerTest {

    // ------------------------------------------------------------------ Ogg Opus

    @Test
    fun oggOpusChunkHasBosHeadTagsAndEosPages() {
        val writer = OggOpusWriter()
        val packets = listOf(ByteArray(4) { 0x11 }, ByteArray(6) { 0x22 })
        val chunk = writer.build(packets, granule = 1920L)

        // 逐页拆开
        val pages = splitPages(chunk)
        assertEquals("应为 3 页：OpusHead / OpusTags / 音频", 3, pages.size)

        // 第 1 页：BOS，负载以 OpusHead 开头
        assertEquals(0x02, pages[0].headerType)
        assertEquals(0, pages[0].sequence)
        assertTrue(String(pages[0].payload, 0, 8, Charsets.US_ASCII) == "OpusHead")
        assertEquals(19, pages[0].payload.size)

        // 第 2 页：OpusTags
        assertEquals(0x00, pages[1].headerType)
        assertEquals(1, pages[1].sequence)
        assertTrue(String(pages[1].payload, 0, 8, Charsets.US_ASCII) == "OpusTags")

        // 第 3 页：EOS，带两个包（4 字节 + 6 字节 → 分段表 4, 6）
        assertEquals(0x04, pages[2].headerType)
        assertEquals(2, pages[2].sequence)
        assertEquals(1920L, pages[2].granule)
        assertArrayEquals(byteArrayOf(4, 6), pages[2].lacing)
        assertArrayEquals(packets[0] + packets[1], pages[2].payload)
    }

    @Test
    fun oggPageSplitsPacketsOn255ByteBoundaries() {
        val writer = OggOpusWriter()
        // 一个正好 255 字节的包：分段表应为 [255, 0]（长度是 255 的倍数时必须补 0 段）
        val chunk = writer.build(listOf(ByteArray(255)), granule = 960L)
        val pages = splitPages(chunk)
        val audio = pages[2]
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0), audio.lacing)
        assertEquals(255, audio.payload.size)
    }

    @Test
    fun oggCrcMatchesReferenceImplementation() {
        // 用独立的参考实现重算 CRC 并比对页里写入的值（CRC 错位是最常见的坑）
        val writer = OggOpusWriter()
        val chunk = writer.build(listOf(ByteArray(10) { 0x33 }), granule = 960L)
        for (page in splitPages(chunk)) {
            val zeroed = page.raw.copyOf()
            zeroed[22] = 0; zeroed[23] = 0; zeroed[24] = 0; zeroed[25] = 0
            val expected = referenceCrc(zeroed)
            val actual = (page.raw[22].toInt() and 0xFF) or
                ((page.raw[23].toInt() and 0xFF) shl 8) or
                ((page.raw[24].toInt() and 0xFF) shl 16) or
                ((page.raw[25].toInt() and 0xFF) shl 24)
            assertEquals("第 ${page.sequence} 页 CRC 不对", expected, actual)
        }
    }

    // ------------------------------------------------------------------ FLAC

    @Test
    fun flacHeaderCarriesStreamInfoFields() {
        val header = FlacFile.header(sampleRate = 48_000, channels = 2, bitsPerSample = 16, totalSamples = 0)
        assertEquals(42, header.size) // fLaC(4) + 块头(4) + STREAMINFO(34)
        assertEquals("fLaC", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(0x80, header[4].toInt() and 0xFF) // last-block + STREAMINFO
        assertEquals(34, (header[5].toInt() and 0xFF) shl 16 or ((header[6].toInt() and 0xFF) shl 8) or (header[7].toInt() and 0xFF))

        // STREAMINFO 从偏移 8 开始：前 4 字节是 min/max block size
        val minBlock = ((header[8].toInt() and 0xFF) shl 8) or (header[9].toInt() and 0xFF)
        val maxBlock = ((header[10].toInt() and 0xFF) shl 8) or (header[11].toInt() and 0xFF)
        assertEquals(4096, minBlock)
        assertEquals(4096, maxBlock)

        // 偏移 18..25 是 sampleRate(20) | channels-1(3) | bits-1(5) | totalSamples(36)
        var packed = 0L
        for (i in 0 until 8) packed = (packed shl 8) or (header[18 + i].toLong() and 0xFF)
        val rate = (packed ushr 44) and 0xFFFFF
        val channels = ((packed ushr 41) and 0x7) + 1
        val bits = ((packed ushr 36) and 0x1F) + 1
        assertEquals(48_000L, rate)
        assertEquals(2L, channels)
        assertEquals(16L, bits)
    }

    // ------------------------------------------------------------------ helpers

    private class Page(val raw: ByteArray, val headerType: Int, val granule: Long, val sequence: Int, val lacing: ByteArray, val payload: ByteArray)

    private fun splitPages(data: ByteArray): List<Page> {
        val pages = ArrayList<Page>()
        var i = 0
        while (i < data.size) {
            require(data[i] == 'O'.code.toByte() && data[i + 1] == 'g'.code.toByte() && data[i + 2] == 'g'.code.toByte() && data[i + 3] == 'S'.code.toByte()) {
                "缺少 OggS 魔数 @$i"
            }
            val headerType = data[i + 5].toInt() and 0xFF
            var granule = 0L
            for (b in 0 until 8) granule = granule or ((data[i + 6 + b].toLong() and 0xFF) shl (8 * b))
            var seq = 0
            for (b in 0 until 4) seq = seq or ((data[i + 18 + b].toInt() and 0xFF) shl (8 * b))
            val segCount = data[i + 26].toInt() and 0xFF
            val lacing = data.copyOfRange(i + 27, i + 27 + segCount)
            var payloadLen = 0
            for (s in lacing) payloadLen += s.toInt() and 0xFF
            val payloadStart = i + 27 + segCount
            val payload = data.copyOfRange(payloadStart, payloadStart + payloadLen)
            pages.add(Page(data.copyOfRange(i, payloadStart + payloadLen), headerType, granule, seq, lacing, payload))
            i = payloadStart + payloadLen
        }
        return pages
    }

    /** 独立实现的 Ogg CRC-32（poly 0x04C11DB7，无反射，初值 0）。 */
    private fun referenceCrc(data: ByteArray): Int {
        var crc = 0
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            for (bit in 0 until 8) {
                crc = if (crc and 0x80000000.toInt() != 0) {
                    ((crc shl 1) xor 0x04C11DB7.toInt())
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    @Suppress("unused")
    private fun bytesOut(): ByteArrayOutputStream = ByteArrayOutputStream()
}
