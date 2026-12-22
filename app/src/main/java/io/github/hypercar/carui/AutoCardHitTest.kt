package io.github.hypercar.carui

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Auto 9.5 composites its buttons into a single ui_surface. Work in the virtual display's
 * dp, not the car canvas. Only sample the displayed texture on a candidate single tap.
 */
internal class AutoCardHitTest(width: Int, height: Int, dpi: Int) {
    private val w = width * 160f / dpi
    private val h = height * 160f / dpi
    val columns = (w / 3).roundToInt().coerceIn(1, 512)
    val rows = (h / 3).roundToInt().coerceIn(1, 320)

    fun isControl(u: Float, v: Float, pixels: IntArray?): Boolean {
        val x = u * w
        val y = v * h
        val right = w - x
        val bottom = h - y
        // Leave a map centre on compact displays even when Auto scales its panels down.
        val rail = minOf(324f, w * .42f)
        val leftPanel = x in 12f..rail && y >= 12 && bottom >= 12
        val status = right in 12f..rail && y in 12f..86f
        val tools = right in 12f..86f && bottom in 12f..304f
        val recenter = abs(x - w / 2) <= 72 && bottom in 12f..82f
        if (pixels == null || pixels.size != columns * rows) return leftPanel || status || tools || recenter

        // The destination picker covers the middle, with a continuous horizontal rim
        // and a dimmed map behind it. Keep its keys and results inside Auto.
        if (widePanel(pixels)) return true
        // Navigation can begin or end before a route broadcast arrives. Use the layout
        // actually on screen, including Auto's smaller route overview and temporary pan UI.
        if (turnPanel(pixels)) return guidanceControl(pixels, x, y)
        if (leftPanel) {
            // Search and its shortcut row share a single surface. One of the
            // two may be tinted while the finger is down.
            if (y <= 128) return panelAt(pixels, 50f, rail - 36, fromRight = false) ||
                panelAt(pixels, 100f, rail - 36, fromRight = false)
            if (panelAt(pixels, y, rail - 36, fromRight = false)) return true
        }
        if (status && panelAt(pixels, 50f, rail - 36, fromRight = true)) return true
        if (tools) {
            // The zoom rocker always shows both halves together.
            if (bottom <= 148) return panelAt(pixels, h - 50, 62f, fromRight = true) ||
                panelAt(pixels, h - 114, 62f, fromRight = true)
            val centre = if (bottom <= 222) 188 else 262
            if (panelAt(pixels, h - centre, 62f, fromRight = true)) return true
        }
        return recenter && (verticalEdge(pixels, y, fromRight = false, inset = w / 2 - 64) ||
            hasRecenterLabel(pixels))
    }

    // The maneuver card has a near-black background and a white arrow in both themes.
    private fun turnPanel(pixels: IntArray): Boolean {
        var dark = 0
        var white = 0
        for (y in 32..96 step 4) for (x in 30..144 step 4) {
            val color = pixel(pixels, x.toFloat(), y.toFloat())
            if (distance(color, 0) <= 29) dark++
            if (distance(color, 0xffffff) <= 55) white++
        }
        return dark >= 280 && white >= 5
    }

    private fun guidanceControl(pixels: IntArray, x: Float, y: Float): Boolean {
        val right = w - x
        val bottom = h - y
        val compact = (32..92 step 6).count { distance(pixel(pixels, 284f, it.toFloat()), 0) <= 29 } < 6
        val panelEnd = if (compact) 176f else 308f
        val panelBottom = if (compact) 172f else 242f
        if (x in 12f..panelEnd && y in 12f..panelBottom) return true
        if (x in panelEnd..(panelEnd + 82) && y in 12f..92f) return true // speed / report
        if (y in 12f..88f && abs(x - w / 2) < 210 && blueButton(pixels, x, 50f)) return true

        // Panning replaces the traffic strip with zoom buttons, expands the status
        // bar, and shows Exit / More plus a blue resume button offset toward the route.
        val resumeX = w / 2 + 112
        val panning = blueButton(pixels, resumeX, h - 46)
        if (right in 12f..(if (panning) 322f else 158f) && y in 12f..86f) return true
        if (right in 12f..86f && bottom in 12f..86f) return true // overview
        if (panning) {
            if (right in 12f..86f && bottom in 86f..300f) return true
            if (bottom in 12f..86f && (x in 12f..162f || abs(x - resumeX) <= 76)) return true
        } else if (right in 16f..48f && y >= 100 && bottom >= 94) return true
        return !panning && !compact && x in 12f..344f && y > panelBottom &&
            panelAt(pixels, y, 282f, fromRight = false)
    }

    private fun blueButton(pixels: IntArray, x: Float, y: Float): Boolean {
        var blue = 0
        var white = 0
        for (dy in -24..24 step 4) for (dx in -18..18 step 3) {
            val color = pixel(pixels, x + dx, y + dy)
            if ((color and 255) > 170 && (color and 255) - ((color shr 16) and 255) > 100) blue++
            if (distance(color, 0xffffff) <= 55) white++
        }
        return blue >= 48 && white >= 3
    }

