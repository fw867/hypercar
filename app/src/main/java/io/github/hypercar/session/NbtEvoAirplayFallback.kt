package io.github.hypercar.session

import io.github.hypercar.iap2.AirplayRouteBinding
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.EndpointScope

/** One discovery window per ID6 connection attempt, tied to a verified live iAP2 hotspot. */
internal class NbtEvoAirplayFallback<N> {
    class Binding<N>(val network: N, val credentials: CarPlayEndpoint, val boundAt: Long)

    @Volatile var binding: Binding<N>? = null
        private set
    private var browsed = false

    fun needsBinding(network: N?, credentials: CarPlayEndpoint): Boolean =
        !browsed && eligible(credentials) && (binding?.network != network ||
            binding?.credentials?.sourceGeneration !== credentials.sourceGeneration)

    fun bind(network: N, credentials: CarPlayEndpoint, now: Long) {
        if (binding?.let { it.network == network && it.credentials == credentials } == true) return
        binding = if (!browsed && eligible(credentials)) Binding(network, credentials, now) else null
    }

    private fun eligible(credentials: CarPlayEndpoint): Boolean =
        credentials.sourceGeneration != null && credentials.sourceIsCurrent &&
            credentials.bluetoothHotspot != null && !credentials.passphrase.isNullOrBlank() &&
            credentials.ipAddresses.isEmpty() && credentials.airPlayPort <= 0

    fun isCurrent(expected: Binding<N>): Boolean = binding === expected && expected.credentials.sourceIsCurrent

    fun beginBrowse(expected: Binding<N>, now: Long): Boolean {
        if (browsed || !isCurrent(expected) || now - expected.boundAt < 5_000L) return false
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
            return credentials.copy(airPlayPort = service.port, ipAddresses = hosts, gateway = null,
                requiresBoundAirplayRoute = true, airplayRouteBinding = AirplayRouteBinding())
        }
    }
}

internal fun CarPlayEndpoint.singlePreferredHost(): CarPlayEndpoint? =
    preferredAirplayHost()?.let { copy(ipAddresses = listOf(it)) }
