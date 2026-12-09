package io.github.hypercar.ui.screens

import android.provider.Settings
import io.github.hypercar.R
import io.github.hypercar.session.StartupReadiness
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioSettingsEntriesTest {
    @Test fun onlyDisabledRadiosLinkToTheirOwnSettings() {
        val enabled = StartupReadiness(source = "car_ui")
        val bluetooth = R.string.phone_open_bluetooth_settings to Settings.ACTION_BLUETOOTH_SETTINGS
        val wifi = R.string.phone_open_wifi_settings to Settings.ACTION_WIFI_SETTINGS

        assertEquals(emptyList<Pair<Int, String>>(), enabled.radioSettingsEntries())
        assertEquals(listOf(bluetooth), enabled.copy(bluetoothEnabled = false).radioSettingsEntries())
        assertEquals(listOf(wifi), enabled.copy(wifiEnabled = false).radioSettingsEntries())
        assertEquals(listOf(bluetooth, wifi),
            enabled.copy(bluetoothEnabled = false, wifiEnabled = false).radioSettingsEntries())
    }
}
