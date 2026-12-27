package io.github.hypercar.carui

import java.io.File
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopPackTest {
    @Test fun classicSplitIsAnIndependentBundledChoiceWithStablePhotoExports() {
        val data = root.resolve("builtin/desktops/classic_split.json").readBytes()
        val theme = InstalledTheme.bundled(data)
        val selection = DesktopSelection(theme.pack.style, theme.pack)
        assertTrue(selection.fixed)
        assertEquals(DesktopStyle.LIQUID, theme.pack.style)
        assertFalse(theme.pack.supportsPortrait)
        assertFalse(DesktopSelection().matches(theme.pack))
        assertFalse(theme.pack.canCollapse(DesktopSlot.MUSIC))
        assertFalse(theme.pack.canCollapse(DesktopSlot.APP))
        val exported = ThemeArchive.withPictures(theme, listOf(byteArrayOf(1, 2, 3)))
        assertNotEquals(theme.pack.id, exported.pack.id)
        assertTrue(DesktopSelection(exported.pack.style, exported.pack).fixed)
        for (catalog in listOf("catalog.json", "catalog-v2.json")) {
            val listing = ThemeFormat.catalog(root.resolve(catalog).readBytes()).single { it.pack.id == theme.pack.id }
            assertEquals(theme.pack, listing.verify(data))
        }
        val session = SessionTheme()
        session.begin(1, DesktopSelection())
        session.begin(1, selection)
        assertFalse(session.active.fixed)
        session.begin(2, selection)
        assertTrue(session.active.fixed)
        assertTrue(runCatching { ThemeShelf().acceptImport(InstalledTheme(theme.pack, theme.json)) }.isFailure)
    }

    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private val bytes = root.resolve("builtin/desktops/aurora.json").readBytes()
    private val pack = ThemeFormat.parse(bytes)
    private val listing = ThemeListing(pack, bytes.size, ThemeFormat.hash(bytes))

    @Test fun shippedPreviewsMatchEveryDownloadAndSafeArea() {
        val entries = ThemeFormat.catalog(root.resolve("catalog-v2.json").readBytes())
        assertTrue(entries.any { it.pack.id == "coast" })
        assertEquals(DesktopSlot.entries.toSet() - setOf(DesktopSlot.ALBUM, DesktopSlot.COMPASS, DesktopSlot.SPEED),
            pack.widgets.keys)
        entries.forEach { entry ->
            val filename = entry.pack.id + ".json"
            val file = root.resolve("builtin/desktops/$filename").takeIf { it.exists() } ?: root.resolve("community/$filename")
            val actual = entry.verify(file.readBytes())
            assertEquals(entry.pack, actual)
            if (actual.widgets.isNotEmpty()) {
                val layout = actual.resolve(1280, 480, 1f)
                assertEquals(actual.widgets.size, layout.size)
                for ((w,h) in listOf(1279 to 481, 2736 to 800, 1920 to 720, 800 to 480)) {
                    for (rect in actual.resolve(w, h, desktopDensity(w, h, 1.5f)).values) {
                        assertEquals(rect, rect.intersect(DisplayRect(0, 0, w, h)))
                    }
                }
            }
        }
        assertTrue(pack.resolve(320, 180, 1f).isEmpty())
    }

    @Test fun desktopMapRejectsThePreviousSessionsTexture() {
        val cards = MapCardTargets<Any>(InstrumentMapSource())
        val session = MapApps.launchSession
        val target = requireNotNull(cards.show(Any(), 800, 400, false, session))
        assertNull(cards.show(Any(), 800, 400, false, MapLaunchSession()))
        assertSame(target, cards.visible)
    }

    @Test fun rejectsUnknownCodeOutOfBoundsAndInvalidMaterialBeforeInstall() {
        fun reject(mutate: JSONObject.() -> Unit) {
            val invalid = JSONObject(bytes.decodeToString()).apply(mutate).toString().toByteArray()
            assertTrue(runCatching { ThemeFormat.parse(invalid) }.isFailure)
        }
        reject { put("api", 2) }
        reject { put("id", "../aurora") }
        reject { put("script", "a") }
        reject { put("version", "3") }
        reject { getJSONObject("widgets").remove("dock") }
        reject { getJSONObject("widgets").getJSONObject("map").getJSONArray("box").put(0, 500) }
        reject { getJSONObject("widgets").getJSONObject("clock").put("finish", "unknown") }
        reject { getJSONObject("widgets").getJSONObject("music").put("night", "#ffffff") }
        reject { getJSONObject("widgets").getJSONObject("app").put("opacity", 101) }
    }

    @Test fun previewCanReturnToInstalledVersionAndOnlyShareTheVersionOnScreen() {
        val local = InstalledTheme(pack, bytes.decodeToString())
        val update = listing.copy(pack = pack.copy(version = pack.version + 1), size = bytes.size + 8)
        val remote = ThemeShelf(online = listOf(update)).withLocal(local).offers().single()
        assertNull(remote.shareable)
        assertSame(update, remote.download)
        val installed = remote.copy(previewInstalled = true)
        assertSame(local, installed.shareable)
        assertNull(installed.download)
        assertEquals(local.size, installed.size)
        assertSame(local.pack, installed.pack)
        assertEquals(remote, installed.copy(previewInstalled = false))
    }

    @Test fun storeDeduplicatesOnlineAndLocalAndCategorizesByLayoutNotName() {
        val vertical = ThemeFormat.parse(root.resolve("builtin/desktops/gt_vertical.json").readBytes())
        val local = InstalledTheme(pack, bytes.decodeToString())
        val shelf = ThemeShelf().withLocal(local)
        assertEquals(listOf(pack), shelf.offers().map { it.pack })
        val same = shelf.copy(online = listOf(listing)).offers().single()
        assertNull(same.download)
        assertSame(local, same.installed)
        val upgraded = listing.copy(pack = vertical.copy(id = pack.id, version = pack.version + 1, name = "Travel"))
        val remote = listing.copy(pack = pack.copy(id = "remote", name = "GT 竖屏"))
        val offers = shelf.copy(online = listOf(upgraded, remote)).offers()
        assertEquals(2, offers.size)
        val tall = offers.single { it.pack.supportsPortrait }
        assertSame(upgraded, tall.download)
        assertSame(local, tall.installed)
        assertEquals(upgraded.size, tall.size)
        assertNull(offers.single { !it.pack.supportsPortrait }.installed)
        assertTrue(tall.matches("trAV", "旅程"))
        assertTrue(tall.matches("旅", "旅程"))
        assertTrue(tall.matches("hypercar", "旅程"))
        assertFalse(tall.matches("missing", "旅程"))
    }

    @Test fun largeStoreRetainsBothCategoriesAndUsesLatestPreviewOncePerId() {
        val vertical = ThemeFormat.parse(root.resolve("builtin/desktops/gt_vertical.json").readBytes())
        val catalog = List(128) { i ->
            val preview = if (i % 2 == 0) pack else vertical
            listing.copy(pack = preview.copy(id = "pack$i", author = "Designer $i"))
        }
        val shelf = ThemeShelf(online = catalog)
        val offers = shelf.offers()
        assertEquals(128, offers.distinctBy { it.pack.id }.size)
        assertEquals(64, offers.count { it.pack.supportsPortrait })
        assertEquals("pack127", offers.single { it.matches("designer 127", it.pack.name) }.pack.id)
        assertTrue(offers.all { it.installed == null && it.download != null })
    }

    @Test fun partialOversizedStaleAndSubstitutedDownloadsDoNotReplaceLocalVersion() {
        val local = InstalledTheme(pack, bytes.decodeToString())
        val shelf = ThemeShelf(online = listOf(listing))
        assertSame(listing, shelf.update(pack.id))
        val downloaded = shelf.withLocal(local)
        assertNull(downloaded.update(pack.id))
        assertSame(downloaded, downloaded.withLocal(local))
        val newer = listing.copy(pack = pack.copy(version = pack.version + 1))
        assertSame(newer, downloaded.copy(online = listOf(newer)).update(pack.id))
        assertTrue(runCatching { listing.verify(bytes.copyOf(bytes.size - 1)) }.isFailure)
        assertTrue(runCatching { listing.verify(bytes.copyOf().also { it[5] = 0 }) }.isFailure)
        assertTrue(runCatching { listing.copy(pack = pack.copy(author = "other")).verify(bytes) }.isFailure)
        assertArrayEquals(bytes, bytes.inputStream().readThemeBytes(bytes.size))
        assertTrue(runCatching { bytes.inputStream().readThemeBytes(bytes.size - 1) }.isFailure)
    }

    @Test fun pendingThemeCannotChangeAnActiveOrRebuiltHome() {
        val session = SessionTheme()
        val custom = DesktopSelection(pack.style, pack)
        val stock = DesktopSelection()
        session.begin(7, custom)
        session.begin(7, stock)
        assertSame(custom, session.active)
        session.begin(8, stock)
        assertSame(stock, session.active)
        session.begin(8, custom)
        assertSame(stock, session.active)
    }

    @Test fun splitLayoutsHaveNoAutomaticOrManualFoldAndOverlayHandlesAreIndependent() {
        fun host(pack: DesktopPack) = DesktopHost(pack, pack.resolve(1280, 480, 1f))
        for (p in listOf(pack, ThemeFormat.parse(root.resolve("community/coast.json").readBytes()))) {
            assertTrue(DesktopSelection(p.style, p).fixed)
            for (slot in listOf(DesktopSlot.MUSIC, DesktopSlot.APP)) {
                assertNull(host(p).handle(slot, 1280, 480, 1f))
            }
        }
        val raw = JSONObject(bytes.decodeToString())
        val widgets = raw.getJSONObject("widgets")
        widgets.getJSONObject("map").getJSONArray("box").put(2, 1000)
        fun read() = host(ThemeFormat.parse(raw.toString().toByteArray()))
        fun handle(slot: DesktopSlot = DesktopSlot.MUSIC) = read().handle(slot, 1280, 480, 1f)
        assertNotNull(handle())
        val looks = JSONObject().put("visible", false)
        widgets.getJSONObject("music").put("collapseHandle", looks)
        assertNull(handle())
        assertNotNull(handle(DesktopSlot.APP))
        looks.put("visible", true).put("box", org.json.JSONArray("[500,100,50,200]"))
            .put("collapsedBox", org.json.JSONArray("[950,200,50,100]"))
        assertEquals(DisplayRect(640, 48, 64, 96), handle()!!.open)
        assertEquals(DisplayRect(1216, 96, 64, 48), handle()!!.closed)
        looks.put("collapsedBox", org.json.JSONArray("[750,850,50,100]"))
        assertNull(handle())
        looks.put("box", org.json.JSONArray("[990,100,50,200]"))
        assertTrue(runCatching { read() }.isFailure)
        assertFalse(DesktopSelection().fixed)
    }

    @Test fun auroraAlignsBothPanesAndKeepsThreeWeatherColumnsWithoutBackgrounds() {
        val music = pack.widgets.getValue(DesktopSlot.MUSIC)
        val dock = pack.widgets.getValue(DesktopSlot.DOCK)
        assertEquals(PanelFinish.GLASS, music.finish)
        assertEquals(dock, music.copy(y = dock.y, height = dock.height))
        val weather = pack.widgets.getValue(DesktopSlot.WEATHER)
        assertTrue(weather.icons)
        assertEquals(3, weather.days)
        for (tile in listOf(weather, pack.widgets.getValue(DesktopSlot.CLOCK))) {
            assertEquals(PanelFinish.CLEAR, tile.finish)
            assertEquals(0, tile.border)
        }
        for ((w,h) in listOf(800 to 480, 1280 to 480, 1920 to 720, 2732 to 800)) {
            val density = desktopDensity(w, h, 1f)
            val boxes = pack.resolve(w,h,density)
            val map = boxes.getValue(DesktopSlot.MAP)
            val panel = boxes.getValue(DesktopSlot.MUSIC)
            assertTrue(abs((panel.x - map.right) - (w - panel.right)) <= 2)
            assertEquals(w * 615 / 1000, map.width)
            assertEquals(panel.x, boxes.getValue(DesktopSlot.APP).x)
            val area = boxes.getValue(DesktopSlot.WEATHER)
            assertTrue(weather.showIcons(area.width / density - 6, area.height / density - 6))
        }
        assertFalse(weather.showIcons(100f, 50f))
        val raw = JSONObject(bytes.decodeToString())
        raw.getJSONObject("widgets").put("album", JSONObject("""{"box":[700,10,120,80]}"""))
        assertTrue(DesktopSlot.ALBUM in ThemeFormat.parse(raw.toString().toByteArray()).widgets)
        raw.getJSONObject("widgets").getJSONObject("weather").put("icons", 1)
        assertTrue(runCatching { ThemeFormat.parse(raw.toString().toByteArray()) }.isFailure)
    }

    @Test fun gtPortraitKeepsMapTouchBoundsAndTheReservedBufferInSync() {
        val json = root.resolve("builtin/desktops/gt_vertical.json").readText()
        val vertical = ThemeFormat.parse(json.toByteArray())
        assertTrue(vertical.supportsPortrait)
        assertTrue(DesktopSelection(vertical.style, vertical).fixed)
        for ((w,h) in listOf(480 to 800, 600 to 1024, 720 to 1280, 768 to 1024, 1080 to 1920,
                1080 to 2340, 1440 to 2560, 2732 to 800)) {
            val safe = DisplayRect(18, 10, w, h)
            val density = desktopDensity(w+36, h+20, 2f, safe, vertical)
            val layout = vertical.resolve(w, h, density)
            assertEquals(vertical.widgets.size, layout.size)
            val map = layout.getValue(DesktopSlot.MAP)
            val music = layout.getValue(DesktopSlot.MUSIC)
            val dock = layout.getValue(DesktopSlot.DOCK)
            val art = vertical.illustrations.single().panel.rect(w, h)
            if (h > w) {
                assertTrue(art.bottom < map.y && map.bottom < music.y && music.bottom < dock.y)
                assertTrue(map.width > w * .95)
                assertTrue(layout.getValue(DesktopSlot.SPEED).right < layout.getValue(DesktopSlot.COMPASS).x)
            } else assertTrue(map.right < music.x)
            assertNull(map.intersect(layout.getValue(DesktopSlot.APP)))
            val source = MapCanvas().resolve(map.width, map.height)
            val fit = MapFit.inside(source.first, source.second, map.width, map.height)
            assertTrue(fit.x in 0..1 && fit.y in 0..1)
        }
        val portrait = DisplayRect(0, 0, 720, 1280)
        assertEquals(desktopDensity(720,1280,1.5f), desktopDensity(720,1280,1.5f,portrait,pack), .0001f)
        val bad = JSONObject(json)
        val panel = bad.getJSONArray("illustrations").getJSONObject(0).getJSONObject("panel")
        panel.put("portraitBox", org.json.JSONArray("[16,250,968,177]"))
        assertTrue(runCatching { ThemeFormat.parse(bad.toString().toByteArray()) }.isFailure)
        val partial = JSONObject(json)
        partial.getJSONObject("widgets").getJSONObject("dock").remove("portraitBox")
        assertTrue(runCatching { ThemeFormat.parse(partial.toString().toByteArray()) }.isFailure)
    }

    @Test fun drawingIsBoundedAndCannotCoverTheMapOrDock() {
        val gt = root.resolve("builtin/desktops/gt.json").readText()
        val parsed = ThemeFormat.parse(gt.toByteArray())
        assertTrue(parsed.illustrations.single().layers.isNotEmpty())
        assertTrue(parsed.widgets.keys.containsAll(listOf(DesktopSlot.SPEED, DesktopSlot.COMPASS)))
        for (slot in listOf(DesktopSlot.COMPASS, DesktopSlot.SPEED)) {
            assertTrue(parsed.widgets.getValue(slot).gtDial)
        }
        for (slot in listOf("speed", "compass", "clock", "music")) {
            val raw = JSONObject(gt)
            val widgets = raw.getJSONObject("widgets")
            if (slot == "clock") widgets.put(slot, JSONObject("""{"box":[0,0,50,50]}"""))
            val widget = widgets.getJSONObject(slot)
            widget.put("dial", if (slot == "clock" || slot == "music") "gt" else "invalid")
            assertTrue(runCatching { ThemeFormat.parse(raw.toString().toByteArray()) }.isFailure)
        }
        fun reject(change: JSONObject.() -> Unit) {
            val data = JSONObject(gt)
            data.getJSONArray("illustrations").getJSONObject(0).apply(change)
            assertTrue(runCatching { ThemeFormat.parse(data.toString().toByteArray()) }.isFailure)
        }
        for (y in listOf(0, 875)) reject {
            getJSONObject("panel").put("box", org.json.JSONArray("[600,$y,150,100]"))
        }
        reject { put("url", "https://example.org") }
        reject { put("viewBox", org.json.JSONArray("[2049,10]")) }
        for (invalid in listOf("M 0 1 L 401 0 Z", "M 1 0 C 5 4 Z", "M 0 0 L 20 1", "M 0 0 Z",
            "M 0 1 L 0 -1 Z", "M 0 0 " + "L 2 3 ".repeat(127) + "Z")) {
            reject { getJSONArray("layers").getJSONObject(0).put("path", invalid) }
        }
        reject {
            val path = "M 0 0 " + "L 1 2 ".repeat(110) + "Z"
            for (index in 0..4) getJSONArray("layers").getJSONObject(index).put("path", path)
        }
    }

    @Test fun gpsCourseAndSpeedExpireTogetherAndNeverCrossSubscriptions() {
        val samples = MotionSamples()
        val fix = io.github.hypercar.iap2.Iap2VehicleLocation(0.0, 0.0, 1000, speedMetersPerSecond = 10.0,
            bearingDegrees = 359.9, subscription = Any())
        val gga = fix.copy(receivedAtMillis = 2000, speedMetersPerSecond = null, bearingDegrees = null)
        assertNull(samples.read(fix, 999))
        assertEquals(DesktopMotion(36, 0), samples.read(fix, 1000))
        assertEquals(DesktopMotion(36, 0), samples.read(gga, 3999))
        assertNull(samples.read(gga, 4000))
        assertEquals(DesktopMotion(0, null), samples.read(fix.copy(speedMetersPerSecond = 0.0), 1000))
        assertNull(samples.read(gga.copy(subscription = Any()), 2000))
        assertEquals(DesktopMotion(36, null), samples.read(fix.copy(bearingDegrees = Double.NaN), 1000))
        assertNull(samples.read(null, 1100))
        assertNull(samples.read(gga, 2000))
        assertNull(samples.read(fix.copy(speedMetersPerSecond = Double.POSITIVE_INFINITY), 1000))
        assertNull(samples.read(fix.copy(fixQuality = 0), 1000))
    }

    @Test fun weatherAcceptsOnlySupportedHorizons() {
        val raw = JSONObject(bytes.decodeToString())
        val widget = raw.getJSONObject("widgets").getJSONObject("weather")
        for (days in listOf(1, 3, 7, 0, 2, 4, 8)) {
            widget.put("days", days)
            val result = runCatching { ThemeFormat.parse(raw.toString().toByteArray()) }
            if (days in listOf(1, 3, 7)) assertEquals(days, result.getOrThrow().widgets.getValue(DesktopSlot.WEATHER).days)
            else assertTrue(result.isFailure)
        }
    }

    @Test fun smallMapStillHasAStableRawBufferAndIndependentDestination() {
        val canvas = MapCanvas()
        canvas.resolve(0, 0)
        val source = canvas.resolve(320, 180)
        assertEquals(800 to 450, source)
        for ((w,h) in listOf(320 to 180, 2552 to 800, 400 to 760, 765 to 397)) {
            assertSame(source, canvas.resolve(w, h))
            val fit = MapFit.inside(source.first, source.second, w, h)
            assertTrue(fit.x >= 0 && fit.y >= 0)
            assertTrue(abs(fit.x * 2 + source.first * fit.scale - w) <= 1.001f)
            assertTrue(abs(fit.y * 2 + source.second * fit.scale - h) <= 1.001f)
            assertTrue(fit.x == 0 || fit.y == 0)
        }
        val moved = pack.widgets.getValue(DesktopSlot.MAP).copy(x = 385)
        assertEquals(1280, moved.rect(1280,480).right)
        assertEquals(1280 to 480, MapCanvas().resolve(1280,480))
    }

    @Test fun clusterCropUsesRawMapSizeAndRetiresOldBindingsOnReconnect() {
        val source = InstrumentMapSource()
        var last: InstrumentMapSource.Binding? = null
        for (width in listOf(270, 480, 1680, 2552)) {
            val (w, h) = MapCanvas().resolve(width, if (width == 270) 200 else 800)
            source.bind(105, w, h, MapPresentation.CARD, false, MapProvider.AMAP_AUTO) { true }
            val binding = requireNotNull(source.current)
            last?.let { assertEquals(0L, source.tryAcquire(it)) }
            assertTrue(binding.gpuAllowed)
            for ((cw, ch) in listOf(960 to 540, 512 to 512, 1920 to 480)) {
                val capture = requireNotNull(io.github.hypercar.spike.InstrumentMapCapture.plan(
                    binding.width, binding.height, cw, ch, fillBackground = true))
                assertTrue(capture.left >= 0 && capture.left + capture.width <= w)
                assertTrue(capture.top >= 0 && capture.top + capture.height <= h)
            }
            source.renewProjection()
            assertEquals(0L, source.tryAcquire(binding))
            last = requireNotNull(source.current)
            source.clear()
        }
    }

    @Test fun lyricTracksPlaybackSessionTrackAndSeekRevision() {
        val song = NowPlaying(playing = true, positionMs = 501, durationMs = 1002,
            mediaDetails = MediaPlaybackDetails(sessionRevision = 2, trackRevision = 5), lyricRevision = 9)
        val data = DesktopMedia(song)
        val line = MusicLyric(2, 5, "sample", 9)
        assertEquals(.5f, data.progress, .0001f)
        assertSame(line, data.line(line))
        assertNull(data.line(line.copy(session = 1)))
        assertNull(data.line(line.copy(track = 4)))
        assertNull(data.line(line.copy(revision = 8)))
        assertNull(DesktopMedia(song.copy(playing = false)).line(line))
        assertEquals(-2, DesktopWeather.temperature("晴 -2℃"))
        assertNull(DesktopWeather.temperature("5°C ~ 12°C"))
        assertNull(DesktopWeather.temperature("92°C"))
    }
}
