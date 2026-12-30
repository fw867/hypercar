package io.github.hypercar.carui

import io.github.hypercar.ui.screens.hasPreviewLayout
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeV3Test {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog-v3.json").isFile }
    private val titan = root.resolve("v3/community/titan_flow_hyperos.json").readBytes()

    @Test fun separateCatalogsAndShareFormatsKeepTheirOwnSchema() {
        val entries = ThemeFormat.catalog(root.resolve("catalog-v3.json").readBytes())
        val ids = entries.map { it.pack.id }.toSet()
        assertTrue(ids.containsAll(bundledIds + "titan_flow_hyperos"))
        assertFalse("titan_flow_739_polish" in ids)
        for (entry in entries) {
            val id = entry.pack.id
            val folder = if (id in bundledIds) "builtin/desktops" else "community"
            val bytes = root.resolve("v3/$folder/$id.json").readBytes()
            assertEquals(3, entry.verify(bytes).api)
            val link = ThemeTransfer.link(ThemeTransfer.fromFile(bytes))
            assertEquals(entry.pack, ThemeTransfer.fromLink(link).pack)
        }
        for (catalog in listOf("catalog.json", "catalog-v2.json")) {
            assertTrue(ThemeFormat.catalog(root.resolve(catalog).readBytes()).all { it.pack.legacy })
        }
        val photo = ThemeArchive.withPictures(ThemeTransfer.fromFile(titan), listOf(byteArrayOf(1, 2, 3)))
        assertEquals(3, photo.pack.api)
        assertEquals(ThemeFormat.parse(titan).page, photo.pack.page)
    }

    @Test fun newerFormatBeatsLegacyEvenAtSameVersionButCannotBeDowngraded() {
        val old = ThemeTransfer.fromFile(root.resolve("community/coast.json").readBytes())
        val fresh = ThemeTransfer.fromFile(root.resolve("v3/community/coast.json").readBytes())
        val listing = ThemeFormat.catalog(root.resolve("catalog-v3.json").readBytes()).single { it.pack.id == "coast" }
        val shelf = ThemeShelf(online = listOf(listing)).withLocal(old)
        assertEquals(listing, shelf.update("coast"))
        val updated = shelf.acceptImport(fresh)
        assertSame(fresh, updated.installed["coast"])
        assertSame(updated, updated.withLocal(old))
    }

    @Test fun higherLegacyVersionCannotShadowTheUpgradedBuiltInInEitherLoadOrder() {
        val id = "lagoon"
        val json = JSONObject(root.resolve("builtin/desktops/$id.json").readText()).put("version", 9).toString()
        val old = InstalledTheme.restore(id, json, null)
        val bundled = InstalledTheme.bundled(root.resolve("v3/builtin/desktops/$id.json").readBytes())
        assertEquals(2, old.pack.api)
        assertEquals(3, bundled.pack.api)
        assertTrue(old.pack.version > bundled.pack.version)
        val shelf = ThemeShelf().withLocal(bundled)
        assertSame(bundled, shelf.restoreSaved(old).installed[id])
        assertSame(bundled, ThemeShelf().withLocal(old).mergeLocal(shelf).installed[id])
    }

    @Test fun scenePickerRequiresAResolvableHomeInThePreviewOrientation() {
        val pack = ThemeFormat.parse(titan)
        assertTrue(pack.hasPreviewLayout())
        val music = pack.widgets.getValue(DesktopSlot.MUSIC)
        val tiny = pack.copy(widgets = pack.widgets + (DesktopSlot.MUSIC to music.copy(width = 1)))
        assertFalse(tiny.hasPreviewLayout())
        val tall = ThemeFormat.parse(root.resolve("v3/builtin/desktops/gt_vertical.json").readBytes())
        val portrait = tall.widgets.getValue(DesktopSlot.MUSIC)
        assertTrue(tall.hasPreviewLayout())
        val narrow = portrait.copy(portraitBox = requireNotNull(portrait.portraitBox).copy(width = 1))
        assertFalse(tall.copy(widgets = tall.widgets + (DesktopSlot.MUSIC to narrow)).hasPreviewLayout())
    }

    @Test fun titanMenuInsetsDoNotMoveProjectedAppsAndKeepLargeEffectsStatic() {
        val pack = ThemeFormat.parse(titan)
        val side = requireNotNull(pack.sideDockLayout(2736, 800, 1.66f))
        assertEquals(0, side.page.y)
        assertEquals(2736, side.page.right)
        assertEquals(800, side.page.bottom)
        assertEquals(side.rail.y, side.menu.y)
        assertEquals(side.rail.bottom, side.menu.bottom)
        assertEquals(2736 - 21, side.menu.right)
        val material = requireNotNull(side.menuLook?.material)
        assertNull(material.motion)
        assertEquals(0, material.blur)
        val small = DisplayRect(100, 0, 260, 220)
        val options = PageOptions(false, 150, 150, 150, null)
        assertEquals(small, options.menuRect(side.rail, small, 1f))
        assertEquals(DisplayRect(100, 75, 750, 350),
            options.menuRect(side.rail, DisplayRect(100, 0, 900, 500), 1f))
        assertFalse(pack.simplifySidebar)
        val dock = pack.widgets.getValue(DesktopSlot.DOCK).dockOptions
        assertEquals(4, dock.dividerSpacing)
        assertEquals(28, dock.dividerHeight)
        assertEquals(8, dock.horizontalPadding)
    }

    @Test fun changingOnlyTheMenuMaterialCanCrossTheBudgetWithoutMovingProjection() {
        val pack = ThemeFormat.parse(titan)
        val rail = requireNotNull(pack.sideDock).copy(width = 500)
        val page = requireNotNull(pack.page)
        val material = requireNotNull(page.material)
        val heavy = pack.copy(sideDock = rail)
        val light = heavy.copy(page = page.copy(material = material.copy(highlight = 0f)))
        // The rail covers 48% at 10 passes. One extra menu pass raises 7.92 to 8.44 screens.
        assertFalse(light.simplifySidebar)
        assertSame(light, light.forRendering())
        assertTrue(heavy.simplifySidebar)
        val reduced = heavy.forRendering()
        assertNull(reduced.page)
        assertNull(reduced.sideDock?.material)
        assertSame(reduced, reduced.forRendering())
        val before = requireNotNull(light.sideDockLayout(1280, 480, 1f))
        val after = requireNotNull(reduced.sideDockLayout(1280, 480, 1f))
        assertNotEquals(before.page, before.menu)
        assertEquals(before.page, after.page)
        assertEquals(after.page, after.menu)
        assertNull(after.menuLook)
        assertSame(page, heavy.page)
    }

    @Test fun fullBleedCoverStillHonorsTextAlignmentAndLineOrder() {
        val json = JSONObject(titan.decodeToString()).put("insetCover", false)
        val widget = json.getJSONObject("widgets").getJSONObject("music")
        val music = NowPlaying(playing = true, title = "Song", artist = "Artist", lyricRevision = 3, packageName = "player")
        val lyric = MusicLyric(music.mediaDetails.sessionRevision, music.mediaDetails.trackRevision, "Line", 3, player = "player")
        for (align in listOf("start", "center", "auto")) {
            widget.put("textAlign", align).put("trackLayout", "lyrics_title")
            val pack = ThemeFormat.parse(json.toString().toByteArray())
            val layout = pack.widgets.getValue(DesktopSlot.MUSIC).coverLayout
            assertFalse(pack.insetCover)
            assertEquals(align == "center", layout.centered(pack.insetCover))
            assertEquals("Line" to "Song · Artist", layout.trackLines("Song", "Artist", lyric, music))
        }
    }

    @Test fun lyricLayoutsRejectRetiredPlayersSeeksInterludesAndPausedTracks() {
        val cover = ThemeFormat.parse(titan).widgets.getValue(DesktopSlot.MUSIC).coverLayout
        assertEquals("left", cover.coverPosition)
        assertTrue(cover.centered(true) && cover.lyricsHeader)
        val music = NowPlaying(playing = true, title = "Song", artist = "Artist", lyricRevision = 3, packageName = "player")
        val lyric = MusicLyric(music.mediaDetails.sessionRevision, music.mediaDetails.trackRevision, "Line", 3, player = "player")
        for (order in listOf(cover, cover.copy(trackLayout = "lyrics_title"))) {
            fun lines(value: MusicLyric?, state: NowPlaying = music) = order.trackLines("Song", "Artist", value, state)
            val expected = "Song · Artist" to "Line"
            assertEquals(if (order == cover) expected else (expected.second to expected.first), lines(lyric))
            for (bad in listOf(null, lyric.copy(revision = 2), lyric.copy(player = "other"),
                lyric.copy(track = lyric.track + 1), lyric.copy(interlude = true), lyric.copy(text = " "))) {
                assertEquals("Song" to "Artist", lines(bad))
            }
            assertEquals("Song" to "Artist", lines(lyric, music.copy(playing = false)))
        }
    }

    @Test fun oldPicturePackagesReportUpgradeWithoutDecodingWallpaper() {
        val old = ThemeTransfer.fromFile(root.resolve("community/coast.json").readBytes())
        val archive = ThemeArchive.withPictures(old, listOf(byteArrayOf(1, 2, 3)))
        val encoded = ThemeArchive.encode(archive) { archive.assets.getValue(it.name) }
        assertThrows(LegacyThemeFormat::class.java) {
            ThemeArchive.unpack(encoded, forImport = true) { _, _ -> fail("old image decoded") }
        }
        assertThrows(LegacyThemeFormat::class.java) { ThemeTransfer.fromFile(encoded) }
        assertThrows(LegacyThemeFormat::class.java) {
            ThemeTransfer.fromFile("""{"api":1,"id":"old","retiredField":true}""".toByteArray())
        }
    }

    @Test fun musicPreviewUsesActualRemainingHeightAtHeaderAndPaddingBoundaries() {
        val layout = CoverLayout(lyricsHeader = true)
        assertFalse(layout.showHeader(MusicCardSpace.available(266f)))
        assertTrue(layout.showHeader(MusicCardSpace.available(267f)))
        assertEquals(172f, MusicCardSpace.available(327f), 0f)
        assertEquals(153f, MusicCardSpace.available(328f), 0f)
        assertFalse(layout.inline(176f))
        assertTrue(layout.copy(coverPosition = "left").inline(400f))
    }

    @Test fun guardBothGradientEndsAndAlphaBeforeDrawingMenuText() {
        val pack = ThemeFormat.parse(titan)
        val page = requireNotNull(pack.sideDockLayout(1280, 480, 1f)?.menuLook)
        assertTrue(page.readablePage(false) && page.readablePage(true))
        val m = requireNotNull(page.material)
        val fill = m.background
        val mixed = fill.copy(colors = fill.colors + fill.night, night = fill.night + fill.colors)
        val unsafe = page.copy(material = m.copy(background = mixed))
        assertFalse(unsafe.readablePage(false))
        assertFalse(unsafe.readablePage(true))
        assertFalse(page.copy(material = m.copy(background = fill.copy(opacity = 49))).readablePage(false))
    }

    @Test fun rejectInvalidFieldsAndWrongScope() {
        fun reject(change: (JSONObject) -> Unit) {
            val json = JSONObject(titan.decodeToString()).also(change)
            assertThrows(Exception::class.java) { ThemeFormat.parse(json.toString().toByteArray()) }
        }
        reject { it.put("api", 2) }
        reject { it.remove("sideDock") }
        reject { it.getJSONObject("page").put("marginBottom", 151) }
        reject { it.getJSONObject("page").put("material", "missing") }
        reject { it.getJSONObject("sideDock").put("dividerSpacing", 8) }
        reject { it.getJSONObject("widgets").getJSONObject("dock").put("dividerHeight", 65) }
        reject { it.getJSONObject("widgets").getJSONObject("music").put("lyricsHeader", "yes") }
        reject { it.getJSONObject("widgets").getJSONObject("music").put("trackLayout", "other") }
    }
}
