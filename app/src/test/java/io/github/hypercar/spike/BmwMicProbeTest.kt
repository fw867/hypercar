package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class BmwMicProbeTest {
    @Test fun partialWritesPlayOnceThenRestore() {
        val cue = byteArrayOf(5,6,7,8)
        val mic = byteArrayOf(1,2,3,4)
        val probe = BmwMicProbe(cue) {}
        val out = mutableListOf<Byte>()
        for (t in listOf(0L,4999L,5000L,5001L,5002L,8000L)) {
            probe.write(t, mic, 0, 4) { b, i, n ->
                assertTrue(n >= 2)
                out.add(b[i]); out.add(b[i+1]); 2
            }
        }
        assertArrayEquals(byteArrayOf(1,2,1,2,5,6,7,8,1,2,1,2),out.toByteArray())
    }
    @Test fun stalledCueExpires() {
        val probe = BmwMicProbe(byteArrayOf(5,6)) {}
        val mic = byteArrayOf(1,2)
        probe.write(0,mic,0,2) { _,_,_ -> 2 }
        probe.write(5000,mic,0,2) { _,_,_ -> 0 }
        probe.write(8000,mic,0,2) { b,_,_ -> assertSame(mic,b); 2 }
    }
    @Test fun systemMuteStillSkipsWrites() {
        val mic = WechatMicrophoneFrames()
        mic.buffer.put(1).putShort(2).putShort(123)
        mic.drain(true) { _,_,_ -> error("muted") }
        assertEquals(0, mic.buffer.position())
    }
}
