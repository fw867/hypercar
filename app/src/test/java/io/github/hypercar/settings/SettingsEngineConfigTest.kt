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
    @Test fun corsairAudioIsOptInAndDoesNotChangeTheGenericProtocolOrOtherProfiles() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, args -> args[1] })
            fun config(profile: HeadUnitProfile) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity", headUnitProfile = profile,
                carWithSource = true, systemCarLifeSource = false,
            ))
            val originalProfile = HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND
            assertFalse(SettingsStore.corsairA2dp)
            assertTrue(originalProfile.dropProfilesBeforeIap2)
            assertTrue(config(originalProfile).getString("corsair_audio") == "airplay")
            val bt = originalProfile.withCorsairAudio(true).connectionPolicy()
            assertFalse(bt.matchesCoordinatorProfile(originalProfile))
            assertFalse(bt.dropProfilesBeforeIap2)
            assertTrue(bt.keepCallAudioProfile && bt.dialOnCarBluetoothLink && !bt.allowOutboundIap2)
            val local = config(bt)
            assertTrue(local.getString("head_unit_profile") == "generic")
            assertTrue(local.getString("corsair_audio") == "a2dp")
            assertTrue(local.getBoolean("skip_bluetooth_handoff"))
            assertTrue(local.getBoolean("enable_audio") && local.getBoolean("carwith_microphone"))
            assertFalse(local.getBoolean("independent_navigation_audio"))
            for (other in listOf(HeadUnitProfiles.GENERIC, HeadUnitProfiles.LINCOLN,
                HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.AUDI_MHI2Q, HeadUnitProfiles.MOTORCYCLE)) {
                assertTrue(other.withCorsairAudio(true) === other)
                assertFalse(config(other).has("corsair_audio"))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun id9RecordFirstNeedsBluetoothEvidenceAndRetainsId9Capabilities() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, args -> args[1] })
            fun config(profile: HeadUnitProfile, confirmed: Boolean) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity", headUnitProfile = profile,
                carWithSource = true, systemCarLifeSource = true, receiverModel = "IDC23-U12-BMW-26-11",
                id9U12Confirmed = confirmed,
            ))
            val matched = config(HeadUnitProfiles.BMW_ID9, true)
            assertTrue(matched.getBoolean("id9_screen_bootstrap"))
            assertTrue(matched.getBoolean("bmw_box_bootstrap"))
            assertTrue(matched.getBoolean("skip_bluetooth_handoff"))
            assertTrue(matched.getString("receiver_model") == "IDC23-U12-BMW-26-11")
            val cached = config(HeadUnitProfiles.BMW_ID9, false)
            assertFalse(cached.has("receiver_model"))
            assertFalse(cached.getBoolean("bmw_box_bootstrap"))
            assertFalse(cached.getBoolean("skip_bluetooth_handoff"))
            for (profile in listOf(HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.GENERIC)) {
                assertTrue(config(profile, true).similar(config(profile, false)))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun manualConnectionIsNeverInheritedByTheNextAutomaticConnection() {
        val prefs = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = prefs.get(SettingsStore)
        try {
            prefs.set(SettingsStore, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, args -> args[1] })
            fun config(manual: Boolean) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity", headUnitProfile = HeadUnitProfiles.GENERIC,
                carWithSource = true, systemCarLifeSource = false, manualConnection = manual,
            )).optBoolean("manual_connection")
            assertTrue(config(true))
            assertFalse(config(false))
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun independentNavigationDefaultsOffAndRespectsSavedChoicesForEverySource() {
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
            fun json(gateway: Boolean, system: Boolean, xiaomi: Boolean = false) = JSONObject(SettingsStore.engineConfigJson(
                "127.0.0.1", 7000, "11:22:33:44:55:66", "/identity",
                headUnitProfile = HeadUnitProfiles.BMW_ID85, carWithSource = gateway, systemCarLifeSource = system,
                xiaomiCarWith = xiaomi,
            ))
            fun config(gateway: Boolean, system: Boolean) = json(gateway, system).getBoolean("independent_navigation_audio")
            assertTrue(json(true, false, true).getBoolean("xiaomi_carwith"))
            assertFalse(json(true, false).has("xiaomi_carwith"))
            assertFalse(json(true, true, true).has("xiaomi_carwith"))
            assertFalse(json(false, false, true).has("xiaomi_carwith"))

            for ((gateway, system) in listOf(false to false, true to false, true to true)) {
                enabled = null
                assertFalse(config(gateway, system))
                enabled = true
                assertTrue(config(gateway, system))
                enabled = false
                assertFalse(config(gateway, system))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }

    @Test fun emitsCallAudioForEnabledSelfRenderedProjectionOnEveryProfile() {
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
                selfCallAudio = enabled,
            )).optBoolean("self_call_audio")

            for (profile in HeadUnitProfiles.builtin + HeadUnitProfiles.GENERIC.copy(id = "remote_test")) {
                assertTrue(profile.id, config(profile))
                assertFalse(profile.id, config(profile, enabled = false))
                assertFalse(profile.id, config(profile, gateway = true))
                assertFalse(profile.id, config(profile, gateway = true, system = true))
            }
        } finally {
            prefs.set(SettingsStore, original)
        }
    }
}
