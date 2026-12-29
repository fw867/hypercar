package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.AirplayRouteBinding
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import io.github.hypercar.net.EndpointScope
import java.net.Inet4Address
import java.net.InetAddress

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

    // H3: Android route checks may block. Only compare the verified report and
    // commit under the publisher locks. A second change leaves activation queued.
    fun admitVerifiedRedial(
        advertiser: Any, inbox: Any, report: () -> CarPlayEndpoint?,
        verify: (CarPlayEndpoint) -> Boolean, commit: (CarPlayEndpoint) -> Boolean,
    ): Boolean {
        repeat(2) {
            val snapshot = report() ?: return false
            if (!verify(snapshot)) return false
            synchronized(advertiser) {
                synchronized(inbox) {
                    if (report() === snapshot) return commit(snapshot)
                }
            }
        }
        return false
    }

    class PortRedial<N : Any>(
        val network: N, val carSelection: Long, val binding: Binding<N>?,
        val route: AirplayTarget, invitation: CtrlInvitation<N>?,
        private val authenticated: AudiCachedDiscovery.Window<N>? = null,
    ) {
        @Volatile var invitation = invitation
            private set
        @Volatile var cacheReport: CarPlayEndpoint? = null
            private set
        @Volatile var cacheAcks: List<CtrlInvitation<N>> = emptyList()
            private set
        var ctrlBoundary: CtrlInvitationInbox.RedialBoundary<N, CtrlInvitation<N>>? = null
            private set
        private var ownerLosses: WifiLossSnapshots<N>? = null
        private var retired = false
        @Volatile var attempted = false
            private set

        val currentSource: Boolean get() = route.sourceIsCurrent && (authenticated == null ||
            authenticated.source.authenticatedDiscoveryLink(authenticated.attempt))

        fun matchesPeer(host: String): Boolean = route.host == host || EndpointScope.sameAddressOnNetwork(route.host, host) ||
            (authenticated?.chery == true && route.confirmsDualStackInvite(host))

        // Both activation sources are serialized by the caller at the actual connect boundary.
        fun begin(currentInvite: CtrlInvitation<N>? = invitation, report: CarPlayEndpoint? = null,
                  acknowledged: List<CtrlInvitation<N>> = emptyList()): Boolean {
            if (attempted || !currentSource) return false
            if (binding == null || authenticated != null) {
                if (report?.sourceGeneration !== route.sourceGeneration ||
                    report?.hostMatchingAirplayRoute(route) == null) return false
                cacheReport = report
                cacheAcks = acknowledged
            }
            invitation = currentInvite
            attempted = true
            return true
        }

        // Called with the advertiser and endpoint inbox locked, after route verification.
        fun beginAuthenticated(losses: WifiLossSnapshots<N>, invite: CtrlInvitation<N>?,
                               report: CarPlayEndpoint, acks: List<CtrlInvitation<N>>,
                               boundary: CtrlInvitationInbox.RedialBoundary<N, CtrlInvitation<N>>? = null): Boolean {
            val owner = authenticated ?: return false
            if (losses.attempt != owner.attempt || invite?.isOn(network) == false ||
                (owner.chery && invite != null && !matchesPeer(invite.host))) return false
            var admitted = false
            owner.source.runIfCurrent {
                losses.claimLiveNetwork(network) {
                    admitted = begin(invite, report, acks)
                    if (admitted) {
                        ctrlBoundary = boundary
                        ownerLosses = losses
                    }
                }
            }
            return admitted
        }

        // Caller holds the advertiser and endpoint inbox locks. The old failure must
        // never consume evidence from a new listener, Bluetooth link or network.
        fun retireAuthenticated(losses: WifiLossSnapshots<N>, cleanup: () -> Unit): Boolean {
            val owner = authenticated ?: return false
            if (ownerLosses !== losses || retired || !currentSource) return false
            var done = false
            owner.source.runIfCurrent {
                losses.claimLiveNetwork(network) {
                    if (!retired && currentSource) {
                        retired = true
                        cleanup()
                        done = true
                    }
                }
            }
            return done
        }

        fun acceptsFresh(report: CarPlayEndpoint?): Boolean =
            authenticated != null && retired && currentSource && report != null && report !== cacheReport &&
                report.sourceGeneration === route.sourceGeneration && report.hostMatchingAirplayRoute(route) != null

        fun successor(report: CarPlayEndpoint, losses: WifiLossSnapshots<N>): PortRedial<N>? {
            if (losses !== ownerLosses || !acceptsFresh(report) || losses.observedNetworkLoss(network)) return null
            return PortRedial(network, carSelection, binding, route, null, authenticated)
        }

        private fun samePortAlias(target: AirplayTarget): Boolean = authenticated?.chery == true &&
            route.port == target.port && route.verifiedNetworkHandle?.let(target::allowsNetwork) == true &&
            route.confirmsDualStackInvite(target.host)

        fun confirms(latest: AirplayTarget?): Boolean = currentSource && latest != null &&
            latest.sourceGeneration === route.sourceGeneration &&
            (route.sameRoute(latest) || attempted && samePortAlias(latest))

        // Cache handoffs consume their exact FIFO batch. A later 0x4301 on
        // the same link can legitimately retry a receiver that was not ready.
        // Only a newly dequeued, verified report can reopen the failed H3 port.
        // A merged copy or retained route alone is not a fresh activation.
        fun matches(endpoint: CarPlayEndpoint, arrival: CarPlayEndpoint? = null): Boolean {
            return (binding != null || authenticated != null) && endpoint.sourceGeneration === route.sourceGeneration &&
                endpoint.hostMatchingAirplayRoute(route) != null && !acceptsFresh(arrival)
        }

        fun matches(target: AirplayTarget, invite: CtrlInvitation<N>?): Boolean =
            (binding != null || authenticated != null) && (invite == null || invite === invitation) &&
                (target.sourceGeneration == null || target.sourceGeneration === route.sourceGeneration) &&
                (route.sameRoute(target) || samePortAlias(target))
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

    fun isCurrent(expected: Binding<N>): Boolean = binding === expected && expected.credentials.sourceIsCurrent

    fun isCurrent(expected: Binding<N>, carSelection: Long): Boolean =
        isCurrent(expected) && expected.carSelection == carSelection

    fun reservePortRedial(network: N, carSelection: Long, route: AirplayTarget,
                          invitation: CtrlInvitation<N>?, fromCache: Boolean = false,
                          authenticated: AudiCachedDiscovery<N>? = null): PortRedial<N>? {
        if (authenticated != null) {
            val window = authenticated.committedFor(network, route) ?: return null
            if (fromCache || window.live?.let { !isCurrent(it, carSelection) } == true ||
                attemptedPortRedial(network, carSelection) != null) return null
            return PortRedial(network, carSelection, window.live, route, invitation, window).also { portRedial = it }
        }
        // A remembered socket has a verified live 0x4301 but need not have a legacy 0x5703.
        val owner = if (fromCache) null else
            binding?.takeIf { it.network == network && isCurrent(it, carSelection) } ?: return null
        if (route.sourceGeneration == null || !route.sourceIsCurrent ||
            (!fromCache && portRedial?.binding != null) || attemptedPortRedial(network, carSelection) != null)
            return null
        return PortRedial(network, carSelection, owner, route, invitation).also { portRedial = it }
    }

    // A fresh activation is one dial, even if ctrl and iAP2 both reported it.
    // Replace the failed reservation only at connect, after rechecking the latest report.
    fun admitSuccessor(previous: PortRedial<N>, next: PortRedial<N>, report: CarPlayEndpoint,
                       admit: () -> Boolean): Boolean {
        if (portRedial !== previous || !previous.acceptsFresh(report) || !admit()) return false
        portRedial = next
        return true
    }

    fun attemptedPortRedial(network: N?, carSelection: Long): PortRedial<N>? = portRedial?.takeIf {
        it.attempted && it.network == network && it.carSelection == carSelection &&
            (it.binding == null || isCurrent(it.binding, carSelection)) && it.currentSource
    }

    fun observeListener(expected: Binding<N>, generation: Long?, now: Long) {
        if (!isCurrent(expected) || listenerGeneration == generation) return
        listenerGeneration = generation
        listeningSince = generation?.let { now }
    }

    fun readyToBrowse(expected: Binding<N>, now: Long): Boolean {
        val readyAt = listeningSince ?: return false
        return !browsed && isCurrent(expected) && now - readyAt >= 5_000L
    }

    fun beginBrowse(expected: Binding<N>, now: Long, invitationPending: Boolean): Boolean {
        if (invitationPending || !readyToBrowse(expected, now)) return false
        browsed = true
        return true
    }

    enum class ResponderPolicy {
        HOTSPOT_ONLY, MISSING_FAMILY, WIRELESS_BOX;

        companion object {
            fun forProfile(profileId: String) = when {
                HeadUnitProfiles.isWirelessAdapter(profileId) -> WIRELESS_BOX
                profileId == HeadUnitProfiles.AUDI_MIB3.id || profileId == HeadUnitProfiles.CHERY_H3_ID -> HOTSPOT_ONLY
                else -> MISSING_FAMILY
            }
        }
    }

    companion object {
        private fun eligible(credentials: CarPlayEndpoint): Boolean =
            credentials.legacyWifiConfiguration && credentials.sourceGeneration != null && credentials.sourceIsCurrent &&
                !credentials.fromInvite && !credentials.proactive &&
                credentials.bluetoothHotspot != null && credentials.passphrase != null &&
                credentials.ipAddresses.isEmpty() && credentials.airPlayPort <= 0

        private fun unicast(address: InetAddress) = !address.isAnyLocalAddress && !address.isLoopbackAddress &&
            !address.isMulticastAddress && address.hostAddress != "255.255.255.255"

        private fun validSender(peer: String): Boolean {
            // Exclude names before numeric parsing. Link-local v6 comes from the bound socket with a scope ID.
            if (EndpointScope.invitationHost(peer) != peer) return false
            val ip = try { InetAddress.getByName(peer.substringBefore('%')) }
                catch (_: java.net.UnknownHostException) { return false }
            if (!unicast(ip) || (ip is Inet4Address) != (':' !in peer)) return false
            return if (ip !is Inet4Address && ip.isLinkLocalAddress)
                (peer.substringAfter('%', "").toIntOrNull() ?: 0) > 0 else '%' !in peer
        }

        /** A routed public resolver cannot identify the vehicle. DHCP fills only a missing IPv4 family. */
        fun hotspotHosts(gateways: List<InetAddress>, dns: List<InetAddress>, dhcp: Inet4Address?,
                         onLink: (String) -> Boolean): Set<String> {
            fun usable(address: InetAddress): String? = address.hostAddress?.takeIf { unicast(address) && onLink(it) }
            val hosts = (gateways + dns).mapNotNullTo(linkedSetOf(), ::usable)
            if (hosts.none { ':' !in it } && dhcp != null) usable(dhcp)?.let(hosts::add)
            return hosts
        }

        /** The receiver's own live PTR/SRV/A or AAAA proof never authorizes sibling addresses. */
        fun endpoint(credentials: CarPlayEndpoint, service: AirplayServiceProbe.Endpoint,
                     hotspotHosts: Set<String>, policy: ResponderPolicy = ResponderPolicy.HOTSPOT_ONLY,
                     report: (String) -> Unit = {}): CarPlayEndpoint? {
            fun reject(reason: String): CarPlayEndpoint? { report(reason); return null }
            if (service.port !in 1..65535) return reject("invalid_port")
            if (!service.instance.trimEnd('.').equals("carplay._airplay._tcp.local", ignoreCase = true))
                return reject("other_instance")
            if (policy == ResponderPolicy.WIRELESS_BOX && service.directResponder != null) {
                val peer = service.directResponder
                if (peer != service.host || peer !in service.addresses || ':' in peer ||
                    EndpointScope.invitationHost(peer) != peer) return reject("sender_mismatch")
                report("verified_sender")
                return boundEndpoint(credentials, service.port, listOf(peer))
            }
            val hosts = service.addresses.filter { address ->
                hotspotHosts.any { EndpointScope.sameAddressOnNetwork(it, address) }
            }.distinctBy(EndpointScope::addressKey)
            if (hosts.isNotEmpty()) {
                report("hotspot_match")
                return boundEndpoint(credentials, service.port, hosts)
            }
            if (policy != ResponderPolicy.MISSING_FAMILY) return reject("no_hotspot_match")
            if (!eligible(credentials)) return reject("stale_credentials")
            val peer = service.directResponder ?: return reject("missing_sender_proof")
            if (peer != service.host || peer !in service.addresses || service.targetHost.isBlank() ||
                !validSender(peer)) return reject("sender_mismatch")
            if (hotspotHosts.any { (':' in it) == (':' in peer) }) return reject("family_host_mismatch")
            report("verified_sender")
            return boundEndpoint(credentials, service.port, listOf(peer))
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
