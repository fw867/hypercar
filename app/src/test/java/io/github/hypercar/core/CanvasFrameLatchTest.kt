package io.github.hypercar.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasFrameLatchTest {
    @Test fun timedOutCanvasMustBeDrainedBeforePostingTheNextFrame() {
        val latch = CanvasFrameLatch()
        latch.posted()
        assertFalse(latch.consume(0L))
        assertTrue(latch.pending)

        // A late buffer is drained instead of being stamped with the next render's PTS.
        assertTrue(latch.consume(100L))
        assertFalse(latch.pending)
        latch.posted()
        assertFalse(latch.consume(100L))
        assertFalse(latch.consume(99L))
        assertTrue(latch.pending)
        assertTrue(latch.consume(101L))
        assertFalse(latch.pending)
        assertFalse(latch.consume(102L))
    }
}
