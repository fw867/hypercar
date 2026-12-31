package io.github.hypercar.session

import io.github.hypercar.iap2.AirplayRouteBinding

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.CarWifiApMemory
import io.github.hypercar.net.CarWifiJoinPolicy
import io.github.hypercar.net.RawWpaKey
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.WifiRequestAssociation
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** Cached access to the local-only hotspot. This never represents AirPlay activation. */
internal object CarHotspotReconnect {
    // Keep the original alias and directory so upgrades can read existing BMW caches.
    private const val KEY_ALIAS = "bmw-local-wifi"
    private const val NONCE_BYTES = 12
    private const val SYSTEM_AUTOJOIN_GRACE_MILLIS = 8_000L
    private const val ACL_CACHE_WINDOW_MILLIS = 30_000L
    private const val SHORT_ACL_MILLIS = 1_000L

    /** Only a current 0x4301 can authorize a transition retry. Recovery and
     * replacement requests already have their own submission budgets. */
    fun allowsSaeRetry(profile: HeadUnitProfile, sdk: Int, endpoint: CarPlayEndpoint,
                       hotspot: BluetoothHotspot?, recovery: Boolean, replacement: Boolean): Boolean =
        sdk >= 34 && !profile.usesBmwCtrlRecovery && !recovery && !replacement &&
            (profile.id != HeadUnitProfiles.LINCOLN_ID || hotspot?.bssid != null) &&
            endpoint.declaresTransition && !endpoint.legacyWifiConfiguration &&
            !endpoint.addressOnlyAirplayReport && !endpoint.partialWirelessApReport &&
            endpoint.replayedWifiConfiguration == null && endpoint.canRequestHotspot(hotspot) &&
            CarWifiJoinPolicy.transitionPassphrase(endpoint.wifiSecurityType, endpoint.passphrase.orEmpty())

    /** Final check after scanning and shell setup, also used by channel retries.
     * The caller holds the ctrl publisher's monitor through requestNetwork. */
    class LiveJoinGate(private val replacingCredentials: Boolean, private val allowStation: Boolean,
                       private val singleSubmission: Boolean = false) {
        private var submitted = false
        var stationPending = false
            private set
        var invitationPending = false
            private set

        fun submit(stationMatches: () -> Boolean, verifiedInvite: () -> Boolean,
                   current: () -> Boolean, request: () -> Unit): Boolean {
            if ((singleSubmission && submitted) || stationPending || invitationPending || !current()) return false
            if (!replacingCredentials) {
                stationPending = allowStation && stationMatches()
                invitationPending = verifiedInvite()
                if (stationPending || invitationPending || !current()) return false
            }
            submitted = true
            request()
            return true
        }
    }

    // An already joining/connected STA is always checked, even when the grace period is zero.
    fun preferLocalRequest(specifierReady: Boolean, defaultValidated: Boolean, defaultInternet: Boolean,
                           defaultVpn: Boolean, possibleCarWifi: Boolean = false): Boolean =
        specifierReady && defaultValidated && defaultInternet && !defaultVpn && !possibleCarWifi

    fun systemAutojoinWaitMillis(edge: AclTrigger.Edge?, now: Long, savedAutojoin: Boolean): Long =
        if (edge == null || !savedAutojoin) 0L
        else (SYSTEM_AUTOJOIN_GRACE_MILLIS - (now - edge.observedAt)).coerceIn(0, SYSTEM_AUTOJOIN_GRACE_MILLIS)

    fun <N : Any> keepsAcknowledgedInvite(invite: CtrlInvitation<N>, network: N, receiver: String?, ssid: String?,
        report: CarPlayEndpoint, credentials: CarWifiRequestIdentity?): Boolean {
        val hotspot = report.bluetoothHotspot ?: return false
        return invite.isOn(network) && hotspot.peer.equals(receiver, true) &&
            invite.verifiedReceiver?.equals(hotspot.peer, true) != false && hotspot.ssid == ssid &&
            report.ssid == ssid && report.passphrase != null &&
            credentials?.matchesRequest(report.ssid, report.passphrase, report.wifiSecurityType) != false
    }

    /** A joined network may need another observation before its ctrl listener can be published. */
    class BoundCtrlPublication<N : Any>(
        val credentials: CarPlayEndpoint,
        val network: N,
        val credentialRevision: Long,
    ) {
        fun isCurrent(boundNetwork: N?, hotspot: BluetoothHotspot?): Boolean =
            network == boundNetwork && credentials.canRequestHotspot(hotspot)
    }

    class Credentials(val ssid: String, passphrase: String, val securityType: Int? = null) {
        val passphrase = RawWpaKey.canonical(passphrase)
        internal fun matchesLiveReport(receiver: String, endpoint: CarPlayEndpoint): Boolean =
            endpoint.bluetoothHotspot?.peer.equals(receiver, ignoreCase = true) &&
                CarWifiRequestIdentity(ssid, passphrase, securityType)
                    .matchesRequest(endpoint.ssid, endpoint.passphrase, endpoint.wifiSecurityType)

        internal fun encode(): ByteArray = ByteArrayOutputStream().apply {
            DataOutputStream(this).use {
                it.writeUTF(ssid)
                it.writeUTF(passphrase)
                it.writeInt(securityType ?: -1)
            }
        }.toByteArray()

        companion object {
            internal fun decode(bytes: ByteArray): Credentials = DataInputStream(ByteArrayInputStream(bytes)).use {
                val ssid = it.readUTF()
                val password = it.readUTF()
                // Previous records end immediately after the password.
                val security = if (it.available() == 0) null else it.readInt().takeIf { value -> value >= 0 }
                Credentials(ssid, password, security)
            }
        }
    }

    data class HintTransition(
        val mergeFrom: CarPlayEndpoint?,
        val retiredSsidAddresses: Set<String>,
        val invalidateLateAddress: Boolean,
    )

    /** A genuine classic Bluetooth edge permits one automatic cache check. */
    class AclTrigger {
        class Edge(val receiver: String, val observedAt: Long)

        private var current: Edge? = null
        private var claimed = false
        private var connectedAt: Long? = null
        private var wake: ProjectionTargetEpoch.Wake.Acl? = null

