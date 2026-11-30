package io.github.hypercar.session

/** One direct attempt per round, after giving the normal invitation path time on the bound hotspot. */
internal class CitroenPairedReconnect<N> {
    data class Route<N>(val network: N, val ssid: String, val receiver: String, val gateway: String)

    private var pending: Route<N>? = null
    private var since = 0L
    private var attempted = false

    fun candidate(route: Route<N>?, now: Long): Route<N>? {
        if (attempted) return null
        if (route != pending) {
            pending = route
            since = now
        }
        return route?.takeIf { now - since >= INVITE_GRACE_MS }
    }

    /** Selection and mDNS can be superseded before the bound socket is ready to connect. */
    fun beginDial(route: Route<N>, now: Long): Boolean {
        if (attempted || pending != route || now - since < INVITE_GRACE_MS) return false
        attempted = true
        return true
    }

    companion object {
        const val INVITE_GRACE_MS = 3_000L

        fun pairedReceiver(
            ssid: String, networks: Set<String>, target: String?, activePeer: String?, boundReceiver: String?,
            isPaired: (String) -> Boolean,
        ): String? {
            // An explicit target does not make an SSID shared by multiple receivers unambiguous.
            val receiver = KnownCarNetworkPolicy.receiver(ssid, networks, targetMac = null) ?: return null
            return receiver.takeIf {
                target?.equals(it, ignoreCase = true) != false &&
                    activePeer?.equals(it, ignoreCase = true) != false &&
                    boundReceiver?.equals(it, ignoreCase = true) != false && isPaired(it)
            }
        }
    }
}
