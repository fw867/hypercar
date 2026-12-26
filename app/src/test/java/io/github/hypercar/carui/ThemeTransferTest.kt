package io.github.hypercar.carui

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class ThemeTransferTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private val bytes = root.resolve("community/coast.json").readBytes()
    private fun file(bytes: ByteArray) = ThemeTransfer.fromFile(bytes)
    private val local = file(bytes)

    @Test fun allCatalogThemesRoundTripThroughFileLinkAndQr() {
        val catalog = ThemeFormat.catalog(root.resolve("catalog-v2.json").readBytes())
        for (listing in catalog) {
            val name = listing.pack.id + ".json"
            val file = root.resolve("builtin/desktops/$name").takeIf { it.exists() } ?: root.resolve("community/$name")
            val theme = file(file.readBytes())
            val link = ThemeTransfer.link(theme)
            val copy = ThemeTransfer.fromLink(link)
            assertEquals(theme, ThemeTransfer.fromFile(link.toByteArray()))
            assertEquals(theme, copy)
            assertEquals(listing.pack, listing.verify(copy.json.toByteArray()))
            val modules = ThemeTransfer.qr(link)
            if (modules == null) {
                assertTrue(link.length > 2953 && !file.path.contains("builtin"))
                continue
            }
            val side = sqrt(modules.size.toDouble()).toInt()
            val scale = 1024 / side
            val size = side * scale
            val pixels = IntArray(size * size) { modules[(it / size / scale) * side + it % size / scale] }
            assertEquals(name, theme, ThemeTransfer.fromImage(pixels, size, size))
        }
    }

    @Test fun rejectsDamagedAndNonThemeInputs() {
        val link = ThemeTransfer.link(local)
        for (pos in listOf(0, 15, 50, 125, link.lastIndex)) {
            val changed = link.toByteArray()
            changed[pos] = (changed[pos].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { ThemeTransfer.fromFile(changed) }
        }
        assertEquals(local, ThemeTransfer.fromFile(bytes))
        for (invalid in listOf("https://example.net", link.replace("/v1/", "/v2/"),
            link.dropLast(3), link + "!", link + "AA",
            "a".repeat(ThemeTransfer.MAX_LINK + 1))) {
            assertThrows(Exception::class.java) { ThemeTransfer.fromLink(invalid) }
        }
        assertNull(ThemeTransfer.qr("a".repeat(2954)))
        assertThrows(Exception::class.java) { ThemeTransfer.fromImage(IntArray(2500), 50, 50) }
        val raw = local.json
        for (invalid in listOf(raw + "{}", raw.replaceFirst("{", "{\"api\":1,"),
            raw.replaceFirst("{", "{/*comment*/"), "[".repeat(20_000), raw.replace("\"coast\"", "\"../file\""))) {
            assertThrows(Exception::class.java) { file(invalid.toByteArray()) }
        }
        assertThrows(Exception::class.java) { file(bytes + 0xff.toByte()) }
    }

    @Test fun boundsInflatedSizeAndRejectsTrailingStream() {
        fun inflate(data: ByteArray, tail: ByteArray = byteArrayOf()): ByteArray {
            val out = ByteArrayOutputStream()
            DeflaterOutputStream(out).use { it.write(data) }
            return ThemeTransfer.inflate(out.toByteArray() + tail)
        }
        val max = local.json.toByteArray() + ByteArray(ThemeFormat.MAX_PACK - bytes.size) { 32 }
        assertArrayEquals(max, inflate(max))
        assertThrows(Exception::class.java) { inflate(max + ByteArray(100_000) { 32 }) }
        assertThrows(Exception::class.java) { inflate(bytes, byteArrayOf(0)) }
    }

    @Test fun importsCannotOverwriteKnownIdsOrChangeCurrentSelection() {
        val imported = ThemeShelf().acceptImport(local)
        assertSame(imported, imported.acceptImport(local))
        val other = file(local.json.replace("coast", "liquid").toByteArray())
        assertThrows(Exception::class.java) { imported.acceptImport(other) }
        val newer = file(local.json.replace("\"version\": 1", "\"version\": 2").toByteArray())
        assertThrows(Exception::class.java) { imported.acceptImport(newer) }
        val data = newer.json.toByteArray()
        val listing = ThemeListing(newer.pack, data.size, ThemeFormat.hash(data))
        val online = imported.copy(online = listOf(listing))
        val earlier = DesktopSelection(local.pack.style, local.pack)
        val running = SessionTheme()
        running.begin(1, earlier, true)
        val saved = online.acceptImport(newer)
        assertThrows(Exception::class.java) { saved.acceptImport(local) }
        assertTrue(earlier.matches(local.pack))
        assertFalse(earlier.matches(saved.offers().single().pack))
        val selected = DesktopSelection(newer.pack.style, newer.pack)
        running.begin(1, selected, false)
        assertSame(earlier, running.active)
        assertTrue(running.immersive)
        running.begin(2, selected, false)
        assertSame(selected, running.active)
        assertFalse(running.immersive)
    }
}
