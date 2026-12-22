package io.github.hypercar.yadea

import io.github.hypercar.session.AsyncLogcat as Log
import io.github.hypercar.core.RustCoreBridge
import java.nio.ByteBuffer

internal data class PackedYuvFrame(val width: Int, val height: Int, val bytes: ByteArray)

internal data class YuvPlane(
    val buffer: ByteBuffer,
    val base: Int,
    val rowStride: Int,
    val pixelStride: Int,
)

internal object Yuv420Frame {
    @Volatile private var nativeFailureReported = false

    fun pack(
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        y: YuvPlane,
        u: YuvPlane,
        v: YuvPlane,
    ): PackedYuvFrame {
        require(left >= 0 && top >= 0 && width > 0 && height > 0)
        require(width % 2 == 0 && height % 2 == 0)
        if (listOf(y, u, v).all { it.buffer.isDirect }) {
            val native = runCatching {
                RustCoreBridge.nativePackNv21(
                    y.buffer, y.base, u.buffer, u.base, v.buffer, v.base,
                    left, top, width, height,
                    y.rowStride, y.pixelStride,
                    u.rowStride, u.pixelStride,
                    v.rowStride, v.pixelStride,
                )
            }.onFailure {
                if (!nativeFailureReported) {
                    nativeFailureReported = true
                    Log.w("YadeaVideo", "native NV21 packer unavailable; using Java fallback", it)
                }
            }.getOrNull()
            if (native != null && native.size == width * height * 3 / 2) {
                return PackedYuvFrame(width, height, native)
            }
        }
        return packSoftware(left, top, width, height, y, u, v)
    }

    private fun packSoftware(
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        y: YuvPlane,
        u: YuvPlane,
        v: YuvPlane,
    ): PackedYuvFrame {
        val output = ByteArray(width * height * 3 / 2)
        val luma = if (y.pixelStride == 1) y.copy(buffer = y.buffer.duplicate()) else y
        var offset = 0
        for (row in 0 until height) {
            luma.copyRow(top + row, left, width, output, offset)
            offset += width
        }
        val chromaWidth = width / 2
        for (row in 0 until height / 2) {
            val sourceRow = top / 2 + row
            val sourceX = left / 2
            u.copyRow(sourceRow, sourceX, chromaWidth, output, offset, interleaveWith = v)
            offset += chromaWidth * 2
        }
        return PackedYuvFrame(width, height, output)
    }

    private fun YuvPlane.copyRow(
        row: Int,
        x: Int,
        width: Int,
        output: ByteArray,
        offset: Int,
        interleaveWith: YuvPlane? = null,
    ) {
        val start = base + row * rowStride + x * pixelStride
        if (interleaveWith == null) {
            if (pixelStride == 1) {
                buffer.position(start)
                buffer.get(output, offset, width)
            } else {
                for (index in 0 until width) {
                    output[offset + index] = buffer.get(start + index * pixelStride)
                }
            }
            return
        }
        val otherStart = interleaveWith.base + row * interleaveWith.rowStride +
                x * interleaveWith.pixelStride
        var sourceOffset = 0
        var targetOffset = offset
        while (sourceOffset < width) {
            // YuvImage expects NV21, whose chroma plane is interleaved V/U.
            output[targetOffset++] = interleaveWith.buffer.get(
                otherStart + sourceOffset * interleaveWith.pixelStride,
            )
            output[targetOffset++] = buffer.get(start + sourceOffset * pixelStride)
            sourceOffset++
        }
    }
}
