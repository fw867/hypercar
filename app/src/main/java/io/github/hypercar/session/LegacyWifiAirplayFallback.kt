package io.github.hypercar.session

import io.github.hypercar.iap2.AirplayRouteBinding
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.EndpointScope
import java.net.Inet4Address

/** One discovery window per connection attempt, tied to a verified live 0x5703 hotspot. */
internal class LegacyWifiAirplayFallback<N : Any> {
    class Binding<N>(val network: N, val credentials: CarPlayEndpoint, val carSelection: Long)

    /** Normal activation wins up to the connect boundary. Once committed, reuse a matching socket. */
    class Dial {
        @Volatile private var started = false

        fun allows(activationPending: () -> Boolean): Boolean = started || !activationPending()

        // The caller holds the same locks used to accept ctrl and iAP2 activation.
        fun begin(activationPending: () -> Boolean): Boolean {
            if (started || activationPending()) return false
            started = true
            return true
        }
    }

    class PortRedial<N : Any>(val binding: Binding<N>, val route: AirplayTarget, val invitation: CtrlInvitation<N>?) {
        @Volatile var attempted = false
            private set

        fun begin(): Boolean {
            if (attempted) return false
            attempted = true
            return true
        }

        fun matches(endpoint: CarPlayEndpoint): Boolean = endpoint.airPlayPort == route.port &&
            endpoint.sourceGeneration === route.sourceGeneration &&
            endpoint.hostMatchingAirplayRoute(route) != null

        fun matches(target: AirplayTarget, invite: CtrlInvitation<N>?): Boolean =
            (invite == null || invite === invitation) &&
                (target.sourceGeneration == null || target.sourceGeneration === route.sourceGeneration) &&
                route.sameRoute(target)
    }

    @Volatile var binding: Binding<N>? = null
        private set
    private var browsed = false
    private var listenerGeneration: Long? = null
    private var listeningSince: Long? = null
    @Volatile private var portRedial: PortRedial<N>? = null
    val ownsDiscoveryWindow: Boolean get() = binding != null || browsed

    fun needsBinding(network: N?, credentials: CarPlayEndpoint, carSelection: Long): Boolean =
        !browsed && eligible(credentials) && (binding?.network != network || binding?.credentials != credentials ||
            binding?.carSelection != carSelection)

    fun bind(network: N, credentials: CarPlayEndpoint, carSelection: Long) {
        if (binding?.let { it.network == network && it.credentials == credentials && it.carSelection == carSelection } == true) return
        binding = if (!browsed && eligible(credentials)) Binding(network, credentials, carSelection) else null
        listenerGeneration = null
        listeningSince = null
    }

    private fun eligible(credentials: CarPlayEndpoint): Boolean =
        credentials.legacyWifiConfiguration && credentials.sourceGeneration != null && credentials.sourceIsCurrent &&
            !credentials.fromInvite && !credentials.proactive &&
            credentials.bluetoothHotspot != null && credentials.passphrase != null &&
            credentials.ipAddresses.isEmpty() && credentials.airPlayPort <= 0

    fun isCurrent(expected: Binding<N>): Boolean = binding === expected && expected.credentials.sourceIsCurrent

    fun isCurrent(expected: Binding<N>, carSelection: Long): Boolean =
        isCurrent(expected) && expected.carSelection == carSelection

    fun reservePortRedial(network: N, carSelection: Long, route: AirplayTarget,
                          invitation: CtrlInvitation<N>?): PortRedial<N>? {
        val owner = binding?.takeIf { it.network == network && isCurrent(it, carSelection) } ?: return null
        if (portRedial != null || route.sourceGeneration == null || !route.sourceIsCurrent) return null
        return PortRedial(owner, route, invitation).also { portRedial = it }
    }

    fun attemptedPortRedial(network: N?, carSelection: Long): PortRedial<N>? = portRedial?.takeIf {
        it.attempted && it.binding.network == network && isCurrent(it.binding, carSelection) && it.route.sourceIsCurrent
    }

    fun observeListener(expected: Binding<N>, generation: Long?, now: Long) {
        if (!isCurrent(expected) || listenerGeneration == generation) return
        listenerGeneration = generation
        listeningSince = generation?.let { now }
    }

    fun beginBrowse(expected: Binding<N>, now: Long, invitationPending: Boolean): Boolean {
        val readyAt = listeningSince ?: return false
        if (browsed || invitationPending || !isCurrent(expected) || now - readyAt < 5_000L) return false
        browsed = true
        return true
    }

    companion object {
        /** Require the actual CarPlay service and a host supplied by the verified hotspot's link properties. */
        fun endpoint(credentials: CarPlayEndpoint, service: AirplayServiceProbe.Endpoint,
                     hotspotHosts: Set<String>): CarPlayEndpoint? {
            if (service.port !in 1..65535 ||
                !service.instance.trimEnd('.').equals("carplay._airplay._tcp.local", ignoreCase = true)) return null
            val hosts = service.addresses.filter { address ->
                hotspotHosts.any { EndpointScope.sameAddressOnNetwork(it, address) }
            }.distinctBy(EndpointScope::addressKey)
            if (hosts.isEmpty()) return null
            return boundEndpoint(credentials, service.port, hosts)
        }

        fun gatewayEndpoint(credentials: CarPlayEndpoint, gateway: Inet4Address, port: Int): CarPlayEndpoint? {
            if (gateway.isAnyLocalAddress || gateway.isLoopbackAddress || gateway.isMulticastAddress || port !in 1..65535)
                return null
            val host = gateway.hostAddress ?: return null
            return boundEndpoint(credentials, port, listOf(host))
        }

        private fun boundEndpoint(credentials: CarPlayEndpoint, port: Int, hosts: List<String>): CarPlayEndpoint =
            credentials.copy(airPlayPort = port, ipAddresses = hosts, gateway = null,
                requiresBoundAirplayRoute = true, airplayRouteBinding = AirplayRouteBinding())
    }
}

internal fun CarPlayEndpoint.singlePreferredHost(): CarPlayEndpoint? =
    preferredAirplayHost()?.let { copy(ipAddresses = listOf(it)) }

internal class LegacyWifiPortChanged(val route: AirplayTarget) : AirplayEndpointChanged()

/** Ctrl identifies the peer by address. Only a verified 0x4301 can replace its connected port. */
internal fun AirplayTarget.confirmLegacyWifiHandoff(invitedHost: String?, report: AirplayTarget?): AirplayTarget {
    fun matchesInvite(address: String): Boolean = invitedHost == null || address == invitedHost ||
        EndpointScope.sameAddressOnNetwork(address, invitedHost)

    if (!matchesInvite(host)) throw AirplayEndpointChanged()
    val reportedRoute = report?.takeIf { matchesInvite(it.host) }
    if (reportedRoute != null) {
        if (!reportedRoute.sourceIsCurrent) throw AirplayEndpointChanged()
        if (port != reportedRoute.port && sameRoute(reportedRoute.copy(port = port))) throw LegacyWifiPortChanged(reportedRoute)
        if (!sameRoute(reportedRoute)) throw AirplayEndpointChanged()
        return withRouteEvidence(reportedRoute)
    }
    return this
}
