package io.github.hypercar.carui

internal object ProjectionEdges {
    const val W = 128
    const val H = 72

    /** The measurements are estimates on a thumbnail, never a request to crop or recover video. */
    fun describe(pixels: IntArray?, width: Int, height: Int): String {
        if (pixels == null || pixels.size != W * H) return "edges=unknown reason=copy_unavailable"
        fun peak(x: Int, y: Int): Int {
            val rgb = pixels[y * W + x]
            return maxOf(rgb shr 16 and 255, rgb shr 8 and 255, rgb and 255)
        }
        var lit = 0
        for (y in H / 4 until 3 * H / 4) for (x in W / 4 until 3 * W / 4) {
            if (peak(x, y) >= 40) lit++
        }
        val center = lit * 400 / (W * H)
        if (center < 20) return "edges=unknown centerLitPct=$center reason=low_contrast"

        // Allow isolated compression noise. A dim, textured edge is inconclusive.
        fun depth(vertical: Boolean, reverse: Boolean): Int {
            val extent = if (vertical) W else H
            val span = if (vertical) H else W
            for (i in 0 until extent / 3) {
                val pos = if (reverse) extent - 1 - i else i
                var nonBlack = 0
                var bright = 0
                for (j in 0 until span) {
                    val level = if (vertical) peak(pos, j) else peak(j, pos)
                    if (level > 10) nonBlack++
                    if (level >= 40) bright++
                }
                if (nonBlack > span / 32) return if (bright >= span / 8) i else -1
            }
            return -1
        }
        val left = depth(true, false)
        val right = depth(true, true)
        val top = depth(false, false)
        val bottom = depth(false, true)
        val evidence = when {
            left >= 2 && right >= 2 || top >= 2 && bottom >= 2 -> "source_bands"
            left == 0 && right == 0 && top == 0 && bottom == 0 -> "content_at_edges"
            else -> "unknown"
        }
        fun px(n: Int, size: Int, samples: Int) = if (n < 0) "?" else ((n * size + samples / 2) / samples).toString()
        return "edges=$evidence centerLitPct=$center ltrbPx=" +
            "${px(left, width, W)},${px(top, height, H)},${px(right, width, W)},${px(bottom, height, H)}"
    }
}

internal class EdgeProbeWindow {
    private var page: Any? = null
    private var binding: Any? = null
    private var lastFrame = 0L
    private var next = 0L
    private var first = true

    fun current(page: Any, binding: Any) = page === this.page && binding === this.binding
    fun clear() {
        page = null
        binding = null
    }

    fun due(now: Long, page: Any, binding: Any, frames: Long): Boolean {
        if (!current(page, binding)) {
            this.page = page
            this.binding = binding
            lastFrame = frames
            next = now + 1_500
            first = true
        }
        if (now < next || frames <= lastFrame) return false
        lastFrame = frames
        next = now + if (first) 2_000 else 60_000
        first = false
        return true
    }
}
