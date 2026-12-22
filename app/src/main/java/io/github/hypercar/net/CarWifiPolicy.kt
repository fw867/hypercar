package io.github.hypercar.net

import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import java.net.Inet6Address
import java.net.InetAddress

/** A Wi-Fi capability alone is not proof that an unvalidated AP belongs to this car. */
internal object CarWifiPolicy {
    /** Only break a tie for already matched SSIDs when every handle identifies the same AP. */
    fun <N : Any> preferLocal(candidates: Collection<N>, bssid: (N) -> String?, readyLocal: (N) -> Boolean): N? {
        if (candidates.size <= 1) return candidates.singleOrNull()
        val aps = candidates.map { CarWifiApMemory.normalize(bssid(it)) }.distinct()
        if (aps.singleOrNull() == null) return null
        return candidates.singleOrNull(readyLocal)
    }

    // A stale station callback can outlive a network's move to a different AP.
    fun verifiedAp(expectedSsid: String, liveSsid: String?, liveBssid: String?,
                   observedSsid: String?, observedBssid: String?): String? {
        if (visibleSsid(liveSsid)?.let { it != expectedSsid } == true ||
            visibleSsid(observedSsid)?.let { it != expectedSsid } == true) return null
        val live = CarWifiApMemory.normalize(liveBssid)
        val observed = CarWifiApMemory.normalize(observedBssid)
        if (live != null && observed != null && live != observed) return null
        return live ?: observed
    }

    fun handoffSourceSsid(rawSsid: String?, target: String): String? =
        visibleSsid(rawSsid)?.takeUnless { it == target }

    fun visibleSsid(value: String?): String? =
        value?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.removeSurrounding("\"")?.takeUnless { it.isBlank() }

    fun isStationJoining(state: SupplicantState?): Boolean = when (state) {
        SupplicantState.AUTHENTICATING, SupplicantState.ASSOCIATING, SupplicantState.ASSOCIATED,
        SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE -> true
        else -> false
    }

    fun joiningStationSsid(value: String?, state: SupplicantState?): String? =
        if (isStationJoining(state)) visibleSsid(value) else null

    fun connectedStationSsid(value: String?, state: SupplicantState?): String? =
        if (state == SupplicantState.COMPLETED) visibleSsid(value) else null

    fun hasUsableAddress(link: LinkProperties?): Boolean =
        link?.linkAddresses?.any { isUsableAddress(it.address) } == true

    fun isUsableAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress &&
            (address is Inet6Address || !address.isLinkLocalAddress)

    fun canReuse(caps: NetworkCapabilities?, verifiedRequest: Boolean = false): Boolean = caps != null &&
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && safe(
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), verifiedRequest)

    fun safe(internet: Boolean, validated: Boolean, verifiedRequest: Boolean = false): Boolean =
        !internet || validated || verifiedRequest

    fun samePairedHotspot(pairedPeer: Boolean, freshInformation: Boolean,
                          announcedSsid: String?, currentSsid: String?): Boolean =
        pairedPeer && freshInformation && !announcedSsid.isNullOrBlank() && announcedSsid == currentSsid

    /** A current invitation on the already identified car network can arrive before 0x5703. */
    fun invitationNetworkFailure(knownCar: Boolean, sameNetwork: Boolean, peerMatches: Boolean,
                                 announcedSsid: String?, currentSsid: String?,
                                 hasAddress: Boolean, routeToPeer: Boolean, boundSsid: String? = null): CarWifiFailure? {
        val ssid = currentSsid ?: boundSsid
        return when {
            !knownCar || !sameNetwork || !peerMatches || ssid.isNullOrBlank() -> CarWifiFailure.UNVERIFIED_NETWORK
            (boundSsid != null && boundSsid != ssid) ||
                (!announcedSsid.isNullOrBlank() && announcedSsid != ssid) -> CarWifiFailure.AP_MISMATCH
            !hasAddress -> CarWifiFailure.NO_USABLE_ADDRESS
            !routeToPeer -> CarWifiFailure.NO_INVITATION_ROUTE
            else -> null
        }
    }

    /** Desktop receivers share an internet LAN; their device MAC is not the router's BSSID. */
    fun canReuseDesktop(peerIdentifiedAsDesktop: Boolean, advertisedSsid: String?, currentSsid: String?,
                        hasAddress: Boolean, validated: Boolean): Boolean =
        peerIdentifiedAsDesktop && validated && hasAddress &&
            !advertisedSsid.isNullOrBlank() && advertisedSsid == currentSsid
}