        @Synchronized fun connected(receiver: String, observedAt: Long, source: ProjectionTargetEpoch.Wake.Acl? = null) {
            val edge = current
            if (edge == null || !edge.receiver.equals(receiver, ignoreCase = true) ||
                connectedAt == null && !edge.isRecent(observedAt)) {
                current = Edge(receiver, observedAt)
                claimed = false
                connectedAt = observedAt
            } else if (connectedAt == null) {
                connectedAt = observedAt
            }
            wake = source
        }

        @Synchronized fun disconnected(receiver: String? = null) {
            if (receiver == null || current?.receiver.equals(receiver, ignoreCase = true)) {
                current = null
                connectedAt = null
                wake = null
            }
        }

        @Synchronized fun onDisconnect(receiver: String, profileDrop: Boolean, observedAt: Long,
                                        retainForBmwWifiHandoff: Boolean = false): Boolean {
            val started = connectedAt
            val edge = current
            if (started != null && edge != null && edge.receiver.equals(receiver, ignoreCase = true)) {
                // A paired BMW can end ACL while the system or our cached hotspot request is joining.
                // Keep the original one-shot window so a short reconnect cannot extend it.
                val wifiHandoff = retainForBmwWifiHandoff && edge.isRecent(observedAt)
                if (observedAt >= started && (observedAt - started <= SHORT_ACL_MILLIS || wifiHandoff)) connectedAt = null
                else disconnected(receiver)
            }
            return !profileDrop
        }

        private fun Edge.isRecent(now: Long): Boolean = now - observedAt in 0L..ACL_CACHE_WINDOW_MILLIS

        @Synchronized fun currentReceiver(now: Long): String? =
            current?.takeIf { isCurrent(it, now) }?.receiver

        @Synchronized fun candidate(target: String?, now: Long): Edge? {
            val edge = current ?: return null
            if (claimed || !edge.receiver.equals(target, ignoreCase = true) || !edge.isRecent(now)) return null
            return edge
        }

        fun submit(edge: Edge, now: Long, request: () -> Unit = {}): Boolean {
            synchronized(this) {
                if (candidate(edge.receiver, now) !== edge) return false
                claimed = true
            }
            try {
                request()
                return true
            } catch (failure: Throwable) {
                synchronized(this) {
                    if (current === edge) claimed = false
                }
                throw failure
            }
        }

        @Synchronized fun isCurrent(edge: Edge, now: Long): Boolean =
            current === edge && (connectedAt != null || edge.isRecent(now))

        /** A service start may round-trip after the ACL has already disappeared. */
        @Synchronized fun matchesWake(source: ProjectionTargetEpoch.Wake.Acl, now: Long): Boolean =
            connectedAt == null && wake == source && current?.isRecent(now) == true
    }

    class RestoreAttempt(private val autoAcl: AclTrigger?) {
        class Trigger(val receiver: String, val acl: AclTrigger.Edge?)

        private var manualClaimed = false

        fun candidate(receiver: String?, now: Long): Trigger? {
            if (autoAcl != null) {
                val target = receiver ?: autoAcl.currentReceiver(now)
                return autoAcl.candidate(target, now)?.let { Trigger(it.receiver, it) }
            }
            if (receiver == null || manualClaimed) return null
            manualClaimed = true
            return Trigger(receiver, null)
        }

        fun submit(trigger: Trigger, now: Long, request: () -> Unit = {}): Boolean {
            val acl = autoAcl
            if (acl != null) return trigger.acl?.let { acl.submit(it, now, request) } == true
            request()
            return true
        }
    }

    /** A live report can reuse a compatible Android request only after it was submitted. */
    class CachedJoin(val receiver: String, val credentials: Credentials) {
        private class SubmittedAp(val bssid: String?, val frequency: Int?, val unavailable: (() -> Boolean)?)
        @Volatile private var submittedAp: SubmittedAp? = null
        val submitted: Boolean get() = submittedAp != null

        // Called only under the ctrl/credential admission locks. A channel fallback needs
        // fresh admission, but the ACL edge was consumed by the first Android request.
        fun submitAfterAdmission(claim: (() -> Unit) -> Boolean, request: () -> Unit): Boolean {
            if (!submitted) return claim(request)
            request()
            return true
        }

        fun markSubmitted(bssid: String?, frequency: Int?, unavailable: (() -> Boolean)? = null) {
            submittedAp = SubmittedAp(CarWifiApMemory.normalize(bssid), frequency, unavailable)
        }

        // Compatibility remains useful to identify a report received before onUnavailable.
        // A report received afterwards must never share the failed Android request.
        fun canReuse(report: CarPlayEndpoint, requireLive: Boolean = false): Boolean {
            val ap = submittedAp ?: return false
            if (requireLive && ap.unavailable?.invoke() == true) return false
            val reportedAp = report.bluetoothHotspot?.bssid
            val frequency = CarWifiJoinPolicy.frequency(report.wifiChannel)
            return report.sourceIsCurrent && credentials.matchesLiveReport(receiver, report) &&
                (reportedAp == null || ap.bssid == null || reportedAp.equals(ap.bssid, ignoreCase = true)) &&
                (frequency == null || ap.frequency == null || frequency == ap.frequency)
        }

        fun matchesAssociatedAp(report: CarPlayEndpoint, observedBssid: String?): Boolean =
            canReuse(report) && CarWifiApMemory.matchesAdvertised(
                report.bluetoothHotspot?.bssid, observedBssid, submittedAp?.bssid)

        // BMW also uses compatibility after onUnavailable to classify its manual
        // reconnect. Other profiles can only share a still-live raw WPA2 request.
        fun sharesSubmission(report: CarPlayEndpoint, bmwRecovery: Boolean): Boolean =
            if (bmwRecovery) canReuse(report)
            else RawWpaKey.matches(credentials.passphrase) && report.wifiSecurityType != null &&
                CarWifiJoinPolicy.security(credentials.securityType, credentials.passphrase) == CarWifiJoinPolicy.Security.WPA2 &&
                canReuse(report, requireLive = true)
    }

