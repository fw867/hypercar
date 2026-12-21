package io.github.hypercar.carui

import kotlin.math.roundToInt

// Keep the saved width attached to music, and the order relative to the driving side.
internal data class HomeCardLayout(val musicRatio: Float? = null, val swapped: Boolean = false) {
    fun mapOnRight(defaultRight: Boolean) = defaultRight xor swapped
    fun swap() = copy(swapped = !swapped)
    fun reset() = HomeCardLayout()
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
