package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.EndpointScope

/** One per connection attempt. Never turn cached credentials into a live Bluetooth hotspot report. */
internal class AudiCachedDiscovery<N> {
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

    class Window<N>(
        val network: N, val listener: Long, val source: Iap2EndpointGeneration,
        val join: CarHotspotReconnect.CachedJoin, val attempt: Long, val since: Long,
    ) {
        var searched = false

        fun endpoint(service: AirplayServiceProbe.Endpoint, hotspotHosts: Set<String>): CarPlayEndpoint? {
            // MMI service names vary. Require the SRV responder itself to be a
            // gateway/DHCP server on this WLAN and to advertise its own address.
            val host = service.host
            if (service.port !in 1..65535 || host !in service.addresses ||
                !service.instance.trimEnd('.').endsWith("._airplay._tcp.local", true) ||
                hotspotHosts.none { EndpointScope.sameAddressOnNetwork(it, host) } ||
                service.srvResponder?.let { EndpointScope.sameAddressOnNetwork(it, host) } != true ||
                ':' !in host && service.directResponder != host) return null
            val saved = join.credentials
            return CarPlayEndpoint(saved.ssid, saved.passphrase, service.port, null, null, null, listOf(host), null,
                requiresBoundAirplayRoute = true, requiresMatchingAirplayCredentials = true,
                sourceGeneration = source, wifiSecurityType = saved.securityType)
        }
    }

    private var window: Window<N>? = null
    private var committed: Window<N>? = null
    val dialed: Boolean get() = committed != null

    fun observe(profile: String, attempt: Long, network: N, listener: Long?, join: CarHotspotReconnect.CachedJoin,
                peer: String?, source: Iap2EndpointGeneration?, now: Long): Window<N>? {
        if (dialed) return null
        if (profile != "audi_mib3" || listener == null || !join.receiver.equals(peer, true) ||
            source?.authenticatedAudiLink(attempt) != true) {
            window = null
            return null
        }
        val existing = window
        if (existing != null && existing.network == network && existing.listener == listener &&
            existing.join === join && existing.source === source) return existing
        return Window(network, listener, source, join, attempt, now).also { window = it }
    }

    fun ready(expected: Window<N>, now: Long): Boolean =
        window === expected && committed == null && !expected.searched && expected.source.authenticatedAudiLink(expected.attempt) &&
            now - expected.since >= 5_000L

    // Before connect, normal activation wins. After connect, the common socket
    // handoff checks the invitation/report against the already selected route.
    fun allows(expected: Window<N>, pending: () -> Boolean): Boolean =
        window === expected && expected.source.canPublish && (committed === expected || !pending())

    /** An already queued report may outlive its RFCOMM socket. It cannot
     * replace the authenticated generation used to claim the discovered FD. */
    fun confirmHandoff(target: AirplayTarget, invitedHost: String?, report: AirplayTarget?): AirplayTarget {
        val owner = committed ?: throw AirplayEndpointChanged()
        if (target.sourceGeneration !== owner.source || !owner.source.authenticatedAudiLink(owner.attempt))
            throw AirplayEndpointChanged()
        return target.confirmAirplayHandoff(invitedHost, report?.takeIf { it.sourceGeneration === owner.source })
    }

    /** Called under the advertiser and endpoint inbox locks at socket admission. */
    fun admit(expected: Window<N>, now: Long, losses: WifiLossSnapshots<N>, pending: () -> Boolean): Boolean {
        if (losses.attempt != expected.attempt || !ready(expected, now) || pending()) return false
        // Use the same lock order as handOffControlSocket. Only claim the dial
        // here, with no socket operations or Android queries under either lock.
        var admitted = false
        expected.source.runIfCurrent {
            if (ready(expected, now)) {
                admitted = losses.claimLiveNetwork(expected.network) { committed = expected }
            }
        }
        return admitted
    }
}
