package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.net.CarWifiApMemory
import io.github.hypercar.net.CarWifiFailure
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.BluetoothHotspot
import kotlinx.coroutines.Job

/** One manual attempt. A pairing completed during this attempt must not change first-pair policy. */
internal class BmwManualReconnect private constructor(private val paired: Set<String>) {
    companion object {
        const val WAIT_STEP = "已收到车机热点参数，等待系统入网或车机重新邀请"

        fun observationsAgree(hotspot: BluetoothHotspot, ssid: String?, bssid: String?,
                              callbackSsid: String?, callbackBssid: String?): Boolean {
            val queried = CarWifiApMemory.normalize(bssid)
            val observed = CarWifiApMemory.normalize(callbackBssid)
            return KnownCarNetworkPolicy.bmwApObservationsAgree(hotspot.ssid, ssid, queried, callbackSsid, observed) &&
                !KnownCarNetworkPolicy.conflictingBssid(hotspot.bssid, queried ?: observed)
        }

        fun bindingWaitStage(failure: CarWifiFailure): String? = when (failure) {
            CarWifiFailure.CAPABILITIES_UNAVAILABLE -> "capabilities_pending"
            CarWifiFailure.NO_USABLE_ADDRESS -> "address_pending"
            CarWifiFailure.CHECK_EXCEPTION -> "check_pending"
            CarWifiFailure.BIND_REFUSED, CarWifiFailure.BIND_EXCEPTION -> "bind_pending"
            else -> null
        }

        fun start(profile: HeadUnitProfile, manual: Boolean, wifiRetry: Boolean, receivers: () -> Set<String>): BmwManualReconnect? {
            if (!manual || wifiRetry || !profile.usesBmwCtrlRecovery) return null
            val paired = receivers().mapTo(mutableSetOf()) { it.uppercase() }
            return if (paired.isEmpty()) null else BmwManualReconnect(paired)
        }
    }

    var waiting = false
        private set

    fun accepts(peer: String?): Boolean = peer != null && peer.uppercase() in paired

    fun queuedReplacement(current: CarPlayEndpoint, newest: CarPlayEndpoint): Boolean =
        newest !== current && accepts(newest.bluetoothHotspot?.peer)

    fun waitAfter(report: CarPlayEndpoint, fresh: Boolean, stage: String?): Boolean {
        if (stage == null || !fresh || !report.sourceIsCurrent || !accepts(report.bluetoothHotspot?.peer)) return false
        // A paired car may have changed its SSID. Keep this attempt's proof separate
        // from the saved network list and from reports allowed to submit a request.
        verifyWifi = DeferredReport(report, reuseOnly = true)
        waiting = true
        return true
    }

    private var verifyWifi: DeferredReport? = null

    fun verification(inbox: CarHotspotReconnect.EndpointInbox, incoming: CarPlayEndpoint?): DeferredReport? {
        val held = verifyWifi ?: return null
        if (!inbox.canResumeCredentials(held.report) ||
            incoming != null && !incoming.addressOnlyAirplayReport && incoming.passphrase != null) {
            verifyWifi = null
            return null
        }
        return held.takeIf { waiting && !awaitingCtrl }
    }

    // The activation loop revalidates an address after discovery. Losing the
    // network in between must not turn that second check into a new submission.
    fun verificationOnly(endpoint: CarPlayEndpoint): Boolean {
        val failed = verifyWifi?.report ?: return false
        return failed.sourceIsCurrent && failed.sourceGeneration === endpoint.sourceGeneration &&
            failed.bluetoothHotspot == endpoint.bluetoothHotspot && failed.matchesHotspotRequest(endpoint)
    }

    fun bound() {
        waiting = false
        deferredCtrl = null
    }

    // Owned by the activation loop. Keep the report through selection until the invitation's
    // network is revalidated. Never put it back into the Bluetooth inbox as a new 0x5703.
    class DeferredReport(val report: CarPlayEndpoint, val reuseOnly: Boolean)
    private var deferredCtrl: DeferredReport? = null
    val awaitingCtrl: Boolean get() = deferredCtrl != null

