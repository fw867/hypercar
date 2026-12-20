package io.github.hypercar.carui

import kotlin.math.roundToInt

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
}
