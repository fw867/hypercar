package io.github.hypercar.net

/**
 * Pure trigger/dedup state for surfacing the system Wi-Fi approval dialog.
 *
 * One instance per join, shared across all AP hints and full-scan retries.
 * The notification remains the user's entry point until the entire join ends.
 */
internal class WifiApprovalPromptState {
    private var shown = false
    private var finished = false
    // A late finally from an older join must not cancel its successor's prompt.
    val tag: String by lazy { java.util.UUID.randomUUID().toString() }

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
        if (!needsPrompt || mainActivityForeground || !colorOsLike || shown || finished) return false
        shown = true
        return true
    }

    @Synchronized
    fun finishJoin(): Boolean {
        if (finished) return false
        finished = true
        return shown
    }
}
