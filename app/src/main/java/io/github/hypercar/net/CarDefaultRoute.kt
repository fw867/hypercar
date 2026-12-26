package io.github.hypercar.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** Process binding is intentional. Only the default route selected by Android affects other apps. */
internal data class CarDefaultRoute(
    val defaultNetwork: Long?, val processNetwork: Long?, val carNetwork: Long,
    val wifi: Boolean, val vpn: Boolean, val internet: Boolean, val validated: Boolean,
    val dnsCount: Int, val gateway: Boolean, val cellularValidated: Boolean,
) {
    val suspect: Boolean get() = defaultNetwork == carNetwork && wifi && !vpn && !validated &&
        internet && (dnsCount == 0 || !gateway)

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

internal class CarDefaultRouteCheck {
    private var suspectSince: Long? = null

    // This observer belongs to one network callback. Discard transients during DHCP/validation.
    fun persistent(now: Long, route: CarDefaultRoute?): Boolean {
        if (route?.suspect != true) {
            suspectSince = null
            return false
        }
        val start = suspectSince ?: now.also { suspectSince = it }
        return now - start >= 5_000
    }
}
