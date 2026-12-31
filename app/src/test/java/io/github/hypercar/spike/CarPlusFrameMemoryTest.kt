package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class CarPlusFrameMemoryTest {
    private class Buffer(val bytes: Int) : AutoCloseable {
        var closed = false
        override fun close() {
            check(!closed)
            closed = true
        }
    }

    @Test fun sameSourceReusesOnlyStorageAndResizingRetiresIt() {
        val slot = CarPlusFrameSlot(::Buffer)
        var captures = 0
        val first = requireNotNull(slot.capture(4096) { captures++; it })
        assertSame(first, slot.capture(4096) { captures++; it })
        assertEquals(2, captures)
        val resized = requireNotNull(slot.capture(8192) {
            assertTrue(first.closed)
            assertEquals(8192, it.bytes)
            it
        })
        assertFalse(resized.closed)
        slot.close()
        assertTrue(resized.closed)
        assertNull(slot.capture(8192) { true })
    }

    @Test fun staleOrFailedReadsNeverSupplyTheNextFrame() {
        val slot = CarPlusFrameSlot(::Buffer)
        val first = requireNotNull(slot.capture(64) { it })
        assertNull(slot.capture<Boolean>(64) { null })
        assertTrue(first.closed)
        val second = requireNotNull(slot.capture(64) { it })
        assertNotSame(first, second)
        assertTrue(runCatching { slot.capture<Boolean>(64) { error("lost Binder") } }.isFailure)
        assertTrue(second.closed)
        val large = requireNotNull(slot.capture(8192 * 1024 + 1) { it })
        assertTrue(large.closed)
        slot.close()
    }

    @Test fun retiringDuringACaptureNeverClosesTheBufferUnderTheWriter() {
        val slot = CarPlusFrameSlot(::Buffer)
        val next = CarPlusFrameSlot(::Buffer)
        lateinit var replacement: Buffer
        val old = requireNotNull(slot.capture(64) { inFlight ->
            assertNull(slot.capture(64) { true })
            slot.close()
            replacement = requireNotNull(next.capture(64) { it })
            assertNotSame(inFlight, replacement)
            assertFalse(inFlight.closed)
            inFlight
        })
        assertTrue(old.closed)
        slot.close()
        assertNull(slot.capture(64) { true })
        assertSame(replacement, next.capture(64) { it })
        assertFalse(replacement.closed)
        next.close()
        assertTrue(replacement.closed)
    }
}
