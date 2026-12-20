package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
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

    class PortRedial<N : Any>(
        val network: N, val carSelection: Long, val binding: Binding<N>?,
        val route: AirplayTarget, invitation: CtrlInvitation<N>?,
    ) {
        @Volatile var invitation = invitation
            private set
        @Volatile var cacheReport: CarPlayEndpoint? = null
            private set
        @Volatile var cacheAcks: List<CtrlInvitation<N>> = emptyList()
            private set
        @Volatile var attempted = false
            private set

        // Both activation sources are serialized by the caller at the actual connect boundary.
        fun begin(currentInvite: CtrlInvitation<N>? = invitation, report: CarPlayEndpoint? = null,
                  acknowledged: List<CtrlInvitation<N>> = emptyList()): Boolean {
            if (attempted || !route.sourceIsCurrent) return false
            if (binding == null) {
                if (report?.sourceGeneration !== route.sourceGeneration ||
                    report?.hostMatchingAirplayRoute(route) == null) return false
                cacheReport = report
                cacheAcks = acknowledged
            }
            invitation = currentInvite
            attempted = true
            return true
        }

        fun confirms(latest: AirplayTarget?): Boolean = route.sourceIsCurrent && latest != null &&
            latest.sourceGeneration === route.sourceGeneration && route.sameRoute(latest)

        // Cache handoffs consume their exact FIFO batch. A later 0x4301 on
        // the same link can legitimately retry a receiver that was not ready.
        fun matches(endpoint: CarPlayEndpoint): Boolean = binding != null && endpoint.airPlayPort == route.port &&
            endpoint.sourceGeneration === route.sourceGeneration &&
            endpoint.hostMatchingAirplayRoute(route) != null

        fun matches(target: AirplayTarget, invite: CtrlInvitation<N>?): Boolean =
            binding != null && (invite == null || invite === invitation) &&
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
                          invitation: CtrlInvitation<N>?, fromCache: Boolean = false): PortRedial<N>? {
        // A remembered socket has a verified live 0x4301 but need not have a legacy 0x5703.
        val owner = if (fromCache) null else
            binding?.takeIf { it.network == network && isCurrent(it, carSelection) } ?: return null
        if (route.sourceGeneration == null || !route.sourceIsCurrent ||
            (!fromCache && portRedial?.binding != null) || attemptedPortRedial(network, carSelection) != null)
            return null
        return PortRedial(network, carSelection, owner, route, invitation).also { portRedial = it }
    }

    fun attemptedPortRedial(network: N?, carSelection: Long): PortRedial<N>? = portRedial?.takeIf {
        it.attempted && it.network == network && it.carSelection == carSelection &&
            (it.binding == null || isCurrent(it.binding, carSelection)) && it.route.sourceIsCurrent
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

    enum class ResponderPolicy {
        HOTSPOT_ONLY, MISSING_HOTSPOT_HOSTS, WIRELESS_BOX;

        companion object {
            fun forProfile(profileId: String, hostsKnown: Boolean) = when {
                profileId == HeadUnitProfiles.WIRELESS_BOX_ID -> WIRELESS_BOX
                profileId == HeadUnitProfiles.BMW_ID85.id && !hostsKnown -> MISSING_HOTSPOT_HOSTS
                else -> HOTSPOT_ONLY
            }
        }
    }

    companion object {
        /** The receiver's own live PTR/SRV/A proof never authorizes sibling addresses. */
        fun endpoint(credentials: CarPlayEndpoint, service: AirplayServiceProbe.Endpoint,
                     hotspotHosts: Set<String>, policy: ResponderPolicy = ResponderPolicy.HOTSPOT_ONLY): CarPlayEndpoint? {
            if (service.port !in 1..65535 ||
                !service.instance.trimEnd('.').equals("carplay._airplay._tcp.local", ignoreCase = true)) return null
            if (policy == ResponderPolicy.WIRELESS_BOX && service.directResponder != null) {
                val peer = service.directResponder
                if (peer != service.host || peer !in service.addresses || ':' in peer ||
                    EndpointScope.invitationHost(peer) != peer) return null
                return boundEndpoint(credentials, service.port, listOf(peer))
            }
            val hosts = service.addresses.filter { address ->
                if (hotspotHosts.isEmpty()) policy == ResponderPolicy.MISSING_HOTSPOT_HOSTS && service.directResponder == address
                else hotspotHosts.any { EndpointScope.sameAddressOnNetwork(it, address) }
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
