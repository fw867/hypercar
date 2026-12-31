package io.github.hypercar.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager

/** Process binding is intentional. Only the default route selected by Android affects other apps. */
internal data class CarDefaultRoute(
    val defaultNetwork: Long?, val processNetwork: Long?, val carNetwork: Long,
    val wifi: Boolean, val vpn: Boolean, val internet: Boolean, val validated: Boolean,
    val dnsCount: Int, val gateway: Boolean, val cellularValidated: Boolean,
) {
    // Some ROMs promote the local STA to a validated default without adding
    // Internet routes. Only warn on both missing signals and a ready cellular
    // alternative in that case. A single missing signal is inconclusive.
    val suspect: Boolean get() = defaultNetwork == carNetwork && wifi && !vpn && internet &&
        (if (validated) cellularValidated && dnsCount == 0 && !gateway else dnsCount == 0 || !gateway)

    companion object {
        @Suppress("DEPRECATION")
        fun read(cm: ConnectivityManager, car: Network, observe: (NetworkCapabilities) -> Unit): CarDefaultRoute? {
            val active = cm.activeNetwork
            val caps = cm.getNetworkCapabilities(car) ?: return null
            observe(caps)
            val link = cm.getLinkProperties(car) ?: return null
            val cellular = cm.allNetworks.any { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@any false
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            if (active != cm.activeNetwork) return null
            return CarDefaultRoute(active?.networkHandle, cm.boundNetworkForProcess?.networkHandle, car.networkHandle,
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                link.dnsServers.size, link.routes.any { it.isDefaultRoute && it.gateway?.isAnyLocalAddress == false },
                cellular)
        }
    }
}

internal class CarDefaultRouteCheck(expectedSsid: String? = null) {
    private val target = expectedSsid?.takeUnless { it.isBlank() || it == WifiManager.UNKNOWN_SSID }

    // Android 12+ strips the SSID by default. BMW also needs the AP proof without a known SSID.
    fun callbackFlags(bmwRecovery: Boolean): Int =
        if (bmwRecovery || target != null) ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO else 0

    private var suspectSince: Long? = null
    private var previous: CarDefaultRoute? = null
    private var otherHotspot = false
    @Volatile var revision = 0L
        private set

    // Network callbacks may arrive between IO samples or while the toast is queued on Main.
    @Synchronized fun invalidate() {
        suspectSince = null
        revision++
    }

    @Synchronized fun capabilitiesChanged(changed: Boolean, visibleSsid: String?) {
        // A redacted name cannot undo a known mismatch on a reused network handle.
        val mismatch = if (target != null && visibleSsid != null) visibleSsid != target else otherHotspot
        if (changed || mismatch != otherHotspot) invalidate()
        otherHotspot = mismatch
    }

    fun canNotify(sampleRevision: Long, readStarted: Long, now: Long): Boolean =
        revision == sampleRevision && now - readStarted in 0L..1_000L

    // This observer belongs to one network callback. Discard transients during DHCP/validation.
    @Synchronized fun persistent(now: Long, route: CarDefaultRoute?, sampleRevision: Long = revision): Boolean {
        if (sampleRevision != revision || otherHotspot) return false
        if (previous != route) suspectSince = null
        previous = route
        if (route?.suspect != true || route.processNetwork != route.carNetwork) {
            suspectSince = null
            return false
        }
        val start = suspectSince ?: now.also { suspectSince = it }
        return now - start >= 5_000
    }
}
