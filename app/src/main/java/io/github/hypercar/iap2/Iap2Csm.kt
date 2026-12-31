package io.github.hypercar.iap2

import java.io.ByteArrayOutputStream

/**
 * iAP2 控制会话（CSM）分帧与 TLV 参数体编解码。
 *
 * 帧：`0x4040 | u16 总长(含头6字节) | u16 消息ID | 体`，大端，无校验和。
 * 参数：`u16 参数总长(含4字节头) | u16 参数ID | 值`，可嵌套（参数值为子参数序列）。
 * 字符串以 NUL 结尾的 UTF-8 传输。
 *
 * CSM 字节流再由链路层 [Iap2LinkEngine]（控制会话 ID，默认 10）分片承载。
 * 本文件内全部解析函数均为纯函数，便于单测。
 */
object Iap2Csm {
    const val START = 0x4040
    const val HEADER_BYTES = 6
    const val MAX_FRAME_BYTES = 0xFFFF
    internal const val PARAM_HEADER_BYTES = 4

    data class Frame(
        val messageId: Int,
        val body: ByteArray,
    ) {
        // Local RFCOMM ordering metadata, never encoded or included in frame identity.
        internal var trackIngressOrder: Long = 0L

        override fun equals(other: Any?): Boolean = other is Frame && other.messageId == messageId && other.body.contentEquals(body)

        override fun hashCode(): Int = messageId * 31 + body.contentHashCode()

        // A generated data class string would expand the entire byte array, including pairing data.
        override fun toString() = "Frame(messageId=${Iap2MessageIds.nameOf(messageId)}, bytes=${body.size})"
    }

    fun encode(
        messageId: Int,
        body: ByteArray = ByteArray(0),
    ): ByteArray {
        require(messageId in 0..0xFFFF) { "messageId must fit u16" }
        require(body.size <= MAX_FRAME_BYTES - HEADER_BYTES) { "body too large" }
        val out = ByteArray(HEADER_BYTES + body.size)
        writeU16(out, 0, START)
        writeU16(out, 2, out.size)
        writeU16(out, 4, messageId)
        body.copyInto(out, HEADER_BYTES)
        return out
    }

    /** 增量解析器：喂入任意分片的 CSM 字节流，弹出完整帧。 */
    class Parser {
        private var buffer = ByteArray(0)
        internal var receivedBytes = 0L
            private set

        internal val pendingFrameOffset: Long? get() =
            (receivedBytes - buffer.size).takeIf { buffer.firstOrNull() == 0x40.toByte() }

        internal val pendingMessageId: Int? get() =
            if (buffer.size >= HEADER_BYTES) readU16(buffer, 4) else null

        /** After [offer], a remaining start marker may still be missing part of its message ID. */
        internal fun pendingMayBe(messageId: Int): Boolean = buffer.firstOrNull() == 0x40.toByte() &&
            (buffer.size < 5 || buffer[4] == (messageId ushr 8).toByte()) &&
            (buffer.size < HEADER_BYTES || buffer[5] == messageId.toByte())

        internal fun pendingMayBeEmpty(messageId: Int): Boolean = buffer.size < HEADER_BYTES &&
            (buffer.size < 3 || buffer[2] == 0.toByte()) &&
            (buffer.size < 4 || buffer[3] == HEADER_BYTES.toByte()) && pendingMayBe(messageId)

        fun offer(chunk: ByteArray): List<Frame> = buildList {
            offerWithOffsets(chunk) { frame, _ -> add(frame) }
        }

        internal fun offerWithOffsets(chunk: ByteArray, onFrame: (Frame, Long) -> Unit) {
            receivedBytes += chunk.size
            buffer += chunk
            while (true) {
                val start = indexOfStart(buffer)
                if (start < 0) {
                    // 没有帧头：保留最后 1 字节以防跨 chunk 的 0x40
                    buffer = buffer.takeLast(1).toByteArray()
                    break
                }
                if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
                if (buffer.size < HEADER_BYTES) break
                val length = readU16(buffer, 2)
                if (length < HEADER_BYTES || length > MAX_FRAME_BYTES) {
                    buffer = buffer.copyOfRange(1, buffer.size)
                    continue
                }
                if (buffer.size < length) break
                val messageId = readU16(buffer, 4)
                onFrame(Frame(messageId, buffer.copyOfRange(HEADER_BYTES, length)), receivedBytes - buffer.size)
                buffer = buffer.copyOfRange(length, buffer.size)
            }
        }

        private fun indexOfStart(bytes: ByteArray): Int {
            if (bytes.size < 2) return -1
            for (index in 0..bytes.size - 2) {
                if (bytes[index] == 0x40.toByte() && bytes[index + 1] == 0x40.toByte()) return index
            }
            return -1
        }
    }

