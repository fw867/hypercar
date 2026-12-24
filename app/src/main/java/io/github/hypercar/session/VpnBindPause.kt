package io.github.hypercar.session

/** Applies only to new automatic attempts. The local-only request can be released during cleanup. */
internal class VpnBindPause(
    val attempt: Long,
    private val selection: Long,
    private val profile: String,
    private val vpn: Long,
    private val network: Long,
    private val peer: String?,
    private val ssid: String?,
    private val bssid: String?,
    started: Long,
) {
    private val until = started + 15_000L

    // Compared again under autoConnectChanges, even for wakes that never slept.
    fun stillOwns(current: VpnBindPause?, clicked: Long, owner: Long): Boolean =
        current === this && clicked == attempt && owner == attempt

    data class Observation(val defaultVpn: Long?, val wifi: Long?, val ssid: String?)
    private var sampledAt = 0L
    private var sample: Observation? = null

    // Multiple standby, ACL and Wi-Fi wakes share one system query per polling interval.
    @Synchronized fun observe(now: Long, read: (Long) -> Observation): Observation {
        sample?.takeIf { now - sampledAt in 0L until 500L }?.let { return it }
        return read(network).also { sampledAt = now; sample = it }
    }

    fun remaining(now: Long, owner: Long, carSelection: Long, profileId: String, defaultVpn: Long?,
                  wifi: Long?, target: String?, hotspot: String?, ap: String?, station: Observation? = null): Long {
        if (owner != attempt || carSelection != selection || profileId != profile || defaultVpn != vpn) return 0
        // Missing identity during cleanup is not a change. A positive change releases the wait.
        if (station?.wifi != null && station.wifi != network ||
            station?.ssid != null && ssid != null && station.ssid != ssid ||
            wifi != null && network != wifi ||
            target != null && peer != null && !peer.equals(target, true) ||
            hotspot != null && ssid != null && hotspot != ssid ||
            ap != null && bssid != null && !ap.equals(bssid, true)) return 0
        return (until - now).coerceAtLeast(0)
    }
}
