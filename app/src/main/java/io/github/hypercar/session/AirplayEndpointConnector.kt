package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.EndpointScope
import io.github.hypercar.net.AirplayServiceProbe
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

/** One live SRV result on one WLAN. Never persisted or used to equate unrelated iAP2 routes. */
internal class DualStackAirplayService private constructor(
    val network: Long, val port: Int, val ipv4: String, private val ipv6: Set<String>,
    // H3 only. Pin the IPv6 hotspot or the explicit 0x4301 redirect.
    // The other family confirms the peer but never authorizes another dial.
    private val pinnedHost: String? = null,
) {
    val dialHost get() = pinnedHost ?: ipv4

    fun confirms(target: AirplayTarget, invite: String, handle: Long): Boolean {
        if (handle != network || !target.allowsNetwork(network) || target.port != port) return false
        if (target.host != dialHost) return false
        return if (target.host == ipv4) ':' in invite && EndpointScope.addressKey(invite) in ipv6
        else EndpointScope.sameAddressOnNetwork(ipv4, invite)
    }

    fun cheryRedirect(connected: AirplayTarget, reported: AirplayTarget): AirplayTarget? {
        if (connected.dualStack !== this || connected.verifiedNetworkHandle != network ||
            connected.port != port || reported.port == port || !reported.allowsNetwork(network) ||
            connected.sourceGeneration == null || reported.sourceGeneration !== connected.sourceGeneration ||
            !connected.sourceIsCurrent || !(connected.sameRoute(reported.copy(port = port)) ||
                confirms(connected, reported.host, network))) return null
        return reported.copy(verifiedNetworkHandle = network, dualStack =
            DualStackAirplayService(network, reported.port, ipv4, ipv6, reported.host))
    }

    fun fallback(failed: AirplayTarget?, invite: String, handle: Long): AirplayTarget? {
        if (failed == null || !failed.sourceIsCurrent || !failed.allowsNetwork(handle) || failed.port != port ||
            !EndpointScope.sameAddressOnNetwork(failed.host, invite)) return null
        val alternate = AirplayTarget(ipv4, port, handle, failed.sourceGeneration, this, fallbackFrom = invite)
        return alternate.takeIf { confirms(it, invite, handle) }
    }

    /** Only a live 0x4301 naming this IPv4 address may move the proven pair to another port. */
    fun reconcileFallback(route: AirplayTarget, invite: String?, report: CarPlayEndpoint): AirplayTarget? {
        if (route.fallbackFrom == null || invite == null || !route.confirmsDualStackInvite(invite) ||
            !report.sourceIsCurrent || report.verifiedAirplayNetworkHandle?.let { it != network } == true ||
            route.sourceGeneration != null && report.sourceGeneration !== route.sourceGeneration) return null
        val samePort = report.airPlayPort == port
        val namesV4 = report.ipAddresses.any { EndpointScope.sameAddressOnNetwork(it, ipv4) }
        if (!namesV4 && !(samePort && report.ipAddresses.any { EndpointScope.sameAddressOnNetwork(it, invite) })) return null
        if (!samePort && report.sourceGeneration == null) return null
        val proof = if (samePort) this else DualStackAirplayService(network, report.airPlayPort, ipv4, ipv6)
        return route.copy(port = report.airPlayPort, sourceGeneration = report.sourceGeneration, dualStack = proof)
    }

    companion object {
        fun verified(service: AirplayServiceProbe.Endpoint, network: Long, chery: Boolean = false,
                     onLink: (String) -> Boolean): DualStackAirplayService? {
            if (service.instance.isBlank() || service.targetHost.isBlank() || service.port !in 1..65535) return null
            val live = service.dualStackAddresses.filter { it in service.addresses && onLink(it) }
            val v4 = live.singleOrNull { ':' !in it && EndpointScope.addressKey(it) != null } ?: return null
            val v6 = live.filter { ':' in it }.mapNotNull(EndpointScope::addressKey).toSet()
            if (v6.isEmpty()) return null
            val pinned = service.host.takeIf { chery && ':' in it }
            if (pinned != null && (pinned !in live || pinned != service.directResponder ||
                    pinned != service.srvResponder || EndpointScope.addressKey(pinned) !in v6)) return null
            return DualStackAirplayService(network, service.port, v4, v6, pinned)
        }
    }
}