    // ---- TLV 参数体 ----

    data class Param(
        val id: Int,
        val value: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Param && other.id == id && other.value.contentEquals(value)

        override fun hashCode(): Int = id * 31 + value.contentHashCode()

        override fun toString() = "Param(id=$id, bytes=${value.size})"
    }

    fun param(
        id: Int,
        value: ByteArray,
    ): ByteArray {
        require(id in 0..0xFFFF) { "paramId must fit u16" }
        val out = ByteArray(4 + value.size)
        writeU16(out, 0, out.size)
        writeU16(out, 2, id)
        value.copyInto(out, 4)
        return out
    }

    fun u8(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf(value.toByte()))

    fun s16(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf((value ushr 8).toByte(), value.toByte()))

    fun u16(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf((value ushr 8).toByte(), value.toByte()))

    fun u32(
        id: Int,
        value: Long,
    ): ByteArray = param(id, u32Bytes(value))

    fun u64(
        id: Int,
        value: Long,
    ): ByteArray = param(id, u64Bytes(value))

    fun string(
        id: Int,
        value: String,
    ): ByteArray {
        require('\u0000' !in value) { "NUL-terminated string must not contain U+0000" }
        return param(id, value.encodeToByteArray() + byteArrayOf(0))
    }

    /** 嵌套参数组：参数值为子参数序列（如 0x4300 的无线组件、0x4301 的无线组）。 */
    fun group(
        id: Int,
        vararg children: ByteArray,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        children.forEach(output::write)
        return param(id, output.toByteArray())
    }

    fun parseParams(body: ByteArray): List<Param> {
        val params = ArrayList<Param>()
        var offset = 0
        while (offset + 4 <= body.size) {
            val length = readU16(body, offset)
            if (length < 4 || offset + length > body.size) break
            params += Param(readU16(body, offset + 2), body.copyOfRange(offset + 4, offset + length))
            offset += length
        }
        return params
    }

    fun hasNonEmptyParameter(body: ByteArray, id: Int): Boolean = nonEmptyParameter(body, id) != null

    /** Authentication data cannot be accepted from a partial TLV or duplicate parameter. */
    internal fun nonEmptyParameter(body: ByteArray, id: Int): Param? {
        val params = parseParams(body)
        if (params.sumOf { it.value.size + PARAM_HEADER_BYTES } != body.size) return null
        return params.singleOrNull { it.id == id }?.takeIf { it.value.isNotEmpty() }
    }

    fun u32Bytes(value: Long): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )

    fun u64Bytes(value: Long): ByteArray =
        ByteArray(8) { index -> (value ushr (8 * (7 - index))).toByte() }

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun writeU16(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }
}

/**
 * NUL 结尾的 CSM 字符串。**必须去掉全部尾部 NUL，不能只去一个**：
 * Audi MMI 3315 实测把 0x4301 无线组里的地址字段填充到定长（IPv6 后跟 22 个 NUL、
 * IPv4 后跟 5 个），只去一个会得到 `"10.174.189.1\0\0\0\0"` —— `contains('.')` 为真、
 * `contains(':')` 为假，能骗过所有「是不是 IPv4」的判断，但 Android 的 getaddrinfo
 * 解析不了它（日志表现为 `Unable to resolve host "10.174.189.1"`，NUL 不可见极难定位）。
 * 教训：协议字段里的 NUL 填充一律剥光全部尾部 0x00（2026-10-18 实车定谳）。
 */
fun Iap2Csm.Param.asStringOrNull(): String? {
    if (value.isEmpty()) return null
    var end = value.size
    while (end > 0 && value[end - 1] == 0.toByte()) end--
    return value.copyOf(end).decodeToString()
}

/** 同 [asStringOrNull]，但空值折叠为 ""（SSID/密码等允许为空的字段用）。 */
fun Iap2Csm.Param.asStringOrEmpty(): String = asStringOrNull() ?: ""

/** 大端 u16 序列（0x1D01 的收/发消息清单等）。 */
fun Iap2Csm.Param.asU16List(): List<Int> {
    if (value.size < 2 || value.size % 2 != 0) return emptyList()
    return List(value.size / 2) {
        ((value[it * 2].toInt() and 0xFF) shl 8) or (value[it * 2 + 1].toInt() and 0xFF)
    }
}

fun Iap2Csm.Param.asU8(): Int? = value.firstOrNull()?.toInt()?.and(0xFF)

fun Iap2Csm.Param.asU32(): Int =
    if (value.size >= 4) {
        ((value[0].toInt() and 0xFF) shl 24) or
            ((value[1].toInt() and 0xFF) shl 16) or
            ((value[2].toInt() and 0xFF) shl 8) or
            (value[3].toInt() and 0xFF)
    } else {
        0
    }
