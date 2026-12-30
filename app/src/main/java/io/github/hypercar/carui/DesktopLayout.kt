package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class SideDockLayout(val rail: DisplayRect, val page: DisplayRect, val appearance: WidgetBox,
    val menu: DisplayRect = page, val menuLook: WidgetBox? = null)

// Only settings, apps and about use the inset frame. Projection, dialer and
// navigation keep the original viewport and input coordinates.
internal fun PageOptions.menuRect(rail: DisplayRect, page: DisplayRect, density: Float): DisplayRect {
    val top = if (followSideDock) rail.y else page.height * marginTop / 1000
    val bottom = if (followSideDock) rail.bottom else page.height - page.height * marginBottom / 1000
    val width = page.width - page.right * marginRight / 1000
    return if (width >= 240 * density && bottom - top >= 200 * density)
        DisplayRect(page.x, top, width, bottom - top) else page
}

// Bound the cost of a large menu background. Keep the gradient, highlight,
// inner rim and glow, without another full-screen blur or animation clock.
internal fun PageOptions.menuLook(rail: WidgetBox): WidgetBox {
    val spec = material ?: rail.material
    return rail.copy(finish = if (rail.finish == PanelFinish.GLASS) PanelFinish.MATTE else rail.finish,
        material = spec?.copy(blur = 0, refraction = 0f, motion = null,
        shadow = 0, texture = "none"), radius = material?.radius ?: rail.radius)
}

// A page can span the whole text area. Checking only the first stop could
// leave the opposite side of a gradient unreadable in one of the two modes.
internal fun WidgetBox.readablePage(dark: Boolean): Boolean {
    fun readable(color: Color, opacity: Int) =
        color.alpha * opacity >= 50f && (color.luminance() > .45f) != dark
    val fill = material?.background ?: return readable(panelTint(dark), 100)
    return (if (dark) fill.night else fill.colors).all { readable(it, fill.opacity) }
}

// Both rectangles are relative to the receiver's safe area. Never let an
// unsuitable sidebar on a different aspect ratio obscure the page or its controls.
internal fun DesktopPack.sideDockLayout(width: Int, height: Int, density: Float): SideDockLayout? {
    val home = widgets[DesktopSlot.DOCK] ?: return null
    val gap = ((sideDock?.dockOptions?.gap ?: 0) * density).roundToInt()
    val custom = sideDock?.rect(width, height)?.takeIf {
        it.width >= maxOf(86, sideDock.buttonSize) * density && it.height >= 200 * density &&
            width - it.right - gap >= 240 * density
    }
    val margin = ceil(10 * density).toInt()
    val rail = custom ?: DisplayRect(margin, margin, ceil(88 * density).toInt(), height - margin * 2)
    if (rail.height <= 0 || width - rail.right < 240 * density) return null
    val left = rail.right + if (custom != null) gap else 0
    val page = DisplayRect(left, 0, width - left, height)
    val look = if (custom != null) requireNotNull(sideDock)
        else if (home.buttonSize == 60 && home.dockOptions == DockOptions()) home
        else home.copy(buttonSize = 60, dockOptions = DockOptions())
    val menu = this.page?.takeIf { custom != null && !simplifySidebar }
    return SideDockLayout(rail, page, look, menu?.menuRect(rail, page, density) ?: page, menu?.menuLook(look))
}

/**
 * Find a contiguous, touchable map area around the vehicle. Even a transparent widget
 * shields the map. Only one of the two panes exists at a time, and neither when folded.
 * This runs when resolving the host or its handle, never on the drawing or input path.
 */
internal fun Map<DesktopSlot, DisplayRect>.usableMap(
    density: Float, pane: DesktopSlot?, handle: DisplayRect? = null,
): DisplayRect? {
    val map = getValue(DesktopSlot.MAP)
    val minWidth = 270 * density
    val minHeight = 155 * density
    if (map.width < minWidth || map.height < minHeight) return null
    val blockers = buildList {
        for ((slot, box) in this@usableMap) {
            if (slot == DesktopSlot.MAP) continue
            if ((slot == DesktopSlot.APP || slot == DesktopSlot.MUSIC) && slot != pane) continue
            map.intersect(box)?.let { add(it) }
        }
        if (handle != null) map.intersect(handle)?.let { add(it) }
    }
    if (blockers.isEmpty()) return map

    // Keep a full touch target clear at the centre. The surrounding space need not
    // be symmetric, e.g. a music pane along the right edge of a full-width map.
    val side = ceil(FloatingPaneBounds.GRIP_DP * density).toInt()
    val center = DisplayRect(map.x + (map.width - side) / 2, map.y + (map.height - side) / 2, side, side)
    val tops = mutableListOf(map.y)
    val bottoms = mutableListOf(map.bottom)
    for (box in blockers) {
        if (box.intersect(center) != null) return null
        if (box.bottom <= center.y) tops.add(box.bottom)
        if (box.y >= center.bottom) bottoms.add(box.y)
    }
    // A maximal free rectangle ends at a map or blocker edge. For each such vertical
    // interval, grow horizontally from the centre until reaching the nearest blockers.
    var best: DisplayRect? = null
    var bestArea = 0L
    for (top in tops) nextBottom@ for (bottom in bottoms) {
        if (bottom - top < minHeight) continue
        var left = map.x
        var right = map.right
        for (box in blockers) {
            if (box.y >= bottom || box.bottom <= top) continue
            when {
                box.right <= center.x -> left = maxOf(left, box.right)
                box.x >= center.right -> right = minOf(right, box.x)
                else -> continue@nextBottom
            }
        }
        if (right - left < minWidth) continue
        val area = (right - left).toLong() * (bottom - top)
        if (area > bestArea) {
            bestArea = area
            best = DisplayRect(left, top, right - left, bottom - top)
        }
    }
    return best
}
