package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.EndpointScope

/** One per connection attempt. Never turn cached credentials into a live Bluetooth hotspot report. */
internal class AudiCachedDiscovery<N : Any>(
    // Same monotonic time base as AirplayDnsRecords, separate from the 5 s invitation timer.
    private val proofClockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    // awaitUsableEndpoint may be re-entered after an invitation interrupts
    // discovery. The successful cache association belongs to the attempt.
    private class Association<N>(val network: N, val request: Any, val selection: Long,
                                 val join: CarHotspotReconnect.CachedJoin)
    @Volatile private var association: Association<N>? = null

    fun bound(network: N, request: Any, selection: Long, join: CarHotspotReconnect.CachedJoin) {
        association = Association(network, request, selection, join)
    }

    fun joinFor(network: N, request: Any, selection: Long): CarHotspotReconnect.CachedJoin? =
        association?.takeIf { it.network == network && it.request === request && it.selection == selection }?.join

    class Window<N : Any>(
        val network: N, val listener: Long, val source: Iap2EndpointGeneration,
        val join: CarHotspotReconnect.CachedJoin?, val attempt: Long, val since: Long,
        val live: LegacyWifiAirplayFallback.Binding<N>? = null,
        val chery: Boolean = live != null,
    ) {
        var searched = false

        fun endpoint(service: AirplayServiceProbe.Endpoint, hotspotHosts: Set<String>): CarPlayEndpoint? {
            // MMI service names vary. Require the SRV responder itself to be a
            // gateway/DHCP server on this WLAN and to advertise its own address.
            if (!verifiedHotspotService(service, hotspotHosts, chery)) return null
            live?.let {
                return it.credentials.copy(airPlayPort = service.port, ipAddresses = listOf(service.host),
                    gateway = null, requiresBoundAirplayRoute = true,
                    airplayRouteBinding = io.github.hypercar.iap2.AirplayRouteBinding())
            }
            val saved = checkNotNull(join).credentials
            return CarPlayEndpoint(saved.ssid, saved.passphrase, service.port, null, null, null, listOf(service.host), null,
                requiresBoundAirplayRoute = true, requiresMatchingAirplayCredentials = true,
                sourceGeneration = source, wifiSecurityType = saved.securityType)
        }
    }

    companion object {
        fun verifiedHotspotService(service: AirplayServiceProbe.Endpoint, hotspotHosts: Set<String>,
                                   chery: Boolean = false): Boolean {
            val host = service.host
            val peer = service.srvResponder ?: return false
            if (service.port !in 1..65535 || host !in service.addresses ||
                !service.instance.trimEnd('.').endsWith("._airplay._tcp.local", true) ||
                hotspotHosts.none { EndpointScope.sameAddressOnNetwork(it, host) } ||
                (chery || ':' !in host) && service.directResponder != host) return false
            if (EndpointScope.sameAddressOnNetwork(peer, host)) {
                return !chery || host.substringAfter('%', "") == peer.substringAfter('%', "")
            }
            // #621: H3 repeats the same live PTR/SRV/A/AAAA over IPv6 during
            // collection. Use only the independently proven IPv4 hotspot address.
            return chery && ':' !in host && ':' in peer &&
                host in service.dualStackAddresses && service.dualStackAddresses.any {
                    it in service.addresses && EndpointScope.sameAddressOnNetwork(it, peer) &&
                        it.substringAfter('%', "") == peer.substringAfter('%', "")
                }
        }
    }

    @Volatile private var window: Window<N>? = null
    @Volatile private var committed: Window<N>? = null
    val dialed: Boolean get() = committed != null
    val cacheDialed: Boolean get() = committed?.join != null

    fun committedFor(network: N, route: AirplayTarget): Window<N>? = committed?.takeIf {
        it.network == network && it.source === route.sourceGeneration && it.source.authenticatedDiscoveryLink(it.attempt)
    }

    // A live 0x5703 and a cached join can replace one another before connect.
    // A cancelled browse spends neither path's single shared dial.
    fun observeChery(attempt: Long, binding: LegacyWifiAirplayFallback.Binding<N>, listener: Long?,
                     peer: String?, source: Iap2EndpointGeneration?, now: Long): Window<N>? {
        if (dialed) return null
        val credentials = binding.credentials
        if (listener == null || source == null || credentials.sourceGeneration !== source ||
            credentials.bluetoothHotspot?.peer?.equals(peer, true) != true ||
            !source.authenticatedDiscoveryLink(attempt)) {
            window = null
            return null
        }
        val old = window
        if (old != null && old.live === binding && old.listener == listener &&
            old.attempt == attempt && old.source === source) return old
        return Window(binding.network, listener, source, null, attempt, now, binding).also { window = it }
    }

    fun observe(profile: String, attempt: Long, network: N, listener: Long?, join: CarHotspotReconnect.CachedJoin,
                peer: String?, source: Iap2EndpointGeneration?, now: Long): Window<N>? {
        if (dialed) return null
        if ((profile != "audi_mib3" && profile != HeadUnitProfiles.CHERY_H3_ID) || listener == null || !join.receiver.equals(peer, true) ||
            source?.authenticatedDiscoveryLink(attempt) != true) {
            window = null
            return null
        }
        val existing = window
        val chery = profile == HeadUnitProfiles.CHERY_H3_ID
        if (existing != null && existing.chery == chery && existing.network == network && existing.listener == listener &&
            existing.attempt == attempt && existing.join === join && existing.source === source) return existing
        return Window(network, listener, source, join, attempt, now, chery = chery).also { window = it }
    }

    fun ready(expected: Window<N>, now: Long): Boolean =
        window === expected && committed == null && !expected.searched && expected.source.authenticatedDiscoveryLink(expected.attempt) &&
            now - expected.since >= 5_000L

    // Before connect, normal activation wins. After connect, the common socket
    // handoff checks the invitation/report against the already selected route.
    fun allows(expected: Window<N>, pending: () -> Boolean): Boolean =
        window === expected && expected.source.canPublish && (committed === expected || !pending())

    /** An already queued report may outlive its RFCOMM socket. It cannot
     * replace the authenticated generation used to claim the discovered FD. */
    fun confirmHandoff(target: AirplayTarget, invitedHost: String?, report: AirplayTarget?): AirplayTarget {
        val owner = committed ?: throw AirplayEndpointChanged()
        if (target.sourceGeneration !== owner.source || !owner.source.authenticatedDiscoveryLink(owner.attempt))
            throw AirplayEndpointChanged()
        val current = report?.takeIf { it.sourceGeneration === owner.source }
        if (owner.chery && current != null && target.dualStack != null) {
            // Validate ctrl independently. A verified report can supersede the
            // port even when it names only the opposite family of this peer.
            target.confirmAirplayHandoff(invitedHost, null)
            if (current.port != target.port) {
                val next = target.dualStack.cheryRedirect(target, current) ?: throw AirplayEndpointChanged()
                throw AirplayPortChanged(next)
            }
            if (target.confirmsDualStackInvite(current.host) &&
                target.verifiedNetworkHandle?.let(current::allowsNetwork) == true) return target
        }
        return target.confirmAirplayHandoff(invitedHost, current)
    }

    /** Called under the advertiser and endpoint inbox locks at socket admission. */
    fun admit(expected: Window<N>, now: Long, losses: WifiLossSnapshots<N>,
              proofExpiresAtMs: Long = Long.MAX_VALUE, pending: () -> Boolean): Boolean {
        if (losses.attempt != expected.attempt || !ready(expected, now) || pending()) return false
        // Use the same lock order as handOffControlSocket. Only claim the dial
        // here, with no socket operations or Android queries under either lock.
        var admitted = false
        expected.source.runIfCurrent {
            if (ready(expected, now)) {
                losses.claimLiveNetwork(expected.network) {
                    // A DNS deadline applies only to starting the dial, never to
                    // a connected socket being handed to the engine.
                    if (!expected.chery || proofClockMs() < proofExpiresAtMs) {
                        committed = expected
                        admitted = true
                    }
                }
            }
        }
        return admitted
    }
}
