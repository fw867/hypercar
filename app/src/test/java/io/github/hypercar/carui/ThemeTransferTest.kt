package io.github.hypercar.carui

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class ThemeTransferTest {
    @Test fun documentReaderRejectsNoProgressAndAllowsShortReads() {
        val stalled = object : java.io.InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int) = if (++reads == 1) 0 else -1
        }
        assertThrows(IllegalArgumentException::class.java) { stalled.readThemeBytes(4) }
        assertEquals(1, stalled.reads)
        val input = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 3))
        }
        assertArrayEquals(bytes, input.readThemeBytes(bytes.size))
    }

    @Test fun objectsAndArraysHaveABoundedNumberOfValuesBeforeSchemaValidation() {
        fun read(count: Int) = readThemeJson(("{\"values\":[" + "0,".repeat(count - 1) + "0]}").toByteArray())
        assertEquals(4094, read(4094).getJSONArray("values").length())
        assertThrows(IllegalArgumentException::class.java) { read(4095) }
    }

    @Test fun eachCatalogPreviewHasItsOwnBudgetWithinTheWholeIndex() {
        fun preview(count: Int) = """{"preview":{"data":[${"0,".repeat(count - 1)}0]}}"""
        fun parse(a: Int, b: Int) = readThemeJson(
            """{"api":1,"themes":[${preview(a)},${preview(b)}]}""".toByteArray(), catalog = true)
        assertEquals(2, parse(4094, 4094).getJSONArray("themes").length())
        assertThrows(IllegalArgumentException::class.java) { parse(4095, 1) }
        assertThrows(IllegalArgumentException::class.java) { parse(1, 4095) }
    }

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
        running.begin(1, earlier)
        val saved = online.acceptImport(newer)
        assertThrows(Exception::class.java) { saved.acceptImport(local) }
        assertTrue(earlier.matches(local.pack))
        assertFalse(earlier.matches(saved.offers().single().pack))
        val selected = DesktopSelection(newer.pack.style, newer.pack)
        running.begin(1, selected)
        assertSame(earlier, running.active)
        running.begin(2, selected)
        assertSame(selected, running.active)
    }
}