    /** Serialize endpoint arrivals with the decision to activate on a cached network. */
    class EndpointInbox(
        private val lock: Any = Any(),
        private val standby: AtomicReference<CarPlayEndpoint?> = AtomicReference(null),
        private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        private val isRetired: (CarPlayEndpoint) -> Boolean = { false },
        private val hasProposedCredentials: ((CarPlayEndpoint) -> Boolean)? = null,
        private val onFreshCredentialsEnqueued: (CarPlayEndpoint) -> Unit = {},
        private val hasFreshCredentials: (CarPlayEndpoint) -> Boolean,
    ) {
        private class Arrival(val endpoint: CarPlayEndpoint, val enqueuedAt: Long, val freshAtEnqueue: Boolean)
        private class DeferredArrival(val endpoint: CarPlayEndpoint, val enqueuedAt: Long,
            val commit: (CarPlayEndpoint) -> Unit, val publish: (CarPlayEndpoint) -> Unit) {
            var followingAddress: DeferredArrival? = null
        }

        private class WifiRecovery(val lost: CarWifiRequestIdentity?, val deadlineMillis: Long) {
            var selected: CarPlayEndpoint? = null
            var joining = true
            val deferred = ArrayDeque<DeferredArrival>()

            fun hasRetiredUnknownSelection(): Boolean = lost == null && selected?.sourceIsCurrent == false

            fun replacesLost(endpoint: CarPlayEndpoint): Boolean {
                if (endpoint.wifiSecurityType != null && endpoint.passphrase?.let {
                        CarWifiJoinPolicy.security(endpoint.wifiSecurityType, it) == null
                    } == true) return false
                return !matchesLostRequest(lost, endpoint)
            }

            fun independentAddress(endpoint: CarPlayEndpoint, pinned: CarPlayEndpoint? = selected): Boolean =
                endpoint.addressOnlyAirplayReport && endpoint.sourceGeneration != null &&
                    pinned?.sourceGeneration !== endpoint.sourceGeneration

            fun matchesSelection(endpoint: CarPlayEndpoint, pinned: CarPlayEndpoint?): Boolean =
                endpoint.passphrase == null || independentAddress(endpoint, pinned) || pinned?.let {
                    it.matchesHotspotRequest(endpoint) && it.bluetoothHotspot == endpoint.bluetoothHotspot
                } == true

            fun defer(endpoint: CarPlayEndpoint, enqueuedAt: Long, commit: (CarPlayEndpoint) -> Unit,
                publish: (CarPlayEndpoint) -> Unit) {
                val repeat = deferred.indexOfLast { it.endpoint == endpoint }
                val followingAddress = if (repeat >= 0) deferred.removeAt(repeat).followingAddress else null
                if (deferred.size >= 16) deferred.removeFirst()
                deferred.addLast(DeferredArrival(endpoint, enqueuedAt, commit, publish).apply {
                    this.followingAddress = followingAddress
                })
            }
        }

        private companion object {
            fun matchesLostRequest(lost: CarWifiRequestIdentity?, endpoint: CarPlayEndpoint): Boolean =
                lost?.matchesRecoveryRequest(endpoint.ssid, endpoint.passphrase, endpoint.wifiSecurityType,
                    endpoint.bluetoothHotspot?.bssid) == true ||
                    endpoint.replayedWifiConfiguration?.let {
                        lost?.matchesRecoveryRequest(it.ssid, it.passphrase, it.securityType, it.bssid)
                    } == true
        }

        private val pending = ArrayDeque<Arrival>()
        private val wake = Channel<Unit>(Channel.CONFLATED)
        private var latestReceivedCredentials: CarPlayEndpoint? = null
        private var latestCtrlCredentials: CarPlayEndpoint? = null
        // Scoped to this inbox and the exact retained Wi-Fi lease. Route fields
        // (including a late 0x4301 address) are not part of requestNetwork identity.
        private class FailedRawJoin(val report: CarPlayEndpoint, val owner: Any?, val handle: Long?,
                                    val delivery: WifiRequestAssociation.Delivery?) {
            fun matches(next: CarPlayEndpoint): Boolean =
                report.sourceIsCurrent && report.sourceGeneration === next.sourceGeneration &&
                    report.bluetoothHotspot == next.bluetoothHotspot && report.matchesHotspotRequest(next) &&
                    (next.wifiChannel?.takeIf { it > 0 } ?: report.wifiChannel) == report.wifiChannel
        }
        private var failedRawJoin: FailedRawJoin? = null
        private var wifiRecovery: WifiRecovery? = null
        private var closed = false

        fun isAccepting(): Boolean = synchronized(lock) { !closed }

        fun offer(
            endpoint: CarPlayEndpoint,
            onDeferredAccept: ((CarPlayEndpoint) -> Unit)? = null,
            onDeferredAddress: (CarPlayEndpoint) -> Unit = {},
            onDeferredPublish: (CarPlayEndpoint) -> Unit = {},
            onRetainedAddress: (CarPlayEndpoint) -> Unit = {},
            onAccept: () -> Unit = {},
        ): Boolean =
            synchronized(lock) {
                if (closed || !canQueue(endpoint) || endpoint.sourceGeneration?.canPublish == false)
                    return@synchronized false
                val enqueuedAt = nowMillis()
                val recovery = wifiRecovery
                // A new SSID is only published by onAccept. Check its proposed
                // credentials here, then validate the current hotspot in enqueue.
                val replacesRetiredSelection = recovery?.hasRetiredUnknownSelection() == true &&
                    !endpoint.addressOnlyAirplayReport && (hasProposedCredentials ?: hasFreshCredentials)(endpoint)
                if (recovery != null) {
                    if (endpoint.addressOnlyAirplayReport && endpoint.verifiedAirplayNetworkHandle == null && recovery.joining) {
                        val peer = endpoint.bluetoothHotspot?.peer ?: recovery.selected?.bluetoothHotspot?.peer
                        val future = recovery.deferred.lastOrNull {
                            it.endpoint.sourceGeneration === endpoint.sourceGeneration &&
                                it.endpoint.sourceIsCurrent && it.endpoint.bluetoothHotspot?.peer?.equals(peer, ignoreCase = true) == true
                        }
                        if (future != null) {
                            if (endpoint.partialWirelessApReport &&
                                (!endpoint.matchesHotspotRequest(future.endpoint) ||
                                    endpoint.bluetoothHotspot != future.endpoint.bluetoothHotspot ||
                                    (endpoint.wifiChannel ?: 0) > 0 && (future.endpoint.wifiChannel ?: 0) > 0 &&
                                    endpoint.wifiChannel != future.endpoint.wifiChannel)) return@synchronized false
                            // A route-only report received behind pending credentials is
                            // provisional until the matching network has actually bound.
                            val route = endpoint.copy(
                                ssid = future.endpoint.ssid, passphrase = future.endpoint.passphrase,
                                wifiSecurityType = future.endpoint.wifiSecurityType,
                                wifiChannel = future.endpoint.wifiChannel?.takeIf { it > 0 }
                                    ?: endpoint.wifiChannel.takeIf { endpoint.partialWirelessApReport } ?: future.endpoint.wifiChannel,
                                bluetoothHotspot = future.endpoint.bluetoothHotspot,
                                requiresBoundAirplayRoute = true,
                                requiresMatchingAirplayCredentials = true,
                                airplayRouteBinding = endpoint.airplayRouteBinding ?: AirplayRouteBinding(),
                            )
                            if (endpoint.sourceGeneration?.canPublish != false) {
                                future.followingAddress = DeferredArrival(route, enqueuedAt, {}, onDeferredAddress)
                                onRetainedAddress(route)
                            }
                            return@synchronized false
                        }
                    }
                    // With no old password to compare, the first eligible report holds
                    // the request even while the worker is still cleaning up the old session.
                    val pinned = recovery.selected ?: if (recovery.lost == null || enqueuedAt > recovery.deadlineMillis) {
                        timelyReplacement(recovery)
                    } else null
                    if (replacesRetiredSelection && recovery.joining && enqueuedAt > recovery.deadlineMillis) {
                        // A timely selection already started recovery. Hold the first
                        // still-current successor until that older join has settled.
                        if (recovery.deferred.none { canQueue(it.endpoint) } && endpoint.sourceGeneration?.canPublish != false) {
                            noteFreshCtrlCredentials(endpoint)
                            recovery.defer(withoutVerifiedRoute(endpoint), enqueuedAt, onDeferredAccept ?: { onAccept() },
                                onDeferredPublish)
                        }
                        return@synchronized false
                    }
                    if (!replacesRetiredSelection && (recovery.joining || recovery.lost == null) &&
                        (pinned != null || enqueuedAt > recovery.deadlineMillis) && !recovery.matchesSelection(endpoint, pinned)) {
                        // An unknown lost password cannot be distinguished from a rollback.
                        // For a known loss, hold newer reports without publishing or committing them.
                        if (recovery.lost != null && !endpoint.addressOnlyAirplayReport && endpoint.sourceGeneration?.canPublish != false) {
                            if ((hasProposedCredentials ?: hasFreshCredentials)(endpoint)) noteFreshCtrlCredentials(endpoint)
                            recovery.defer(withoutVerifiedRoute(endpoint), enqueuedAt, onDeferredAccept ?: { onAccept() },
                                onDeferredPublish)
                        }
                        return@synchronized false
                    }
                }
                var committed = false
                endpoint.whileSourceCurrent {
                    if (endpoint.sourceGeneration?.canPublish == false) return@whileSourceCurrent
                    onAccept()
                    enqueue(endpoint, enqueuedAt)
                    if (replacesRetiredSelection) recovery?.selected = endpoint
                    committed = true
                }
                committed
            }

        private fun withoutVerifiedRoute(endpoint: CarPlayEndpoint): CarPlayEndpoint {
            if (endpoint.verifiedAirplayNetworkHandle == null) return endpoint
            return credentialsOnly(endpoint)
        }

        private fun credentialsOnly(endpoint: CarPlayEndpoint) =
            endpoint.copy(ipAddresses = emptyList(), gateway = null, airPlayPort = 0,
                requiresBoundAirplayRoute = false, requiresMatchingAirplayCredentials = false, airplayRouteBinding = null)

        /** A cache handoff reads the latest report ahead of the FIFO. Retire only that batch. */
        fun consumeCacheReports(used: CarPlayEndpoint, route: AirplayTarget,
                                latest: AtomicReference<CarPlayEndpoint?>,
                                matchesPeer: ((String) -> Boolean)? = null) = synchronized(lock) {
            if (closed || used.sourceGeneration == null || used.sourceGeneration !== route.sourceGeneration ||
                used.hostMatchingAirplayRoute(route) == null) return@synchronized
            latest.compareAndSet(used, null)
            // A following 0x5703 may reuse the same route binding. Even matching address,
            // generation and port cannot identify the report that authorized this dial.
            val last = pending.indexOfFirst { it.endpoint === used }
            if (last < 0) return@synchronized
            for (i in last downTo 0) {
                val arrival = pending[i]
                val e = arrival.endpoint
                if (e.sourceGeneration !== used.sourceGeneration || e.airPlayPort !in 1..65535) continue
                // An earlier H3 report in this same FIFO batch can name the
                // opposite family. Do not let it reopen the retired port.
                if (e.hostMatchingAirplayRoute(route.copy(port = e.airPlayPort)) == null &&
                    (matchesPeer == null || e.verifiedAirplayNetworkHandle?.let { !route.allowsNetwork(it) } == true ||
                        e.ipAddresses.none(matchesPeer))) continue
                if (arrival.freshAtEnqueue) pending[i] = Arrival(credentialsOnly(e), arrival.enqueuedAt, true)
                else pending.removeAt(i)
            }
        }

        private fun canQueue(endpoint: CarPlayEndpoint): Boolean =
            endpoint.sourceIsCurrent && !isRetired(endpoint) && wifiRecovery?.replacesLost(endpoint) != false

        fun accepts(endpoint: CarPlayEndpoint): Boolean = synchronized(lock) { !closed && canQueue(endpoint) }

        fun canResumeCredentials(endpoint: CarPlayEndpoint): Boolean = synchronized(lock) {
            !closed && canQueue(endpoint) && eligibleCredentials(endpoint) && !credentialsPending()
        }

        fun classifyHintTransition(previous: CarPlayEndpoint?, next: CarPlayEndpoint): HintTransition = synchronized(lock) {
            val ssidChanged = previous?.ssid != null && next.ssid != null && previous.ssid != next.ssid
            // Routing history must survive retirement of the source, while the
            // retired credentials and endpoints must not participate in merging.
            val retiredAddresses = if (ssidChanged) {
                val old = checkNotNull(previous)
                (old.ipAddresses + listOfNotNull(old.gateway)).mapTo(mutableSetOf()) { it.substringBefore('%') }
            } else emptySet()
            HintTransition(previous?.takeIf { !closed && canQueue(it) }, retiredAddresses,
                previous?.changesHotspotCredentials(next) == true)
        }

        private fun enqueue(endpoint: CarPlayEndpoint, enqueuedAt: Long) {
            val fresh = eligibleCredentials(endpoint)
            if (fresh) noteFreshCtrlCredentials(endpoint)
            pending.addLast(Arrival(endpoint, enqueuedAt, fresh))
            if (fresh) latestReceivedCredentials = endpoint
            wake.trySend(Unit)
        }

        private fun noteFreshCtrlCredentials(endpoint: CarPlayEndpoint) {
            if (failedRawJoin?.matches(endpoint) == false) failedRawJoin = null
            latestCtrlCredentials = endpoint
            onFreshCredentialsEnqueued(endpoint)
        }

        fun ctrlRevisionFor(endpoint: CarPlayEndpoint, revision: () -> Long?): Long? = synchronized(lock) {
            val latest = latestCtrlCredentials?.takeIf { it.sourceIsCurrent }
            if (closed || !endpoint.sourceIsCurrent || latest != null &&
                (!latest.matchesHotspotRequest(endpoint) || latest.bluetoothHotspot != endpoint.bluetoothHotspot)) null
            else revision()
        }

        fun poll(): CarPlayEndpoint? = synchronized(lock) {
            if (closed) return@synchronized null
            val buffered = standby.getAndSet(null)?.takeIf(::canQueue)
            if (buffered != null) {
                if (latestReceivedCredentials == null && hasFreshCredentials(buffered)) latestReceivedCredentials = buffered
                return@synchronized buffered
            }
            var next = pending.removeFirstOrNull()
            while (next != null && !canQueue(next.endpoint)) next = pending.removeFirstOrNull()
            next?.endpoint
        }

        fun signalStateChanged() { wake.trySend(Unit) }

        suspend fun receive(timeoutMillis: Long, networkChanges: ReceiveChannel<Unit>? = null): CarPlayEndpoint? {
            poll()?.let { return it }
            // A timeout can race the wakeup, but only poll removes the actual endpoint.
            withTimeoutOrNull(timeoutMillis) {
                if (networkChanges == null) wake.receiveCatching()
                else select<Unit> {
                    wake.onReceiveCatching { }
                    networkChanges.onReceiveCatching { }
                }
            }
            return poll()
        }

        fun canUseEndpoint(hasCache: Boolean, carNetworkReady: Boolean, freshCredentials: Boolean): Boolean = synchronized(lock) {
            (freshCredentials || !credentialsPending()) && CarHotspotReconnect.canUseEndpoint(hasCache, carNetworkReady, freshCredentials)
        }

        fun <T> whenCredentialsDrained(activate: () -> T): T? = synchronized(lock) {
            if (credentialsPending()) null else activate()
        }

        /** Share the admission boundary with ctrl ACK registration and 0x5703 receipt. */
        fun submitCachedWifi(ctrlLock: Any, canSubmit: () -> Boolean, submit: () -> Boolean): Boolean =
            synchronized(ctrlLock) { whenCredentialsDrained { canSubmit() && submit() } == true }

        // A completed association tolerates equivalent WPA2 declarations. A
        // pending transition request, however, cannot use a WPA2-only successor
        // as permission for SAE. A route-only update must not hide that change.
        fun transitionChanged(report: CarPlayEndpoint, saeSubmitted: Boolean = false): Boolean = synchronized(lock) {
            val next = newestPendingCredentials { !it.addressOnlyAirplayReport && !it.partialWirelessApReport }
                ?: return@synchronized false
            val confirmsSae = CarWifiJoinPolicy.confirmsSae(report.wifiSecurityType, next.wifiSecurityType, saeSubmitted)
            !report.matchesHotspotRequest(next, associated = confirmsSae) || next.bluetoothHotspot != report.bluetoothHotspot ||
                (!confirmsSae && next.wifiSecurityType?.let { it != 3 } == true) ||
                next.wifiChannel?.let { it > 0 && it != report.wifiChannel } == true ||
                next.sourceGeneration !== report.sourceGeneration
        }

        /** Same lock order as cached joins. Do slow station checks before admission.
         * Neither ctrl acknowledgement nor a new report can slip between the
         * last identity check and requestNetwork. */
        fun submitTransition(ctrlLock: Any, report: CarPlayEndpoint, saeSubmitted: Boolean = false,
                             submit: () -> Boolean): Boolean =
            synchronized(ctrlLock) {
                synchronized(lock) {
                    !closed && canQueue(report) && !transitionChanged(report, saeSubmitted) && submit()
                }
            }

        fun hasPendingCredentials(): Boolean = synchronized(lock) { credentialsPending() }

        fun latestFreshCredentials(): CarPlayEndpoint? = synchronized(lock) {
            newestPendingCredentials() ?: latestReceivedCredentials?.takeIf { canQueue(it) && eligibleCredentials(it) }
        }

        // offer() commits under this lock before the diagnostic publisher updates the late
        // address. At FD transfer the newest queued report on this exact link wins.
        fun handoffReport(route: AirplayTarget, published: CarPlayEndpoint?): CarPlayEndpoint? = synchronized(lock) {
            if (closed || route.sourceGeneration == null || !route.sourceIsCurrent) return@synchronized null
            fun matches(e: CarPlayEndpoint) = e.sourceGeneration === route.sourceGeneration &&
                e.airPlayPort in 1..65535 && e.ipAddresses.isNotEmpty() &&
                (e.verifiedAirplayNetworkHandle == null || e.verifiedAirplayNetworkHandle == route.verifiedNetworkHandle) &&
                canQueue(e)
            pending.lastOrNull { matches(it.endpoint) }?.endpoint ?: published?.takeIf(::matches)
        }

        fun hasPendingActivation(): Boolean = synchronized(lock) {
            credentialsPending() || pending.any { it.endpoint.ipAddresses.isNotEmpty() && canQueue(it.endpoint) } ||
                standby.get()?.let { it.ipAddresses.isNotEmpty() && canQueue(it) } == true
        }

        fun credentialsChanged(matchesApplied: (CarPlayEndpoint) -> Boolean): Boolean = synchronized(lock) {
            newestPendingCredentials()?.let { !matchesApplied(it) } == true
        }

        fun rememberFailedRawJoin(report: CarPlayEndpoint, owner: Any?, handle: Long?,
                                  delivery: WifiRequestAssociation.Delivery? = null) = synchronized(lock) {
            if (closed || !report.sourceIsCurrent || report.passphrase?.let(RawWpaKey::matches) != true)
                return@synchronized
            val failed = FailedRawJoin(report, owner, handle, delivery)
            // A successor may already have been queued during rollback.
            if (newestPendingCredentials()?.let(failed::matches) != false) failedRawJoin = failed
        }

        fun repeatsFailedRawJoin(report: CarPlayEndpoint, owner: Any?, handle: Long?,
                                 delivery: WifiRequestAssociation.Delivery? = null): Boolean = synchronized(lock) {
            val failed = failedRawJoin ?: return@synchronized false
            if (failed.owner !== owner || failed.handle != handle || failed.delivery != delivery || !failed.matches(report)) {
                failedRawJoin = null
                return@synchronized false
            }
            true
        }

        // Drain only credential-only duplicates. Leave any new route for normal processing.
        fun consumeFailedRawRepeats(failed: CarPlayEndpoint) = synchronized(lock) {
            if (failed.passphrase?.let(RawWpaKey::matches) != true) return@synchronized
            while (pending.isNotEmpty()) {
                val first = pending.first()
                val next = first.endpoint
                if (!first.freshAtEnqueue || next.sourceGeneration !== failed.sourceGeneration ||
                    !next.legacyWifiConfiguration || next.airPlayPort != 0 || next.ipAddresses.isNotEmpty() ||
                    next.gateway != null || next.bluetoothHotspot != failed.bluetoothHotspot ||
                    next.wifiChannel != failed.wifiChannel || !failed.matchesHotspotRequest(next)) break
                pending.removeFirst()
            }
        }

        fun joinChannelChanged(endpoint: CarPlayEndpoint): Boolean {
            val latest = newestCredentials(endpoint)
            return endpoint.bluetoothHotspot == latest.bluetoothHotspot && endpoint.matchesHotspotRequest(latest) &&
                latest.wifiChannel?.let { it > 0 && it != endpoint.wifiChannel } == true
        }

        fun shouldRetryJoin(endpoint: CarPlayEndpoint, checkJoinChannel: Boolean = false,
                            saeSubmitted: Boolean = false): Boolean {
            if (!endpoint.sourceIsCurrent) return true
            // A pure SAE confirmation queued at the deadline must not buy
            // the same credentials another association or another minute.
            if (saeSubmitted) return transitionChanged(endpoint, saeSubmitted = true)
            return credentialsChanged { endpoint.matchesHotspotRequest(it) } ||
                checkJoinChannel && joinChannelChanged(endpoint)
        }

        fun beginWifiRecovery(lost: CarWifiRequestIdentity?, deadlineMillis: Long) = synchronized(lock) {
            if (!closed && wifiRecovery?.deadlineMillis != deadlineMillis) {
                failedRawJoin = null
                wifiRecovery = WifiRecovery(lost, deadlineMillis)
            }
        }

        private fun timelyReplacement(recovery: WifiRecovery): CarPlayEndpoint? {
            fun eligible(arrival: Arrival): Boolean = arrival.enqueuedAt <= recovery.deadlineMillis &&
                arrival.freshAtEnqueue && canQueue(arrival.endpoint)
            return (if (recovery.lost == null) pending.firstOrNull(::eligible) else pending.lastOrNull(::eligible))?.endpoint
        }

        fun canRetryLostHotspot(): Boolean = synchronized(lock) {
            val recovery = wifiRecovery ?: return@synchronized false
            !closed && nowMillis() < recovery.deadlineMillis && recovery.selected == null &&
                timelyReplacement(recovery) == null && recovery.deferred.none { canQueue(it.endpoint) }
        }

        suspend fun awaitReplacementCredentials(
            lostCredentials: CarWifiRequestIdentity?,
            deadlineMillis: Long,
            publishLatest: (CarPlayEndpoint) -> Unit = {},
            waitUntilMillis: Long = deadlineMillis,
            onSelected: (CarPlayEndpoint) -> Unit = {},
        ): CarPlayEndpoint? {
            val recovery = synchronized(lock) {
                beginWifiRecovery(lostCredentials, deadlineMillis)
                wifiRecovery ?: return null
            }
            while (true) {
                val signalled = withTimeoutOrNull((minOf(waitUntilMillis, deadlineMillis) - nowMillis()).coerceAtLeast(0)) {
                    while (synchronized(lock) { timelyReplacement(recovery) == null }) {
                        if (wake.receiveCatching().isClosed) return@withTimeoutOrNull false
                    }
                    true
                } == true
                // Enqueue and the timeout decision share this lock. If DETECT retired a
                // chosen report before it was committed, keep waiting within the same budget.
                synchronized(lock) {
                    if (closed || wifiRecovery !== recovery) return null
                    val selected = timelyReplacement(recovery)
                    if (selected == null) {
                        if (signalled) return@synchronized
                        if (waitUntilMillis >= deadlineMillis) close()
                        return null
                    }
                    if (!selected.whileSourceCurrent {
                        recovery.selected = selected
                        pending.removeAll { !canQueue(it.endpoint) || !recovery.matchesSelection(it.endpoint, selected) }
                        standby.updateAndGet { it?.takeIf { endpoint -> canQueue(endpoint) && recovery.matchesSelection(endpoint, selected) } }
                        latestReceivedCredentials = pending.lastOrNull { it.freshAtEnqueue }?.endpoint ?: selected
                        onSelected(selected)
                    }) return@synchronized
                    latestReceivedCredentials?.let(publishLatest)
                    return selected
                }
            }
        }

        fun finishRecoveryJoin(accept: (CarPlayEndpoint) -> Boolean = { true }) = synchronized(lock) {
            val recovery = wifiRecovery ?: return@synchronized
            recovery.joining = false
            fun release(arrival: DeferredArrival, endpoint: CarPlayEndpoint): Boolean {
                var accepted = false
                endpoint.whileSourceCurrent {
                    if (canQueue(endpoint) && endpoint.sourceGeneration?.canPublish != false && accept(endpoint) &&
                        endpoint.sourceGeneration?.canPublish != false) {
                        arrival.commit(endpoint)
                        enqueue(endpoint, arrival.enqueuedAt)
                        accepted = true
                    }
                }
                if (accepted) arrival.publish(endpoint)
                return accepted
            }
            while (true) {
                val deferred = recovery.deferred.removeFirstOrNull() ?: break
                val endpoint = withoutVerifiedRoute(deferred.endpoint)
                if (!release(deferred, endpoint)) continue
                if (recovery.hasRetiredUnknownSelection()) recovery.selected = endpoint
                val route = deferred.followingAddress ?: continue
                if (route.endpoint.verifiedAirplayNetworkHandle == null) release(route, route.endpoint)
            }
        }

        fun finishRecovery() = synchronized(lock) { wifiRecovery = null }

        fun canStopAfterWifiLoss(
            lostCredentials: CarWifiRequestIdentity?,
            replacementAllowed: Boolean,
            activation: ProactiveActivation? = null,
            ownerIsCurrent: () -> Boolean,
        ): Boolean = synchronized(lock) {
            if (!ownerIsCurrent()) return@synchronized false
            if (!replacementAllowed && activation == null) return@synchronized true
            if (replacementAllowed && wifiRecovery?.let { it.joining && it.deferred.any { arrival -> canQueue(arrival.endpoint) } } == true) {
                return@synchronized false
            }
            val latest = latestReceivedCredentials?.takeIf { canQueue(it) && hasFreshCredentials(it) } ?: newestPendingCredentials()
            if (latest == null || matchesLostRequest(lostCredentials, latest)) {
                return@synchronized true
            }
            // Releasing the pending activation wakes the same connect job. It retires the
            // old engine and applies the credentials still in this inbox.
            if (activation != null) !activation.interceptTerminal("视频就绪前旧 Wi-Fi 已断开，处理本轮新热点凭据")
            else !replacementAllowed
        }

        fun newestCredentials(current: CarPlayEndpoint): CarPlayEndpoint = synchronized(lock) {
            val generation = current.sourceGeneration
            newestPendingCredentials { candidate ->
                val source = candidate.sourceGeneration
                generation == null || source == null || source === generation ||
                    source.rfcommRegistration > generation.rfcommRegistration
            } ?: current
        }

        private fun credentialsPending(): Boolean = newestPendingCredentials() != null

        private fun eligibleCredentials(endpoint: CarPlayEndpoint): Boolean =
            wifiRecovery?.independentAddress(endpoint) != true && hasFreshCredentials(endpoint)

        private fun newestPendingCredentials(allowed: (CarPlayEndpoint) -> Boolean = { true }): CarPlayEndpoint? {
            if (closed) return null
            return pending.lastOrNull { canQueue(it.endpoint) && allowed(it.endpoint) && eligibleCredentials(it.endpoint) }?.endpoint
                ?: standby.get()?.takeIf { canQueue(it) && allowed(it) && eligibleCredentials(it) }
        }

        fun close() = synchronized(lock) {
            closed = true
            wake.close()
            pending.clear()
            latestReceivedCredentials = null
            latestCtrlCredentials = null
            failedRawJoin = null
            wifiRecovery = null
        }
    }

