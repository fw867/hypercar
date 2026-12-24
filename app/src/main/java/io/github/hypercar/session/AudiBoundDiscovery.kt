package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope

/** Each connection round gets a small budget, even if its network or credentials change. */
internal class AudiBoundDiscovery<N : Any> {
    val cached = AudiCachedDiscovery<N>()

    class Dial(private val preferred: AirplayTarget) {
        @Volatile private var startedIpv4 = false

        fun begin(target: AirplayTarget): Boolean {
            startedIpv4 = target.dualStack != null && preferred.sameRoute(target)
            return true
        }

        fun allowsCtrl(verifiedHost: String?): Boolean {
            val service = preferred.dualStack ?: return false
            if (!preferred.sourceIsCurrent || preferred.verifiedNetworkHandle != service.network ||
                preferred.host != service.ipv4 || preferred.port != service.port) return false
            // The independently verified dial owns its socket once started. An ACK
            // without current local-address proof cannot redirect or retire it.
            if (verifiedHost == null) return startedIpv4
            return preferred.acceptsCtrlRoute(verifiedHost, null, null)
        }
    }

    class Binding<N>(val network: N, val credentials: CarPlayEndpoint)
    private class Query(val job: Job) {
        var cancelled = false
        var started = false
    }

    @Volatile var binding: Binding<N>? = null
        private set
    @Volatile private var remaining = 3
    private var setupFailed: Binding<N>? = null
    private val activeQuery = AtomicReference<Query?>(null)

    fun bind(profile: String, network: N, credentials: CarPlayEndpoint): Binding<N>? {
        binding = if (profile == "audi_mib3" && credentials.ipAddresses.isEmpty() &&
            credentials.airPlayPort <= 0 && credentials.bluetoothHotspot != null) Binding(network, credentials) else null
        return binding
    }

    fun isCurrent(expected: Binding<N>): Boolean =
        binding === expected && expected.credentials.sourceIsCurrent

    private fun CarPlayEndpoint.live5703() = legacyWifiConfiguration && sourceGeneration != null && sourceIsCurrent

    fun needsRebind(network: N?, credentials: CarPlayEndpoint, wait: EndpointWait): Boolean =
        binding?.let {
            it.network != network || !isCurrent(it) ||
                // A preceding AP-only 0x4301 may have already advertised the same SSID.
                wait == EndpointWait.CACHE_MISS && !it.credentials.live5703() && credentials.live5703() &&
                    credentials.ipAddresses.isEmpty() && credentials.airPlayPort <= 0
        } == true

    fun bindingFor(network: N?, wait: EndpointWait, profileRequiresActivation: Boolean): Binding<N>? =
        binding?.takeIf {
            !profileRequiresActivation && it.network == network && isCurrent(it) &&
                (wait.allowProbes || wait == EndpointWait.CACHE_MISS && it.credentials.live5703())
        }

    fun mayProbe(expected: Binding<N>): Boolean =
        !cached.dialed && isCurrent(expected) && remaining > 0 && setupFailed !== expected

    fun cancelQuery(whileCurrent: () -> Boolean = { true }) {
        val query = activeQuery.get() ?: return
        val cancel = synchronized(query) {
            if (activeQuery.get() !== query || !whileCurrent()) false
            else { query.cancelled = true; true }
        }
        if (cancel) query.job.cancel()
    }

    suspend fun <T> query(expected: Binding<N>, current: () -> Boolean,
        browse: suspend (start: () -> Boolean) -> T?): T? = supervisorScope {
        lateinit var query: Query
        val job = async(start = CoroutineStart.LAZY) {
            if (!mayProbe(expected) || !current()) return@async null
            browse {
                // Read session and invitation state before taking the local query lock.
                if (!current()) false else synchronized(query) {
                    if (query.cancelled || !query.job.isActive || !mayProbe(expected)) false
                    else if (query.started) true
                    else {
                        query.started = true
                        remaining--
                        true
                    }
                }
            }
        }
        query = Query(job)
        check(activeQuery.compareAndSet(null, query))
        try {
            val result = job.await()
            if (!current() || !isCurrent(expected)) return@supervisorScope null
            synchronized(query) {
                if (query.cancelled) return@supervisorScope null
                // A failed socket setup must not cause unlimited unsent probes on the same binding.
                if (!query.started) setupFailed = expected
            }
            result
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
            if (!job.isCancelled) throw cancelled
            null
        } finally {
            activeQuery.compareAndSet(query, null)
        }
    }
}
