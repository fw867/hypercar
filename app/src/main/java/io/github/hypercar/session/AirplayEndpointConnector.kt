package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.EndpointScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AirplayHandoff(private val fromCache: Boolean, private val discoveryNetwork: Long?) {
    val requiresLiveWifi: Boolean get() = fromCache || discoveryNetwork != null

    // A cached port redial also carries the Network it must reuse. Only a fresh
    // discovery can supply this route proof for the one-shot pairing retry.
    fun confirmsDiscovery(target: AirplayTarget, network: Long): Boolean =
        !fromCache && discoveryNetwork == network && target.allowsNetwork(network)
}

internal enum class EndpointWait {
    INITIAL, CACHE_MISS, INVITATION_ONLY;

    val allowProbes: Boolean get() = this == INITIAL
}

/** Android owns the connected socket until the native start commits under the session lock. */
internal suspend fun <P, T> handOffControlSocket(
    lock: Mutex,
    credentialCommitLock: Any,
    closeUnclaimed: () -> Unit,
    checkCurrent: () -> Unit,
    prepare: () -> P,
    sourceGeneration: () -> Iap2EndpointGeneration? = { null },
    claimNetwork: ((() -> Unit) -> Boolean)? = null,
    start: (P, transfer: (() -> T) -> T) -> T,
): T {
    val context = currentCoroutineContext()
    var transferred = false
    try {
        return lock.withLock {
            context.ensureActive()
            checkCurrent()
            val prepared = prepare()
            start(prepared) { adopt ->
                synchronized(credentialCommitLock) {
                    context.ensureActive()
                    checkCurrent()
                    // Claim ownership atomically with DETECT. Native startup can
                    // wait for the previous engine, so run it outside the epoch lock.
                    val generation = sourceGeneration()
                    val claim = {
                        if (claimNetwork == null) transferred = true
                        else if (!claimNetwork { transferred = true }) throw AirplayEndpointChanged()
                    }
                    if (generation == null) claim()
                    else if (!generation.runIfCurrent(claim)) throw AirplayEndpointChanged()
                    adopt()
                }
            }
        }
    } finally {
        if (!transferred) closeUnclaimed()
    }
}

internal open class AirplayEndpointChanged : CancellationException()

internal class AirplayPortChanged(val route: AirplayTarget) : AirplayEndpointChanged()

/** Ctrl identifies the peer by address. Only a verified 0x4301 can replace its connected port. */
internal fun AirplayTarget.confirmAirplayHandoff(invitedHost: String?, report: AirplayTarget?): AirplayTarget {
    fun matchesInvite(address: String): Boolean = invitedHost == null || address == invitedHost ||
        EndpointScope.sameAddressOnNetwork(address, invitedHost)

    if (!matchesInvite(host)) throw AirplayEndpointChanged()
    val reportedRoute = report?.takeIf { matchesInvite(it.host) }
    if (reportedRoute != null) {
        if (!reportedRoute.sourceIsCurrent) throw AirplayEndpointChanged()
        if (port != reportedRoute.port && sameRoute(reportedRoute.copy(port = port))) throw AirplayPortChanged(reportedRoute)
        if (!sameRoute(reportedRoute)) throw AirplayEndpointChanged()
        return withRouteEvidence(reportedRoute)
    }
    return this
}

internal data class AirplayTarget(val host: String, val port: Int, val verifiedNetworkHandle: Long? = null,
    val sourceGeneration: Iap2EndpointGeneration? = null) {
    init { require(host.isNotBlank() && port in 1..65535) }
    val sourceIsCurrent: Boolean get() = sourceGeneration?.isCurrent != false
    fun allowsNetwork(networkHandle: Long): Boolean =
        verifiedNetworkHandle == null || verifiedNetworkHandle == networkHandle

    // A connector owns one bound Network. A report can add verification to that
    // route, but must not change the peer, explicit scope, port or verified Network.
    fun sameRoute(other: AirplayTarget): Boolean =
        port == other.port &&
            (verifiedNetworkHandle == null || other.verifiedNetworkHandle == null ||
                verifiedNetworkHandle == other.verifiedNetworkHandle) &&
            (host == other.host || host.substringAfter('%', "") == other.host.substringAfter('%', "") &&
                EndpointScope.sameAddressOnNetwork(host, other.host))

    fun withRouteEvidence(report: AirplayTarget): AirplayTarget = copy(
        verifiedNetworkHandle = report.verifiedNetworkHandle ?: verifiedNetworkHandle,
        sourceGeneration = report.sourceGeneration ?: sourceGeneration,
    )

    override fun toString() = "$host:$port"
}