    /** Network discovery may run outside the session lock. Its result must survive the same handoff epoch. */
    class Handoff<R : Any, N : Any> {
        class CtrlBinding<R, N>(
            val request: R, val network: N, val receiver: String, val ssid: String, val bssid: String?,
            val credentialRevision: Long,
        )

        private data class State<R, N>(
            val request: R? = null, val receiver: String? = null, val network: N? = null, val provisional: Boolean = false,
            val ctrlBinding: CtrlBinding<R, N>? = null,
        )
        private val state = AtomicReference(State<R, N>())

        val cachedRequest: R? get() = state.get().takeIf { it.network != null }?.request
        val boundReceiver: String? get() = state.get().takeIf { it.network != null }?.receiver
        val provisionalNetwork: N? get() = state.get().takeIf { it.provisional }?.network
        val provisionalCtrlBinding: CtrlBinding<R, N>? get() = state.get().takeIf { it.provisional }?.ctrlBinding

        fun discoveryToken(): Any? = state.get().takeUnless { it.request != null && (it.network == null || it.provisional) }
        fun canCommitDiscovery(token: Any?): Boolean = token != null && token === state.get()

        fun begin(request: R, receiver: String): Boolean {
            val previous = state.get()
            return previous.request == null && state.compareAndSet(previous, State(request, receiver))
        }

