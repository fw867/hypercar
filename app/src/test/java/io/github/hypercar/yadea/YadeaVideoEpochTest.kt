package io.github.hypercar.yadea

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YadeaVideoEpochTest {
    @Test fun touchFromAnOldPreviewIsRejectedEvenAfterReturningToTheSamePage() {
        val pages = YadeaPreviewPages()
        val home = pages.current
        assertTrue(pages.isCurrent(home))
        pages.advance()
        val map = pages.current
        assertFalse(pages.isCurrent(home))
        pages.advance()
        assertFalse(pages.isCurrent(home))
        assertFalse(pages.isCurrent(map))
        assertTrue(pages.isCurrent(pages.current))
        assertFalse(YadeaPreviewPages().isCurrent(pages.current))
    }

    @Test fun sameCodecPageChangesClearQueuedJpegsAndRejectLateOutputs() {
        val epoch = YadeaVideoEpoch()
        val sink = MaxFpsFrameSink(30)
        val home = epoch.current
        assertTrue(epoch.publish(home) { sink.offer(byteArrayOf(1)) })
        epoch.advance()
        sink.clear()
        assertNull(sink.take())
        assertFalse(epoch.publish(home) { sink.offer(byteArrayOf(2)) })
        val map = epoch.current
        assertTrue(epoch.publish(map) { sink.offer(byteArrayOf(3)) })
        epoch.advance()
        sink.clear()
        assertFalse(epoch.publish(map) { sink.offer(byteArrayOf(4)) })
        assertTrue(epoch.publish(epoch.current) { sink.offer(byteArrayOf(5)) })
        assertEquals(5, sink.take()?.bytes?.single()?.toInt())
    }
}
