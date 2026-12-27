package io.github.hypercar.carui

import com.google.zxing.PlanarYUVLuminanceSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalCoroutinesApi::class)
internal object ThemeImages {
    const val QR_BYTES = 8 * 1024 * 1024
    const val PHOTO_BYTES = 16 * 1024 * 1024
    const val MAX_SIDE = 2048
    private const val MAX_CHUNKS = 8192

    // Serialise the large, synchronous reads and conversions. Neither queue is
    // used when the car loads its wallpaper, even if a document provider stalls.
    val transfers = Dispatchers.IO.limitedParallelism(1)
    val previews = Dispatchers.IO.limitedParallelism(1)

    fun target(mime: String, animated: Boolean, width: Int, height: Int, limit: Int,
        name: String? = null): Pair<Int, Int> {
        require(!animated && limit in 1..MAX_SIDE)
        val extension = name?.substringAfterLast('.')
        require(when (mime) {
            "image/jpeg" -> extension == null || extension == "jpg" || extension == "jpeg"
            "image/png" -> extension == null || extension == "png"
            "image/webp" -> extension == null || extension == "webp"
            else -> false
        })
        require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 32_000_000L)
        val side = maxOf(width, height)
        if (side <= limit) return width to height
        return (width * limit / side).coerceAtLeast(1) to (height * limit / side).coerceAtLeast(1)
    }

    // Reject unknown containers before handing them to a platform codec. Some
    // decoders expose only the first frame, so inspect later chunks too. Skip
    // payloads by their bounded lengths, never scan pixels for marker strings.
    fun checkStillContainer(data: ByteArray): String {
        require(data.size in 4..PHOTO_BYTES)
        val bytes = ByteBuffer.wrap(data)
        val signature = bytes.getInt(0)
        return when {
            signature ushr 8 == 0xffd8ff -> "image/jpeg"
            signature == 0x89504e47.toInt() -> {
                require(data.size >= 8 && bytes.getInt(4) == 0x0d0a1a0a)
                checkPng(bytes)
                "image/png"
            }
            else -> {
                require(data.size >= 12 && signature == 0x52494646 && bytes.getInt(8) == 0x57454250) // RIFF WEBP
                checkWebp(bytes.order(ByteOrder.LITTLE_ENDIAN))
                "image/webp"
            }
        }
    }

    private fun checkPng(bytes: ByteBuffer) {
        var pos = 8
        var pixels = false
        repeat(MAX_CHUNKS) {
            require(pos <= bytes.limit() - 12)
            val length = bytes.getInt(pos)
            require(length in 0..(bytes.limit() - pos - 12))
            val type = bytes.getInt(pos + 4)
            if (pos == 8) require(type == 0x49484452) // IHDR
            when (type) {
                0x49484452 -> require(pos == 8 && length == 13)
                0x6163544c, 0x6663544c, 0x66644154 -> throw IllegalArgumentException("Animated PNG")
                0x49444154 -> if (length > 0) pixels = true // IDAT
                0x49454e44 -> { // IEND
                    require(pixels && length == 0 && pos + 12 == bytes.limit())
                    return
                }
            }
            pos += length + 12
        }
        throw IllegalArgumentException("Too many PNG chunks")
    }

    private fun checkWebp(bytes: ByteBuffer) {
        require(bytes.getInt(4) == bytes.limit() - 8)
        var pos = 12
        var pixels = false
        var count = 0
        while (pos < bytes.limit()) {
            require(++count <= MAX_CHUNKS && pos <= bytes.limit() - 8)
            val length = bytes.getInt(pos + 4)
            require(length in 0..(bytes.limit() - pos - 8))
            when (bytes.getInt(pos)) {
                0x58385056 -> require(pos == 12 && length == 10 && bytes.get(pos + 8).toInt() and 2 == 0) // VP8X
                0x4d494e41, 0x464d4e41 -> throw IllegalArgumentException("Animated WebP") // ANIM, ANMF
                0x20385056, 0x4c385056 -> { // VP8, VP8L
                    require(!pixels && length > 0)
                    pixels = true
                }
            }
            pos += 8 + length + (length and 1) // RIFF pads odd chunks to even lengths
        }
        require(pixels && pos == bytes.limit())
    }

    // Match ZXing's RGBLuminanceSource using just one ARGB row. The complete
    // grayscale plane is at most 4 MiB and is reused by the QR reader.
    fun qrSource(width: Int, height: Int, readRow: (Int, IntArray) -> Unit): PlanarYUVLuminanceSource {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE)
        val row = IntArray(width)
        val plane = ByteArray(width * height)
        var next = 0
        for (y in 0 until height) {
            readRow(y, row)
            for (pixel in row) {
                val red = pixel shr 16 and 255
                val green = pixel shr 8 and 255
                val blue = pixel and 255
                plane[next++] = ((red + green * 2 + blue) shr 2).toByte()
            }
        }
        return PlanarYUVLuminanceSource(plane, width, height, 0, 0, width, height, false)
    }
}
