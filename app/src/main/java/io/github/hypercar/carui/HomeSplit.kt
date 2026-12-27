package io.github.hypercar.carui

import kotlin.math.roundToInt

// Browser and Yadea historically used the split when a theme supplied no layout.
// Their output choice must not change the theme saved for the next CarPlay session.
internal fun DesktopPack?.usesSplitLayout(independent: Boolean) =
    this?.classicSplit == true || independent && this?.widgets.isNullOrEmpty()

/** Shared by the immersive map reservation and the visible classic split. Coordinates
 * are relative to the receiver's safe area, excluding the Dock and page indicator. */
internal data class SplitDesktop(val frame: DisplayRect, val map: DisplayRect) {
    companion object {
        const val GAP_DP = 20
        fun layout(width: Int, height: Int, density: Float, arrangement: CarHomeArrangement,
                   ratio: Float?, mapOnly: Boolean = false): SplitDesktop? {
            if (width <= 0 || height <= 0 || !density.isFinite() || density <= 0) return null
            fun px(dp: Int) = (dp * density).roundToInt()
            val bottom = arrangement.dockEdge == CarDockEdge.BOTTOM
            val margin = px(22)
            val left = if (!bottom && arrangement.dockEdge != CarDockEdge.RIGHT) px(112) else margin
            val right = if (arrangement.dockEdge == CarDockEdge.RIGHT) px(112) else margin
            val w = width - left - right
            val h = height - margin * 2 - px(15) - if (bottom) px(80) else 0
            val gap = px(GAP_DP)
            if (w - gap < 2 || h < 2) return null
            val frame = DisplayRect(left, margin, w, h)
            if (mapOnly) return SplitDesktop(frame, frame)
            val split = HomeSplit(w - gap, width, density)
            val map = split.layout(split.musicWidth(ratio), null, arrangement.mapOnRight, gap, px(48)).map
            return SplitDesktop(frame, DisplayRect(left + map.x, margin, map.committed, h))
        }
    }
}

/** A Dock tap may first return an expanded app to its card. Only the home layout
 * revision can change before we acquire the stamp for fullscreen input. */
internal class SplitMapOpen(private val session: Long, private val maps: MapLaunchSession, private val cycle: Long) {
    fun accepts(receiver: ReceiverUiState, current: MapLaunchSession, page: CarTouchPage.Stamp) =
        session == receiver.session && maps === current && cycle == page.screenCycle && !page.map &&
            receiver.screenOwned != false && receiver.route == null && receiver.destination == null &&
            !receiver.limits.blockMapApp
}

/** Widths in pixels. [available] excludes the dock, outer margins and divider. */
internal class HomeSplit(val available: Int, private val safeWidth: Int, density: Float) {
    // Leave room for playback controls and map guidance. Relax on very narrow receivers.
    private val minMusic = minOf(180f * density, available * .4f).roundToInt()
    private val minMap = (240f * density).coerceIn(available * .3f, available * .5f).toInt()

    fun musicWidth(ratio: Float?): Int {
        val width = if (ratio != null && ratio.isFinite()) available * ratio else safeWidth * .25f
        return width.roundToInt().coerceIn(minMusic, available - minMap)
    }

    fun drag(start: Int, dx: Float, mapOnRight: Boolean): Int =
        (start + if (mapOnRight) dx else -dx).roundToInt().coerceIn(minMusic, available - minMap)

    data class Pane(val x: Int, val preview: Int, val committed: Int)
    data class Layout(val map: Pane, val music: Pane, val gripX: Int, val gripWidth: Int)

    fun layout(saved: Int, dragging: Int?, mapOnRight: Boolean, gap: Int, hit: Int): Layout {
        val width = (dragging ?: saved).coerceIn(minMusic, available - minMap)
        val boundary = if (mapOnRight) width else available - width
        // Keep the finger target centred on the gap even on a very narrow safe area.
        val grip = minOf(hit, gap + 2 * minOf(width, available - width))
        return Layout(
            Pane(if (mapOnRight) boundary + gap else 0, available - width, available - saved),
            Pane(if (mapOnRight) 0 else boundary + gap, width, saved),
            boundary + (gap - grip) / 2, grip,
        )
    }
}
