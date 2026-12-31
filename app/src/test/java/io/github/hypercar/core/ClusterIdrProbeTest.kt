package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ClusterIdrProbeTest {
    private val sps = byteArrayOf(0, 0, 1, 0x67, 0x42, 0x40, 0, 0, 3, 1, 1)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0x24)
    private val slice = byteArrayOf(0, 0, 0, 1, 0x65, 1)

    @Test fun duplicateHeadersAndMultipleSlicesStayIntactForTheSender() {
        val sei = byteArrayOf(0, 0, 1, 6, 7)
        val picture = slice + slice
        val bytes = sps + pps + sps + pps + sei + picture
        val original = bytes.copyOf()
        val parsed = checkNotNull(ClusterIdrProbe.parse(bytes))
        assertEquals(ByteBuffer.wrap(byteArrayOf(0) + sps), parsed.sps)
        assertEquals(ByteBuffer.wrap(pps), parsed.pps)
        assertArrayEquals(picture, bytes.copyOfRange(parsed.picture, bytes.size))
        assertArrayEquals(original, bytes)
    }

    @Test fun ppsBeforeSpsMatchesTheSendersFirstParameterPair() {
        val parsed = checkNotNull(ClusterIdrProbe.parse(pps + sps + slice))
        assertEquals(ByteBuffer.wrap(byteArrayOf(0) + sps), parsed.sps)
        assertEquals(ByteBuffer.wrap(pps), parsed.pps)
        assertEquals(pps.size + sps.size, parsed.picture)
    }

    @Test fun requiresAnnexBAndPayloadAfterEachRequiredHeader() {
        val maxSps = byteArrayOf(0, 0, 1, 0x67) + ByteArray(8191) { 0x42 }
        assertNotNull(ClusterIdrProbe.parse(maxSps + pps + slice))
        for (bytes in listOf(byteArrayOf(1) + sps + pps + slice,
            maxSps + byteArrayOf(0x42) + pps + slice,
            sps.copyOf(4) + pps + slice, sps + pps.copyOf(5) + slice,
            sps + pps + slice.copyOf(5), sps + pps + slice.copyOf(5) + slice)) {
            assertNull(ClusterIdrProbe.parse(bytes))
        }
    }

    @Test fun noFallbackToAnEarlierIdrWhenTheSyncRequestIsLate() {
        assertNotNull(ClusterIdrProbe.parse(sps + pps + slice))
        val delta = byteArrayOf(0, 0, 1, 0x41, 1)
        for (bytes in listOf(byteArrayOf(), sps + pps, slice, sps + slice, pps + slice,
            sps + pps + delta, sps + pps + delta + slice, sps + pps + byteArrayOf(0, 0, 1),
            sps + pps + slice + ByteArray(1024 * 1024))) {
            assertNull(ClusterIdrProbe.parse(bytes))
        }
    }

    @Test fun neverQueuesOrReplacesAnInFlightSoftwareDecode() {
        val budget = ClusterIdrProbe.Budget()
        assertTrue(budget.begin(0))
        assertFalse(budget.begin(1))
        budget.end(2, attempted = false) // response was still a delta frame
        assertTrue(budget.begin(3))
        assertFalse(budget.begin(60_000)) // a blocked decoder still owns its slot
        budget.end(61_000, attempted = true)
        assertFalse(budget.begin(70_999))
        assertTrue(budget.begin(71_000))
    }

    @Test fun readsOnlyTheSafeCenterRespectingPaddingAndPixelStride() {
        val y = ByteBuffer.allocate(12 * 36 + 3).apply {
            for (i in 0 until capacity()) put(i, 240.toByte())
            position(3)
        }
        val safe = DisplayRect(4, 2, 8, 8)
        for (v in 4..7) for (u in 6..9) y.put(3 + v * 36 + u * 2, 16)
        assertEquals("meanY=16,min=16,peak=16,n=16", ClusterIdrProbe.measure(y, 36, 2, 16, 12, safe))
        y.put(3 + 7 * 36 + 9 * 2, 176.toByte())
        assertEquals("meanY=26,min=16,peak=176,n=16", ClusterIdrProbe.measure(y, 36, 2, 16, 12, safe))
        assertEquals(3, y.position())
    }

    @Test fun singlePixelAtTheLastStrideOffsetMustBeInsideThePlaneAndCrop() {
        assertEquals("meanY=42,min=42,peak=42,n=1", ClusterIdrProbe.measure(
            ByteBuffer.wrap(byteArrayOf(42)), 1, 1, 1, 1, DisplayRect(0, 0, 1, 1)))
        val y = ByteBuffer.allocate(16).apply {
            put(15, 255.toByte())
            position(2)
        }
        val corner = DisplayRect(2, 1, 1, 1)
        assertEquals("meanY=255,min=255,peak=255,n=1", ClusterIdrProbe.measure(y, 7, 3, 3, 2, corner))
        for (crop in listOf(corner.copy(x = -1), corner.copy(y = -1),
            corner.copy(width = 2), corner.copy(height = 2))) {
            assertNull(ClusterIdrProbe.measure(y, 7, 3, 3, 2, crop))
        }
        assertNull(ClusterIdrProbe.measure(y, 6, 3, 3, 2, corner))
        assertNull(ClusterIdrProbe.measure(y, 7, Int.MAX_VALUE, 3, 2, corner))
        y.limit(15)
        assertNull(ClusterIdrProbe.measure(y, 7, 3, 3, 2, corner))
        assertEquals(2, y.position())
    }

    @Test fun invalidCropStrideAndTruncatedOutputAreUnknown() {
        val safe = DisplayRect(514, 192, 612, 526)
        val y = ByteBuffer.allocate(1920 * 900)
        assertEquals("meanY=0,min=0,peak=0,n=512", ClusterIdrProbe.measure(y, 1920, 1, 1920, 900, safe))
        assertNull(ClusterIdrProbe.measure(y, 1919, 1, 1920, 900, safe))
        assertNull(ClusterIdrProbe.measure(y, 1920, 1, 1920, 900, safe.copy(x = Int.MAX_VALUE)))
        assertNull(ClusterIdrProbe.measure(y, 1920, 1, 1920, 900, safe.copy(height = 0)))
        y.limit(1)
        assertNull(ClusterIdrProbe.measure(y, 1920, 1, 1920, 900, safe))
    }
}
