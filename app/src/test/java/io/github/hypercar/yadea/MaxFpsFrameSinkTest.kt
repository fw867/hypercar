package io.github.hypercar.yadea

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaxFpsFrameSinkTest {
    @Test fun cutoverStopsTheRemainingDatagramsOfAnAlreadyDequeuedFrame() {
        var now = 0L
        val sink = MaxFpsFrameSink(30) { now }
        sink.offer(ByteArray(90_000))
        val old = checkNotNull(sink.take())
        var sent = 0
        val complete = YadeaWire.forEachImageDatagram(old.bytes, 1, 100, { sink.isCurrent(old) }) {
            sent++
            sink.clear()
        }
        assertEquals(1, sent)
        assertFalse(complete)
        now += 34_000_000L
        sink.offer(byteArrayOf(2))
        assertTrue(sink.isCurrent(checkNotNull(sink.take())))
    }
    @Test
    fun admitsAtMostTenFrameStartsPerSecond() {
        var now = 0L
        val sink = MaxFpsFrameSink(10) { now }
        val admitted = mutableListOf<Long>()

        repeat(100) {
            now = it * 10_000_000L
            sink.offer(byteArrayOf(it.toByte()))
            if (sink.take() != null) admitted += now
        }

        assertEquals(10, admitted.size)
        admitted.zipWithNext().forEach { (first, second) ->
            assertEquals(100_000_000L, second - first)
        }
    }

    @Test
    fun aDelayedReadDoesNotCauseCatchUpBursts() {
        var now = 0L
        val sink = MaxFpsFrameSink(10) { now }
        sink.offer(byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), sink.take()?.bytes)

        now = 250_000_000L
        sink.offer(byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), sink.take()?.bytes)
        now = 349_999_999L
        sink.offer(byteArrayOf(3))
        assertNull(sink.take())
        now = 350_000_000L
        assertArrayEquals(byteArrayOf(3), sink.take()?.bytes)
    }

    @Test
    fun clearDropsTheQueuedFrameWithoutChangingTheRateSlot() {
        var now = 0L
        val sink = MaxFpsFrameSink(10) { now }
        sink.offer(byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), sink.take()?.bytes)
        sink.offer(byteArrayOf(2))
        sink.clear()
        now = 100_000_000L
        assertNull(sink.take())
        sink.offer(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), sink.take()?.bytes)
    }
}
