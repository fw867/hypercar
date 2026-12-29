package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeMaterialTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private val data = root.resolve("builtin/desktops/lagoon.json").readBytes()
    private val theme = ThemeTransfer.fromFile(data)

    @Test fun originalCatalogIsStillUsableAndNewThemeSharesMaterials() {
        val old = ThemeFormat.catalog(root.resolve("catalog.json").readBytes())
        val next = ThemeFormat.catalog(root.resolve("catalog-v2.json").readBytes())
        assertTrue(next.containsAll(old))
        assertFalse(old.any { it.pack.id == "lagoon" })
        val pack = next.single { it.pack.id == "lagoon" }.verify(data)
        val dock = pack.widgets.getValue(DesktopSlot.DOCK)
        assertSame(dock.material, pack.widgets.getValue(DesktopSlot.MUSIC).material)
        assertEquals(1.5f, dock.material!!.width)
        assertEquals(26, dock.radius)
        assertEquals(.55f, dock.material.refraction)
        val wall = requireNotNull(pack.wallpaper)
        assertEquals("radial", wall.layer(false).fill!!.type)
        assertEquals("linear", wall.layer(true).fill!!.type)
        assertNotEquals(dock.material.background.colors, dock.material.background.night)
        assertEquals(theme, ThemeTransfer.fromLink(ThemeTransfer.link(theme)))
    }

    @Test fun sharedSweepRespectsPanelAxisAndSidebarGapIsInDp() {
        val json = JSONObject(theme.json)
        json.put("sideDock", JSONObject("""{"box":[8,20,72,960],"gap":8,"buttonSize":72,"alignment":"center","material":"tide"}"""))
        json.getJSONObject("widgets").getJSONObject("dock").put("statusWidth", 120).put("iconFrame", false)
        json.getJSONObject("widgets").getJSONObject("music").put("coverSize", 96).put("contentAlign", "center")
        json.getJSONObject("materials").getJSONObject("tide").put("sweepWidth", 50).put("sweepIntensity", .25)
        val pack = ThemeTransfer.fromFile(json.toString().toByteArray()).pack
        val side = requireNotNull(pack.sideDockLayout(2736, 800, 1.66f))
        assertEquals(side.rail.right + 13, side.page.x)
        assertEquals(2736, side.page.right)
        assertEquals("center", side.appearance.dockOptions.alignment)
        val dock = pack.widgets.getValue(DesktopSlot.DOCK)
        assertFalse(dock.dockOptions.iconFrame)
        assertEquals(120, dock.dockOptions.statusWidth)
        assertEquals(CoverLayout(96, "center"), pack.widgets.getValue(DesktopSlot.MUSIC).coverLayout)
        val material = requireNotNull(dock.material)
        assertSame(material, side.appearance.material)
        assertEquals(.25f, material.sweepIntensity, 0f)
        val vertical = sweepAxis(100f, 600f, material.sweepWidth)
        assertTrue(vertical.vertical)
        assertFalse(sweepAxis(600f, 100f, 50).vertical)
        assertEquals(-300f, vertical.offset(0f), 0f)
        assertEquals(600f, vertical.offset(1f), 0f)
    }

    @Test fun flatWallpaperUsesExactOpaqueDayAndNightColorsOnly() {
        val json = JSONObject(theme.json)
        json.put("wallpaper", JSONObject("""{"day":{"color":"#D6E4F1"},"night":{"color":"#1C202C"}}"""))
        val wall = requireNotNull(ThemeTransfer.fromFile(json.toString().toByteArray()).pack.wallpaper)
        val day = requireNotNull(wall.day.fill)
        assertEquals(Color(0xFFD6E4F1), day.opaqueSolid(false))
        assertEquals(Color(0xFF1C202C), wall.night.fill?.opaqueSolid(true))
        assertNull(day.copy(opacity = 99).opaqueSolid(false))
        assertNull(theme.pack.wallpaper?.day?.fill?.opaqueSolid(false))
    }

    @Test fun refusesAmbiguousUnboundedOrExecutableEffects() {
        fun reject(change: JSONObject.() -> Unit) {
            val item = JSONObject(theme.json).apply(change)
            assertThrows(Exception::class.java) { ThemeFormat.parse(item.toString().toByteArray()) }
        }
        fun JSONObject.tide() = getJSONObject("materials").getJSONObject("tide")
        reject { put("api", 1) }
        reject { tide().put("shader", "source") }
        reject { tide().put("refraction", 1.1) }
        reject { tide().put("blur", 33) }
        reject { tide().put("sweepWidth", 101) }
        reject { tide().put("sweepIntensity", -0.1) }
        reject { getJSONObject("widgets").getJSONObject("dock").put("gap", 12) }
        reject { getJSONObject("widgets").getJSONObject("music").put("contentVertical", "left") }
        reject { tide().getJSONObject("border").put("width", -1) }
        reject { tide().getJSONObject("background").getJSONArray("colors").put("#FFFFFF") }
        reject { getJSONObject("widgets").getJSONObject("dock").put("material", "missing") }
        reject { getJSONObject("widgets").getJSONObject("music").put("finish", "glass") }
        reject { getJSONObject("materials").getJSONObject("mist").put("motion", "pulse") }
        reject { getJSONObject("wallpaper").getJSONObject("day").put("url", "file:///wall.png") }
        reject { getJSONObject("wallpaper").getJSONObject("day").put("radius", 0) }
    }

    private val a = byteArrayOf(1, 2, 3)
    private val b = byteArrayOf(4, 5, 6)
    private fun archive(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun packageUsesOnlyItsOwnPicturesAndKeepsBothModesAcrossReexport() {
        for (photos in listOf(listOf(a), listOf(a, b))) {
            val copy = ThemeArchive.withPictures(theme, photos)
            assertNotEquals(theme.pack.id, copy.pack.id)
            val encoded = ThemeArchive.encode(copy) { copy.assets.getValue(it.name) }
            var checks = 0
            val imported = ThemeArchive.unpack(encoded) { _, _ -> checks++ }
            assertEquals(photos.size, checks)
            assertEquals(copy.pack, imported.pack)
            val wall = imported.pack.wallpaper!!
            assertEquals("day.jpg", wall.day.picture!!.name)
            assertEquals(if (photos.size == 1) "day.jpg" else "night.jpg", wall.night.picture!!.name)
            assertArrayEquals(photos.last(), imported.assets.getValue(wall.night.picture.name))
            assertThrows(Exception::class.java) { ThemeTransfer.link(imported) }
            assertThrows(Exception::class.java) { ThemeTransfer.fromFile(copy.json.toByteArray()) }
            val ticket = SessionTheme()
            ticket.begin(41, DesktopSelection(theme.pack.style, theme.pack, "private.jpg"))
            val chosen = DesktopSelection(copy.pack.style, copy.pack)
            ticket.begin(41, chosen)
            assertEquals("private.jpg", ticket.active.photo)
            ticket.begin(42, chosen)
            assertEquals(chosen, ticket.active)
            assertFalse(copy.json.contains("private.jpg"))
        }
    }

    @Test fun failedThemeCommitRemovesNewPicturesButRetainsSharedOnes() {
        val dir = java.nio.file.Files.createTempDirectory("theme-assets").toFile()
        try {
            val first = ThemeArchive.withPictures(theme, listOf(a))
            val second = ThemeArchive.withPictures(theme, listOf(a, b))
            ThemeArchive.install(dir, first) {}
            assertThrows(IllegalStateException::class.java) {
                ThemeArchive.install(dir, second) {
                    assertEquals(2, dir.list()!!.size)
                    error("metadata write failed")
                }
            }
            assertArrayEquals(a, dir.listFiles()!!.single().readBytes())
            dir.listFiles()!!.single().writeBytes(b)
            assertThrows(IllegalStateException::class.java) {
                ThemeArchive.install(dir, second) {
                    assertArrayEquals(a, dir.resolve(ThemeFormat.hash(a)).readBytes())
                    error("metadata write failed after repairing shared image")
                }
            }
            assertArrayEquals(a, dir.listFiles()!!.single().readBytes())
            ThemeArchive.install(dir, second) {}
            assertEquals(2, dir.list()!!.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun removingThemeKeepsSharedPicturesAndDefersTheLiveWallpaperUntilReconnect() {
        val dir = java.nio.file.Files.createTempDirectory("theme-remove").toFile()
        try {
            val shared = ThemeArchive.withPictures(theme, listOf(a))
            val removed = ThemeArchive.withPictures(theme, listOf(a, b))
            ThemeArchive.install(dir, removed) {}
            val unrelated = dir.resolve("0".repeat(64)).also { it.createNewFile() }
            val shelf = ThemeShelf().withLocal(removed).withLocal(shared).withoutLocal(removed)
            val pending = removed.pack.pictures.map { it.sha256 }.toSet() + "../unsafe"
            val live = SessionTheme()
            live.begin(1, DesktopSelection(removed.pack.style, removed.pack))
            val deferred = ThemeArchive.prune(dir, pending, shelf, null, live.active.pack)
            assertEquals(setOf(ThemeFormat.hash(b)), deferred)
            assertArrayEquals(b, dir.resolve(ThemeFormat.hash(b)).readBytes())
            live.begin(2, DesktopSelection())
            assertTrue(ThemeArchive.prune(dir, deferred, shelf, null, live.active.pack).isEmpty())
            assertFalse(dir.resolve(ThemeFormat.hash(b)).exists())
            assertArrayEquals(a, dir.resolve(ThemeFormat.hash(a)).readBytes())
            assertTrue(unrelated.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun reinstallProtectsRepairedLivePicturesAndSupersedesPendingCleanup() {
        val dir = java.nio.file.Files.createTempDirectory("theme-reinstall").toFile()
        try {
            val active = ThemeArchive.withPictures(theme, listOf(a)).pack
            val candidate = ThemeArchive.withPictures(theme, listOf(a, b))
            val pending = candidate.pack.pictures.map { it.sha256 }.toSet()
            // The live file was missing. An aborted reinstall repairs it, but must
            // roll back the unrelated new picture.
            assertThrows(IllegalStateException::class.java) {
                ThemeArchive.install(dir, candidate, { hash -> active.pictures.any { it.sha256 == hash } }) {
                    error("metadata write failed")
                }
            }
            assertArrayEquals(a, dir.listFiles()!!.single().readBytes())
            ThemeArchive.install(dir, candidate) {}
            val shelf = ThemeShelf().withLocal(candidate)
            // Replay the previous deletion's cleanup after both reinstall and reconnect.
            assertTrue(ThemeArchive.prune(dir, pending, shelf, null, null).isEmpty())
            assertArrayEquals(a, dir.resolve(ThemeFormat.hash(a)).readBytes())
            assertArrayEquals(b, dir.resolve(ThemeFormat.hash(b)).readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun changingWallpaperRetainsOnlyPendingAndLiveConnectionFiles() {
        val dir = java.nio.file.Files.createTempDirectory("desktop-photo").toFile()
        try {
            val names = setOf("wall-1.jpg", "wall-2.jpg", "wall-3.jpg", "other.jpg")
            names.forEach { dir.resolve(it).createNewFile() }
            PersonalWallpaper.clean(dir, "wall-3.jpg", "wall-1.jpg")
            assertEquals(names - "wall-2.jpg", dir.list()!!.toSet())
            PersonalWallpaper.clean(dir, null, "wall-3.jpg")
            assertEquals(setOf("wall-3.jpg", "other.jpg"), dir.list()!!.toSet())
            PersonalWallpaper.clean(dir, null, null)
            assertEquals(setOf("other.jpg"), dir.list()!!.toSet())
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsDamagedDirectoryEvenWhenLocalEntriesDecodeSuccessfully() {
        val copy = ThemeArchive.withPictures(theme, listOf(a, b))
        val bytes = ThemeArchive.encode(copy) { copy.assets.getValue(it.name) }
        val end = bytes.size - 22
        val start = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(end + 16)
        for (offset in listOf(start, start + 16, start + 20, start + 24, start + 42, start + 46,
            end + 4, end + 8, end + 12, end + 16)) {
            val damaged = bytes.clone()
            damaged[offset] = (damaged[offset].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) {
                ThemeArchive.unpack(damaged) { _, _ -> fail("unexpected image decode") }
            }
        }
    }

    @Test fun rejectsUnlistedDataBetweenTheLastEntryAndTheDirectory() {
        val copy = ThemeArchive.withPictures(theme, listOf(a))
        val bytes = ThemeArchive.encode(copy) { copy.assets.getValue(it.name) }
        val order = java.nio.ByteOrder.LITTLE_ENDIAN
        val start = java.nio.ByteBuffer.wrap(bytes).order(order).getInt(bytes.size - 6)
        val gap = ByteArray(40)
        val padded = bytes.copyOfRange(0, start) + gap + bytes.copyOfRange(start, bytes.size)
        java.nio.ByteBuffer.wrap(padded).order(order).putInt(padded.size - 6, start + gap.size)
        assertThrows(IllegalArgumentException::class.java) {
            ThemeArchive.unpack(padded) { _, _ -> fail("unexpected image decode") }
        }
    }

    @Test fun storedEntryCannotClaimExtraBytesAfterItsPayload() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("theme.json").apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = java.util.zip.CRC32().apply { update(data) }.value
            })
            zip.write(data)
            zip.closeEntry()
        }
        val valid = output.toByteArray()
        assertEquals(theme, ThemeArchive.unpack(valid) { _, _ -> fail() })
        val order = java.nio.ByteOrder.LITTLE_ENDIAN
        val start = java.nio.ByteBuffer.wrap(valid).order(order).getInt(valid.size - 6)
        val gap = ByteArray(40)
        val malformed = valid.copyOfRange(0, start) + gap + valid.copyOfRange(start, valid.size)
        java.nio.ByteBuffer.wrap(malformed).order(order).apply {
            putInt(malformed.size - 6, start + gap.size)
            putInt(18, data.size + gap.size)
            putInt(start + gap.size + 20, data.size + gap.size)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThemeArchive.unpack(malformed) { _, _ -> fail() }
        }
    }

    @Test fun rejectsMissingSwappedOversizedCorruptAndUnlistedEntriesBeforeInstallation() {
        val copy = ThemeArchive.withPictures(theme, listOf(a, b))
        val entries = copy.assets + ("theme.json" to copy.json.toByteArray())
        fun reject(bytes: ByteArray) {
            assertThrows(Exception::class.java) { ThemeArchive.unpack(bytes) { _, _ -> } }
        }
        reject(archive(entries - "day.jpg"))
        reject(archive(entries + ("day.jpg" to b)))
        assertThrows(IllegalArgumentException::class.java) {
            ThemeArchive.unpack(archive(entries + ("night.jpg" to a))) { _, _ ->
                fail("both wallpaper digests must be checked before any image decode")
            }
        }
        reject(archive(entries + ("../day.jpg" to a)))
        reject(archive(entries + ("theme.json" to ByteArray(32769))))
        reject(archive(entries + ("day.jpg" to ByteArray(ThemeArchive.MAX_IMAGE + 1))))
        reject(archive(entries).dropLast(1).toByteArray())
        assertThrows(Exception::class.java) {
            ThemeArchive.unpack(archive(entries)) { _, _ -> error("image decode failed") }
        }
    }
}