        fun matchesTarget(target: String?, established: Boolean): Boolean =
            established || state.get().receiver?.equals(target, ignoreCase = true) != false

        fun isJoining(request: R): Boolean = state.get().let { it.request === request && it.network == null }

        fun bind(request: R, network: N, ctrlBinding: CtrlBinding<R, N>? = null) {
            val previous = state.get()
            check(previous.request === request && previous.network == null)
            check(ctrlBinding == null ||
                ctrlBinding.request === request && ctrlBinding.network == network && ctrlBinding.receiver == previous.receiver)
            check(state.compareAndSet(previous, previous.copy(network = network, provisional = true, ctrlBinding = ctrlBinding)))
        }

        fun finishJoining(request: R) {
            val previous = state.get()
            if (previous.request === request && previous.network == null) state.compareAndSet(previous, State())
        }

        fun confirm(network: N) {
            val previous = state.get()
            if (previous.provisional && previous.network == network)
                state.compareAndSet(previous, previous.copy(provisional = false, ctrlBinding = null))
        }

        fun provisionalRequest(network: N): R? = state.get().takeIf { it.provisional && it.network == network }?.request

        // The failed replacement's address, AP and credentials are never copied.
        // A live cache delivery on the same car can earn a new listener ticket
        // only after the caller independently verifies the old route.
        fun revalidateCtrl(expected: CtrlBinding<R, N>, failed: CarPlayEndpoint, revision: Long,
                           verifyRoute: () -> Boolean): Boolean {
            val before = state.get()
            val password = failed.passphrase ?: return false
            if (!before.provisional || before.ctrlBinding !== expected || revision <= expected.credentialRevision ||
                !failed.sourceIsCurrent || failed.fromInvite || failed.proactive ||
                !failed.bluetoothHotspot?.peer.equals(expected.receiver, true) ||
                !RawWpaKey.matches(password) ||
                CarWifiJoinPolicy.security(failed.wifiSecurityType, password) != CarWifiJoinPolicy.Security.WPA2 ||
                !verifyRoute() || !failed.sourceIsCurrent) return false
            val renewed = CtrlBinding(expected.request, expected.network, expected.receiver,
                expected.ssid, expected.bssid, revision)
            return state.compareAndSet(before, before.copy(ctrlBinding = renewed))
        }

