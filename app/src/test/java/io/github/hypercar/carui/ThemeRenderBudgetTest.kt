package io.github.hypercar.carui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ThemeRenderBudgetTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private val catalog = ThemeFormat.catalog(root.resolve("catalog-v2.json").readBytes())
    private val lagoon = catalog.single { it.pack.id == "lagoon" }.pack
    private val music = lagoon.widgets.getValue(DesktopSlot.MUSIC)

    @Test fun sidebarHasAnIndependentBudgetAndNeverChangesTheExport() {
        val raw = org.json.JSONObject(root.resolve("builtin/desktops/lagoon.json").readText())
        val side = org.json.JSONObject("""{"box":[8,20,780,960],"buttonSize":72,"material":"tide"}""")
        raw.put("sideDock", side)
        val theme = ThemeTransfer.fromFile(raw.toString().toByteArray())
        val pack = theme.pack
        assertTrue(pack.simplifySidebar)
        assertFalse(pack.simplifyHome)
        val rendered = pack.forRendering()
        assertSame(pack.widgets, rendered.widgets)
        assertFalse(rendered.simplifiedEffects)
        assertNull(rendered.sideDock?.material)
        assertEquals(72, rendered.sideDock?.buttonSize)
        assertEquals(pack.sideDockLayout(2736, 800, 1.66f)?.page, rendered.sideDockLayout(2736, 800, 1.66f)?.page)
        assertEquals(theme, ThemeTransfer.fromLink(ThemeTransfer.link(theme)))
        val narrow = pack.copy(sideDock = pack.sideDock!!.copy(width = 72))
        assertSame(narrow, narrow.forRendering())
        val heavy = narrow.copy(widgets = narrow.widgets + (DesktopSlot.CLOCK to music.copy(width = 950, height = 980)))
        assertTrue(heavy.simplifyHome)
        assertSame(narrow.sideDock, heavy.forRendering().sideDock)
        assertTrue(narrow.copy(sideDock = narrow.sideDock!!.copy(
            portraitBox = DisplayRect(0, 0, 850, 990))).simplifySidebar)
    }
    private fun exceeds(boxes: List<WidgetBox>) = ThemeRenderBudget.exceeds(
        DesktopSlot.entries.filter { it != DesktopSlot.MAP && it != DesktopSlot.APP }.zip(boxes).toMap(), emptyList())

    @Test fun currentCatalogNeedsNoSimplificationOrFallbackAtItsDesignSize() {
        for (item in catalog) {
            val pack = item.pack
            assertSame(pack.id, pack, pack.forRendering())
            if (pack.widgets.isEmpty()) continue
            assertTrue(pack.id, pack.resolve(1280, 480, 1f).isNotEmpty())
            if (pack.supportsPortrait) assertTrue(pack.id, pack.resolve(540, 960, 1f).isNotEmpty())
        }
    }

    @Test fun sharedMaterialsChargeEachUseEvenOnSmallPanels() {
        val tiny = music.copy(width = 10, height = 10,
            material = music.material!!.copy(motion = null, shadow = 6))
        assertFalse(exceeds(List(4) { tiny }))
        assertTrue(exceeds(List(6) { tiny }))
    }

    @Test fun portraitAndLandscapeHaveTheSameAnimatedCoverageLimit() {
        val pulse = music.material!!.copy(blur = 0, refraction = 0f, glow = null, texture = "none",
            border = null, motion = "pulse")
        val half = music.copy(width = 500, height = 1000, material = pulse)
        assertFalse(exceeds(listOf(half, half)))
        for (extra in listOf(half.copy(width = 501), half.copy(portraitBox = DisplayRect(0, 0, 501, 1000)))) {
            assertTrue(exceeds(listOf(half, extra)))
        }
    }

    @Test fun excessiveEffectsAreReducedOnlyForDrawingAndKeepLayoutAndSharing() {
        val raw = root.resolve("builtin/desktops/lagoon.json").readText()
        val heavy = org.json.JSONObject(raw)
        val materials = heavy.getJSONObject("materials")
        val mist = materials.getJSONObject("mist")
        mist.put("innerGlow", materials.getJSONObject("tide").getJSONObject("innerGlow"))
            .put("refraction", .5).put("blur", 12)
        mist.getJSONObject("background").put("nightColor", "#071A3000")
        val fill = materials.getJSONObject("tide").getJSONObject("background")
        fill.getJSONArray("colors").put(0, "#FFFFFF80")
        fill.getJSONArray("nightColors").put(0, "#132E4340")
        fill.put("opacity", 50)
        materials.getJSONObject("tide").put("shadow", 8)
        val theme = ThemeTransfer.fromFile(heavy.toString().toByteArray())
        val pack = theme.pack
        assertTrue(pack.simplifiedEffects)
        val display = pack.forRendering()
        assertFalse(display.simplifiedEffects)
        assertTrue(display.widgets.values.all { it.material == null })
        for (slot in listOf(DesktopSlot.MUSIC, DesktopSlot.DOCK)) {
            val box = display.widgets.getValue(slot)
            assertEquals(64f / 255f, box.panelTint(false).alpha, .0001f)
            assertEquals(32f / 255f, box.panelTint(true).alpha, .0001f)
        }
        val clock = display.widgets.getValue(DesktopSlot.CLOCK)
        assertEquals(0f, clock.panelTint(true).alpha, 0f)
        assertEquals(.68f, clock.panelTint(false).alpha, .002f)
        assertEquals(pack.resolve(1280, 480, 1f), display.resolve(1280, 480, 1f))
        assertEquals(pack.wallpaper, display.wallpaper)
        assertEquals(theme, ThemeTransfer.fromLink(ThemeTransfer.link(theme)))
    }

    @Test fun legacyGlassAndMixedPanelStylesCannotBypassTheAreaBudget() {
        val glass = music.copy(material = null, finish = PanelFinish.GLASS, width = 500, height = 1000)
        assertFalse(exceeds(List(3) { glass }))
        assertTrue(exceeds(List(4) { glass }))
        assertTrue(exceeds(listOf(glass, glass, glass, music)))
        val raw = org.json.JSONObject(root.resolve("builtin/desktops/aurora.json").readText())
        val widgets = raw.getJSONObject("widgets")
        for (slot in listOf("weather", "clock", "lyrics", "album", "speed", "compass")) {
            widgets.put(slot, org.json.JSONObject().put("box", org.json.JSONArray("[624,0,370,800]")))
        }
        val theme = ThemeTransfer.fromFile(raw.toString().toByteArray())
        assertTrue(theme.pack.simplifiedEffects)
        val reduced = theme.pack.forRendering()
        assertFalse(reduced.simplifiedEffects)
        assertFalse(reduced.widgets.values.any { it.finish == PanelFinish.GLASS })
        assertFalse(reduced.resolve(1280, 480, 1f).isEmpty())
        assertEquals(theme, ThemeTransfer.fromLink(ThemeTransfer.link(theme)))
    }

    @Test fun totalVectorLayersAndPaintedAreaAreBoundedSeparately() {
        val art = catalog.single { it.pack.id == "gt_vertical" }.pack.illustrations.single()
        val small = art.copy(panel = art.panel.copy(width = 10, height = 10, portraitBox = null))
        assertFalse(ThemeRenderBudget.exceeds(emptyMap(), listOf(small, small)))
        assertTrue(ThemeRenderBudget.exceeds(emptyMap(), listOf(small, small, small)))
        val full = art.layers.first().copy(commands = parseDrawing("M 0 0 L 600 0 L 600 200 L 0 200 Z", 600, 200))
        val large = small.copy(panel = small.panel.copy(width = 500, height = 500, finish = PanelFinish.CLEAR,
            border = 0), layers = List(33) { full })
        assertFalse(ThemeRenderBudget.exceeds(emptyMap(), listOf(large.copy(layers = List(32) { full }))))
        assertTrue(ThemeRenderBudget.exceeds(emptyMap(), listOf(large)))
    }
}
