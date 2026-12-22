package io.github.hypercar.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import kotlinx.coroutines.delay

/** Bind rejection alone never proves that a local-only request has expired. */
internal object WifiBindRecovery {
    enum class State { READY, PENDING, GONE, REJECTED }
    enum class Result { BOUND, KEEP, EXPIRED }

    suspend fun recover(
        failure: CarWifiFailure,
        deadline: Long,
        now: () -> Long,
        current: () -> Boolean,
        inspect: () -> State,
        bind: () -> CarWifiFailure?,
    ): Result {
        if (failure != CarWifiFailure.BIND_REFUSED && failure != CarWifiFailure.BIND_EXCEPTION)
            return Result.KEEP
        var previous = inspect()
        for (wait in listOf(100L, 200L)) {
            if (previous == State.REJECTED || !current() || deadline - now() <= wait) break
            delay(wait)
            if (!current() || now() >= deadline) break
            val state = inspect()
            if (!current() || now() >= deadline) break
            if (state == State.GONE && previous == State.GONE) return Result.EXPIRED
            if (state == State.READY) {
                when (bind()) {
                    null -> return Result.BOUND
                    CarWifiFailure.BIND_REFUSED, CarWifiFailure.BIND_EXCEPTION -> Unit
                    else -> return Result.KEEP
                }
            }
            previous = state
        }
        return Result.KEEP
    }

    // A redacted or transiently missing capability is common during DHCP and handoff.
    fun absent(hasCaps: Boolean, hasLink: Boolean, listed: Boolean, isDefault: Boolean, isBound: Boolean) =
        !hasCaps && !hasLink && !listed && !isDefault && !isBound

    @Suppress("DEPRECATION")
    fun inspect(cm: ConnectivityManager, network: Network, ssid: String?, owned: Boolean,
                matches: (NetworkCapabilities) -> Boolean, log: (String) -> Unit): State = try {
        val caps = cm.getNetworkCapabilities(network)
        val link = cm.getLinkProperties(network)
        val listed = network in cm.allNetworks
        val default = cm.activeNetwork
        val bound = cm.boundNetworkForProcess
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val visible = CarWifiPolicy.visibleSsid((caps?.transportInfo as? WifiInfo)?.ssid)
        val address = CarWifiPolicy.hasUsableAddress(link)
        val route = link?.routes?.any { it.destination.prefixLength > 0 && !it.hasGateway() } == true
        val state = when {
            absent(caps != null, link != null, listed, default == network, bound == network) -> State.GONE
            caps == null -> State.PENDING
            !wifi || vpn || !matches(caps) || visible != null && ssid != null && visible != ssid -> State.REJECTED
            !owned && (ssid.isNullOrBlank() || visible != ssid) -> State.PENDING
            !address || !route -> State.PENDING
            else -> State.READY
        }
        log("state=$state default=$default bound=$bound listed=$listed caps=${caps != null} wifi=$wifi vpn=$vpn " +
            "internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
            "validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
            "link=${link != null} address=$address local_route=$route ssid_visible=${visible != null} owned=$owned")
        state
    } catch (error: RuntimeException) {
        log("state=PENDING check_exception=${error.javaClass.simpleName}")
        State.PENDING
    }
}
