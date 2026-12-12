package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.CarWifiJoinPolicy
import java.security.PublicKey

/** One provisional AirPlay re-pair per authenticated Bluetooth link. */
internal class ReceiverKeyRecovery(
    private val receiver: String,
    private val original: CarPlayEndpoint,
) {
    private var initialMfiKey: ByteArray? = null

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
            !receiver.equals(hotspot.peer, true) || !original.legacyWifiConfiguration ||
            !original.canRequestHotspot(hotspot) || current?.sourceGeneration !== source ||
            !current.canRequestHotspot(hotspot) || !original.matchesHotspotRequest(current)) return false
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
