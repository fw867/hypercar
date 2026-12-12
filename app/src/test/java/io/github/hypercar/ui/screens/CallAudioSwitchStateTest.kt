package io.github.hypercar.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioSwitchStateTest {
    @Test fun unavailableServiceDisablesTheRowEvenWithAnOldOptIn() {
        for (saved in listOf(false, true)) {
            val state = CallAudioSwitchState(saved, connected = false, shizukuReady = false)
            assertFalse(state.enabled)
            assertFalse(state.checked)
            assertFalse(state.canChange(readyNow = true))
        }
    }

    @Test fun rechecksAuthorizationAtTapTime() {
        val state = CallAudioSwitchState(saved = false, connected = false, shizukuReady = true)
        assertTrue(state.enabled)
        assertFalse(state.checked)
        assertFalse(state.canChange(readyNow = false))
        assertTrue(state.canChange(readyNow = true))
    }

    @Test fun restoredAuthorizationShowsSavedChoiceButConnectionStillLocksEditing() {
        val state = CallAudioSwitchState(saved = true, connected = true, shizukuReady = true)
        assertTrue(state.checked)
        assertFalse(state.enabled)
        assertFalse(state.canChange(readyNow = true))
    }
}
