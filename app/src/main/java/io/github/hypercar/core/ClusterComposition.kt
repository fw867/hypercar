package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import java.lang.ref.WeakReference
import kotlin.math.ceil

// A narrow positioning strip is meaningful only inside a full-sized map viewport.
internal fun clusterViewport(width: Int, height: Int, safe: DisplayRect, background: DisplayRect? = null): DisplayRect? {
    if (width !in 64..16384 || height !in 48..16384 ||
        safe.width !in 8..width || safe.height !in 16..height ||
        safe.x !in 0..width - safe.width || safe.y !in 0..height - safe.height) return null
    val view = background ?: if (safe.width >= 64 && safe.height >= 48) safe else DisplayRect(0, 0, width, height)
    return view.takeIf {
        it.width in 64..width && it.height in 48..height &&
            it.x in 0..width - it.width && it.y in 0..height - it.height &&
            safe.x >= it.x && safe.y >= it.y && safe.right <= it.right && safe.bottom <= it.bottom
    }
}

// Round outwards to preserve the fractional antialiased edges. All positions use
// canvas coordinates, including when the receiver moves the viewport off the origin.
internal fun ClusterMapLayout.bannerBounds(): DisplayRect? {
    if (!showGuidanceOverlay) return null
    val top = bannerTop.toInt()
    return DisplayRect(safe.x, top, safe.width, ceil(bannerBottom).toInt() - top)
}

internal fun ClusterMapLayout.compassBounds(): DisplayRect? {
    if (!showGuidanceOverlay) return null
    val x = safe.right - compassRadius * 1.25f
    val left = (x - compassRadius).toInt()
    val top = (compassY - compassRadius).toInt()
    return DisplayRect(left, top, ceil(x + compassRadius).toInt() - left,
        ceil(compassY + compassRadius).toInt() - top).intersect(safe)
}

internal data class ClusterGuidanceKey(
    val layout: ClusterMapLayout, val text: String, val eta: String?, val course: Int?, val night: Boolean?,
) {
    private fun geometryOrColorChanged(old: ClusterGuidanceKey?) =
        old == null || layout.view != old.layout.view || layout.safe != old.layout.safe || night != old.night
    fun bannerChanged(old: ClusterGuidanceKey?) = geometryOrColorChanged(old) || text != old?.text || eta != old?.eta
    fun compassChanged(old: ClusterGuidanceKey?) = geometryOrColorChanged(old) || course != old?.course
}

// Versions start over with each encoder. The GPU bridge can outlive its owner.
internal class ClusterOverlayCache {
    private var source: WeakReference<Any>? = null
    private var version = -1L

    fun needsUpload(bitmap: Any, revision: Long) = version != revision || source?.get() !== bitmap

    fun uploaded(bitmap: Any, revision: Long) {
        if (source?.get() !== bitmap) source = WeakReference(bitmap)
        version = revision
    }

    fun reset() {
        source = null
        version = -1L
    }
}

internal fun clusterMapShade(night: Boolean) = if (night) 64 else 0
internal fun clusterMapBrightness(night: Boolean) = 1f - clusterMapShade(night) / 255f