        fun clear(request: R) {
            val previous = state.get()
            if (previous.request === request) state.compareAndSet(previous, State())
        }
    }

    fun credentialBlockReason(target: String?, bonded: String?, paired: Boolean, desktop: Boolean): String? = when {
        target == null || PairingEvidence.receiverKey(target) == null -> "target_not_selected"
        !target.equals(bonded, ignoreCase = true) -> "bluetooth_not_bonded"
        !paired -> "carplay_not_paired"
        desktop -> "desktop_receiver"
        else -> null
    }

    /**
     * Manual cache restore prefers an explicit target; otherwise it follows the active iAP2/ACL peer
     * (only when that peer is an eligible paired car) or the single eligible paired car.
     */
    fun resolveManualTarget(
        explicitTarget: String?,
        activePeer: String?,
        currentAclReceiver: String?,
        pairedCandidates: Set<String>,
    ): String? {
        if (!explicitTarget.isNullOrBlank()) return explicitTarget
        val normalized = pairedCandidates.mapNotNull { candidate ->
            candidate.takeIf { PairingEvidence.receiverKey(it) != null }
        }.distinctBy { it.uppercase() }
        fun match(peer: String): String? = normalized.firstOrNull { it.equals(peer, ignoreCase = true) }
        if (!activePeer.isNullOrBlank()) return match(activePeer)
        if (!currentAclReceiver.isNullOrBlank()) return match(currentAclReceiver)
        return normalized.singleOrNull()
    }

