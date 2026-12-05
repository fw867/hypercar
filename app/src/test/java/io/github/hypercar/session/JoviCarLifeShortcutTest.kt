package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class JoviCarLifeShortcutTest {
    @Test fun prefersTheDedicatedWirelessPageWhenItCanOpen() {
        val page = JoviCarLifeShortcut.openFirst {
            assertEquals("com.vivo.carlauncher", it.packageName)
            assertEquals("vivo.carlauncher.intent.action.CARLIFE_WLAN", it.action)
            assertNull(it.activityName)
            true
        }
        assertEquals(JoviCarLifeShortcut.Page.Wireless, page)
    }

    @Test fun missingOrRejectedWirelessEntriesFallBackToThePackageScopedSettingsLink() {
        val attempted = mutableListOf<String>()
        val page = JoviCarLifeShortcut.openFirst {
            attempted += it.action
            it.packageName == "com.vivo.car.networking" && it.uri != null
        }
        assertEquals(JoviCarLifeShortcut.Page.Settings, page)
        assertEquals(listOf("vivo.carlauncher.intent.action.CARLIFE_WLAN",
            "vivo.carlauncher.intent.action.CARLIFE_WLAN", "android.intent.action.VIEW",
            "android.intent.action.VIEW"), attempted)
        assertNull(JoviCarLifeShortcut.openFirst { false })
    }
}
