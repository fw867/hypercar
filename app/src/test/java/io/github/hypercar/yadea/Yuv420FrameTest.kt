package io.github.hypercar.yadea

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class Yuv420FrameTest {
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