/** Ctrl identifies the peer by address. Only a verified 0x4301 can replace its connected port. */
internal fun AirplayTarget.confirmAirplayHandoff(invitedHost: String?, report: AirplayTarget?): AirplayTarget {
    fun matchesInvite(address: String): Boolean = invitedHost == null || address == invitedHost ||
        EndpointScope.sameAddressOnNetwork(address, invitedHost)

    if (!matchesInvite(host) && !confirmsDualStackInvite(invitedHost)) throw AirplayEndpointChanged()
    val reportedRoute = report?.takeIf { matchesInvite(it.host) ||
        confirmsDualStackInvite(invitedHost) && EndpointScope.sameAddressOnNetwork(host, it.host) }
    if (reportedRoute != null) {
        if (!reportedRoute.sourceIsCurrent) throw AirplayEndpointChanged()
        if (port != reportedRoute.port) {
            val invitedV6 = fallbackFrom != null && verifiedNetworkHandle != null && confirmsDualStackInvite(invitedHost) &&
                reportedRoute.sourceGeneration != null && reportedRoute.allowsNetwork(verifiedNetworkHandle) &&
                matchesInvite(reportedRoute.host)
            if (invitedV6 || sameRoute(reportedRoute.copy(port = port))) throw AirplayPortChanged(reportedRoute)
        }
        if (!sameRoute(reportedRoute)) throw AirplayEndpointChanged()
        return withRouteEvidence(reportedRoute)
    }
    return this
}

