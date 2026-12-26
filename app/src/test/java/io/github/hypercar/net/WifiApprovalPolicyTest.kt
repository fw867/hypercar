package io.github.hypercar.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiApprovalPolicyTest {
    @Test fun shellSelectionNeverTriggersPrompt() {
        val state = WifiApprovalPromptState()
        assertFalse(state.claim(shellSelectionExpected = true, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.finishJoin())
    }

    @Test fun foregroundOrNonColorOsDoesNotTriggerPrompt() {
        val state = WifiApprovalPromptState()
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = true, colorOsLike = true))
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = false))
        // Neither non-trigger consumes the one prompt for this join round.
        assertTrue(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
    }

    @Test fun retriesInOneJoinTriggerOnlyOnceAndCleanupIsIdempotent() {
        val state = WifiApprovalPromptState()
        assertTrue(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
        // Hint fallback and full-scan retry in the same join stay quiet.
        assertFalse(state.claim(shellSelectionExpected = false, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.finishJoin())
        assertFalse(state.finishJoin())
        assertFalse(state.claim(false, false, true))
    }

    @Test fun joinCancelledDuringFullScanCannotDismissTheNextJoinsNotification() {
        val old = WifiApprovalPromptState()
        val fresh = WifiApprovalPromptState()
        assertTrue(old.claim(false, false, true))
        assertFalse(old.claim(false, false, true))
        assertTrue(fresh.claim(false, false, true))
        val notifications = mutableSetOf(old.tag, fresh.tag)
        if (old.finishJoin()) notifications.remove(old.tag)
        assertTrue(notifications.single() == fresh.tag)
        assertTrue(fresh.finishJoin())
    }

    @Test fun failedShellSelectorCanClaimFallbackOnce() {
        val state = WifiApprovalPromptState()
        assertFalse(state.claim(shellSelectionExpected = true, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertFalse(state.claimFallback(shellSelectionFailed = true, mainActivityForeground = false, colorOsLike = true))
        assertTrue(state.finishJoin())
    }

    @Test fun shellDisconnectAfterSubmitClaimsSystemSelectionFallbackOnce() {
        val state = WifiApprovalPromptState()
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
        assertTrue(state.finishJoin())
    }
}