/** Keep an address-only report's port paired with an address verified on the bound WLAN. */
internal fun CarPlayEndpoint.verifiedAirplayEndpoint(
    boundSsid: String?, networkHandle: Long, retiredAddresses: Set<String> = emptySet(),
    hasMatchingCredentials: Boolean = false, isOnLink: (String) -> Boolean,
): CarPlayEndpoint? {
    if (!sourceIsCurrent) return null
    if (!requiresBoundAirplayRoute) return this
    val binding = airplayRouteBinding ?: return null
    if (binding.networkHandle?.let { it != networkHandle } == true) return null
    if (ssid != null && ssid != boundSsid) return null
    if (requiresMatchingAirplayCredentials && !hasMatchingCredentials) return null
    val addresses = ipAddresses.filter { it.substringBefore('%') !in retiredAddresses && isOnLink(it) }
    if (addresses.isEmpty() || !binding.bind(networkHandle)) return null
    return copy(ipAddresses = addresses, gateway = null)
}

internal fun CarPlayEndpoint.preferredAirplayHost(): String? {
    val addresses = ipAddresses.filter { it.isNotBlank() }
    return addresses.firstOrNull { it.contains('.') && !it.contains(':') }
        ?: addresses.firstOrNull()
        ?: gateway?.takeIf { it.isNotBlank() }
}

/** A fresh dual-stack report can confirm the route of an already connected discovery socket. */
internal fun CarPlayEndpoint.hostMatchingAirplayRoute(route: AirplayTarget): String? {
    if (airPlayPort != route.port) return null
    return ipAddresses.firstOrNull { host ->
        host.isNotBlank() && route.sameRoute(AirplayTarget(host, airPlayPort, verifiedAirplayNetworkHandle, sourceGeneration))
    }
}

/** Invitations identify a host, not a port. Preserve a recent explicit SRV/iAP2 port. */
internal class AirplayEndpointHints(private val defaultPort: Int = 7000) {
    private val advertised = mutableMapOf<String, AirplayTarget>()
    private var lastInvitation: Any? = null
    /** The first existing invitation must supersede a cached/scanned endpoint too. */
    fun invitation(identity: Any, host: String): AirplayTarget? {
        if (identity === lastInvitation) return null
        lastInvitation = identity
        return invited(host)
    }
    fun advertised(target: AirplayTarget): AirplayTarget {
        advertised[EndpointScope.addressKey(target.host) ?: target.host] = target
        return target
    }
    fun invited(host: String): AirplayTarget = advertised[EndpointScope.addressKey(host) ?: host]
        ?.takeIf { it.sourceIsCurrent } ?: AirplayTarget(host, defaultPort)
}

// The inbox is FIFO. A cache probe must leave its latest 0x4301 override for
// the actual activation, even if the probe reads it just as its window expires.
internal fun java.util.concurrent.atomic.AtomicReference<CarPlayEndpoint?>.reportForAirplayDial(
    fromCache: Boolean,
): CarPlayEndpoint? = if (fromCache) get() else getAndSet(null)

