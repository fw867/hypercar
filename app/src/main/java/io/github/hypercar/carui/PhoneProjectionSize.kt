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

    // WeChat can retain density-dependent resources after Android moves its task back
    // to the phone. Keep the density constant and scale the buffer, never the phone.
    fun forApp(packageName: String, phoneDpi: Int, card: Boolean): PhoneProjectionSize {
        if (packageName != ProjectionApps.WECHAT_PACKAGE || phoneDpi <= 0) return this
        val maxEdge = if (card) 2048 else WECHAT_TABLET.width
        val maxArea = if (card) 2048 * 2048 else WECHAT_TABLET.width * WECHAT_TABLET.height
        val scale = minOf(phoneDpi.toDouble() / dpi, maxEdge.toDouble() / maxOf(width, height),
            kotlin.math.sqrt(maxArea.toDouble() / width / height))
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceIn(1, maxArea / w)
        return PhoneProjectionSize(w, h, phoneDpi)
    }

    companion object {
        fun musicCard(width: Int, height: Int, uiDensity: Float): PhoneProjectionSize {
            require(width > 0 && height > 0)
            // Match the effective Compose density after fitting the buffer into the card.
            // At Android's 120 dpi floor, 360 dp needs 270 px. Extremely narrow cards
            // use the same centered fit for drawing and input rather than stretching.
            val scale = maxOf(1.0, 270.0 / minOf(width, height))
                .coerceAtMost(2048.0 / maxOf(width, height))
            val w = (width * scale).roundToInt().coerceIn(270, 2048)
            val h = (height * scale).roundToInt().coerceIn(270, 2048)
            val maxDpi = minOf(640, minOf(w, h) * 160 / 360)
            val dpi = (uiDensity * 160 * scale).roundToInt().coerceIn(120, maxDpi)
            return PhoneProjectionSize(w, h, dpi)
        }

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
