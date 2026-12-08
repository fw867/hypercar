package io.github.hypercar.session

/** A remembered SSID is only a discovery hint; AirPlay must still verify this receiver's identity. */
object KnownCarNetworkPolicy {
    internal fun conflictingBssid(expected: String?, observed: String?): Boolean =
        expected != null && observed != null && !expected.equals(observed, ignoreCase = true)

    internal fun id85CtrlProof(
        currentPeer: String?, savedPeer: String, ssid: String, visibleSsid: String?,
        savedBssid: String?, liveBssid: String?, retainedRequest: Boolean,
        verifiedPeerMayChangeAp: Boolean = false,
        verifiedReservedSsid: String? = null,
    ): String? {
        val observedSsid = visibleSsid ?: verifiedReservedSsid
        val allowsApChange = verifiedPeerMayChangeAp && (retainedRequest || observedSsid == ssid)
        if (!savedPeer.equals(currentPeer, ignoreCase = true) ||
            observedSsid != null && observedSsid != ssid ||
            !allowsApChange && savedBssid != null && liveBssid != null &&
                !savedBssid.equals(liveBssid, ignoreCase = true)) return null
        return when {
            retainedRequest -> "retained_request"
            savedBssid != null && savedBssid.equals(liveBssid, ignoreCase = true) -> "saved_bssid"
            visibleSsid == ssid -> "visible_ssid"
            verifiedReservedSsid == ssid -> "reserved_ssid"
            else -> null
        }
    }

    internal fun <T : Any> sessionSsid(network: T, visibleSsid: String?, joinedNetwork: T?, joinedSsid: String?): String? =
        visibleSsid ?: joinedSsid.takeIf { joinedNetwork == network }

    internal fun <N, A> uniqueStationLink(networks: List<N>, address: A, addresses: (N) -> List<A>): N? =
        networks.singleOrNull { address in addresses(it) }

    internal fun <T : Any> singleStationNetwork(before: List<T>?, current: () -> List<T>): T? =
        before?.singleOrNull()?.takeIf { current().singleOrNull() == it }

    /** Secondary Wi-Fi has no default-station identity. Require one handle and a unique saved SSID owner. */
    internal fun <T> id85RecoveryHotspot(
        live: List<Pair<T, String>>, saved: Set<String>, peer: String?, verifiedReceiver: (String) -> String?,
    ): Pair<T, String>? = live.singleOrNull { (_, ssid) ->
        val owner = receiver(ssid, saved, null)
        owner != null && (peer == null || peer.equals(owner, ignoreCase = true)) &&
            owner.equals(verifiedReceiver(ssid), ignoreCase = true)
    }

    fun receiver(ssid: String?, networks: Set<String>, targetMac: String?): String? {
        if (ssid.isNullOrBlank()) return null
        val candidates = networks.mapNotNull { row ->
            val mac = row.substringAfterLast('|', "").uppercase(java.util.Locale.ROOT)
            mac.takeIf {
                row.substringBeforeLast('|', "") == ssid &&
                    PairingEvidence.receiverKey(mac) != null &&
                    (targetMac.isNullOrBlank() || mac.equals(targetMac, ignoreCase = true))
            }
        }.distinct()
        return candidates.singleOrNull()
    }
}
