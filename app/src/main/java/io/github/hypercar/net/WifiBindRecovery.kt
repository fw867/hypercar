package io.github.hypercar.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import kotlinx.coroutines.delay

/** Bind rejection alone never proves that a local-only request has expired. */
internal object WifiBindRecovery {
    enum class State { READY, PENDING, GONE, REJECTED }
    enum class Result { BOUND, KEEP, EXPIRED, REPEATED_REFUSAL }

    const val VPN_HINT = "已连接车机热点，但多次绑定失败。当前默认网络为 VPN，可能影响连接。请尝试在 VPN 分应用设置中排除 HyperCar，或暂停 VPN 后重试。"

    // Only the caller's default network matters. An installed or unrelated VPN is not evidence.
    fun defaultVpn(cm: ConnectivityManager): Long? = try {
        cm.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }?.networkHandle
    } catch (_: RuntimeException) { null }

    // Once the default changes or cannot be verified, the old VPN is no longer
    // a consistent explanation, even if its handle is visible again at the end.
    class VpnEvidence(private val initial: Long?) {
        private var stable = initial != null

        fun observe(handle: Long?) {
            if (handle != initial) stable = false
        }

        fun suspected(result: Result, finalState: State, after: Long?): Boolean =
            stable && result == Result.REPEATED_REFUSAL && finalState == State.READY && initial == after
    }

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
        var refusals = if (failure == CarWifiFailure.BIND_REFUSED) 1 else 0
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
                    CarWifiFailure.BIND_REFUSED -> refusals++
                    CarWifiFailure.BIND_EXCEPTION -> Unit
                    else -> return Result.KEEP
                }
            }
            previous = state
        }
        return if (refusals == 3 && current() && now() < deadline) Result.REPEATED_REFUSAL else Result.KEEP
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
