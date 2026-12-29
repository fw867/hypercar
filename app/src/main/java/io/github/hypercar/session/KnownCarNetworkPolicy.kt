package io.github.hypercar.session

/** A remembered SSID is only a discovery hint; AirPlay must still verify this receiver's identity. */
object KnownCarNetworkPolicy {
    internal fun conflictingBssid(expected: String?, observed: String?): Boolean =
        expected != null && observed != null && !expected.equals(observed, ignoreCase = true)

    internal fun bmwSessionBssid(previous: String?, verifiedCredentials: String?, observed: String?): String? =
        verifiedCredentials ?: previous ?: observed

    internal fun bmwSessionApConflicts(expected: String?, observed: String?, proofActive: Boolean,
                                       announcedReplacement: String?): Boolean =
        conflictingBssid(expected, observed) &&
            (proofActive || !observed.equals(announcedReplacement, ignoreCase = true))

    internal fun bmwLivePeer(activePeer: String?, roundAclPeer: String?, pairedPeer: String,
                             isAclOnline: (String) -> Boolean): String? =
        activePeer ?: roundAclPeer ?: pairedPeer.takeIf(isAclOnline)

    internal fun bmwPublishedApMatches(
        expectedSsid: String, expectedBssid: String?, visibleSsid: String?, visibleBssid: String?,
        ownedRequestBssid: String?, monitorSsid: String? = null, monitorBssid: String? = null,
    ): Boolean {
        if (!bmwApObservationsAgree(expectedSsid, visibleSsid, visibleBssid, monitorSsid, monitorBssid)) return false
        val bssid = visibleBssid ?: monitorBssid ?: ownedRequestBssid
        return expectedBssid == null || expectedBssid.equals(bssid, ignoreCase = true)
    }

    /** The capabilities query and callback can catch up at different times after an AP change. */
    internal fun bmwApObservationsAgree(
        expectedSsid: String, queriedSsid: String?, queriedBssid: String?, observedSsid: String?, observedBssid: String?,
    ): Boolean = (queriedSsid == null || queriedSsid == expectedSsid) &&
        (observedSsid == null || observedSsid == expectedSsid) && !conflictingBssid(queriedBssid, observedBssid)

    internal fun bmwCtrlProof(
        currentPeer: String?, savedPeer: String, ssid: String, visibleSsid: String?,
        savedBssid: String?, liveBssid: String?, retainedRequest: Boolean,
        liveBluetoothPeer: String? = null,
        verifiedReservedSsid: String? = null,
    ): String? {
        val observedSsid = visibleSsid ?: verifiedReservedSsid
        val allowsApChange = retainedRequest || savedPeer.equals(liveBluetoothPeer, ignoreCase = true) && observedSsid == ssid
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

    internal fun withLegacyEndpoint(saved: Set<String>, endpoint: String, target: String?): Set<String> {
        // The legacy endpoint has no receiver. Only the selected receiver may supply its pairing evidence.
        val ssid = endpoint.substringAfter('|', "")
        return if (ssid.isNotBlank() && target != null) saved + "$ssid|$target" else saved
    }

    /** Secondary Wi-Fi has no default-station identity. Require one handle and a unique saved SSID owner. */
    internal fun <T> bmwRecoveryHotspot(
        live: List<Pair<T, String>>, saved: Set<String>, peer: String?, verifiedReceiver: (String) -> String?,
    ): Pair<T, String>? = live.singleOrNull { (_, ssid) ->
        val owner = receiver(ssid, saved, null)
        owner != null && (peer == null || peer.equals(owner, ignoreCase = true)) &&
            owner.equals(verifiedReceiver(ssid), ignoreCase = true)
    }

    // For paired MGU fallback, do not disambiguate a shared SSID by selection
    // or infer an owner from a legacy AirPlay endpoint.
    internal fun id85ReconnectTarget(ssid: String, peer: String, saved: Set<String>, paired: Boolean,
                                   evidence: PairingEvidence): Boolean =
        paired && evidence.identityPresent && evidence.receiverCredentialPresent &&
            peer.equals(receiver(ssid, saved, null), ignoreCase = true)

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
