package io.github.hypercar.spike

import kotlin.math.abs
import kotlin.math.ceil

/** Shared by the client allocating the buffer and the shell service capturing into it. */
internal class InstrumentMapCapture private constructor(
    val left: Int, val top: Int, val width: Int, val height: Int, val scale: Float,
    private val bufferWidth: Int, private val bufferHeight: Int,
) {
    val byteCount: Int get() = bufferWidth * bufferHeight * 4

    fun accepts(width: Int, height: Int): Boolean = width in 1..bufferWidth && height in 1..bufferHeight &&
        abs(width - this.width * scale) <= 1f && abs(height - this.height * scale) <= 1f

    companion object {
        const val LEGACY_WIDTH = 960
        const val LEGACY_HEIGHT = 540
        private const val MAX_DISPLAY_EDGE = 16384

        fun plan(sourceWidth: Int, sourceHeight: Int, areaWidth: Int, areaHeight: Int,
                 fillBackground: Boolean): InstrumentMapCapture? {
            if (sourceWidth !in 1..MAX_DISPLAY_EDGE || sourceHeight !in 1..MAX_DISPLAY_EDGE) return null
            if (!fillBackground) {
                if (areaWidth !in 1..LEGACY_WIDTH || areaHeight !in 1..LEGACY_HEIGHT) return null
                val scale = minOf(areaWidth.toFloat() / sourceWidth, areaHeight.toFloat() / sourceHeight)
                return InstrumentMapCapture(0, 0, sourceWidth, sourceHeight, scale, areaWidth, areaHeight)
            }
            if (areaWidth !in 1..MAX_DISPLAY_EDGE || areaHeight !in 1..MAX_DISPLAY_EDGE) return null
            // Capture the part of the native display that can actually be visible in the background.
            val cropWidth = (sourceHeight * areaWidth / areaHeight).coerceIn(1, sourceWidth)
            val cropHeight = (sourceWidth * areaHeight / areaWidth).coerceIn(1, sourceHeight)
            val scale = minOf(1f, areaWidth.toFloat() / cropWidth, areaHeight.toFloat() / cropHeight,
                // Bound the shared RGBA buffer even if both displays report very large dimensions.
                4096f / maxOf(cropWidth, cropHeight), 2160f / minOf(cropWidth, cropHeight))
            val bufferWidth = ceil(cropWidth * scale).toInt().coerceIn(1, areaWidth)
            val bufferHeight = ceil(cropHeight * scale).toInt().coerceIn(1, areaHeight)
            return InstrumentMapCapture((sourceWidth - cropWidth) / 2, (sourceHeight - cropHeight) / 2,
                cropWidth, cropHeight, scale, bufferWidth, bufferHeight)
        }
    }
}
