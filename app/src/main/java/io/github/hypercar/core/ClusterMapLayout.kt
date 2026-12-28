package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.settings.InstrumentCrop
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

    // Measured in follow mode on the phone's full UCar layout. At 280 dpi the
    // marker sits ~221px (cruise) or ~345px (guidance) right of the source
    // center on both the card and the fullscreen surface. These are effective
    // insets, not the width of a particular view or the spare crop columns.
    fun phoneUCarInset(width: Int, height: Int, dpi: Int?, routeActive: Boolean, splitCard: Boolean = false): Float {
        if (dpi == null || dpi <= 0 || width <= height || safe.width >= view.width) return 0f
        val dp = if (routeActive) 394f else 252f
        // Scale the reference panel down continuously on cards narrower than
        // the measured 1024dp split. Never scale up on a wider card/fullscreen.
        val density = if (splitCard) minOf(dpi / 160f, width / 1024f) else dpi / 160f
        return minOf(width * .5f, dp * density)
    }

    fun carPlusInset(width: Int, height: Int, dpi: Int?, routeActive: Boolean): Float {
        // A compact mini-map has no full UCar side panel. For a wide host
        // use its own logical density, bounded by the available map height.
        if (height <= 0 || width <= 2 * height) return 0f
        val heightDpi = (height * 160f / 400f).roundToInt()
        // Keep two map widths per height. A few surface-alignment pixels on
        // a near-2:1 card must not be interpreted as a full-width sidebar.
        val spare = width - 2 * height
        return minOf(spare.toFloat(), phoneUCarInset(width, height, minOf(dpi ?: heightDpi, heightDpi), routeActive))
    }

    // Marker X / actual window width at 1.0x in follow mode. Density only
    // distinguishes the compact Baidu card from a card with full controls.
    // Never multiply these ratios by the phone's DPI or the UI zoom.
    fun carWithInset(width: Int, height: Int, region: InstrumentCrop, provider: MapProvider?, baiduDpi: Int?,
                     guiding: Boolean): Float {
        if (height <= 0 || width <= height || safe.width >= view.width) return 0f
        val dpi = baiduDpi ?: 0
        // Only the measured baseline depends on the app. Manual trim belongs to the layout.
        val ratio = when (provider) {
            MapProvider.AMAP -> when {
                region == InstrumentCrop.Card -> .5f
                guiding -> .627f
                else -> .581f
            }
            MapProvider.BAIDU -> when {
                dpi !in 72..960 -> .5f
                region == InstrumentCrop.Card -> if (!guiding && width * 160L >= 1024L * dpi) .645f else .5f
                guiding -> .590f
                else -> .602f
            }
            else -> .5f
        }
        return (ratio - .5f) * 2f * width
    }

    // Same signed correction for GPU, native and fallback capture. Preserve
    // the automatic sidebar when moving away from zero, including generic maps.
    fun trimmedInset(width: Int, spare: Int, fullscreenGuidance: Boolean, base: Float, steps: Int): Float {
        val panel = if (base > 0f) base
            else if (fullscreenGuidance && safe.width < view.width) minOf(spare.toFloat(), width / 4f) else 0f
        // The inset is twice the displacement of the marker from the center.
        return panel + width * steps.coerceIn(-InstrumentCrop.LIMIT, InstrumentCrop.LIMIT) / 100f
    }

    fun capture(width: Int, height: Int, fullscreenGuidance: Boolean,
                routeActive: Boolean = fullscreenGuidance, ucarInset: Float = 0f, trimSteps: Int = 0): InstrumentMapCapture? =
        InstrumentMapCapture.plan(width, height, view.width, view.height, fillBackground = true,
            topForHeight = { cropTop(height, it, routeActive) }) { cropWidth ->
            val spare = width - cropWidth
            // Clamp the capture rectangle, never the measured anchor.
            val panel = trimmedInset(width, spare, fullscreenGuidance, ucarInset, trimSteps)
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

    // Geometry only, not a measurement of the icon. Use the actual bitmap and rounded
    // fallback rectangle that drawMap receives, including non-zero viewport origins.
    fun projectedAlignment(plan: InstrumentMapCapture, sourceWidth: Int, inset: Float,
                         fit: Placement, bitmapWidth: Int, bitmapHeight: Int, fallback: DisplayRect?): String {
        val width = fallback?.width ?: bitmapWidth
        val scale = fit.canvasScale(view, width, fallback?.height ?: bitmapHeight)
        val anchor = (sourceWidth + inset) / 2f
        val sampleX = if (fallback == null) (anchor - plan.left) * width / plan.width
            else anchor * bitmapWidth / sourceWidth - fallback.x
        val projected = view.x + view.width / 2f + (sampleX - width / 2f) * scale + fit.offsetX
        val target = safe.x + safe.width / 2f
        return "sourceAnchorX=$anchor targetX=$target estimatedX=$projected residualX=${projected - target} " +
            "offsetPx=(${fit.offsetX},${fit.offsetY}) canvasScale=$scale"
    }

    /** The capture RPC only accepts integer, aspect-filled crops. A portrait source can
     * have no spare columns, leaving the marker outside an 8px strip. Apply the minimum
     * extra uniform scale at composition, pinned vertically to the same source point. */
    fun placement(plan: InstrumentMapCapture, sourceWidth: Int, sourceHeight: Int,
                  fullscreenGuidance: Boolean, routeActive: Boolean, ucarInset: Float = 0f,
                  alignProjected: Boolean = false, trimSteps: Int = 0): Placement {
        val base = maxOf(view.width.toFloat() / plan.width, view.height.toFloat() / plan.height)
        val panel = trimmedInset(sourceWidth, sourceWidth - plan.width, fullscreenGuidance, ucarInset, trimSteps)
        val markerX = (sourceWidth + panel) / 2f - plan.left
        val target = centerX * view.width
        val delta = target - (view.width / 2f + (markerX - plan.width / 2f) * base)
        // Do not chase subpixel rounding, or magnify the map to reach a remote axis.
        if (abs(delta) <= 1f) return Placement(base, 0f, 0f, 1f)
        val required = if (delta > 0) target / markerX else (view.width - target) / (plan.width - markerX)
        // Fit the distance from the marker to the right edge when panning
        // alone is insufficient. Bound magnification on remote/narrow axes.
        // A projected card near 2:1 can have a centered marker and no sidebar.
        // It still needs enough zoom to reach the off-center instrument axis.
        val pinned = if (delta < 0f) plan.left + plan.width == sourceWidth else plan.left == 0
        val maxZoom = if (pinned && (trimSteps != 0 || delta < 0f && (ucarInset > 0f || alignProjected))) 2.3f else 1.04f
        val zoom = (required / base).coerceIn(1f, maxZoom)
        val scale = base * zoom
        val limit = ((plan.width * scale - view.width) / 2f).coerceAtLeast(0f)
        val x = target - view.width / 2f - (markerX - plan.width / 2f) * scale
        val compactY = if (routeActive) .75f else .5f
        val panelY = if (routeActive) .72f else .70f
        val anchorY = when {
            ucarInset <= 0f -> compactY
            alignProjected -> compactY + (panelY - compactY) * (ucarInset / (sourceHeight * .5f)).coerceIn(0f, 1f)
            else -> panelY
        }
        val markerY = sourceHeight * anchorY - plan.top
        val y = (plan.height / 2f - markerY.coerceIn(0f, plan.height.toFloat())) * (scale - base)
        return Placement(scale, x.coerceIn(-limit, limit), y, zoom)
    }
}
