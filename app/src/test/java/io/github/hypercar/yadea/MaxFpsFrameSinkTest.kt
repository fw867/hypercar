package io.github.hypercar.yadea

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaxFpsFrameSinkTest {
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
        assertArrayEquals(byteArrayOf(1), sink.take())

        now = 250_000_000L
        sink.offer(byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), sink.take())
        now = 349_999_999L
        sink.offer(byteArrayOf(3))
        assertNull(sink.take())
        now = 350_000_000L
        assertArrayEquals(byteArrayOf(3), sink.take())
    }

    @Test
    fun clearDropsTheQueuedFrameWithoutChangingTheRateSlot() {
        var now = 0L
        val sink = MaxFpsFrameSink(10) { now }
        sink.offer(byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), sink.take())
        sink.offer(byteArrayOf(2))
        sink.clear()
        now = 100_000_000L
        assertNull(sink.take())
        sink.offer(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), sink.take())
    }
}
