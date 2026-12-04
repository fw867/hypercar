package io.github.hypercar.yadea

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class Yuv420FrameTest {
    @Test
    fun softwareFallbackCopiesPaddedRowsFromNonzeroPositionsWithoutMovingTheSource() {
        val y = ByteBuffer.wrap(byteArrayOf(99, 98, 1, 2, 97, 96, 3, 4, 95, 94))
        y.position(2)
        val u = ByteBuffer.wrap(byteArrayOf(99, 10))
        val v = ByteBuffer.wrap(byteArrayOf(99, 40))
        u.position(1)
        v.position(1)
        val frame = Yuv420Frame.pack(0, 0, 2, 2, YuvPlane(y, y.position(), 4, 1),
            YuvPlane(u, u.position(), 1, 1), YuvPlane(v, v.position(), 1, 1))

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 40, 10), frame.bytes)
        assertEquals(2, y.position())
        assertEquals(1, u.position())
        assertEquals(1, v.position())
    }

    @Test
    fun softwareFallbackPacksNv21WithCroppedStrides() {
        val y = ByteBuffer.wrap(byteArrayOf(1, 2, 9, 9, 3, 4, 9, 9))
        val u = ByteBuffer.wrap(byteArrayOf(10, 11, 20, 21))
        val v = ByteBuffer.wrap(byteArrayOf(40, 41, 50, 51))

        val frame = Yuv420Frame.pack(
            0, 0, 2, 2,
            YuvPlane(y, 0, 4, 1),
            YuvPlane(u, 0, 2, 1),
            YuvPlane(v, 0, 2, 1),
        )

        assertEquals(2, frame.width)
        assertEquals(2, frame.height)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 40, 10), frame.bytes)
    }

    @Test
    fun softwareFallbackHandlesSemiPlanarPixelStrideTwo() {
        val y = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        val u = ByteBuffer.wrap(byteArrayOf(0, 0, 10, 0, 11, 0, 0, 0))
        val v = ByteBuffer.wrap(byteArrayOf(0, 0, 40, 0, 41, 0, 0, 0))

        val frame = Yuv420Frame.pack(
            0, 0, 2, 2,
            YuvPlane(y, 0, 2, 1),
            YuvPlane(u, 2, 4, 2),
            YuvPlane(v, 2, 4, 2),
        )

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 40, 10), frame.bytes)
    }
}
