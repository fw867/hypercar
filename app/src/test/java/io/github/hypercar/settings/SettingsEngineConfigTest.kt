package io.github.hypercar.settings

import android.content.SharedPreferences
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SettingsEngineConfigTest {
    @Test fun independentNavigationDefaultsOnAndCanBeDisabledForBothSources() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        var enabled: Boolean? = null
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getBoolean" -> if (args[0] == "independent_navigation_audio") enabled ?: args[1] else args[1]
                    "getInt", "getString", "getStringSet" -> args[1]
                    else -> error("Unexpected preference call: ${method.name}")
                }
            })
            fun config(gateway: Boolean) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = HeadUnitProfiles.BMW_ID85, carWithSource = gateway,
            )).getBoolean("independent_navigation_audio")

            for (gateway in listOf(false, true)) {
                enabled = null
                assertTrue(config(gateway))
                enabled = false
                assertFalse(config(gateway))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun emitsBmwCallAudioOnlyForEnabledSelfRenderedId85() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        try {
            val defaults = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getBoolean", "getInt", "getString", "getStringSet" -> args[1]
                    else -> error("Unexpected preference call: ${method.name}")
                }
            }
            prefs.set(SettingsStore, defaults)

            fun config(profile: HeadUnitProfile, enabled: Boolean = true, gateway: Boolean = false,
                       system: Boolean = false) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = profile, carWithSource = gateway, systemCarLifeSource = system,
                bmwSelfCallAudio = enabled,
            )).optBoolean("bmw_id85_self_call_audio")

            assertTrue(config(HeadUnitProfiles.BMW_ID85))
            assertFalse(config(HeadUnitProfiles.BMW_ID85, enabled = false))
            assertFalse(config(HeadUnitProfiles.BMW_ID85, gateway = true))
            assertFalse(config(HeadUnitProfiles.BMW_ID85, gateway = true, system = true))
            assertFalse(config(HeadUnitProfiles.BMW_ID9))
        } finally {
            prefs.set(SettingsStore, original)
        }
    }
}