    fun canRemember(
        passphrase: String?, freshHotspot: Boolean, ownedRequest: Boolean, localOnly: Boolean, desktop: Boolean,
    ): Boolean = !passphrase.isNullOrEmpty() && freshHotspot && ownedRequest && localOnly && !desktop

    fun cacheSsidMatchesReceiver(ssid: String, receiver: String, knownNetworks: Set<String>): Boolean {
        val receiverKey = PairingEvidence.receiverKey(receiver) ?: return false
        return knownNetworks.none { row ->
            row.substringBeforeLast('|', "") == ssid &&
                PairingEvidence.receiverKey(row.substringAfterLast('|', ""))?.let { it != receiverKey } == true
        }
    }

    fun canUseEndpoint(hasCache: Boolean, carNetworkReady: Boolean, freshCredentials: Boolean): Boolean =
        !hasCache || carNetworkReady || freshCredentials

    fun canUseIap2Activation(automaticProvisionalWifi: Boolean, freshCredentials: Boolean): Boolean =
        !automaticProvisionalWifi || freshCredentials

    fun <N> canReplaceBinding(bound: N?, invitationOnly: N?, currentSsid: String?, cachedSsid: String): Boolean =
        bound == null || (bound == invitationOnly && currentSsid != cachedSsid)

    @Synchronized
    fun save(context: Context, receiver: String, credentials: Credentials) {
        val peer = PairingEvidence.receiverKey(receiver) ?: return
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(key(create = true)))
        cipher.updateAAD(peer.encodeToByteArray())
        val payload = credentials.encode()
        val ciphertext = cipher.doFinal(payload)
        check(cipher.iv.size == NONCE_BYTES)
        val file = file(context, peer)
        check(file.baseFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(ciphertext)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    @Synchronized
    fun load(context: Context, receiver: String): Credentials? {
        val peer = PairingEvidence.receiverKey(receiver) ?: return null
        val file = file(context, peer)
        if (!file.baseFile.isFile) return null
        val stored = file.readFully()
        val key = key(create = false) ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, stored, 0, NONCE_BYTES))
        cipher.updateAAD(peer.encodeToByteArray())
        val decoded = cipher.doFinal(stored, NONCE_BYTES, stored.size - NONCE_BYTES)
        return Credentials.decode(decoded)
    }

    @Synchronized
    fun forget(context: Context, receiver: String) {
        PairingEvidence.receiverKey(receiver)?.let { file(context, it).delete() }
    }

    @Synchronized
    fun forgetAll(context: Context) {
        directory(context).listFiles().orEmpty()
            .filter { it.name.matches(Regex("bt_[0-9a-f]{12}(?:\\.new|\\.bak)?")) }
            .forEach { it.delete() }
    }

    private fun directory(context: Context) = File(context.noBackupFilesDir, "bmw-local-wifi")

    private fun file(context: Context, peer: String) = AtomicFile(File(directory(context), peer))

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }
}
