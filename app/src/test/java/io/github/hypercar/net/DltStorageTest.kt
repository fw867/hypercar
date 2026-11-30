package io.github.hypercar.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DltStorageTest {
    @Test fun captureStartsOff() {
        val capture = DltViewerCapture()
        assertFalse(capture.status.value.active)
        assertEquals(0, capture.export().size)
    }

    @Test fun wrapsEveryMessageInOneDatagramWithoutChangingWireBytes() {
        val first = byteArrayOf(0x24, 7, 0, 9, 0x4d, 0x47, 0x48, 0x53, 42)
        val second = byteArrayOf(0x20, 8, 0, 5, 11)
        val records = DltStorage.records(first + second, first.size + second.size, 1_234)
        requireNotNull(records)
        assertEquals(2, records.size)
        val header = byteArrayOf(0x44, 0x4c, 0x54, 1, 1, 0, 0, 0, 0x10, 0x92.toByte(), 3, 0)
        assertArrayEquals(header + "MGHS".toByteArray() + first, records[0])
        assertArrayEquals(header + ByteArray(4) + second, records[1])
    }

    @Test fun rejectsTruncatedMessagesAndHeadersWithoutKeepingPartialRecords() {
        assertNull(DltStorage.records(byteArrayOf(0x24, 0, 0, 7, 0, 0, 0), 7, 0))
        assertNull(DltStorage.records(byteArrayOf(0x20, 0, 0, 4, 0x20, 1, 0, 9), 8, 0))
        assertNull(DltStorage.records(byteArrayOf(0x40, 0, 0, 4), 4, 0))
    }
}
