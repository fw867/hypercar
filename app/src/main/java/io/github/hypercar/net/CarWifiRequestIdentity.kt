package io.github.hypercar.net

/** Credentials identify the live local-only request; never persist or log its password. */
internal class CarWifiRequestIdentity(val ssid: String, val passphrase: String, val securityType: Int? = null,
    val bssid: String? = null) {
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
            matchesRequest(requestedSsid, requestedPassphrase, requestedSecurity)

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
