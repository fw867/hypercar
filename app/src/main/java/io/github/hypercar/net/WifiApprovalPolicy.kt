package io.github.hypercar.net

/**
 * Pure trigger/dedup state for surfacing the system Wi-Fi approval dialog.
 *
 * One [beginJoin] round may surface the prompt at most once, even when the
 * join retries with a different AP hint or falls back to a full scan.
 * [finishAttempt] only withdraws the visible notification; it deliberately
 * keeps the "already shown" bit until [finishJoin] so a retry in the same
 * round cannot pull the activity forward again.
 */
internal class WifiApprovalPromptState {
    private var shown = false
    private var active = false

    @Synchronized
    fun beginJoin() {
        shown = false
        active = false
    }

    /** Claim the prompt before submitting a request without a shell selector. */
    @Synchronized
    fun claim(shellSelectionExpected: Boolean, mainActivityForeground: Boolean, colorOsLike: Boolean): Boolean =
        claimLocked(!shellSelectionExpected, mainActivityForeground, colorOsLike)

    /** Claim the prompt after an expected shell selector turns out unavailable. */
    @Synchronized
    fun claimFallback(shellSelectionFailed: Boolean, mainActivityForeground: Boolean, colorOsLike: Boolean): Boolean =
        claimLocked(shellSelectionFailed, mainActivityForeground, colorOsLike)

    /**
     * Claim the fallback prompt when the request was submitted expecting shell
     * selection, but final selection fell back to the system dialog (e.g.
     * Shizuku/SpikeShell disconnected mid-flight or startWifiSelection failed).
     */
    @Synchronized
    fun claimSystemSelectionFallback(
        shellSelectionExpected: Boolean,
        shellArmed: Boolean,
        mainActivityForeground: Boolean,
        colorOsLike: Boolean,
    ): Boolean = claimLocked(shellSelectionExpected && !shellArmed, mainActivityForeground, colorOsLike)

    private fun claimLocked(needsPrompt: Boolean, mainActivityForeground: Boolean, colorOsLike: Boolean): Boolean {
        if (!needsPrompt || mainActivityForeground || !colorOsLike || shown) return false
        shown = true
        active = true
        return true
    }

    /**
     * End one request attempt. Returns true when the caller must dismiss the
     * notification. Safe to call on every early-return/exception path.
     */
    @Synchronized
    fun finishAttempt(): Boolean {
        val wasActive = active
        active = false
        return wasActive
    }

    /** End the whole join round and allow the next round to prompt again. */
    @Synchronized
    fun finishJoin(): Boolean {
        val wasActive = active
        active = false
        shown = false
        return wasActive
    }
}
