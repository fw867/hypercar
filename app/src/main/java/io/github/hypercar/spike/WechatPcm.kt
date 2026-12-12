package io.github.hypercar.spike

import java.nio.ByteBuffer

/** Engine -> WeChat. The start byte and framed PCM/control messages can span socket reads. */
internal class WechatMicrophoneFrames {
    val buffer: ByteBuffer = ByteBuffer.allocate(65536)
    var started = false
        private set

    fun drain(mute: Boolean, write: (ByteArray, Int, Int) -> Int) {
        if (buffer.position() == 0) return
        buffer.flip()
        if (!started) {
            check(buffer.get().toInt() == 1)
            started = true
        }
        while (buffer.remaining() >= 2) {
            val header = buffer.position()
            val count = buffer.getShort(header).toInt() and 0xffff
            val payload = when (count) {
                0x8001 -> 0
                0x8000 -> 8
                else -> count.also { check(it in 2..0x7ffe && it % 2 == 0) }
            }
            if (buffer.remaining() < payload + 2) break
            if (count < 0x8000 && !mute) {
                val written = write(buffer.array(), header + 2, count)
                check(written in 0..count && written % 2 == 0)
                // Non-blocking AudioTrack may accept only part of a frame.
                if (written < count) {
                    buffer.position(header + written)
                    buffer.putShort(buffer.position(), (count - written).toShort())
                    break
                }
            }
            buffer.position(header + 2 + payload)
        }
        buffer.compact()
    }
}

/** WeChat -> engine. Only the first block carries a length and ready marker. */
internal class WechatDownlink {
    val pcm = ByteArray(963)
    private var ready = false

    fun send(count: Int, write: (ByteArray, Int, Int) -> Int) {
        check(count in 2..960 && count % 2 == 0)
        if (!ready) {
            pcm[0] = (count shr 8).toByte()
            pcm[1] = count.toByte()
            pcm[count + 2] = 1
        }
        var offset = if (ready) 2 else 0
        val end = if (ready) count + 2 else count + 3
        while (offset < end) {
            val n = write(pcm, offset, end - offset)
            check(n in 1..(end - offset))
            offset += n
        }
        ready = true
    }
}
