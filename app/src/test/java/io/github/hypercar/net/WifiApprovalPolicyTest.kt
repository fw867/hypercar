package io.github.hypercar.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiApprovalPolicyTest {
    @Test fun shellSelectionNeverTriggersPrompt() {
        val state = WifiApprovalPromptState()
        state.beginJoin()
        assertFalse(state.claim(shellSelectionExpected = true, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.finishAttempt())
        assertFalse(state.finishJoin())
    }

    @Test fun foregroundOrNonColorOsDoesNotTriggerPrompt() {
        val state = WifiApprovalPromptState()
        state.beginJoin()
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = true, colorOsLike = true))
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = false))
        // Neither non-trigger consumes the one prompt for this join round.
        assertTrue(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
    }

    @Test fun retriesInOneJoinTriggerOnlyOnceAndCleanupIsIdempotent() {
        val state = WifiApprovalPromptState()
        state.beginJoin()
        assertTrue(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
        // Early return / exception path: notification must be dismissed once.
        assertTrue(state.finishAttempt())
        assertFalse(state.finishAttempt())
        // Hint fallback and full-scan retry in the same join stay quiet.
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.finishJoin())
        // The next join round may prompt again.
        state.beginJoin()
        assertTrue(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.finishJoin())
    }

    @Test fun failedShellSelectorCanClaimFallbackOnce() {
        val state = WifiApprovalPromptState()
        state.beginJoin()
        assertFalse(state.claim(shellSelectionExpected = true, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.finishAttempt())
        assertFalse(state.finishJoin())
    }

    @Test fun shellDisconnectAfterSubmitClaimsSystemSelectionFallbackOnce() {
        val state = WifiApprovalPromptState()
        state.beginJoin()
        // Pre-submit expected shell selection so no upfront prompt was shown.
        assertFalse(state.claim(shellSelectionExpected = true, mainActivityForeground = false, colorOsLike = true))
        // When shell armed successfully, no fallback prompt is needed.
        assertFalse(state.claimSystemSelectionFallback(
            shellSelectionExpected = true,
            shellArmed = true,
            mainActivityForeground = false,
            colorOsLike = true,
        ))
        // When Shizuku/SpikeShell drops after submit (shellArmed=false), fallback claims once.
        assertTrue(state.claimSystemSelectionFallback(
            shellSelectionExpected = true,
            shellArmed = false,
            mainActivityForeground = false,
            colorOsLike = true,
        ))
        assertFalse(state.claimSystemSelectionFallback(
            shellSelectionExpected = true,
            shellArmed = false,
            mainActivityForeground = false,
            colorOsLike = true,
        ))
        assertTrue(state.finishAttempt())
        assertFalse(state.finishJoin())
    }
}
