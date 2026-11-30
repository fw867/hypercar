package io.github.hypercar.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** DLT v1 storage headers wrap the original wire messages without re-encoding their payloads. */
internal object DltStorage {
    private val appId = "HCAR".encodeToByteArray()
    private val storageMagic = byteArrayOf(0x44, 0x4c, 0x54, 1)

    fun records(bytes: ByteArray, size: Int, epochMs: Long): List<ByteArray>? {
        if (size !in 4..bytes.size) return null
        var offset = 0
        val records = mutableListOf<ByteArray>()
        while (offset < size) {
            if (size - offset < 4) return null
            val flags = bytes[offset].toInt() and 0xff
            if (flags and 0xe0 != 0x20) return null
            val length = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
            val hasEcu = flags and 4 != 0
            val optionalWords = Integer.bitCount(flags and 0x1c)
            val minimum = 4 + optionalWords * 4 + if (flags and 1 != 0) 10 else 0
            if (length !in minimum..(size - offset)) return null
            val ecu = if (hasEcu) bytes.copyOfRange(offset + 4, offset + 8) else ByteArray(4)
            records += storageHeader(epochMs, ecu, length).put(bytes, offset, length).array()
            offset += length
        }
        return records
    }

    fun marker(message: String, epochMs: Long, counter: Int): ByteArray {
        val utf8 = message.encodeToByteArray()
        val length = 4 + 4 + 10 + 4 + 2 + utf8.size + 1
        require(length <= 0xffff)
        return storageHeader(epochMs, appId, length)
            .order(ByteOrder.BIG_ENDIAN)
            .put(0x25).put(counter.toByte()).putShort(length.toShort())
            .put(appId).put(0x41).put(1).put(appId).put("MARK".encodeToByteArray())
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x8200).putShort((utf8.size + 1).toShort()).put(utf8).put(0).array()
    }

    private fun storageHeader(epochMs: Long, ecu: ByteArray, length: Int): ByteBuffer =
        ByteBuffer.allocate(16 + length).order(ByteOrder.LITTLE_ENDIAN)
            .put(storageMagic).putInt((epochMs / 1000).toInt())
            .putInt((epochMs % 1000 * 1000).toInt()).put(ecu)
}
