package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class WechatPcmTest {
    @Test fun fragmentedControlAndPartialWritesKeepPcmOrder() {
        val mic = WechatMicrophoneFrames()
        val output = mutableListOf<Byte>()
        mic.buffer.put(1).putShort(0x8000.toShort()).putInt(0)
        mic.drain(false) { _, _, _ -> error("control") }
        assertTrue(mic.started)
        mic.buffer.putInt(0).putShort(0x8001.toShort()).put(0)
        mic.drain(false) { _, _, _ -> error("fragment") }
        mic.buffer.put(4).put(byteArrayOf(2,3,4,5)).putShort(2).putShort(0x0607)
        mic.drain(false) { _, _, _ -> 0 }
        repeat(2) {
            mic.drain(false) { bytes, offset, _ ->
                output.addAll(bytes.copyOfRange(offset, offset + 2).toList())
                2
            }
        }
        assertArrayEquals(byteArrayOf(2,3,4,5,6,7), output.toByteArray())
        assertEquals(0, mic.buffer.position())
    }

    @Test fun mutedFramesAreConsumedWithoutPlayback() {
        val mic = WechatMicrophoneFrames()
        mic.buffer.put(1).putShort(2).putShort(123)
        mic.drain(true) { _, _, _ -> error("muted") }
        mic.drain(false) { _, _, _ -> error("replayed") }
        assertEquals(0, mic.buffer.position())
    }

    @Test fun downlinkOnlyFramesTheFirstBlockEvenWithShortWrites() {
        val link = WechatDownlink()
        val output = mutableListOf<Byte>()
        for (block in listOf(byteArrayOf(5,6,7,8), byteArrayOf(9,10))) {
            block.copyInto(link.pcm, 2)
            link.send(block.size) { data, pos, _ -> output.add(data[pos]); 1 }
        }
        assertArrayEquals(byteArrayOf(0,4,5,6,7,8,1,9,10), output.toByteArray())
    }
}
