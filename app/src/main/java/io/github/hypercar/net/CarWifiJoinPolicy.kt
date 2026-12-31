package io.github.hypercar.net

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
