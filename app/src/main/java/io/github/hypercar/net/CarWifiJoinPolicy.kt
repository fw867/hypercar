package io.github.hypercar.net

import android.net.wifi.SupplicantState

/** iAP2 SecurityType values. Unknown declarations must not silently become open networks. */
internal object CarWifiJoinPolicy {
    enum class Security { OPEN, WPA2, WPA3 }

    fun canRetryHint(failureStage: String?, timedOut: Boolean, hintUnavailable: Boolean = false): Boolean = when (failureStage) {
        "association", "ap_not_found", "ap_no_response" -> true
        null, "unknown" -> timedOut || hintUnavailable
        else -> false
    }

    fun canReleaseDirectedRequest(station: WifiJoinDiagnostics.StationProgress, shellArmed: Boolean,
        awaitingChoice: Boolean): Boolean =
        station != WifiJoinDiagnostics.StationProgress.ACTIVE &&
            if (shellArmed) awaitingChoice else station == WifiJoinDiagnostics.StationProgress.IDLE

    private fun invalidCredential(declared: Int?, password: String): String? = when {
        declared == 1 || declared != null && declared !in 0..4 -> "unsupported_security"
        password.isEmpty() -> if (declared == null || declared == 0) null else "missing_passphrase"
        // WPA3-Personal derives its key from the passphrase; the raw WPA2 key cannot replace it.
        RawWpaKey.matches(password) -> when (declared) {
            2, 3 -> null
            4 -> "raw_key_for_wpa3"
            else -> "raw_key_requires_wpa2"
        }
        password.length !in 8..63 -> "unsupported_passphrase_length"
        else -> null
    }

    // Do not expose the actual password, its length or the network name in diagnostics.
    fun rejectionReason(declared: Int?, password: String): String =
        invalidCredential(declared, password) ?: "unsupported_by_device"

    fun security(declared: Int?, password: String): Security? = when {
        invalidCredential(declared, password) != null -> null
        password.isEmpty() -> Security.OPEN
        declared == 4 -> Security.WPA3
        else -> Security.WPA2 // legacy 0-with-password, raw keys and WPA2/WPA3 transition keep WPA2
    }

    // Only a live 0x4301 transition declaration can authorize a change of AKM.
    // Android requires an ASCII passphrase for SAE. A raw PSK is never a passphrase.
    fun transitionPassphrase(declared: Int?, password: String): Boolean =
        declared == 3 && password.length in 8..63 && password.all { it.code in 0x20..0x7e }

    // A missing scan (e.g. location switched off) does not invalidate an explicit
    // transition declaration. Conflicting evidence must never broaden that claim.
    fun permitsSaeRetry(evidence: WifiApSecurityEvidence): Boolean =
        evidence == WifiApSecurityEvidence.MIXED || evidence == WifiApSecurityEvidence.UNKNOWN

    // Type 3 normally maps to WPA2. Only an actual SAE submission can
    // treat a following pure WPA3 declaration as confirmation of that request.
    fun confirmsSae(declared: Int?, next: Int?, saeSubmitted: Boolean): Boolean =
        saeSubmitted && declared == 3 && next == 4

    class StationNetwork(reported: String?, val validatedInternet: Boolean) {
        val ssid = CarWifiPolicy.visibleSsid(reported?.removeSurrounding("\""))
    }

    // connectionInfo may only describe the primary STA. A visible target wins
    // even when it has Internet access. Never infer ownership from redaction.
    fun protectTransitionStation(target: String, reported: String?, state: SupplicantState?, retry: Boolean,
        networks: List<StationNetwork> = emptyList()): Boolean {
        val visible = CarWifiPolicy.visibleSsid(reported?.removeSurrounding("\""))
        val joining = CarWifiPolicy.isStationJoining(state)
        val connected = state == SupplicantState.COMPLETED
        if (networks.any { it.ssid == target } || (connected || joining) && visible == target) return true
        if (joining && visible == null) return true
        if (networks.any { it.ssid == null && !it.validatedInternet }) {
            // A second anonymous local network might already be the car.
            return !(networks.size == 1 && connected && visible != null && visible != target)
        }
        if (networks.isNotEmpty()) return false
        // There may be a gap between association and Android publishing a handle.
        if (connected) return visible == null
        return retry && (state == null || state == SupplicantState.INVALID || state == SupplicantState.UNINITIALIZED)
    }

    // The unqualified legacy channel number is not enough to infer a 6 GHz band.
    fun frequency(channel: Int?): Int? = when {
        channel == null -> null
        channel in 1..13 -> 2407 + 5 * channel
        channel == 14 -> 2484
        channel in 36..64 && channel % 4 == 0 || channel in 100..144 && channel % 4 == 0 ||
            channel in 149..177 && (channel - 149) % 4 == 0 -> 5000 + 5 * channel
        else -> null
    }
}
