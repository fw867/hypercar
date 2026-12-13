package io.github.hypercar.ui.screens

import io.github.hypercar.R
import io.github.hypercar.shizuku.ShizukuState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioSwitchStateTest {
    @Test fun instrumentMapExplainsWhyTheSwitchIsDisabledForBothSources() {
        for (system in listOf(false, true)) {
            fun hint(state: ShizukuState, connected: Boolean = false) = instrumentMapHint(system, connected, state)
            assertEquals(R.string.phone_instrument_map_install_shizuku, hint(ShizukuState.NotInstalled))
            assertEquals(R.string.phone_instrument_map_start_shizuku, hint(ShizukuState.NotRunning))
            assertEquals(R.string.phone_instrument_map_authorize_shizuku, hint(ShizukuState.NotGranted))
            assertEquals(R.string.phone_instrument_map_disconnect, hint(ShizukuState.Ready, true))
            assertEquals(if (system) R.string.phone_system_instrument_map_hint else R.string.phone_instrument_map_hint,
                hint(ShizukuState.Ready))
        }
    }

    @Test fun unavailableServiceDisablesTheRowEvenWithAnOldOptIn() {
        for (saved in listOf(false, true)) {
            val state = ShizukuSwitchState(saved, connected = false, shizukuReady = false)
            assertFalse(state.enabled)
            assertFalse(state.checked)
            assertFalse(state.canChange(readyNow = true))
        }
    }

    @Test fun rechecksAuthorizationAtTapTime() {
        val state = ShizukuSwitchState(saved = false, connected = false, shizukuReady = true)
        assertTrue(state.enabled)
        assertFalse(state.checked)
        assertFalse(state.canChange(readyNow = false))
        assertFalse(state.canChange(readyNow = true, connectedNow = true))
        assertFalse(state.canChange(readyNow = true, sameSource = false))
        assertTrue(state.canChange(readyNow = true))
    }

    @Test fun restoredAuthorizationShowsSavedChoiceButConnectionStillLocksEditing() {
        val state = ShizukuSwitchState(saved = true, connected = true, shizukuReady = true)
        assertTrue(state.checked)
        assertFalse(state.enabled)
        assertFalse(state.canChange(readyNow = true))
    }
}
