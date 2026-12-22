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
        // Auto's route preview is wider than its normal search rail.
        val routeAction = x in 12f..minOf(356f, w * .46f) && y >= 90 && bottom >= 12
        if (pixels == null || pixels.size != columns * rows) return leftPanel || routeAction || status || tools || recenter

        if (photoViewer(pixels) || modalPanel(pixels)) return true
        // Navigation can begin or end before a route broadcast arrives. Use the layout
        // actually on screen, including Auto's smaller route overview and temporary pan UI.
        if (turnPanel(pixels)) return guidanceControl(pixels, x, y)
        if (routeAction && routeButton(pixels, x, y)) return true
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

    private fun panelColor(color: Int): Boolean {
        val r = color shr 16 and 255
        val g = color shr 8 and 255
        val b = color and 255
        return (r <= 65 || r >= 226) && maxOf(r, g, b) - minOf(r, g, b) <= 15
    }

    // Neutral map tiles and white labels can resemble a card. Check for its inset
    // even at night, when the shadow may differ from the map by only a few levels.
    private fun hasInset(pixels: IntArray, y: Float, fromRight: Boolean): Boolean {
        val inner = if (fromRight) w - 24 else 24f
        val outer = if (fromRight) w - 10 else 10f
        var hits = 0
        for (dy in -18..18 step 6) {
            if (distance(pixel(pixels, inner, y + dy), pixel(pixels, outer, y + dy)) >= 5) hits++
            if (hits >= 3) return true
        }
        return false
    }

    // Start sits within a neutral card, even when the button itself is pressed.
    private fun routeButton(pixels: IntArray, x: Float, y: Float): Boolean {
        val rim = pixel(pixels, 24f, y)
        if (!panelColor(rim) || distance(rim, pixel(pixels, 24f, y - 24)) > 10 ||
            distance(rim, pixel(pixels, 24f, y + 6)) > 10 || !hasInset(pixels, y, fromRight = false)) return false
        for (offset in -24..24 step 6) {
            val mid = y + offset
            if (blueAction(pixels, x, mid, 42f, minOf(354f, w), 20, 16)) return true
        }
        return false
    }

    // Require a single flat button with lettering. Never combine separated map markers,
    // or two parallel route lines with the map and a road label between them.
    private fun blueAction(
        pixels: IntArray, x: Float, mid: Float, left: Float, right: Float, minColumns: Int, inset: Int,
    ): Boolean {
        var fill = 0
        var run = 0
        var letters = 0
        var solidColumns = 0
        var cx = left
        while (cx <= right) {
            val top = pixel(pixels, cx, mid - inset)
            val blue = top and 255
            if (blue < 120 || blue - (top shr 16 and 255) < 80 || blue - (top shr 8 and 255) < 40 ||
                distance(top, pixel(pixels, cx, mid + inset)) > 22) {
                run = 0
                cx += 6
                continue
            }
            if (run == 0 || distance(fill, top) > 18) {
                fill = top
                run = 0
                letters = 0
                solidColumns = 0
            }
            var ink = false
            var solid = 0
            for (dy in -6..6 step 3) {
                val sample = pixel(pixels, cx, mid + dy)
                if (distance(sample, 0xffffff) <= 65) ink = true
                if (distance(sample, fill) <= 25) solid++
            }
            if (ink) letters++
            if (solid >= 3) solidColumns++
            run++
            if (run >= minColumns && letters >= 2 && solidColumns * 3 >= run &&
                x >= cx - (run - 1) * 6 - 10 && x <= cx + 10) return true
            cx += 6
        }
        return false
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
        if (x in 12f..panelEnd && y in 12f..panelBottom) {
            // Auto may remove the secondary maneuver row without switching to overview.
            if (y <= 172) return true
            val lower = pixel(pixels, 32f, y - 6)
            if (panelColor(lower) && distance(lower, pixel(pixels, 288f, y - 6)) <= 12) return true
        }
        if (x in panelEnd..(panelEnd + 82) && y in 12f..92f) return true // speed / report
        if (y in 12f..88f && abs(x - w / 2) < 210 && blueAction(pixels, x, 49f, x - 42, x + 42, 6, 22)) return true

        // Panning replaces the traffic strip with zoom buttons, expands the status
        // bar, and shows Exit / More plus a blue resume button offset toward the route.
        val resumeX = w / 2 + 112
        val panning = blueAction(pixels, resumeX, h - 48, resumeX - 66, resumeX + 66, 16, 19)
        if (panning && x in panelEnd..(panelEnd + 82) && y in 92f..150f) return true
        if (!panning && bottom in 14f..68f && abs(x - resumeX) <= 60 &&
            guidanceLabel(pixels, resumeX, h - 42)) return true
        if (right in 12f..(if (panning) 322f else 158f) && y in 12f..86f) return true
        if (right in 12f..86f && bottom in 12f..86f) return true // overview
        if (panning) {
            if (right in 12f..86f && bottom in 86f..300f) return true
            if (bottom in 12f..86f && (x in 12f..162f || abs(x - resumeX) <= 76)) return true
        } else if (right in 16f..48f && y >= 100 && bottom >= 94) return true
        return !panning && !compact && x in 12f..344f && y > panelBottom &&
            panelAt(pixels, y, 282f, fromRight = false)
    }

    // Auto also shows a smaller neutral pill here before the pan toolbar opens.
    private fun guidanceLabel(pixels: IntArray, cx: Float, cy: Float): Boolean {
        val fill = pixel(pixels, cx, cy - 16)
        if (!panelColor(fill)) return false
        var margins = 0
        var ink = 0
        for (dx in -42..42 step 6) {
            if (distance(pixel(pixels, cx + dx, cy - 16), fill) <= 10 &&
                distance(pixel(pixels, cx + dx, cy + 16), fill) <= 10) margins++
            for (dy in -8..8 step 4) {
                if (distance(pixel(pixels, cx + dx, cy + dy), fill) >= 100) ink++
            }
        }
        return margins >= 12 && ink >= 8 &&
            distance(pixel(pixels, cx - 64, cy), fill) > 10 && distance(pixel(pixels, cx + 64, cy), fill) > 10
    }

    // Check the inside as well as the rim. A thin vertical road along a collapsed
    // panel must not turn the exposed map into a control.
    private fun panelAt(pixels: IntArray, y: Float, span: Float, fromRight: Boolean): Boolean {
        if (!hasInset(pixels, y, fromRight)) return false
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

    // Auto's photo viewer is flush with the top-left corner rather than inset.
    // The black bars and back chevron must coexist. A black frame or the inset
    // maneuver arrow alone must never take ownership of the whole card.
    private fun photoViewer(pixels: IntArray): Boolean {
        for (i in 0..5) {
            val x = 6f + w * i / 10
            if (distance(pixel(pixels, x, 8f), 0) > 10 ||
                distance(pixel(pixels, x, h - 10), 0) > 10) return false
        }
        fun bright(left: Int, top: Int): Boolean {
            for (dy in 0..6 step 3) for (dx in 0..9 step 3) {
                if (distance(pixel(pixels, (left + dx).toFloat(), (top + dy).toFloat()), 0xffffff) < 125) return true
            }
            return false
        }
        return bright(38, 23) && bright(32, 31) && bright(38, 38) && !bright(46, 31)
    }

    // The keyboard may cover both the left and bottom edges of Search. Check its
    // wide top rim and back-button margin, or three sides of the narrower menus.
    private fun modalPanel(pixels: IntArray): Boolean {
        val span = minOf(324f, w * .80f)
        for (y in 15..24 step 3) {
            val inside = y + 5f
            val fill = pixel(pixels, span, inside)
            if (!panelColor(fill) || distance(fill, 0) < 16) continue
            var sides = 0
            for (i in 2..12) {
                if (distance(pixel(pixels, inside, h * i / 14), fill) <= 7) sides++
            }
            val header = distance(pixel(pixels, inside, 44f), fill) <= 8 &&
                distance(pixel(pixels, inside, 64f), fill) <= 8
            if (!header && sides < 10) continue
            var wide = 0
            var top = 0
            var bottom = 0
            for (i in 2..12) {
                val x = span * i / 12
                val farX = w * i / 14
                if (distance(pixel(pixels, farX, inside), fill) <= 7 &&
                    distance(pixel(pixels, farX, y - 5f), fill) >= 12) wide++
                if (distance(pixel(pixels, x, inside), fill) <= 7 &&
                    distance(pixel(pixels, x, y - 5f), fill) >= 12) top++
                if (distance(pixel(pixels, x, h - inside), fill) <= 7 &&
                    distance(pixel(pixels, x, h - y + 5f), fill) >= 12) bottom++
            }
            if ((header && wide >= 8) || (sides >= 10 && top >= 7 && bottom >= 7)) return true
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
