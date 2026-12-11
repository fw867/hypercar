package io.github.hypercar.carui

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import kotlin.math.roundToInt

internal data class PhoneProjectionSize(val width: Int, val height: Int, val dpi: Int) {
    fun fit(availableWidth: Int, availableHeight: Int): Pair<Int, Int> {
        val scale = minOf(availableWidth.toDouble() / width, availableHeight.toDouble() / height)
        return (width * scale).roundToInt() to (height * scale).roundToInt()
    }

    fun fitRegion(availableWidth: Int, availableHeight: Int): ProjectionRegion {
        val (fitWidth, fitHeight) = fit(availableWidth, availableHeight)
        val width = fitWidth.coerceAtLeast(1)
        val height = fitHeight.coerceAtLeast(1)
        val left = (availableWidth - width) / 2
        val top = (availableHeight - height) / 2
        return ProjectionRegion(left, top, left + width, top + height)
    }

    fun expanded(width: Int, height: Int): PhoneProjectionSize {
        // Offer a tablet-sized window using the actual CarPlay canvas, without stretching a phone buffer.
        val tabletDpi = (minOf(width, height) * 160 / 600).coerceAtLeast(120)
        return PhoneProjectionSize(width, height, minOf(dpi, tabletDpi))
    }

    fun musicCard(width: Int, height: Int): PhoneProjectionSize {
        // Keep phone controls readable on a small card without requesting tablet UI.
        val minimumDensity = minOf(dpi, 120)
        val minimumShortSide = 360 * minimumDensity / 160.0
        val scale = maxOf(1.0, minimumShortSide / minOf(width, height))
            .coerceAtMost(2048.0 / maxOf(width, height))
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceAtLeast(1)
        val cardDpi = (minOf(w, h) * 160 / 360).coerceIn(minimumDensity, dpi)
        return PhoneProjectionSize(w, h, cardDpi)
    }

    companion object {
        val WECHAT_TABLET = PhoneProjectionSize(3584, 1800, 400)

        @Suppress("DEPRECATION")
        fun read(context: Context): PhoneProjectionSize {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            val metrics = DisplayMetrics()
            display?.getRealMetrics(metrics)
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0 || metrics.densityDpi <= 0) {
                return PhoneProjectionSize(1080, 1920, 480)
            }
            return PhoneProjectionSize(minOf(metrics.widthPixels, metrics.heightPixels),
                maxOf(metrics.widthPixels, metrics.heightPixels), metrics.densityDpi)
        }
    }
}
