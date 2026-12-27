package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.spike.InstrumentMapCapture
import kotlin.math.abs
import kotlin.math.roundToInt

/** The background fills the view, but its focal point belongs on the instrument's visible axis. */
internal class ClusterMapLayout(val view: DisplayRect, val safe: DisplayRect) {
    // A narrow safe strip (e.g. 8x368) still defines the map axis, but cannot fit controls.
    val showGuidanceOverlay = safe.width >= 64 && safe.height >= 48
    private val baseSize = if (showGuidanceOverlay) minOf(safe.height * .36f, safe.width * .22f) else 0f
    val compassRadius = baseSize * .42f
    private val normalHeight = minOf(baseSize, maxOf(48f, baseSize * .76f))
    // Leave room for distance, turn, road and arrival time in a narrow inset.
    val bannerHeight = if (safe.width < view.width) minOf(normalHeight, maxOf(48f, safe.width / 8f)) else normalHeight
    // An inset lower edge puts a bottom banner over the car on the full-height map.
    private val topBanner = safe.bottom < view.bottom
    val bannerTop = if (topBanner) safe.y.toFloat() else safe.bottom - bannerHeight
    val bannerBottom = if (topBanner) safe.y + bannerHeight else safe.bottom.toFloat()
    val compassY = (if (topBanner) bannerBottom else safe.y.toFloat()) + compassRadius * 1.25f
    val textSize = bannerHeight * .47f
    data class BannerText(val size: Float, val padding: Float, val labelWidth: Float, val etaX: Float)

    fun fitBanner(label: String, eta: String?, measure: (String, Float) -> Float): BannerText {
        val padding = bannerHeight * .16f
        val minSize = if (bannerHeight < normalHeight) textSize * 5f / 6f else textSize
        val gap = if (eta == null) 0f else padding
        var size = textSize
        // Use a few stable sizes as the distance changes. Remeasure both fields
        // at each size because Android rounds glyph advances to device pixels.
        while (true) {
            val etaWidth = eta?.let { measure(it, size) } ?: 0f
            val etaX = safe.right - padding - etaWidth
            val width = (etaX - safe.x - padding - gap).coerceAtLeast(0f)
            if (size <= minSize || measure(label, size) <= width) {
                return BannerText(size, padding, width, etaX)
            }
            size = maxOf(minSize, size - textSize / 12f)
        }
    }

    private val centerX = (safe.x - view.x + safe.width / 2f) / view.width
    private val roadTop = ((if (topBanner) bannerBottom else safe.y.toFloat()) - view.y) / view.height
    private val roadBottom = ((if (topBanner) safe.bottom.toFloat() else bannerTop) - view.y) / view.height

    private fun cropTop(height: Int, cropHeight: Int, routeActive: Boolean): Int {
        val spare = height - cropHeight
        if (spare == 0 || (safe == view && !routeActive)) return spare / 2

        // Cruise has no banner. Derive padding from the safe height so hiding a
        // top banner on a narrow strip doesn't move the lower marker.
        val upper = if (routeActive) roadTop else (safe.y - view.y).toFloat() / view.height
        val lower = if (routeActive) roadBottom else (safe.bottom - view.y).toFloat() / view.height
        val margin = cropHeight * .1f * safe.height / view.height
        val minTop = height * .77f - cropHeight * lower + margin
        val maxTop = height * .5f - cropHeight * upper - margin
        // Preserve both anchors while they fit. When they overlap, release the
        // secondary constraint continuously, even on a one-pixel resize.
        val top = if (routeActive) {
            // On very short strips keep the marker itself (.75) in the band.
            val marker = height * .75f - cropHeight * (upper + (lower - upper) * .75f)
            val floor = minOf(minTop, marker)
            (spare / 2f).coerceIn(floor, maxOf(floor, maxTop))
        } else {
            val center = height * .5f - cropHeight * (upper + lower) / 2f
            val overlap = (minTop - maxTop).coerceAtLeast(0f)
            val ceiling = maxOf(center, maxTop - overlap)
            (spare / 2f).coerceIn(minOf(minTop, ceiling), ceiling)
        }
        return top.roundToInt().coerceIn(0, spare)
    }

    private fun panelWidth(width: Int, spare: Int, fullscreenGuidance: Boolean): Float =
        if (fullscreenGuidance && safe.width < view.width) minOf(spare.toFloat(), width / 4f) else 0f

    fun capture(width: Int, height: Int, fullscreenGuidance: Boolean,
                routeActive: Boolean = fullscreenGuidance): InstrumentMapCapture? =
        InstrumentMapCapture.plan(width, height, view.width, view.height, fillBackground = true,
            topForHeight = { cropTop(height, it, routeActive) }) { cropWidth ->
            val spare = width - cropWidth
            // In wide UCar guidance the left panel takes roughly a quarter of the source
            // (map midpoint near x=1710 on 2736x800). Never exclude it on a card or in cruise.
            // Clamp the final crop to available space instead of turning the
            // entire offset on/off when that space crosses one panel width.
            val panel = panelWidth(width, spare, fullscreenGuidance)
            if (panel == 0f && centerX == .5f) spare / 2
            else ((width + panel) / 2f - cropWidth * centerX).roundToInt().coerceIn(0, spare)
        }

    class Placement(val scale: Float, val offsetX: Float, val offsetY: Float, val zoom: Float) {
        // Legacy snapshots round the two crop edges independently. Include the
        // translation when fitting their actual pixels, so no edge is exposed.
        fun canvasScale(view: DisplayRect, width: Int, height: Int): Float = maxOf(
            maxOf(view.width * zoom, view.width + 2f * abs(offsetX)) / width,
            maxOf(view.height * zoom, view.height + 2f * abs(offsetY)) / height,
        )
    }

    /** The capture RPC only accepts integer, aspect-filled crops. A portrait source can
     * have no spare columns, leaving the marker outside an 8px strip. Apply the minimum
     * extra uniform scale at composition, pinned vertically to the same source point. */
    fun placement(plan: InstrumentMapCapture, sourceWidth: Int, sourceHeight: Int,
                  fullscreenGuidance: Boolean, routeActive: Boolean): Placement {
        val base = maxOf(view.width.toFloat() / plan.width, view.height.toFloat() / plan.height)
        val panel = panelWidth(sourceWidth, sourceWidth - plan.width, fullscreenGuidance)
        val markerX = (sourceWidth + panel) / 2f - plan.left
        val target = centerX * view.width
        val delta = target - (view.width / 2f + (markerX - plan.width / 2f) * base)
        // Do not chase subpixel rounding, or magnify the map to reach a remote axis.
        if (abs(delta) <= 1f) return Placement(base, 0f, 0f, 1f)
        val required = if (delta > 0) target / markerX else (view.width - target) / (plan.width - markerX)
        val zoom = (required / base).coerceIn(1f, 1.04f)
        val scale = base * zoom
        val limit = ((plan.width * scale - view.width) / 2f).coerceAtLeast(0f)
        val x = target - view.width / 2f - (markerX - plan.width / 2f) * scale
        val markerY = sourceHeight * (if (routeActive) .75f else .5f) - plan.top
        val y = (plan.height / 2f - markerY.coerceIn(0f, plan.height.toFloat())) * (scale - base)
        return Placement(scale, x.coerceIn(-limit, limit), y, zoom)
    }
}
