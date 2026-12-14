package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.CarWifiJoinPolicy
import io.github.hypercar.net.EndpointScope
import java.security.PublicKey

/** A ctrl-first invitation cannot adopt credentials from a later DETECT on the same socket. */
internal class PairingRecoveryAttempt(
    private val receiver: String,
    private val initial: CarPlayEndpoint?,
    private val source: Iap2EndpointGeneration?,
) {
    private val registration = source?.rfcommRegistration
    private var recovery = initial?.let { ReceiverKeyRecovery(receiver, it) }

    private fun sameLink(active: Long?, peer: String?) =
        registration != null && registration > 0 && registration == active && receiver.equals(peer, true)

    fun pending(active: Long?, peer: String?, current: CarPlayEndpoint?): Boolean {
        if (!sameLink(active, peer) || source?.canPublish != true) return false
        if (current == null) return recovery == null
        // An authenticated 0x4301 may beat 0x5703 to socket handoff. Use only
        // the existing short proof window, and never follow a different source.
        return !current.legacyWifiConfiguration && !current.matchesLive5703 &&
            current.sourceGeneration === source &&
            current.canRequestHotspot(current.bluetoothHotspot) && current.replayedWifiConfiguration == null &&
            current.airPlayPort > 0 && current.ipAddresses.isNotEmpty() &&
            (initial == null || initial.sourceGeneration === current.sourceGeneration && initial.matchesHotspotRequest(current))
    }

    fun gate(begin: Boolean, active: Long?, peer: String?, current: CarPlayEndpoint): ReceiverKeyRecovery? {
        if (source?.canPublish != true || current.sourceGeneration !== source ||
            (initial != null && initial.sourceGeneration !== source)) return null
        recovery?.let { return it }
        if (!begin || !sameLink(active, peer)) return null
        return ReceiverKeyRecovery(receiver, current).also { recovery = it }
    }
}

/** One provisional AirPlay re-pair per authenticated Bluetooth link. */
internal class ReceiverKeyRecovery(
    private val receiver: String,
    private val original: CarPlayEndpoint,
) {
    private var initialMfiKey: ByteArray? = null

    // A receiver may advertise an IPv6 link-local address instead of its DHCP gateway.
    // Bind the connected socket to the address, port and Bluetooth ID in this link's 0x4301.
    fun matchesBluetoothRoute(current: CarPlayEndpoint, target: AirplayTarget,
        networkHandle: Long, ownsHotspot: Boolean): Boolean {
        val source = original.sourceGeneration ?: return false
        if (!ownsHotspot || !target.allowsNetwork(networkHandle) || !source.canPublish ||
            !current.matchesLive5703 || current.replayedWifiConfiguration != null ||
            current.sourceGeneration !== source || target.sourceGeneration != null && target.sourceGeneration !== source ||
            current.airPlayPort != target.port || current.ipAddresses.none { EndpointScope.sameAddressOnNetwork(it, target.host) }) return false
        val parts = current.deviceIdentifier?.split(':') ?: return false
        val mac = receiver.split(':')
        return parts.size == 6 && mac.size == 6 && parts.indices.all { i ->
            val part = parts[i]
            part.length in 1..2 && part.all { it.digitToIntOrNull(16) != null } &&
                part.toInt(16) == mac[i].toIntOrNull(16)
        }
    }

    @Synchronized
    fun allow(
        begin: Boolean,
        current: CarPlayEndpoint?,
        registration: Long?,
        activePeer: String?,
        knownPeer: String?,
        bonded: Boolean,
        routeVerified: Boolean,
        wifiId: Long,
        wifiKey: PublicKey?,
        endedRegistration: Long? = null,
    ): Boolean {
        val source = original.sourceGeneration ?: return false
        val key = source.mfiKey()?.encoded?.takeIf { it.isNotEmpty() } ?: return false
        val started = initialMfiKey != null
        val hotspot = original.bluetoothHotspot ?: return false
        // NBT may close RFCOMM immediately after RECORD, before Wi-Fi AA03.
        // Only finish an already verified attempt. A new owner revokes the old source.
        val live = registration == source.rfcommRegistration && receiver.equals(activePeer, true)
        val handoff = started && !begin && wifiId > 0 && registration == null && activePeer == null &&
            endedRegistration == source.rfcommRegistration
        if ((!live && !handoff) || source.rfcommRegistration <= 0 || !bonded || !routeVerified ||
            !receiver.equals(knownPeer, true) ||
            !receiver.equals(hotspot.peer, true) ||
            !original.canRequestHotspot(hotspot) || current?.sourceGeneration !== source ||
            !current.canRequestHotspot(hotspot) || !original.matchesHotspotRequest(current)) return false
        val confirmedLate = current.matchesLive5703 && current.replayedWifiConfiguration == null &&
            original.replayedWifiConfiguration == null
        if (!original.legacyWifiConfiguration && !original.matchesLive5703 && !confirmedLate) return false
        val security = CarWifiJoinPolicy.security(original.wifiSecurityType, original.passphrase.orEmpty())
        if (security == null || security == CarWifiJoinPolicy.Security.OPEN) return false
        if (begin) {
            if (wifiId != 0L || started || !source.claimPairingRecovery()) return false
            initialMfiKey = key.copyOf()
        }
        val expected = initialMfiKey ?: return false
        if (!source.canPublish || !expected.contentEquals(key)) return false
        if (wifiId == 0L) return true
        return wifiId > 0 && expected.contentEquals(wifiKey?.encoded)
    }
}
