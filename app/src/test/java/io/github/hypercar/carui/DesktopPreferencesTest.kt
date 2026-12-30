package io.github.hypercar.carui

import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class DesktopPreferencesTest {
    private val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
    private fun bundled(id: String) = root.resolve("v3/builtin/desktops/$id.json").readBytes()
    private fun reopen(p: SharedPreferences) = DesktopPreferences.load(p) { error("unexpected migration") }

    @Test fun recoverOnlyCommittedRemovalAndKeepTheCurrentSessionUntilReconnect() {
        val json = root.resolve("v3/community/coast.json").readText()
        val values = mutableMapOf<String, Any>("active_theme_v1" to json, "desktop_photo" to "photo.jpg",
            "home_music_ratio" to .42f)
        val p = preferences(values)
        val initial = reopen(p)
        val live = SessionTheme().apply { begin(1, initial) }
        val token = DesktopPreferences.prepareRemoval(p, "coast")
        val interrupted = values.toMutableMap()
        // Death before committing the library change must leave the selection intact.
        assertEquals(initial, DesktopPreferences.load(preferences(values.toMutableMap()), { null }) { error("migration") })
        // Death after committing the library change must agree with the normal completion path.
        assertTrue(DesktopPreferences.finishRemoval(p, "coast", token))
        val restarted = preferences(interrupted)
        val recovered = DesktopPreferences.load(restarted, { token }) { error("migration") }
        assertEquals(DesktopSelection(photo = "photo.jpg"), recovered)
        assertEquals(reopen(p), recovered)
        assertEquals(.42f, DesktopPreferences.ratio(restarted))
        assertEquals(values, interrupted)
        assertEquals(recovered, DesktopPreferences.load(restarted, { error("journal already cleared") }) { error("migration") })
        live.begin(1, recovered)
        assertSame(initial, live.active)
        live.begin(2, recovered)
        assertEquals(recovered, live.active)
    }

    @Test fun staleRemovalCannotClearAReinstallOrAnotherSelection() {
        val json = root.resolve("v3/community/coast.json").readText()
        val p = preferences(mutableMapOf("active_theme_v1" to json))
        val original = reopen(p)
        val old = DesktopPreferences.prepareRemoval(p, "coast")
        assertTrue(DesktopPreferences.finishRemoval(p, "coast", old))
        DesktopPreferences.save(p, original.style, json)
        val newer = DesktopPreferences.prepareRemoval(p, "coast")
        assertNotEquals(old, newer)
        assertFalse(DesktopPreferences.finishRemoval(p, "coast", old))
        assertEquals(original, DesktopPreferences.load(p, { old }) { error("migration") })
        val current = DesktopPreferences.prepareRemoval(p, "coast")
        DesktopPreferences.save(p, DesktopStyle.LIQUID, bundled("classic_split").decodeToString())
        val restored = DesktopPreferences.load(p, { current }) { error("migration") }
        assertEquals("classic_split", restored.pack?.id)
        assertEquals(restored, reopen(p))
    }

    @Test fun staleCompletionCannotConsumeTheMarkerForASecondCommittedRemoval() {
        val json = root.resolve("v3/community/coast.json").readText()
        val saved = mutableMapOf<String, Any>("active_theme_v1" to json)
        val p = preferences(saved)
        val first = DesktopPreferences.prepareRemoval(p, "coast")
        assertTrue(DesktopPreferences.finishRemoval(p, "coast", first))
        DesktopPreferences.save(p, DesktopStyle.LIQUID, json)
        val second = DesktopPreferences.prepareRemoval(p, "coast")
        val before = saved.toMap()
        assertFalse(DesktopPreferences.finishRemoval(p, "coast", first))
        assertEquals(before, saved)
        assertNull(DesktopPreferences.load(preferences(saved.toMutableMap()), { second }) { error("migration") }.pack)
    }

    @Test fun explicitClassicOrOlderDividerMigratesOnceAndLeavesOtherKeysAlone() {
        for (switch in listOf(false, null)) {
            val saved = mutableMapOf<String, Any>("desktop_photo" to "photo.jpg", "default_map" to "amap",
                "home_music_ratio" to .4123f, "wallpaper" to "day")
            val original = saved.toMap()
            if (switch != null) saved["immersive_desktop"] = switch
            val p = preferences(saved)
            val first = DesktopPreferences.load(p) { bundled("classic_split") }
            assertEquals("classic_split", first.pack?.id)
            assertEquals("photo.jpg", first.photo)
            assertFalse(saved.containsKey("immersive_desktop"))
            assertEquals(first, reopen(p))
            assertEquals(.4123f, DesktopPreferences.ratio(p))
            assertEquals(original, saved - setOf("desktop_style", "active_theme_v1"))
            DesktopPreferences.save(p, DesktopStyle.LIQUID, null)
            assertNull(reopen(p).pack)
            assertEquals(.4123f, DesktopPreferences.ratio(p))
        }
    }

    @Test fun newInstallOrExplicitImmersiveWithAnOldRatioNeverBecomesSplitOnRestart() {
        for (ratio in listOf(null, Float.NaN, -1f, 0f, 1f, .39f)) {
            val saved = mutableMapOf<String, Any>()
            if (ratio != null) saved["home_music_ratio"] = ratio
            if (ratio == .39f) saved["immersive_desktop"] = true
            val p = preferences(saved)
            repeat(2) { assertEquals(DesktopSelection(), reopen(p)) }
            if (ratio == null) assertTrue(saved.isEmpty()) else assertEquals(ratio, saved["home_music_ratio"])
        }
    }

    @Test fun keepStyleAndThemeBytesEvenForNoWidgetsPersonalWallpaperOrUnknownFormat() {
        val photo = ThemeArchive.withPictures(InstalledTheme.bundled(bundled("crystal")), listOf(byteArrayOf(1, 2, 3)))
        val themes = listOf("liquid", "crystal", "minimal", "aurora", "classic_split").map { bundled(it).decodeToString() }
        for (json in themes + photo.json + """{"api":999}""") {
            val saved = mutableMapOf<String, Any>("immersive_desktop" to false, "active_theme_v1" to json,
                "home_music_ratio" to .36f)
            val p = preferences(saved)
            repeat(2) {
                val expected = runCatching { ThemeFormat.parse(json.toByteArray()) }.getOrNull()
                assertEquals(expected, reopen(p).pack)
                assertEquals(json, saved["active_theme_v1"])
                assertEquals(.36f, saved["home_music_ratio"])
            }
        }
        for (style in DesktopStyle.entries) {
            val p = preferences(mutableMapOf("immersive_desktop" to false, "desktop_style" to style.id))
            assertEquals(DesktopSelection(style), reopen(p))
        }
    }

    @Test fun independentReceiversKeepSplitWithoutSwitchingTheCarPlayTheme() {
        val p = preferences(mutableMapOf())
        val initial = reopen(p)
        assertTrue(initial.pack.usesSplitLayout(independent = true))
        assertFalse(initial.pack.usesSplitLayout(independent = false))
        DesktopPreferences.saveRatio(p, .37f)
        assertEquals(initial, reopen(p))
        assertEquals(.37f, DesktopPreferences.ratio(p))
        val custom = InstalledTheme.bundled(bundled("aurora"))
        DesktopPreferences.save(p, custom.pack.style, custom.json)
        for (independent in listOf(true, false)) {
            assertFalse(reopen(p).pack.usesSplitLayout(independent))
            assertTrue(ThemeFormat.parse(bundled("classic_split")).usesSplitLayout(independent))
        }
        DesktopPreferences.saveRatio(p, null)
        assertNull(DesktopPreferences.ratio(p))
        assertEquals(custom.pack, reopen(p).pack)
    }

    @Test fun failedAssetCanRetryButCannotOverrideALaterSelectionOrReset() {
        for (choice in listOf("retry", "crystal", "reset")) {
            val saved = mutableMapOf<String, Any>("immersive_desktop" to false)
            val p = preferences(saved)
            assertThrows(IllegalArgumentException::class.java) { DesktopPreferences.load(p) { bundled("aurora") } }
            assertEquals(mapOf("immersive_desktop" to false), saved)
            when (choice) {
                "retry" -> assertTrue(DesktopPreferences.load(p) { bundled("classic_split") }.pack!!.classicSplit)
                "crystal" -> {
                    DesktopPreferences.save(p, DesktopStyle.CRYSTAL, bundled("crystal").decodeToString())
                    assertEquals("crystal", reopen(p).pack?.id)
                }
                else -> {
                    DesktopPreferences.save(p, DesktopStyle.LIQUID, null)
                    assertEquals(DesktopSelection(), reopen(p))
                }
            }
            assertFalse(saved.containsKey("immersive_desktop"))
        }
    }

    @Test fun oldThirdPartySelectionFallsBackOnceAndPreservesUserSettings() {
        val legacy = listOf(root.resolve("community/coast.json").readText(),
            org.json.JSONObject(root.resolve("builtin/desktops/lagoon.json").readText())
                .put("id", "custom_lagoon").toString())
        for (json in legacy) {
            val saved = mutableMapOf<String, Any>("active_theme_v1" to json, "desktop_photo" to "photo.jpg",
                "home_music_ratio" to .42f, "default_map" to "amap")
            val p = preferences(saved)
            val original = DesktopSelection(pack = ThemeFormat.parse(json.toByteArray()))
            val session = SessionTheme().apply { begin(1, original) }
            val next = DesktopPreferences.load(p, readBuiltin = ::bundled)
            assertEquals("classic_split", next.pack?.id)
            assertEquals(3, next.pack?.api)
            assertEquals(.42f, DesktopPreferences.ratio(p))
            assertEquals("photo.jpg", next.photo)
            assertEquals("amap", saved["default_map"])
            assertEquals(next, reopen(p))
            assertTrue(DesktopPreferences.takeFallbackNotice(p))
            assertFalse(DesktopPreferences.takeFallbackNotice(p))
            session.begin(1, next)
            assertSame(original, session.active)
            session.begin(2, next)
            assertEquals(next, session.active)
        }
    }

    @Test fun upgradeEveryBuiltInInPlaceAndDoNotDowngradeIfTheAssetIsUnavailable() {
        for (id in bundledIds) {
            val json = root.resolve("builtin/desktops/$id.json").readText()
            val saved = mutableMapOf<String, Any>("active_theme_v1" to json)
            val p = preferences(saved)
            assertThrows(IllegalStateException::class.java) { DesktopPreferences.load(p) { error("missing") } }
            assertEquals(json, saved["active_theme_v1"])
            val fresh = DesktopPreferences.load(p, readBuiltin = ::bundled)
            assertEquals(ThemeFormat.parse(bundled(id)), fresh.pack)
            assertEquals(3, fresh.pack?.api)
            assertEquals(fresh, reopen(p))
            assertFalse(DesktopPreferences.takeFallbackNotice(p))
        }
    }

    @Test fun retiredFieldsDoNotLoseTheBuiltInIdOrResurrectADeletedSelection() {
        val builtIn = """{"id":"gt_vertical","api":1,"retiredField":true}"""
        val p = preferences(mutableMapOf("active_theme_v1" to builtIn))
        assertEquals("gt_vertical", DesktopPreferences.load(p, readBuiltin = ::bundled).pack?.id)
        assertFalse(DesktopPreferences.takeFallbackNotice(p))

        val obsolete = """{"id":"my_theme","api":2,"retiredField":true}"""
        val pending = preferences(mutableMapOf("active_theme_v1" to obsolete))
        val token = DesktopPreferences.prepareRemoval(pending, "my_theme")
        assertNull(DesktopPreferences.load(pending, { token }) { error("deleted") }.pack)
        assertFalse(DesktopPreferences.takeFallbackNotice(pending))

        val keep = preferences(mutableMapOf("active_theme_v1" to obsolete))
        assertEquals("classic_split", DesktopPreferences.load(keep, readBuiltin = ::bundled).pack?.id)
        DesktopPreferences.save(keep, DesktopStyle.LIQUID, bundled("gt").decodeToString())
        assertFalse(DesktopPreferences.takeFallbackNotice(keep))
        assertEquals("gt", reopen(keep).pack?.id)
    }

    @Test fun futureFormatWithValidIdDoesNotTriggerLegacyMigrationOrNotice() {
        for (id in listOf("lagoon", "future_personal")) {
            val raw = "  " + org.json.JSONObject(bundled("lagoon").decodeToString())
                .put("api", 4).put("id", id).put("futureOption", true).toString() + "\n"
            val saved = mutableMapOf<String, Any>("active_theme_v1" to raw, "home_music_ratio" to .39f)
            val p = preferences(saved)
            repeat(2) {
                assertNull(reopen(p).pack)
                assertEquals(raw, saved["active_theme_v1"])
                assertEquals(.39f, DesktopPreferences.ratio(p))
                assertFalse(DesktopPreferences.takeFallbackNotice(p))
            }
        }
    }

    @Test fun savedApiThreeSnapshotHasPriorityOverBundledOrCatalogUpdates() {
        val snapshot = org.json.JSONObject(bundled("lagoon").decodeToString())
            .put("version", 9).put("name", "My selection").toString()
        val saved = mutableMapOf<String, Any>("active_theme_v1" to snapshot, "immersive_desktop" to false)
        val p = preferences(saved)
        assertEquals(9, reopen(p).pack?.version)
        assertEquals(snapshot, saved["active_theme_v1"])
        assertFalse(DesktopPreferences.takeFallbackNotice(p))
    }

    private fun preferences(values: MutableMap<String, Any>): SharedPreferences {
        fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any?>()
            return proxy(SharedPreferences.Editor::class.java) { self, name, args ->
                when (name) {
                    "remove", "putString", "putFloat" -> self.also { pending[args[0] as String] = args.getOrNull(1) }
                    "apply", "commit" -> {
                        pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                        if (name == "commit") true else null
                    }
                    else -> error(name)
                }
            }
        }
        return proxy(SharedPreferences::class.java) { _, name, args ->
            when (name) {
                "contains" -> values.containsKey(args[0] as String)
                "getString", "getBoolean", "getFloat" -> values[args[0] as String] ?: args[1]
                "edit" -> editor()
                else -> error(name)
            }
        }
    }

    private fun <T : Any> proxy(type: Class<T>, call: (Any, String, Array<out Any?>) -> Any?): T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            call(self, method.name, args.orEmpty())
        }))
}