/** Transport-only recovery. Does not pair, stop iAP2, or treat discovery as activation. */
internal class AirplayEndpointConnector<T>(
    private val current: () -> Boolean,
    private val now: () -> Long,
    private val open: suspend (AirplayTarget) -> T?,
    private val close: (T) -> Unit,
    private val invalidate: (AirplayTarget) -> Unit,
    private val updates: (connectedCache: AirplayTarget?) -> List<AirplayTarget>,
    private val discover: suspend (remainingMillis: Long) -> List<AirplayTarget>,
    private val pause: suspend () -> Unit,
    private val networkHandle: Long? = null,
    private val allowTarget: (AirplayTarget) -> Boolean = { true },
) {
    data class Connected<T>(val target: AirplayTarget, val socket: T)

    private fun availableTargets(targets: List<AirplayTarget>): List<AirplayTarget> =
        targets.filter { it.sourceIsCurrent && (networkHandle == null || it.allowsNetwork(networkHandle)) && allowTarget(it) }.distinct()

    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("AirPlay endpoint session expired")
    }

    /** A verified discovery route gets one dial before control returns to the invitation loop. */
    suspend fun connectOnce(target: AirplayTarget): Connected<T>? {
        checkCurrent()
        if (availableTargets(listOf(target)).isEmpty()) return null
        val socket = open(target) ?: return null
        var accepted = false
        try {
            checkCurrent()
            if (!target.sourceIsCurrent) return null
            accepted = true
            return Connected(target, socket)
        } finally {
            if (!accepted) close(socket)
        }
    }

    suspend fun connect(initial: List<AirplayTarget>, windowMillis: Long, fromCache: Boolean = false): Connected<T>? {
        val deadline = now() + windowMillis
        var candidates = availableTargets(initial)
        var discovered = emptyList<AirplayTarget>()
        var nextDiscoveryAt = now()
        var attempted = false
        val invalidated = mutableSetOf<AirplayTarget>()
        // A live activation owns its own invitation, validation and dial window. Only
        // reuse a cache dial if it already connected to the route just confirmed.
        // A verified SRV answer on this network already superseded the cache.
        fun freshTargets(connected: AirplayTarget? = null): List<AirplayTarget>? {
            val fresh = availableTargets(updates(connected.takeIf { fromCache }))
            if (fromCache && connected != null && fresh.none(connected::sameRoute)) {
                // The socket is already open. A verified same-host port change
                // must use the same single redial as a change during native prepare.
                fresh.firstOrNull { it.sourceGeneration != null && connected.sameRoute(it.copy(port = connected.port)) }
                    ?.let { throw AirplayPortChanged(it) }
            }
            if (fromCache && fresh.isNotEmpty() &&
                fresh.none { connected?.sameRoute(it) == true || it in discovered }) return null
            return fresh
        }
        retry@ while (candidates.isNotEmpty()) {
            checkCurrent()
            if (attempted && now() >= deadline) return null
            val fresh = freshTargets() ?: return null
            if (fresh.isNotEmpty()) candidates = fresh
            for (target in candidates) {
                checkCurrent()
                if (!target.sourceIsCurrent || !allowTarget(target)) continue
                if (attempted && now() >= deadline) return null
                attempted = true
                val socket = open(target)
                if (socket != null) {
                    var accepted = false
                    try {
                        checkCurrent()
                        val arrived = freshTargets(target) ?: return null
                        checkCurrent()
                        val report = arrived.firstOrNull(target::sameRoute)
                        // The cache retry window limits dialing. A live confirmation of this
                        // already-connected FD at the deadline must not trigger another dial.
                        if (now() >= deadline && !(fromCache && report != null)) return null
                        if (arrived.isNotEmpty() && (report == null || !target.sourceIsCurrent)) {
                            candidates = arrived
                            continue@retry
                        }
                        val selected = report?.let(target::withRouteEvidence) ?: target
                        if (!target.sourceIsCurrent || !selected.sourceIsCurrent) continue
                        accepted = true
                        return Connected(selected, socket)
                    } finally {
                        if (!accepted) close(socket)
                    }
                }
                checkCurrent()
                if (target.sourceIsCurrent && invalidated.add(target)) invalidate(target)
                // Fresh invitation/iAP2 parameters take precedence over old fallback ports.
                val arrived = freshTargets() ?: return null
                if (arrived.isNotEmpty() && arrived != candidates) { candidates = arrived; continue@retry }
            }
            checkCurrent()
            val arrived = freshTargets() ?: return null
            if (arrived.isNotEmpty() && arrived != candidates) { candidates = arrived; continue }
            val beforeDiscovery = now()
            if (beforeDiscovery >= deadline) return null
            if (beforeDiscovery >= nextDiscoveryAt) {
                val resolved = availableTargets(discover(deadline - beforeDiscovery))
                checkCurrent()
                if (resolved.isNotEmpty()) discovered = resolved
                nextDiscoveryAt = now() + DISCOVERY_RETRY_INTERVAL_MILLIS
                val newest = freshTargets() ?: return null
                if (newest.isNotEmpty() && newest != candidates) { candidates = newest; continue }
                if (newest.isEmpty() && resolved.isNotEmpty() && resolved != candidates) { candidates = resolved; continue }
            }
            if (now() >= deadline) return null
            pause()
        }
        return null
    }

    private companion object {
        const val DISCOVERY_RETRY_INTERVAL_MILLIS = 400L
    }
}
