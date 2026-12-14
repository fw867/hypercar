package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test
import io.github.hypercar.session.AutomaticConnectionPolicy.IdleAction.*

class AutomaticConnectionPolicyTest {
    @Test fun notificationPauseSurvivesRestartWithoutAnAlarmAndCannotOverrideLaterChanges() {
        val policy = AutomaticConnectionPolicy
        val manual = policy.standby(true, false)
        val listening = policy.standby(false, false)
        val timed = policy.standby(false, true)
        assertNull(AutomaticConnectionPause.decode(AutomaticConnectionPause.UNTIL_RESUMED))
        assertEquals(AutomaticConnectionPolicy.Standby.MANUAL_PAUSE, manual)
        assertEquals(AutomaticConnectionPolicy.Standby.COOLDOWN, timed)
        assertEquals(AutomaticConnectionPolicy.Standby.LISTENING, listening)
        for (shown in listOf(manual, listening, timed)) {
            for (current in listOf(manual, listening, timed)) {
                assertEquals(shown == current, policy.acceptsStandbyAction(true, false, shown, current))
                assertFalse(policy.acceptsStandbyAction(false, false, shown, current))
                assertFalse(policy.acceptsStandbyAction(true, true, shown, current))
            }
        }
    }

    @Test fun pauseBlocksAllAutomaticStartsButNeverManualStarts() {
        for (enabled in listOf(false, true)) {
            assertTrue(AutomaticConnectionPolicy.mayStart(true, enabled, paused = true))
            assertFalse(AutomaticConnectionPolicy.mayStart(false, enabled, paused = true))
            assertFalse(AutomaticConnectionPolicy.keepListeningAfterStop(enabled, paused = true))
            assertEquals(enabled, AutomaticConnectionPolicy.keepIdentityAfterStop(enabled, paused = true))
            assertEquals(if (enabled) KEEP_IDENTITY else STOP_LISTENING, AutomaticConnectionPolicy.modeChanged(enabled, false, paused = true))
            assertEquals(KEEP_SESSION, AutomaticConnectionPolicy.modeChanged(enabled, true, paused = true))
        }
        assertTrue(AutomaticConnectionPolicy.mayStart(false, true, paused = false))
        assertEquals(START_LISTENING, AutomaticConnectionPolicy.modeChanged(true, false, paused = false))
    }

    @Test fun manualStartWorksWithBothAutomaticModes() {
        for (enabled in listOf(false, true)) {
            assertTrue(AutomaticConnectionPolicy.mayStart(manual = true, autoConnect = enabled))
        }
        assertFalse(AutomaticConnectionPolicy.mayStart(manual = false, autoConnect = false))
        assertTrue(AutomaticConnectionPolicy.mayStart(manual = false, autoConnect = true))
    }

    @Test fun idleSwitchControlsStandbyInsteadOfStartingASession() {
        assertEquals(START_LISTENING, AutomaticConnectionPolicy.modeChanged(true, false))
        assertEquals(STOP_LISTENING, AutomaticConnectionPolicy.modeChanged(false, false))
    }

    @Test fun switchingAutomaticModeNeverInterruptsAnActiveSession() {
        for (enabled in listOf(false, true)) {
            assertEquals(KEEP_SESSION, AutomaticConnectionPolicy.modeChanged(enabled, true))
        }
    }

    @Test fun manualStopRetainsOnlyTheCapabilitiesSelectedByAutomaticMode() {
        assertTrue(AutomaticConnectionPolicy.keepListeningAfterStop(true))
        assertFalse(AutomaticConnectionPolicy.keepListeningAfterStop(false))
    }
}
