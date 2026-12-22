package io.github.hypercar.bluetooth

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import io.github.hypercar.net.CarNetworkReuse
import java.util.Locale

object CarTargetPolicy {
    internal fun normalizeAddress(value: String?): String? =
        CarNetworkReuse.mac(value?.trim())
            ?.takeUnless { it == "ff:ff:ff:ff:ff:ff" }
            ?.uppercase(Locale.ROOT)

    /** 自动模式不以 ACL 缓存限制入站；ACL 地址只用于出站候选排序。 */
    fun acceptsIncoming(explicitTarget: String?, peer: String?): Boolean =
        explicitTarget.isNullOrBlank() || explicitTarget.equals(peer, ignoreCase = true)

    internal fun matchesSelectedBond(explicitTarget: String?, peer: String?, bonded: Boolean): Boolean =
        bonded && !explicitTarget.isNullOrBlank() && explicitTarget.equals(peer, ignoreCase = true)

    // Some headsets advertise accessory iAP2 too. HFP, A2DP and the hands-free class
    // are shared with cars, so none of those alone is a reason to exclude a peer.
    private val headsetName = Regex(
        """耳机|(?:^|[^a-z])(?:headsets?|headphones?|earbuds?|earphones?|airpods?|freebuds|buds|tws|blackshark)(?![a-z])""",
        RegexOption.IGNORE_CASE,
    )

    internal fun excludedAccessory(name: String?, deviceClass: Int?, knownCar: Boolean): Boolean {
        if (knownCar) return false
        return deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
            deviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
            headsetName.containsMatchIn(name.orEmpty())
    }

    internal data class Peer(
        val address: String,
        val cachedIap2: Boolean,
        val knownCar: Boolean = false,
        val name: String? = null,
        val deviceClass: Int? = null,
        val type: Int = BluetoothDevice.DEVICE_TYPE_UNKNOWN,
        val lastMiss: Long? = null,
    ) {
        val eligible: Boolean get() = type != BluetoothDevice.DEVICE_TYPE_LE &&
            !excludedAccessory(name, deviceClass, knownCar)
    }

    /** Read each bond once. Yield the ACL peer before looking up unrelated devices over Binder. */
    internal fun automaticOutgoingCandidates(
        aclHint: String?, bonded: Collection<String>, scanStarted: Long,
        current: () -> Boolean, read: (String) -> Peer, checkService: (String) -> Boolean,
    ): Sequence<String> = sequence {
        var tried = false
        val preferred = bonded.firstOrNull { it.equals(aclHint, true) }
        if (preferred != null && current() && read(preferred).eligible && current()) {
            tried = true
            yield(preferred)
        }
        val pending = mutableListOf<Peer>()
        for (address in bonded) {
            if (!current()) return@sequence
            if (address == preferred) continue
            val peer = read(address)
            if (!peer.eligible) continue
            if (peer.cachedIap2) {
                if (!current()) return@sequence
                tried = true
                yield(address)
            } else if (peer.lastMiss == null || scanStarted - peer.lastMiss >= SDP_MISS_MS) {
                pending.add(peer)
            }
        }
        pending.sortWith(compareBy<Peer> { it.lastMiss ?: Long.MIN_VALUE }
            .thenByDescending { it.knownCar }
            .thenByDescending { it.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO }
            .thenByDescending { it.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE })
        for (peer in pending) {
            if (!current()) return@sequence
            if (checkService(peer.address) && current()) {
                yield(peer.address)
                return@sequence
            }
            // A failed dial must not wait for an entire scan before the next retry.
            if (tried) return@sequence
        }
    }

    internal const val SDP_MISS_MS = 10_000L

    /**
     * 一次「蓝牙连上」值不值得敲门：必须已配对，且要么是用户指定的目标，要么在 SDP 里
     * 声明了 iAP2 配件服务。耳机/手表/平板会连上蓝牙但不会声明该服务，所以不会被拨号。
     */
    internal fun linkedDialCandidate(
        explicitTarget: String?, peer: String?, bonded: Boolean, hasIap2: Boolean,
    ): Boolean = bonded && !peer.isNullOrBlank() &&
        if (explicitTarget.isNullOrBlank()) hasIap2 else explicitTarget.equals(peer, ignoreCase = true)

    /** Automatic ACL wake must also work for previously used or service-identified receivers. */
    fun acceptsAcl(explicitTarget: String?, peer: String, name: String?, knownCar: Boolean, hasIap2: Boolean,
                   deviceClass: Int? = null): Boolean {
        if (!explicitTarget.isNullOrBlank()) return explicitTarget.equals(peer, true)
        if (excludedAccessory(name, deviceClass, knownCar)) return false
        return knownCar || hasIap2 || (name != null && listOf("BMW", "MINI", "宝马").any { name.contains(it, true) })
    }
}
