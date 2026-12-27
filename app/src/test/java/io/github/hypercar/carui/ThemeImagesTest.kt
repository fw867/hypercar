package io.github.hypercar.carui

import com.google.zxing.RGBLuminanceSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class ThemeImagesTest {
    @Test fun qrAndWallpapersShareStaticFormatAndExtensionChecks() {
        for ((mime, name) in listOf("image/jpeg" to "a.jpg", "image/jpeg" to "a.jpeg",
            "image/webp" to "a.webp", "image/png" to "a.png")) {
            for (file in listOf(null, name)) {
                assertEquals(80 to 90, ThemeImages.target(mime, false, 80, 90, 2048, file))
                assertThrows(IllegalArgumentException::class.java) {
                    ThemeImages.target(mime, true, 80, 90, 2048, file)
                }
            }
        }
        for ((mime, name) in listOf("image/gif" to null, "image/svg+xml" to null,
            "image/heif" to null, "image/png" to "day.jpg", "image/jpeg" to "a.webp")) {
            assertThrows(IllegalArgumentException::class.java) {
                ThemeImages.target(mime, false, 80, 90, 2048, name)
            }
        }
    }

    @Test fun checksSourceBudgetBeforeScalingAndBoundsEveryOutput() {
        fun target(w: Int, h: Int, limit: Int = 2048) = ThemeImages.target("image/png", false, w, h, limit)
        assertEquals(2048 to 1024, target(8000, 4000))
        assertEquals(1 to 2048, target(1, 8192))
        assertEquals(480 to 1, target(8192, 1, 480))
        assertEquals(144 to 256, target(2160, 3840, 256))
        assertEquals(2048 to 2048, target(4096, 4096))
        for ((w, h) in listOf(8193 to 1, 1 to 8193, 0 to 1, 1 to -1,
            8000 to 4001, 8192 to 8192, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { target(w, h, 256) }
        }
        for (invalid in listOf(0, 2049, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { target(16, 16, invalid) }
            assertThrows(IllegalArgumentException::class.java) {
                ThemeImages.qrSource(invalid, 1) { _, _ -> fail("invalid size reached row reader") }
            }
        }
    }

    private fun reject(data: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { ThemeImages.checkStillContainer(data) }
    }

    @Test fun rejectsMalformedContainersAndAnimationEvenAfterPngPixels() {
        fun chunk(type: String, data: ByteArray = byteArrayOf(), length: Int = data.size) =
            ByteBuffer.allocate(12 + data.size).putInt(length).put(type.toByteArray()).put(data).array()
        val png = ByteBuffer.allocate(8).putInt(0x89504e47.toInt()).putInt(0x0d0a1a0a).array() +
            chunk("IHDR", ByteArray(13))
        val image = chunk("IDAT", "acTL".toByteArray())
        val end = chunk("IEND")
        assertEquals("image/png", ThemeImages.checkStillContainer(png + image + end))
        assertEquals("image/jpeg", ThemeImages.checkStillContainer(byteArrayOf(-1, -40, -1, -32)))
        reject("GIF89a".toByteArray())
        for (type in listOf("acTL", "fcTL", "fdAT")) {
            reject(png + chunk(type) + image + end)
            reject(png + image + chunk(type) + end)
        }
        reject(png + image)
        reject(png + end)
        reject(png + image + end + image)
        reject(png + image + chunk("IDAT", length = Int.MAX_VALUE) + end)
        reject(png + image + chunk("IDAT", length = -1) + end)
        reject(png + image + ByteArray(8192 * 12) + end)
    }

    @Test fun rejectsHiddenWebpAnimationAndInvalidRiffChunkLengths() {
        fun chunk(type: String, data: ByteArray, length: Int = data.size) =
            ByteBuffer.allocate(8 + data.size + (data.size and 1)).order(ByteOrder.LITTLE_ENDIAN)
                .put(type.toByteArray()).putInt(length).put(data).array()
        fun webp(content: ByteArray) = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(4 + content.size).put("WEBP".toByteArray()).array() + content
        val header = chunk("VP8X", byteArrayOf(0x10) + ByteArray(9))
        val image = chunk("VP8L", "ANIM0".toByteArray())
        for (content in listOf(image, header + image, chunk("VP8 ", ByteArray(2)))) {
            assertEquals("image/webp", ThemeImages.checkStillContainer(webp(content)))
        }
        reject(webp(chunk("VP8X", byteArrayOf(0x12) + ByteArray(9)) + image))
        for (type in listOf("ANIM", "ANMF")) reject(webp(header + image + chunk(type, ByteArray(8))))
        reject(webp(image + image))
        reject(webp(header + chunk("VP8 ", ByteArray(1), Int.MAX_VALUE)))
        reject(webp(image.copyOf(image.size - 1)))
        reject(webp(image) + 0.toByte())
    }

    @Test fun rowConversionMatchesZxingAndReadsExistingThemeQr() {
        val rgb = IntArray(256) { it * 0x147a9b }
        val expected = RGBLuminanceSource(16, 16, rgb)
        val actual = ThemeImages.qrSource(16, 16) { y, row -> rgb.copyInto(row, 0, 16 * y, 16 * (y + 1)) }
        assertArrayEquals(expected.matrix, actual.matrix)

        val file = listOf(File("../themes"), File("themes")).map { it.resolve("community/coast.json") }.first { it.isFile }
        val theme = ThemeTransfer.fromFile(file.readBytes())
        val modules = requireNotNull(ThemeTransfer.qr(ThemeTransfer.link(theme)))
        val side = sqrt(modules.size.toDouble()).toInt()
        val scale = 1024 / side
        val source = ThemeImages.qrSource(side * scale, side * scale) { y, row ->
            for (x in row.indices) row[x] = modules[(y / scale) * side + x / scale]
        }
        assertEquals(theme, ThemeTransfer.fromImage(source))
    }
}
