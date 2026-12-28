package io.github.hypercar.carui

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopLayoutTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }

    private fun theme(id: String = "aurora", edit: JSONObject.() -> Unit): DesktopPack {
        val json = JSONObject(root.resolve("builtin/desktops/$id.json").readText())
        json.getJSONObject("widgets").edit()
        return ThemeFormat.parse(json.toString().toByteArray())
    }

    private fun JSONObject.move(slot: String, box: String, portrait: Boolean = false) {
        getJSONObject(slot).put(if (portrait) "portraitBox" else "box", JSONArray(box))
    }

    @Test fun menuAvoidsFloatingDockOnWidePortraitAndSideLayouts() {
        for ((w, h, dock) in listOf(
            Triple(2736, 800, DisplayRect(1680, 640, 1024, 144)),
            Triple(540, 960, DisplayRect(8, 10, 524, 90)),
            Triple(1280, 480, DisplayRect(12, 8, 88, 464)),
            Triple(1280, 480, DisplayRect(1140, 8, 88, 464)),
        )) {
            val page = dock.menuBesideDock(w, h)
            assertNull(page.intersect(dock))
            assertEquals(page, page.intersect(DisplayRect(0, 0, w, h)))
            assertTrue(page.width * page.height > w * h * .75)
        }
    }

    @Test fun onlyAnOverlappingOpenPaneRefitsTheTextureInsideTheClearArea() {
        for (pane in listOf(DesktopSlot.MUSIC, DesktopSlot.APP)) {
            val pack = theme { move("map", "[0,0,1000,1000]") }
            val host = DesktopHost(pack, pack.resolve(2736, 800, 1.6f))
            val handle = host.handle(pane, 2736, 800, 1.6f)
            val clear = host.mapControls(1.6f, pane, handle, false)
            val viewport = requireNotNull(host.mapViewport(pane, false, clear))
            assertNull(viewport.intersect(host[pane]))
            val fit = MapFit.inside(2736, 800, viewport)
            assertTrue(fit.x >= viewport.x && fit.y >= viewport.y)
            assertTrue(fit.x + 2736 * fit.scale <= viewport.right + 1)
            assertTrue(fit.y + 800 * fit.scale <= viewport.bottom + 1)
            assertNull(host.mapViewport(pane, true, clear))
            val split = theme {}
            assertNull(DesktopHost(split, split.resolve(2736, 800, 1.6f)).mapViewport(pane, false, clear))
        }
        assertEquals(MapFit(.5f, 320, 100), MapFit.inside(1280, 480, DisplayRect(320, 80, 640, 280)))
    }

    @Test fun dockCannotHideEitherWindowAndOnlyTheAffectedOrientationFallsBack() {
        for (slot in listOf("music", "app", "clock", "weather", "lyrics")) {
            val unsafe = theme { move(slot, "[624,185,367,720]") }
            assertTrue(unsafe.resolve(1280, 480, 1f).isEmpty())
        }
        val tall = theme("gt_vertical") { move("app", "[16,640,968,300]", portrait = true) }
        assertFalse(tall.resolve(1280, 480, 1f).isEmpty())
        assertTrue(tall.resolve(1080, 1920, 2f).isEmpty())
    }

    @Test fun transparentWidgetsStillInterceptMapTouchesAndCanCoverTheMapTogether() {
        val central = theme { move("clock", "[300,450,20,100]") }
        assertTrue(central.resolve(1280, 480, 1f).isEmpty())
        val strips = theme {
            move("clock", "[0,0,215,1000]")
            move("weather", "[402,0,213,1000]")
        }
        assertTrue(strips.resolve(1280, 480, 1f).isEmpty())
        assertFalse(strips.resolve(1280, 480, .8f).isEmpty())
    }

    @Test fun windowsAlternateAndDoNotJointlyObstructMap() {
        val pack = theme {
            move("music", "[0,0,215,1000]")
            move("app", "[402,0,213,1000]")
        }
        assertEquals(pack.widgets.size, pack.resolve(1280, 480, 1f).size)
    }

    @Test fun retryFitsInVisibleMapWhenTheCenterIsClearButTheAreaBelowIsCovered() {
        val wide = theme { move("clock", "[0,555,615,150]") }
        val tall = theme("gt_vertical") { move("dock", "[16,445,968,95]", portrait = true) }
        for ((pack, screen, blocker) in listOf(
            Triple(wide, 1280 to 480, DesktopSlot.CLOCK),
            Triple(tall, 1080 to 1920, DesktopSlot.DOCK),
        )) {
            val density = if (pack === wide) 1f else 2f
            val host = DesktopHost(pack, pack.resolve(screen.first, screen.second, density))
            val map = host[DesktopSlot.MAP]
            val controls = requireNotNull(host.mapControls(density, DesktopSlot.MUSIC, null, false))
            assertEquals(DisplayRect(0, 0, map.width, host[blocker].y - map.y), controls)
            assertTrue(controls.height >= 155 * density)
            assertTrue(controls.height < map.height / 2 + 48 * density)
        }
    }

    @Test fun foldedControlsAvoidTheRestoreGripAndUnfoldedControlsAvoidTheWindow() {
        val pack = theme { move("map", "[0,0,1000,1000]") }
        val host = DesktopHost(pack, pack.resolve(1280, 480, 1f))
        val handle = requireNotNull(host.handle(DesktopSlot.MUSIC, 1280, 480, 1f))
        val open = requireNotNull(host.mapControls(1f, DesktopSlot.MUSIC, handle, false))
        val folded = requireNotNull(host.mapControls(1f, DesktopSlot.MUSIC, handle, true))
        assertNull(open.intersect(host[DesktopSlot.MUSIC]))
        assertNull(open.intersect(handle.open))
        assertNull(folded.intersect(handle.closed))
        assertEquals(handle.badgeBounds, folded)
    }

    @Test fun handlesAreLimitedInBothStatesAndMayRestoreInsideTheHiddenWindow() {
        fun handle(open: String, closed: String): PaneHandle? {
            val pack = theme {
                move("map", "[0,0,1000,1000]")
                getJSONObject("music").put("collapseHandle", JSONObject()
                    .put("box", JSONArray(open)).put("collapsedBox", JSONArray(closed)))
            }
            val host = DesktopHost(pack, pack.resolve(1280, 480, 1f))
            assertNotNull(host.handle(DesktopSlot.APP, 1280, 480, 1f))
            return host.handle(DesktopSlot.MUSIC, 1280, 480, 1f)
        }
        val side = "[560,350,40,160]"
        val inside = "[650,350,40,160]"
        val center = "[480,420,40,160]"
        val oversized = "[20,20,400,500]"
        assertNull(handle(inside, side))
        for (bad in listOf(center, oversized)) {
            assertNull(handle(bad, side))
            assertNull(handle(side, bad))
        }
        val valid = requireNotNull(handle(side, inside))
        assertNull(valid.closed.intersect(valid.badgeBounds))
    }
}
