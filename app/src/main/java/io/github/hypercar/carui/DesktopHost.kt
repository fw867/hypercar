package io.github.hypercar.carui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.components.liquidSurface
import kotlin.math.roundToInt

internal data class DesktopHost(val pack: DesktopPack, val slots: Map<DesktopSlot, DisplayRect>) {
    operator fun get(slot: DesktopSlot) = slots.getValue(slot)
    fun look(slot: DesktopSlot) = pack.widgets.getValue(slot)

    // Both the guidance overlay and the visible projection use map-local coordinates.
    fun mapControls(density: Float, pane: DesktopSlot, handle: PaneHandle?, folded: Boolean): DisplayRect? {
        val clear = if (folded && handle != null) handle.badgeBounds
            else slots.usableMap(density, pane, handle?.open) ?: return null
        val map = this[DesktopSlot.MAP]
        return clear.copy(x = clear.x - map.x, y = clear.y - map.y)
    }

    fun mapViewport(pane: DesktopSlot, folded: Boolean, controls: DisplayRect?): DisplayRect? =
        controls?.takeIf { !folded && this[DesktopSlot.MAP].intersect(this[pane]) != null }
}

internal fun desktopDensity(w: Int, h: Int, base: Float, safe: DisplayRect? = null, pack: DesktopPack? = null) =
    if (safe != null && safe.height > safe.width && pack?.supportsPortrait == true)
        minOf(safe.width / 540f, safe.height / 960f).coerceIn(.75f, 3f)
    else base * minOf(w / 1280f / base, h / 480f / base).coerceIn(.75f, 2f)

@Composable
internal fun rememberDesktopHost(safe: DisplayRect): DesktopHost? {
    val pack = LocalDesktopPack.current
    val density = LocalDensity.current.density
    return remember(pack, safe, density) {
        pack?.let {
            val slots = it.resolve(safe.width, safe.height, density)
            if (slots.isEmpty()) null else DesktopHost(it, slots)
        }
    }
}

@Composable
internal fun Modifier.inSlot(rect: DisplayRect): Modifier = with(LocalDensity.current) {
    absoluteOffset { IntOffset(rect.x, rect.y) }
        .requiredSize(rect.width.toDp(), rect.height.toDp()).clipToBounds()
}

// A simplified material keeps the first colour stop, including its own alpha.
// Match ThemeFill.brush on both the desktop and the phone preview.
internal fun WidgetBox.panelTint(dark: Boolean): Color {
    val tint = if (dark) night else day
    return when (finish) {
        PanelFinish.CLEAR -> Color.Transparent
        PanelFinish.SOLID -> tint.copy(alpha = 1f)
        else -> tint.copy(alpha = tint.alpha * opacity / 100f)
    }
}

@Composable
internal fun Modifier.widgetSurface(look: WidgetBox, frameOnly: Boolean = false): Modifier {
    if (look.material != null) return materialSurface(look.material, look.radius, frameOnly)
    val radius = look.radius.dp
    val shape = RoundedCornerShape(radius)
    val edge = CarAccent.copy(alpha = .46f)
    val rim = if (look.border > 0) Modifier.border(look.border.dp, edge, shape) else Modifier
    if (frameOnly || look.finish == PanelFinish.CLEAR) return clip(shape).then(rim)
    val color = look.panelTint(CarDark)
    return when (look.finish) {
        PanelFinish.GLASS -> liquidSurface(radius, color, if (look.border == 0) Color.Transparent else edge,
            stroke = look.border.coerceAtLeast(1).dp, frosted = true)
        else -> clip(shape).background(color).then(rim)
    }
}

/** Pin the original buffer independently of widget position, decoration and clipping. */
internal class MapCanvas {
    private var size: Pair<Int, Int>? = null
    fun resolve(w: Int, h: Int): Pair<Int, Int> {
        size?.let { return it }
        if (w < 2 || h < 2) return 2 to 2
        // Small dashboard tiles must still supply enough pixels for the instrument map.
        val factor = maxOf(1f, 800f / w, 400f / h).coerceAtMost(maxOf(1f, 2048f / maxOf(w, h)))
        return ((w * factor).roundToInt() to (h * factor).roundToInt()).also { size = it }
    }
}

internal data class PaneHandle(val open: DisplayRect, val closed: DisplayRect, val right: Boolean,
    val badgeBounds: DisplayRect)

internal fun DesktopHost.handle(slot: DesktopSlot, width: Int, height: Int, density: Float): PaneHandle? {
    if (!pack.canCollapse(slot, height > width)) return null
    val spec = look(slot).collapseHandle
    val rect = this[slot]
    val right = rect.x + rect.width / 2 >= width / 2
    val grip = (FloatingPaneBounds.GRIP_DP * density).roundToInt().coerceIn(1, width)
    val h = (72 * density).roundToInt().coerceIn(1, rect.height)
    val y = rect.y + (rect.height - h) / 2
    val open = spec?.box?.inCanvas(width, height) ?: DisplayRect(
        (if (right) rect.x - grip else rect.right).coerceIn(0, width - grip), y, grip, h)
    val closed = spec?.collapsedBox?.inCanvas(width, height) ?: if (spec?.box != null) open
        else open.copy(x = if (right) rect.right - grip else rect.x)
    // A bad grip disables folding for just this pane. A restore grip may occupy the
    // hidden pane's old position, but an open grip must not intercept its controls.
    val maxSide = (96 * density).roundToInt()
    if (listOf(open, closed).any {
            it.width < 24 * density || it.height < 24 * density ||
                it.width > maxSide || it.height > maxSide ||
                it.intersect(this[DesktopSlot.DOCK]) != null || it.intersect(DisplayRect(0, 0, width, height)) != it
        }) return null
    if (open.intersect(rect) != null || slots.usableMap(density, slot, open) == null) return null
    val badgeBounds = slots.usableMap(density, pane = null, handle = closed) ?: return null
    return PaneHandle(open, closed, right, badgeBounds)
}
