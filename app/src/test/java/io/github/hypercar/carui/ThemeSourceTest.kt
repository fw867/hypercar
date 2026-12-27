package io.github.hypercar.carui

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeSourceTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private val bytes = root.resolve("community/coast.json").readBytes()
    private val imported = ThemeTransfer.fromFile(bytes)
    private val listing = ThemeListing(imported.pack, bytes.size, ThemeFormat.hash(bytes))

    @Test fun onlyAnInstalledCopyCanBeRemovedAndTheCatalogRemainsDownloadable() {
        for (theme in listOf(imported, InstalledTheme.downloaded(listing, bytes),
            InstalledTheme.restore(imported.pack.id, imported.json, null))) {
            val local = ThemeShelf(online = listOf(listing)).withLocal(theme)
            assertSame(theme, local.offers().single().removable)
            val removed = local.withoutLocal(theme)
            assertTrue(removed.installed.isEmpty())
            assertNull(removed.offers().single().removable)
            assertSame(listing, removed.update(theme.pack.id))
            assertThrows(IllegalArgumentException::class.java) { removed.withoutLocal(theme) }
            val reinstalled = removed.withLocal(theme.copy())
            assertNotEquals("reinstall must refresh collected actions even with identical files", local, reinstalled)
            assertThrows(IllegalArgumentException::class.java) { reinstalled.withoutLocal(theme) }
            assertTrue(reinstalled.withoutLocal(reinstalled.offers().single().removable!!).installed.isEmpty())
            assertTrue(local.copy(online = emptyList()).withoutLocal(theme).offers().isEmpty())
        }
    }

    @Test fun bundledThemesCannotBeDeletedEvenWithAnUpdateOrOldSourceRecord() {
        for (file in root.resolve("builtin/desktops").listFiles()!!.filter { it.extension == "json" }) {
            val builtIn = InstalledTheme.bundled(file.readBytes())
            val newer = JSONObject(builtIn.json).put("version", builtIn.pack.version + 1).toString()
            for (theme in listOf(builtIn, ThemeTransfer.fromFile(file.readBytes()),
                InstalledTheme.restore(builtIn.pack.id, newer, null))) {
                val local = ThemeShelf().withLocal(theme)
                assertNull(local.offers().single().removable)
                assertThrows(IllegalArgumentException::class.java) { local.withoutLocal(theme) }
            }
        }
    }

    @Test fun updatePreviewIsNotAnInstalledCopyAndStaleConfirmationCannotDeleteTheUpgrade() {
        val newer = ThemeTransfer.fromFile(JSONObject(imported.json).put("version", 2).toString().toByteArray())
        val local = ThemeShelf(online = listOf(listing.copy(pack = newer.pack))).withLocal(imported)
        val offer = local.offers().single()
        assertNull(offer.removable)
        assertSame(imported, offer.copy(previewInstalled = true).removable)
        assertThrows(IllegalArgumentException::class.java) { local.withLocal(newer).withoutLocal(imported) }
    }

    @Test fun apkCatchingUpPreservesOnlyTheExactRecordedCopy() {
        val raw = root.resolve("builtin/desktops/liquid.json").readBytes()
        val builtIn = InstalledTheme.bundled(raw)
        val shelf = ThemeShelf().withLocal(builtIn)
        val offer = ThemeListing(builtIn.pack, raw.size, ThemeFormat.hash(raw))
        for (saved in listOf(InstalledTheme.downloaded(offer, raw), ThemeTransfer.fromFile(raw))) {
            val restored = InstalledTheme.restore(saved.pack.id, saved.json, saved.sourceRecord())
            val merged = shelf.restoreSaved(restored)
            assertEquals(saved.source, merged.offers().single().source)
            assertEquals(saved.source, merged.sourceOf(saved.pack))
            assertSame(shelf, shelf.acceptImport(ThemeTransfer.fromFile(raw)))
        }
        val unknown = InstalledTheme.restore(builtIn.pack.id, builtIn.json, null)
        assertSame(shelf, shelf.restoreSaved(unknown))
        val other = ThemeTransfer.fromFile(JSONObject(builtIn.json).put("name", "different").toString().toByteArray())
        assertSame(shelf, shelf.restoreSaved(other))
        assertEquals(ThemeSource.UNKNOWN, shelf.sourceOf(other.pack))
        val update = InstalledTheme.bundled(JSONObject(builtIn.json).put("version", 2).toString().toByteArray())
        val newer = ThemeShelf().withLocal(update).restoreSaved(ThemeTransfer.fromFile(raw))
        assertEquals(ThemeSource.BUNDLED, newer.sourceOf(update.pack))
        assertEquals(ThemeSource.UNKNOWN, newer.sourceOf(builtIn.pack))
        assertSame(update, newer.installed[builtIn.pack.id])
    }

    @Test fun authoredFieldsCannotInjectLinesOrReorderSurroundingMetadata() {
        for (field in listOf("author", "name", "description")) {
            for (control in "\u2028\u2029\u202e\u2066\u2067\u2068\u2069") {
                val data = JSONObject(imported.json).put(field, "abc" + control + "def").toString()
                assertThrows(IllegalArgumentException::class.java) { ThemeTransfer.fromFile(data.toByteArray()) }
            }
        }
        val rtl = JSONObject(imported.json).put("author", "مصمم")
        assertEquals("مصمم", ThemeTransfer.fromFile(rtl.toString().toByteArray()).pack.author)
    }

    @Test fun sourcesSurviveReloadOnlyForTheRecordedBytes() {
        val downloaded = InstalledTheme.downloaded(listing, bytes)
        assertEquals(ThemeSource.STORE, downloaded.source)
        assertEquals(ThemeSource.IMPORTED, imported.source)
        for (theme in listOf(imported, downloaded)) {
            val record = theme.sourceRecord()
            assertEquals(theme, InstalledTheme.restore(theme.pack.id, theme.json, record))
            val changed = InstalledTheme.restore(theme.pack.id, theme.json + " ", record)
            assertEquals(ThemeSource.UNKNOWN, changed.source)
        }
        for (record in listOf(null, "", "store", "bundled:${listing.digest}")) {
            val legacy = InstalledTheme.restore(imported.pack.id, imported.json, record)
            val offer = ThemeShelf(online = listOf(listing)).withLocal(legacy).offers().single()
            assertEquals(ThemeSource.UNKNOWN, offer.source)
            assertEquals(imported.pack, offer.pack)
        }
        assertThrows(Exception::class.java) { InstalledTheme.restore("other", imported.json, null) }
    }

    @Test fun originDoesNotTravelWithSharedContentOrComeFromAuthorFields() {
        val bundled = InstalledTheme.bundled(root.resolve("builtin/desktops/liquid.json").readBytes())
        assertEquals(ThemeSource.BUNDLED, ThemeOffer(bundled, null).source)
        for (theme in listOf(bundled, InstalledTheme.downloaded(listing, bytes))) {
            val preview = ThemeTransfer.fromLink(ThemeTransfer.link(theme))
            assertEquals(theme.json, preview.json)
            assertEquals(ThemeSource.IMPORTED, ThemeOffer(preview, null).source)
            val shelf = ThemeShelf().withLocal(theme)
            assertSame(shelf, shelf.acceptImport(preview))
        }
        val claiming = JSONObject(imported.json).put("author", "HyperCar").put("name", "Built-in")
        assertEquals(ThemeSource.IMPORTED, ThemeTransfer.fromFile(claiming.toString().toByteArray()).source)
        for (key in listOf("source", "origin")) {
            val forged = JSONObject(imported.json).put(key, "store")
            assertThrows(Exception::class.java) { ThemeTransfer.fromFile(forged.toString().toByteArray()) }
        }
    }

    @Test fun restoredShareResolvesOnlyAfterLoadingTheExactInstalledFile() {
        val bundled = InstalledTheme.bundled(root.resolve("builtin/desktops/liquid.json").readBytes())
        for (saved in listOf(bundled, InstalledTheme.downloaded(listing, bytes), imported)) {
            val snapshot = InstalledTheme.restore(saved.pack.id, saved.json, null)
            val loading = ThemeShelf(online = listOf(listing))
            assertEquals(ThemeSource.UNKNOWN, loading.sourceOf(snapshot))
            val loaded = loading.withLocal(saved)
            assertEquals(saved.source, loaded.sourceOf(snapshot))
            val differentBytes = InstalledTheme.restore(saved.pack.id, saved.json + " ", null)
            assertEquals(snapshot.pack, differentBytes.pack)
            assertEquals(ThemeSource.UNKNOWN, loaded.sourceOf(differentBytes))
            val newer = JSONObject(saved.json).put("version", saved.pack.version + 1).toString().toByteArray()
            assertEquals(ThemeSource.UNKNOWN, loaded.withLocal(ThemeTransfer.fromFile(newer)).sourceOf(snapshot))
            assertEquals(saved.json, snapshot.json)
        }
    }

    @Test fun previewTracksTheShownVersionAndCatalogRefreshNeverRelabelsAnImport() {
        val online = ThemeShelf(online = listOf(listing))
        assertEquals(ThemeSource.STORE, online.offers().single().source)
        val local = online.acceptImport(imported)
        assertEquals(ThemeSource.IMPORTED, local.offers().single().source)
        val update = listing.copy(pack = imported.pack.copy(version = imported.pack.version + 1))
        val offer = local.copy(online = listOf(update)).offers().single()
        assertEquals(ThemeSource.STORE, offer.source)
        assertEquals(ThemeSource.IMPORTED, offer.copy(previewInstalled = true).source)
        assertEquals(ThemeSource.IMPORTED, local.copy(online = emptyList()).offers().single().source)
    }

    @Test fun theSameUpdateHasDifferentSourcesWhenDownloadedAndWhenImported() {
        val bundled = InstalledTheme.bundled(root.resolve("builtin/desktops/liquid.json").readBytes())
        val data = JSONObject(bundled.json).put("version", bundled.pack.version + 1).toString().toByteArray()
        val update = ThemeListing(ThemeFormat.parse(data), data.size, ThemeFormat.hash(data))
        val base = ThemeShelf(online = listOf(update)).withLocal(bundled)
        val downloaded = base.withLocal(InstalledTheme.downloaded(update, data))
        val shared = base.acceptImport(ThemeTransfer.fromFile(data))
        assertEquals(ThemeSource.STORE, downloaded.offers().single().source)
        assertEquals(ThemeSource.IMPORTED, shared.offers().single().source)
        assertEquals(ThemeSource.BUNDLED, base.offers().single().copy(previewInstalled = true).source)
    }
}
