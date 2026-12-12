package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.spike.InstrumentMapCapture
import kotlin.math.roundToInt

/** The background fills the view, but its focal point belongs on the instrument's visible axis. */
internal class ClusterMapLayout(val view: DisplayRect, val safe: DisplayRect) {
    private val baseSize = minOf(safe.height * .36f, safe.width * .22f)
    val compassRadius = baseSize * .42f
    val bannerHeight = minOf(baseSize, maxOf(48f, baseSize * .76f))
    // An inset lower edge puts a bottom banner over the car on the full-height map.
    private val topBanner = safe.bottom < view.bottom
    val bannerTop = if (topBanner) safe.y.toFloat() else safe.bottom - bannerHeight
    val bannerBottom = if (topBanner) safe.y + bannerHeight else safe.bottom.toFloat()
    val compassY = (if (topBanner) bannerBottom else safe.y.toFloat()) + compassRadius * 1.25f
    val textSize = bannerHeight * .47f
    private val centerX = (safe.x - view.x + safe.width / 2f) / view.width

    fun capture(width: Int, height: Int, fullscreenGuidance: Boolean): InstrumentMapCapture? =
        InstrumentMapCapture.plan(width, height, view.width, view.height, fillBackground = true) { cropWidth ->
            val spare = width - cropWidth
            // In wide UCar guidance the left panel takes roughly a quarter of the source
            // (map midpoint near x=1710 on 2736x800). Never exclude it on a card or in cruise.
            val panel = if (fullscreenGuidance && safe.width < view.width && spare >= width / 4f)
                width / 4f else 0f
            if (panel == 0f && centerX == .5f) spare / 2
            else ((width + panel) / 2f - cropWidth * centerX).roundToInt().coerceIn(0, spare)
        }
}