    // Check the inside as well as the rim. A thin vertical road along a collapsed
    // panel must not turn the exposed map into a control.
    private fun panelAt(pixels: IntArray, y: Float, span: Float, fromRight: Boolean): Boolean {
        val edge = if (fromRight) w - 18 else 18f
        val sign = if (fromRight) -1 else 1
        // The search box and shortcuts have their own gray fill. Compare the
        // background and foreground across several rows, not just the row under
        // the finger. At night the rim alone can be almost invisible.
        var whiteRim = 0
        var paper = 0
        var charcoal = 0
        var lightInk = 0
        var darkInk = 0
        for (offset in -24..24 step 3) {
            // On DOWN Auto tints the surface gray. The narrow outer margin may
            // straddle two texels when the card is scaled down.
            for (inset in 3..9 step 3) {
                val rim = pixel(pixels, edge + sign * inset, y + offset)
                val r = rim shr 16 and 255
                val g = rim shr 8 and 255
                val b = rim and 255
                if (minOf(r, g, b) >= 239 && maxOf(r, g, b) - minOf(r, g, b) <= 6) {
                    whiteRim++
                    break
                }
            }
            for (i in 1..24) {
                val color = pixel(pixels, edge + sign * span * i / 25, y + offset)
                val r = color shr 16 and 255
                val g = color shr 8 and 255
                val b = color and 255
                val lo = minOf(r, g, b)
                val hi = maxOf(r, g, b)
                if (lo >= 232 && hi - lo <= 10) paper++
                if (hi <= 64 && hi - lo <= 11) charcoal++
                if (hi >= 158) lightInk++
                if (lo <= 125) darkInk++
            }
        }
        // Pale map tiles with road labels can look like a gray search field,
        // but lack the white inset bordering the panel.
        if (paper >= 200 && whiteRim < 5) return false
        if ((paper >= 200 && darkInk >= 5) || (charcoal >= 200 && lightInk >= 5)) return true
        // A label can sit just above/below the tap. Count its outer rows only
        // when most of the touched portion already matches the night panel.
        if (!fromRight && charcoal >= 260) {
            for (offset in 27..42 step 3) for (i in 1..24) {
                val x = edge + span * i / 25
                if (distance(pixel(pixels, x, y - offset), 0) >= 158) lightInk++
                if (distance(pixel(pixels, x, y + offset), 0) >= 158) lightInk++
            }
            if (lightInk >= 5) return true
        }
        // For a panel area without text require both the rim and a wide flat fill.
        if (!verticalEdge(pixels, y, fromRight)) return false
        for (offset in -15..15 step 5) {
            val row = y + offset
            val fill = pixel(pixels, edge + sign * 9, row)
            if (distance(fill, 0xffffff) > 15 && distance(fill, 0) > 72) continue
            var solid = 0
            for (i in 1..16) {
                if (distance(pixel(pixels, edge + sign * span * i / 17, row), fill) <= 9) solid++
            }
            if (solid >= 9) return true
        }
        return false
    }

    // The outside shadow can vanish on pale roads. Look for the blue location mark
    // followed by contrasting lettering between the two solid inner margins.
    private fun hasRecenterLabel(pixels: IntArray): Boolean {
        val cx = w / 2
        val cy = h - 46
        val fill = pixel(pixels, cx, cy - 19)
        var margins = 0
        var blue = 0
        var ink = 0
        for (x in -48..48 step 3) {
            if (distance(pixel(pixels, cx + x, cy - 19), fill) <= 10 &&
                distance(pixel(pixels, cx + x, cy + 19), fill) <= 10) margins++
            for (dy in -12..12 step 3) {
                val color = pixel(pixels, cx + x, cy + dy)
                if (distance(color, fill) < 55) continue
                if (x >= -12) ink++
                else if ((color and 255) - ((color shr 16) and 255) > 48) blue++
            }
        }
        return margins >= 27 && blue >= 4 && ink >= 8
    }

    // Look for the solid margin just inside the rounded panel and a contrasting
    // shadow outside. A road, a label or a uniform patch of map alone is insufficient.
    private fun verticalEdge(pixels: IntArray, y: Float, fromRight: Boolean, inset: Float = 18f): Boolean {
        for (shift in -6..6 step 3) {
            val edge = if (fromRight) w - inset - shift else inset + shift
            val dx = if (fromRight) -5f else 5f
            for (offset in -12..12 step 6) {
                val mid = y + offset
                val fill = pixel(pixels, edge + dx, mid)
                var hits = 0
                for (i in -9..9 step 3) {
                    val inside = pixel(pixels, edge + dx, mid + i)
                    if (distance(inside, fill) <= 5 && distance(inside, pixel(pixels, edge - dx, mid + i)) >= 12) hits++
                }
                if (hits >= 6) return true
            }
        }
        return false
    }

    private fun widePanel(pixels: IntArray): Boolean {
        for (y in 12..30 step 3) {
            val fill = pixel(pixels, w / 2, y + 5f)
            var hits = 0
            for (i in 4..16) {
                val x = w * i / 20
                if (distance(pixel(pixels, x, y + 5f), fill) <= 6 &&
                    distance(pixel(pixels, x, y - 5f), fill) >= 14) hits++
            }
            if (hits >= 11) return true
        }
        return false
    }

    private fun pixel(pixels: IntArray, x: Float, y: Float): Int =
        pixels[(y * rows / h).toInt().coerceIn(0, rows - 1) * columns +
            (x * columns / w).toInt().coerceIn(0, columns - 1)]

    private fun distance(a: Int, b: Int): Int = maxOf(
        abs((a shr 16 and 255) - (b shr 16 and 255)),
        abs((a shr 8 and 255) - (b shr 8 and 255)),
        abs((a and 255) - (b and 255)),
    )
}