    fun deferForCtrl(report: CarPlayEndpoint, reuseOnly: Boolean) {
        deferredCtrl = DeferredReport(report, reuseOnly)
        waiting = true
    }

    fun takeAfterCtrl(inbox: CarHotspotReconnect.EndpointInbox, incoming: CarPlayEndpoint?,
                      pending: (CarPlayEndpoint) -> Boolean): DeferredReport? {
        val held = deferredCtrl ?: return null
        if (!inbox.canResumeCredentials(held.report) ||
            incoming != null && !incoming.addressOnlyAirplayReport && incoming.bluetoothHotspot != null && incoming.passphrase != null) {
            deferredCtrl = null
            return null
        }
        // An address can refine the held report. The merged result must pass the same guard again.
        if (incoming == null && pending(held.report)) return null
        deferredCtrl = null
        return held
    }

    // EndpointInbox calls onCredentials under the same lock as cache submission.
    // A failed request can finish before the discovery coroutine polls that report.
    @Volatile private var activeCache: Pair<Job, CarHotspotReconnect.CachedJoin>? = null
    @Volatile private var sharedArrival: CarPlayEndpoint? = null

    fun track(job: Job, cache: CarHotspotReconnect.CachedJoin) {
        activeCache = job to cache
    }

    fun onCredentials(report: CarPlayEndpoint) {
        val active = activeCache
        sharedArrival = report.takeIf { active != null && !active.first.isCompleted && active.second.canReuse(it, requireLive = true) }
    }

    /** Keep the existing proof during ACK publication. Activation still requires a published invitation. */
    fun keepPendingCtrl(report: CarPlayEndpoint, receiver: String, ssid: String,
                        credentials: CarWifiRequestIdentity?, observedBssid: String?, pending: Boolean): Boolean {
        val hotspot = report.bluetoothHotspot ?: return false
        return pending && accepts(receiver) && report.sourceIsCurrent && hotspot.peer.equals(receiver, true) &&
            hotspot.ssid == ssid && report.ssid == ssid && report.passphrase != null &&
            credentials?.matchesRequest(report.ssid, report.passphrase, report.wifiSecurityType) != false &&
            CarWifiApMemory.matchesAdvertised(hotspot.bssid, observedBssid, credentials?.bssid)
    }

    fun reuseOnly(arrived: CarPlayEndpoint?, deferred: CarPlayEndpoint?, current: CarPlayEndpoint): Boolean {
        // A new credentials message supersedes any deferred report, even if its bytes
        // are identical. An address alone is still part of the deferred request.
        if (arrived != null && !arrived.addressOnlyAirplayReport && arrived.bluetoothHotspot != null &&
            arrived.passphrase != null) return arrived === sharedArrival && arrived.sourceIsCurrent
        return deferred != null && deferred.sourceIsCurrent && deferred.sourceGeneration === current.sourceGeneration &&
            deferred.bluetoothHotspot == current.bluetoothHotspot && deferred.matchesHotspotRequest(current) &&
            deferred.wifiChannel == current.wifiChannel
    }

    /** Confined to the discovery loop. Never block that loop on an Android network callback. */
    class PendingCache {
        private var pending: Pair<Job, CarPlayEndpoint>? = null

        fun defer(inFlight: Job?, cache: CarHotspotReconnect.CachedJoin?, report: CarPlayEndpoint): Boolean {
            // The caller captured the in-flight job. Its completion may race this assignment.
            pending = if (inFlight != null && cache?.canReuse(report, requireLive = true) == true) inFlight to report else null
            return pending != null
        }

        fun takeReady(inbox: CarHotspotReconnect.EndpointInbox): CarPlayEndpoint? {
            val (job, report) = pending ?: return null
            if (!job.isCompleted || inbox.hasPendingCredentials()) return null
            pending = null
            return report.takeIf { inbox.accepts(it) }
        }
    }
}
