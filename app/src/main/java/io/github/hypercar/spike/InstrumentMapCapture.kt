package io.github.hypercar.spike

import io.github.hypercar.carui.DisplayRect
import java.nio.IntBuffer
import kotlin.math.abs
import kotlin.math.ceil

/** Shared by the client allocating the buffer and the shell service capturing into it. */
internal class InstrumentMapCapture private constructor(
    val areaWidth: Int, val areaHeight: Int, val fillBackground: Boolean,
    val left: Int, val top: Int, val width: Int, val height: Int, val scale: Float,
    private val bufferWidth: Int, private val bufferHeight: Int,
    private val fallbackFor: InstrumentMapCapture? = null,
) {
    val byteCount: Int get() = bufferWidth * bufferHeight * 4

    fun accepts(width: Int, height: Int): Boolean = width in 1..bufferWidth && height in 1..bufferHeight &&
        abs(width - this.width * scale) <= 1f && abs(height - this.height * scale) <= 1f

    fun fallback(sourceWidth: Int, sourceHeight: Int): InstrumentMapCapture? =
        plan(sourceWidth, sourceHeight, minOf(areaWidth, LEGACY_WIDTH), minOf(areaHeight, LEGACY_HEIGHT),
            fillBackground = false, fallbackFor = this)

    /** Only a fallback reads the whole source for a cropped draw. Scale both original edges. */
    fun visibleCrop(w: Int, h: Int): DisplayRect? {
        val crop = fallbackFor ?: return null
        fun scale(x: Int, from: Int, to: Int) = (x * to + from / 2) / from
        val x = scale(crop.left, width, w).coerceAtMost(w - 1)
        val y = scale(crop.top, height, h).coerceAtMost(h - 1)
        val right = scale(crop.left + crop.width, width, w).coerceIn(x + 1, w)
        val bottom = scale(crop.top + crop.height, height, h).coerceIn(y + 1, h)
        return DisplayRect(x, y, right - x, bottom - y)
    }

    val isFallback get() = fallbackFor != null

    /** Read only the pixels to be drawn, without advancing the buffer used to build the bitmap. */
    fun hasMapPixels(pixels: IntBuffer, w: Int, h: Int): Boolean {
        if (!accepts(w, h) || pixels.remaining() < w * h) return false
        val area = visibleCrop(w, h) ?: DisplayRect(0, 0, w, h)
        val origin = pixels.position() + area.y * w + area.x
        val first = pixels.get(origin)
        for (row in 0 until area.height) {
            val start = origin + row * w
            for (index in start until start + area.width) if (pixels.get(index) != first) return true
        }
        return false
    }

    companion object {
        const val LEGACY_WIDTH = 960
        const val LEGACY_HEIGHT = 540
        private const val MAX_DISPLAY_EDGE = 16384

        fun plan(sourceWidth: Int, sourceHeight: Int, areaWidth: Int, areaHeight: Int,
                 fillBackground: Boolean, fallbackFor: InstrumentMapCapture? = null,
                 topForHeight: ((Int) -> Int)? = null,
                 leftForWidth: ((Int) -> Int)? = null): InstrumentMapCapture? {
            if (sourceWidth !in 1..MAX_DISPLAY_EDGE || sourceHeight !in 1..MAX_DISPLAY_EDGE) return null
            if (!fillBackground) {
                if (areaWidth !in 1..LEGACY_WIDTH || areaHeight !in 1..LEGACY_HEIGHT) return null
                val scale = minOf(areaWidth.toFloat() / sourceWidth, areaHeight.toFloat() / sourceHeight)
                if (leftForWidth != null && leftForWidth(sourceWidth) != 0) return null
                if (topForHeight != null && topForHeight(sourceHeight) != 0) return null
                return InstrumentMapCapture(areaWidth, areaHeight, false, 0, 0, sourceWidth, sourceHeight,
                    scale, areaWidth, areaHeight, fallbackFor)
            }
            if (areaWidth !in 1..MAX_DISPLAY_EDGE || areaHeight !in 1..MAX_DISPLAY_EDGE) return null
            // Capture the part of the native display that can actually be visible in the background.
            val cropWidth = (sourceHeight * areaWidth / areaHeight).coerceIn(1, sourceWidth)
            val cropHeight = (sourceWidth * areaHeight / areaWidth).coerceIn(1, sourceHeight)
            val left = leftForWidth?.invoke(cropWidth) ?: ((sourceWidth - cropWidth) / 2)
            val top = topForHeight?.invoke(cropHeight) ?: ((sourceHeight - cropHeight) / 2)
            if (left !in 0..sourceWidth - cropWidth || top !in 0..sourceHeight - cropHeight) return null
            val scale = minOf(1f, areaWidth.toFloat() / cropWidth, areaHeight.toFloat() / cropHeight,
                // Bound the shared RGBA buffer even if both displays report very large dimensions.
                4096f / maxOf(cropWidth, cropHeight), 2160f / minOf(cropWidth, cropHeight))
            val bufferWidth = ceil(cropWidth * scale).toInt().coerceIn(1, areaWidth)
            val bufferHeight = ceil(cropHeight * scale).toInt().coerceIn(1, areaHeight)
            return InstrumentMapCapture(areaWidth, areaHeight, true, left, top,
                cropWidth, cropHeight, scale, bufferWidth, bufferHeight)
        }
    }
}
