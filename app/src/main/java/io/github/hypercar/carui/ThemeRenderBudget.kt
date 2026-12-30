package io.github.hypercar.carui

/**
 * A conservative cost estimate in the theme's 1000 x 1000 coordinate space.
 * Check once when constructing a pack. Both the store and the receiver use the
 * same rendering copy, without changing the file used for updates or sharing.
 */
internal object ThemeRenderBudget {
    private const val SCREEN = 1_000_000L
    private const val MAX_PASSES = 64
    private const val MAX_LAYERS = 96

    // Count each use of a material, including the individual rim strokes in PanelPaint.
    private fun PanelMaterial.passes(): Int {
        var cost = 1
        if (blur > 0) cost++
        if (refraction > 0f) cost++
        if (texture != "none") cost++
        if (highlight > 0f || motion == "pulse") cost++
        if (motion == "sweep") cost++
        if (border != null && width > 0f) cost++
        if (glow != null) cost += 4
        if (shadow > 0) cost += 3
        return cost
    }

    // A Bezier stays inside the bounds of its endpoints and control points.
    // Charging every small detail as a full panel would penalise the GT artwork.
    private fun ThemeIllustration.paintArea(panelArea: Long): Long {
        val view = width.toLong() * height
        var total = 0L
        for (layer in layers) {
            var left = width
            var top = height
            var right = 0
            var bottom = 0
            for (command in layer.commands) {
                val p = command.points
                for (i in p.indices step 2) {
                    left = minOf(left, p[i])
                    right = maxOf(right, p[i])
                    top = minOf(top, p[i + 1])
                    bottom = maxOf(bottom, p[i + 1])
                }
            }
            total += (panelArea * (right - left) * (bottom - top) + view - 1) / view
        }
        return total
    }

    // API 1 glass still draws frost, refraction, tint, sheen and a rim. Only
    // the rim can be present over the live map or an app projection.
    private fun WidgetBox.passes(frameOnly: Boolean): Int {
        if (material != null) return material.passes()
        val rim = if (border > 0) 1 else 0
        return when {
            frameOnly || finish == PanelFinish.CLEAR -> rim
            finish == PanelFinish.GLASS -> 5
            else -> 1 + rim
        }
    }

    fun exceeds(widgets: Map<DesktopSlot, WidgetBox>, art: List<ThemeIllustration>, page: PageOptions? = null): Boolean {
        if (art.sumOf { it.layers.size } > MAX_LAYERS) return true
        var passes = 0
        var covered = 0L
        var animated = 0L
        fun account(panel: WidgetBox, frameOnly: Boolean, drawing: ThemeIllustration? = null) {
            val area = maxOf(panel.width * panel.height, panel.portraitBox?.let { it.width * it.height } ?: 0).toLong()
            val cost = panel.passes(frameOnly)
            passes += cost
            covered += area * cost
            if (drawing != null) covered += drawing.paintArea(area)
            if (panel.material?.motion != null) animated += area
        }
        for ((slot, panel) in widgets) account(panel, slot == DesktopSlot.MAP || slot == DesktopSlot.APP)
        for (drawing in art) account(drawing.panel, false, drawing)
        if (page != null) {
            val rail = widgets.getValue(DesktopSlot.DOCK)
            val menuCost = page.menuLook(rail).passes(false)
            // In either orientation the rail and the page never overlap. Reserve the
            // entire remaining safe area, even when the theme asks for margins.
            val maxRail = maxOf(rail.width * rail.height, rail.portraitBox?.let { it.width * it.height } ?: 0)
            covered = maxOf(menuCost * SCREEN, covered + menuCost * (SCREEN - maxRail))
            passes += menuCost
        }
        return passes > MAX_PASSES || covered > 8 * SCREEN || animated > SCREEN
    }
}

// At most one fill per panel, without changing its geometry or input targets.
private fun WidgetBox.simplified(): WidgetBox {
    val fill = material?.background ?: return copy(border = 0,
        finish = if (finish == PanelFinish.GLASS) PanelFinish.MATTE else finish)
    return copy(material = null, finish = PanelFinish.MATTE, day = fill.colors.first(),
        night = fill.night.first(), opacity = fill.opacity, border = 0)
}

internal fun DesktopPack.forRendering(): DesktopPack {
    if (!simplifiedEffects) return this
    return copy(
        illustrations = if (simplifyHome) emptyList() else illustrations,
        widgets = if (simplifyHome) widgets.mapValues { it.value.simplified() } else widgets,
        sideDock = if (simplifySidebar) sideDock?.simplified() else sideDock,
        // The copy recomputes its budget. Drop the menu override as a whole so
        // it cannot regain custom margins once the costly rail is simplified.
        page = if (simplifySidebar) null else page,
    )
}