internal data class AirplayTarget(val host: String, val port: Int, val verifiedNetworkHandle: Long? = null,
    val sourceGeneration: Iap2EndpointGeneration? = null, val dualStack: DualStackAirplayService? = null,
    val fallbackFrom: String? = null) {
    init { require(host.isNotBlank() && port in 1..65535) }
    val sourceIsCurrent: Boolean get() = sourceGeneration?.isCurrent != false
    fun allowsNetwork(networkHandle: Long): Boolean =
        verifiedNetworkHandle == null || verifiedNetworkHandle == networkHandle

    fun confirmsDualStackInvite(invitedHost: String?): Boolean =
        invitedHost != null && verifiedNetworkHandle != null && sourceIsCurrent &&
            dualStack?.confirms(this, invitedHost, verifiedNetworkHandle) == true

    fun acceptsCtrlRoute(invite: String, selectedReceiver: String?, latestReceiver: String?): Boolean =
        (selectedReceiver == null || latestReceiver == null || selectedReceiver.equals(latestReceiver, true)) &&
            (EndpointScope.sameAddressOnNetwork(host, invite) || confirmsDualStackInvite(invite))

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

/** Select a route only after the report has passed the bound WLAN checks. */
internal fun CarPlayEndpoint.reportedAirplayTarget(network: Long, invitedHost: String?,
                                                  preferredRoute: AirplayTarget?, chery: Boolean = false): AirplayTarget? {
    if (!sourceIsCurrent || airPlayPort !in 1..65535 || verifiedAirplayNetworkHandle?.let { it != network } == true) return null
    if (preferredRoute?.fallbackFrom != null && preferredRoute.allowsNetwork(network)) {
        preferredRoute.dualStack?.reconcileFallback(preferredRoute, invitedHost, this)?.let { return it }
    }
    fun target(host: String) = AirplayTarget(host, airPlayPort, verifiedAirplayNetworkHandle, sourceGeneration)
    val routeHost = preferredRoute?.copy(port = airPlayPort)?.let(::hostMatchingAirplayRoute)
    // ctrl carries no port. An H3 report on the other proven family must
    // survive the invite filter so the old socket cannot be adopted by mistake.
    if (chery && preferredRoute?.dualStack != null && preferredRoute.verifiedNetworkHandle == network &&
        sourceGeneration != null && sourceGeneration === preferredRoute.sourceGeneration) {
        val host = routeHost ?: ipAddresses.firstOrNull { preferredRoute.confirmsDualStackInvite(it) }
        if (host != null) return target(host)
    }
    if (routeHost != null && preferredRoute.fallbackFrom == null && preferredRoute.confirmsDualStackInvite(invitedHost))
        return target(routeHost)
    val host = if (invitedHost == null) routeHost ?: preferredAirplayHost() else invitedHost.takeIf {
        ipAddresses.any { address -> EndpointScope.sameAddressOnNetwork(address, it) }
    }?.let { invite -> routeHost?.takeIf { EndpointScope.sameAddressOnNetwork(it, invite) } ?: invite }
    return host?.let(::target)?.takeIf { it.allowsNetwork(network) }
}

/** Invitations identify a host, not a port. Preserve a recent explicit SRV/iAP2 port. */
internal class AirplayEndpointHints(private val defaultPort: Int = 7000) {
    private val advertised = mutableMapOf<String, AirplayTarget>()
    private var lastInvitation: Any? = null
    private var pendingFallback: AirplayTarget? = null
    fun preferredRoute(connected: AirplayTarget?, fromCache: Boolean): AirplayTarget? = when {
        fromCache -> connected
        connected != null -> connected.takeIf { it.dualStack != null }
        else -> pendingFallback?.takeIf { it.sourceIsCurrent }
    }
    /** The first existing invitation must supersede a cached/scanned endpoint too. */
    fun invitation(identity: Any, host: String, connected: AirplayTarget? = null,
                   portlessRoute: AirplayTarget? = null): AirplayTarget? {
        if (identity === lastInvitation) return null
        lastInvitation = identity
        // MHI2Q ctrl supplies a host only. Do not truncate the port list or undo
        // a successful fallback when the same host confirms the connection.
        if (portlessRoute?.sourceIsCurrent == true && EndpointScope.sameAddressOnNetwork(portlessRoute.host, host))
            return connected
        // Repeated ctrl requests are distinct objects. They can also arrive between
        // completing the browse and opening the fallback socket.
        val preferred = connected ?: pendingFallback
        val target = invited(host, preferred)
        if (target !== preferred) pendingFallback = null
        return target
    }

    fun invited(host: String, preferred: AirplayTarget? = null): AirplayTarget {
        val explicit = advertised[EndpointScope.addressKey(host) ?: host]?.takeIf { it.sourceIsCurrent }
        if (preferred?.verifiedNetworkHandle != null && preferred.confirmsDualStackInvite(host) &&
            (explicit == null || preferred.port == explicit.port && explicit.allowsNetwork(preferred.verifiedNetworkHandle)))
            return preferred
        return explicit ?: AirplayTarget(host, defaultPort)
    }

    fun retryAfterIpv6Failure(failed: AirplayTarget?, invite: String, network: Long,
                              service: DualStackAirplayService?): List<AirplayTarget> {
        pendingFallback = null
        val v4 = service?.fallback(failed, invite, network) ?: return emptyList()
        return listOf(advertised(v4))
    }
    fun advertised(target: AirplayTarget): AirplayTarget {
        // A repeated SRV result for the failed IPv6 address must not erase the
        // verified alias or roll back a subsequent explicit 0x4301 port.
        val pending = pendingFallback
        if (pending != null && target.sourceGeneration == null && target.fallbackFrom == null &&
            target.verifiedNetworkHandle == pending.verifiedNetworkHandle && pending.confirmsDualStackInvite(target.host) &&
            (pending.port == target.port || pending.sourceGeneration != null)) return pending
        pendingFallback = target.takeIf { it.fallbackFrom != null }
        target.fallbackFrom?.let { host ->
            advertised[EndpointScope.addressKey(host) ?: host] =
                AirplayTarget(host, target.port, target.verifiedNetworkHandle, target.sourceGeneration)
        }
        advertised[EndpointScope.addressKey(target.host) ?: target.host] = target
        return target
    }
}

// The inbox is FIFO. A cache probe must leave its latest 0x4301 override for
// the actual activation, even if the probe reads it just as its window expires.
internal fun java.util.concurrent.atomic.AtomicReference<CarPlayEndpoint?>.reportForAirplayDial(
    fromCache: Boolean, unconfirmedInvite: String? = null, failed: AirplayTarget? = null,
): CarPlayEndpoint? {
    if (fromCache) return get()
    if (unconfirmedInvite == null || ':' !in unconfirmedInvite) return getAndSet(null)
    while (true) {
        val report = get() ?: return null
        // Don't consume a potential IPv4 alias before mDNS can verify it, or
        // restart a failed IPv6 dial just because 0x4301 added link evidence.
        val namesInvite = report.ipAddresses.any { EndpointScope.sameAddressOnNetwork(it, unconfirmedInvite) }
        if (!namesInvite || failed != null && failed.sourceIsCurrent && failed.port == report.airPlayPort &&
            EndpointScope.sameAddressOnNetwork(failed.host, unconfirmedInvite) &&
            (failed.sourceGeneration == null || failed.sourceGeneration === report.sourceGeneration)) return null
        if (compareAndSet(report, null)) return report
    }
}

/** Transport-only recovery. Does not pair, stop iAP2, or treat discovery as activation. */
internal class AirplayEndpointConnector<T>(
    private val current: () -> Boolean,
    private val now: () -> Long,
    private val open: suspend (AirplayTarget) -> T?,
    private val close: (T) -> Unit,
    private val invalidate: (AirplayTarget) -> Unit,
    private val updates: (connected: AirplayTarget?) -> List<AirplayTarget>,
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

    suspend fun connect(initial: List<AirplayTarget>, windowMillis: Long, fromCache: Boolean = false,
                        oncePerRoute: Boolean = false): Connected<T>? {
        val deadline = now() + windowMillis
        var candidates = availableTargets(initial)
        var discovered = emptyList<AirplayTarget>()
        var nextDiscoveryAt = now()
        var attempted = false
        val invalidated = mutableSetOf<AirplayTarget>()
        // Scoped to this dial window and bound Network. A new mDNS answer can
        // add evidence for the same socket address without creating a new route.
        val dialed = if (oncePerRoute) mutableListOf<AirplayTarget>() else null
        // Ordinary discovery and cached startup keep their service-start retry window.
        val fallbackRoutes = mutableListOf<AirplayTarget>()
        var reportedFallback: AirplayTarget? = null
        fun AirplayTarget.namesPeer(target: AirplayTarget) =
            sourceIsCurrent && verifiedNetworkHandle != null && target.allowsNetwork(verifiedNetworkHandle) &&
                (host == target.host || confirmsDualStackInvite(target.host))
        fun eligible(targets: List<AirplayTarget>, update: Boolean): List<AirplayTarget> {
            val live = availableTargets(targets)
            if (!fromCache) for (target in live) {
                if (target.fallbackFrom != null && fallbackRoutes.none {
                        it.sourceGeneration === target.sourceGeneration && it.sameRoute(target) && it.fallbackFrom == target.fallbackFrom
                    }) fallbackRoutes += target
                if (update && target.sourceGeneration != null && fallbackRoutes.any { it.namesPeer(target) })
                    reportedFallback = target
            }
            return live
        }
        fun exhaustedRoute(target: AirplayTarget): Boolean {
            if (dialed?.any { it.sourceIsCurrent && it.sameRoute(target) } == true) return true
            // A repeated SRV answer can still name the original port after the
            // receiver has explicitly moved this service with a live 0x4301.
            val reported = reportedFallback
            if (reported != null && reported.sourceIsCurrent && reported.port != target.port &&
                fallbackRoutes.any { it.namesPeer(reported) && it.namesPeer(target) }) return true
            // A failed port is specific to the literal route. A later 0x4301 can
            // add link evidence without creating a different TCP destination.
            if (fallbackRoutes.none { it.namesPeer(target) }) return false
            return invalidated.any { it.sourceIsCurrent && it.sameRoute(target) &&
                (it.sourceGeneration == null || target.sourceGeneration == null || it.sourceGeneration === target.sourceGeneration) }
        }
        // A live activation owns its own invitation, validation and dial window. Only
        // reuse a cache dial if it already connected to the route just confirmed.
        // A verified SRV answer on this network already superseded the cache.
        fun freshTargets(connected: AirplayTarget? = null): List<AirplayTarget>? {
            val fresh = eligible(updates(connected), update = true).filterNot {
                exhaustedRoute(it) && !(oncePerRoute && connected?.sameRoute(it) == true)
            }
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
                if (!target.sourceIsCurrent || exhaustedRoute(target) || !allowTarget(target)) continue
                if (attempted && now() >= deadline) return null
                attempted = true
                dialed?.add(target)
                val socket = open(target)
                if (socket != null) {
                    var accepted = false
                    try {
                        checkCurrent()
                        val arrived = freshTargets(target) ?: return null
                        checkCurrent()
                        val report = arrived.firstOrNull(target::sameRoute)
                        // A verified ctrl confirmation of an open FD at the dial
                        // deadline must not cause another connection attempt.
                        val confirmed = report != null && (fromCache || target.dualStack != null &&
                            (report === target || report.dualStack === target.dualStack))
                        if (now() >= deadline && !confirmed) return null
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
                val results = discover(deadline - beforeDiscovery)
                checkCurrent()
                val resolved = eligible(results, update = false).filterNot(::exhaustedRoute)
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
