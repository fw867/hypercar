package io.github.hypercar.net

/** Credentials identify the live local-only request; never persist or log its password. */
internal class CarWifiRequestIdentity(val ssid: String, val passphrase: String, val securityType: Int? = null,
    val bssid: String? = null, val transitionSae: Boolean = false) {
    // Keep the live 0x4301 identity unchanged. A delivered SAE fallback retires
    // both its original mixed declaration and the actual WPA3 request, not WPA2.
    fun forRecovery(saeSubmitted: Boolean): CarWifiRequestIdentity =
        if (saeSubmitted && CarWifiJoinPolicy.transitionPassphrase(securityType, passphrase))
            CarWifiRequestIdentity(ssid, passphrase, 4, bssid, transitionSae = true)
        else this

    fun requiresDifferentHotspot(requestedSsid: String?): Boolean =
        !requestedSsid.isNullOrBlank() && requestedSsid != ssid
    fun matches(requestedSsid: String?, requestedPassphrase: String?): Boolean =
        !requestedSsid.isNullOrBlank() && requestedSsid == ssid && RawWpaKey.same(passphrase, requestedPassphrase)

    fun matchesRequest(requestedSsid: String?, requestedPassphrase: String?, requestedSecurity: Int?, associated: Boolean = false): Boolean =
        matches(requestedSsid, requestedPassphrase) && (associated || securityMatches(requestedSecurity))

    /** An omitted AP address alone is insufficient to prove that the hotspot changed. */
    fun matchesRecoveryRequest(requestedSsid: String?, requestedPassphrase: String?, requestedSecurity: Int?,
        requestedBssid: String?): Boolean =
        (bssid == null || requestedBssid == null || bssid.equals(requestedBssid, ignoreCase = true)) &&
            matchesRequest(requestedSsid, requestedPassphrase, requestedSecurity,
                associated = transitionSae && requestedSecurity == 3)

    private fun securityMatches(requestedSecurity: Int?): Boolean {
        if (requestedSecurity == null || requestedSecurity == securityType) return true
        val applied = CarWifiJoinPolicy.security(securityType, passphrase) ?: return false
        return applied == CarWifiJoinPolicy.security(requestedSecurity, passphrase)
    }

    fun requiresCredentialUpdate(requestedSsid: String?, requestedPassphrase: String?, requestedSecurity: Int? = null,
        associated: Boolean = false): Boolean =
        !requestedSsid.isNullOrBlank() && requestedPassphrase != null &&
            !matchesRequest(requestedSsid, requestedPassphrase, requestedSecurity, associated)
}
