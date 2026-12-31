package io.github.hypercar.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import io.github.hypercar.perm.AppPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.Executor

/** The SSID-wide PSK/SAE flags below may describe different APs. Only one
 * current scan record can prove that a particular AP offers both. */
internal enum class WifiApSecurityEvidence {
    UNKNOWN, AMBIGUOUS, PSK_ONLY, SAE_ONLY, MIXED;

    class Scan(bssid: String?, val timestampUs: Long, capabilities: String?) {
        val ap = CarWifiApMemory.normalize(bssid)
        val security = classify(capabilities)
    }

    companion object {
        private val maxAgeUs = (WifiApHint.MAX_SCAN_AGE_SECONDS * 1_000_000).toLong()

        private fun classify(capabilities: String?): WifiApSecurityEvidence {
            val protocols = capabilities.orEmpty().uppercase().split('[', ']').filter {
                it.startsWith("RSN-") || it.startsWith("WPA2-") || it.startsWith("WPA3-")
            }
            val tokens = protocols.flatMap { it.split('-', '+', '/') }
            val sae = tokens.any { it == "SAE" || it.startsWith("SAE_") }
            return when {
                "PSK" in tokens && sae -> MIXED
                sae -> SAE_ONLY
                "PSK" in tokens -> PSK_ONLY
                else -> UNKNOWN
            }
        }

        // Android may deliver an older scan snapshot with a failure callback.
        // Keep only the newest fresh sample(s) per AP, retaining ties if the
        // security flags disagree. No callback refreshes their timestamps.
        fun merge(previous: List<Scan>, incoming: List<Scan>, nowUs: Long): List<Scan> =
            (previous + incoming).filter { it.timestampUs > 0 && nowUs - it.timestampUs in 0L..maxAgeUs }
                .groupBy { it.ap }.values.flatMap { records ->
                    val latest = records.maxOf { it.timestampUs }
                    records.filter { it.timestampUs == latest }.distinctBy { it.security }
                }

        // Called with exact SSID matches only. Recheck freshness at use time:
        // the same request may have spent seconds waiting for Android's reply.
        fun resolve(scans: List<Scan>, targetBssid: String?, nowUs: Long): WifiApSecurityEvidence {
            val target = targetBssid?.let { CarWifiApMemory.normalize(it) ?: return UNKNOWN }
            val fresh = scans.filter {
                it.timestampUs > 0 && nowUs - it.timestampUs in 0L..maxAgeUs && (target == null || it.ap == target)
            }
            val latest = fresh.maxByOrNull { it.timestampUs } ?: return UNKNOWN
            if (fresh.any { it.ap != latest.ap }) return AMBIGUOUS
            if (latest.ap == null) return UNKNOWN
            if (fresh.any { it.timestampUs == latest.timestampUs && it.security != latest.security }) return AMBIGUOUS
            return latest.security
        }
    }
}

/** Observations for one local-only request. Never scan, select an AP or modify the request. */
internal class WifiJoinDiagnostics(
    context: Context,
    private val target: String,
    private val channelTrial: WifiChannelHistory.Trial? = null,
    private val targetBssid: String? = null,
    private val mayRetrySae: Boolean = false,
    private val output: (String) -> Unit,
) {
    enum class StationProgress {
        ACTIVE, IDLE, UNKNOWN, COMPLETED_HIDDEN;

        // Redacted or secondary STA state still permits verification by Network handle.
        val mayVerifyNetwork: Boolean get() = this != IDLE
        val ambiguous: Boolean get() = this == UNKNOWN || this == COMPLETED_HIDDEN
        // #410: this protects a pending request, never proves the receiver's identity.
        val protectBmwRequest: Boolean get() = this == ACTIVE || this == COMPLETED_HIDDEN

        // After onUnavailable a redacted primary STA can be unrelated to the failed
        // local-only request. A verified target or a delivered handle still wins.
        fun blocksBmwFallback(joining: Boolean, unavailable: Boolean, delivered: Boolean): Boolean =
            joining || delivered || this == ACTIVE || (this == COMPLETED_HIDDEN && !unavailable)
    }

    val id: String = UUID.randomUUID().toString()
    private val started = SystemClock.elapsedRealtime()
    private val app = context.applicationContext
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val multiSta = runCatching { wifi?.isStaConcurrencyForLocalOnlyConnectionsSupported }.getOrNull()
    private var previousStation: String? = null
    private var removeListener: (() -> Unit)? = null
    private val failureEvidence = SpecifierJoinFailure.Evidence()
    @Volatile private var securityScans = emptyList<WifiApSecurityEvidence.Scan>()
    val apSecurity: WifiApSecurityEvidence
        get() = WifiApSecurityEvidence.resolve(securityScans, targetBssid, SystemClock.elapsedRealtimeNanos() / 1000L)
    @Volatile private var sawTargetStation = false
    @Volatile private var submittedAt: Long? = null
    @Volatile private var available: Pair<Long, Long>? = null
    @Volatile private var releasedAt: Long? = null
    @Volatile var unavailable = false
        private set
    fun unavailable() { unavailable = true }
    val delivered get() = available != null
    var hiddenCompletedObserved = false
        private set
    private var firstLoss: Pair<Long, Long>? = null
    val failureStage: String? get() = failureEvidence.code?.let(::failureReason)

    suspend fun awaitFailureAfterUnavailable(remainingMs: Long = Long.MAX_VALUE) {
        if (removeListener != null) failureEvidence.awaitAfterUnavailable(remainingMs)
    }

    fun log(message: String, at: Long = SystemClock.elapsedRealtime()) =
        output("request_id=$id elapsed_ms=${at - started} mono_ms=$at $message")

    fun submitted() {
        val at = SystemClock.elapsedRealtime()
        submittedAt = at
        log("request_submitted", at)
    }

    fun available(network: Network, specifierMatched: Boolean = false) {
        val at = SystemClock.elapsedRealtime()
        val handle = network.networkHandle
        // The matching specifier identifies the single station even when WifiInfo hides the SSID.
        channelTrial?.observe("delivered")
        if (specifierMatched && multiSta == false) sawTargetStation = true
        val previous = available
        if (previous?.first == handle) return
        available = handle to at
        log("callback=available handle=$handle since_submit_ms=${submittedAt?.let { at - it }} " +
            "replaces_handle=${previous?.first} specifier_matched=$specifierMatched", at)
    }

    fun observes(network: Network): Boolean = available?.first == network.networkHandle

    fun release(reason: String, unregister: () -> Unit) {
        val at = SystemClock.elapsedRealtimeNanos()
        releasedAt = at
        val handle = available?.first
        val lostFirst = synchronized(this) { firstLoss?.let { it.first == handle && it.second <= at } == true }
        log("withdraw_request origin=app reason=$reason handle=$handle observed_loss_before_release=$lostFirst", at / 1_000_000)
        runCatching(unregister).onFailure { log("withdraw_request_error error=${it.javaClass.simpleName}") }
    }

    fun ignoredLoss(network: Network, at: Long) {
        log("callback=lost_ignored source=specifier handle=${network.networkHandle} " +
            "app_release_before_loss=${releasedAt?.let { it <= firstLossAt(network.networkHandle, at) } == true}", at / 1_000_000)
    }

    private fun granted(permission: String) = runCatching {
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }.getOrNull()

    fun hiddenSsidHint(shizukuReady: Boolean): String? {
        hiddenCompletedObserved = true
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val location = AppPermissions.systemLocationEnabled(app)
        log("ssid_visibility=hidden supplicant=COMPLETED fine_location=$fine location_enabled=$location shizuku_ready=$shizukuReady target_verified=false")
        return visibilityHint(fine, location, shizukuReady)
    }

    fun start(specifier: WifiNetworkSpecifier, isCurrent: () -> Boolean,
        recordFailure: (String) -> Unit = {}) {
        val importance = runCatching {
            ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
        }.getOrNull()
        log("request_context sdk=${Build.VERSION.SDK_INT} process_importance=$importance wifi_enabled=${runCatching { wifi?.isWifiEnabled }.getOrNull()} " +
            "local_only_multi_sta=$multiSta")
        val location = AppPermissions.systemLocationEnabled(app)
        val nearby = if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.NEARBY_WIFI_DEVICES) else "not_required"
        log("scan_environment location_enabled=$location fine_location=${granted(Manifest.permission.ACCESS_FINE_LOCATION)} " +
            "nearby_wifi=$nearby coarse_location=${granted(Manifest.permission.ACCESS_COARSE_LOCATION)}")
        station()
        scanCache("before_request")
        if (Build.VERSION.SDK_INT >= 34 && wifi != null) {
            try {
                removeListener = listenForFailure(wifi, specifier, isCurrent, recordFailure)
                log("framework_failure_listener=registered")
            } catch (e: RuntimeException) {
                log("framework_failure_listener=unavailable error=${e.javaClass.simpleName}")
            }
        } else log("framework_failure_listener=unsupported")
    }

    @RequiresApi(34)
    private fun listenForFailure(wifi: WifiManager, specifier: WifiNetworkSpecifier, isCurrent: () -> Boolean,
        recordFailure: (String) -> Unit): () -> Unit {
        val listener = WifiManager.LocalOnlyConnectionFailureListener { failed, code ->
            if (failed != specifier) return@LocalOnlyConnectionFailureListener
            // The retry gate may already have advanced to the next request. This
            // observer only owns the original trial, never the current global one.
            val current = isCurrent()
            if (current || submittedAt != null) channelTrial?.observe(failureReason(code))
            if (current) {
                val stage = failureReason(code)
                publishFailure(mayRetrySae, stage, isCurrent, refresh = { scanCache("framework_failure") }) {
                    recordFailure(stage)
                    failureEvidence.record(code)
                    log("framework_failure=$stage code=$code")
                }
            }
        }
        wifi.addLocalOnlyConnectionFailureListener(Executor { it.run() }, listener)
        return { wifi.removeLocalOnlyConnectionFailureListener(listener) }
    }

    // On multi-STA phones this snapshot may describe another connection. Always expose
    // whether the visible SSID matches, and retain unknown when Android redacts it.
    @Suppress("DEPRECATION")
    fun station(): StationProgress {
        val (snapshot, progress) = runCatching {
            val info = wifi?.connectionInfo
            val match = ssidMatch(info?.ssid, target)
            val state = info?.supplicantState
            if (match == "true" && state == SupplicantState.COMPLETED) sawTargetStation = true
            "system_sta ssid_match=$match supplicant=${state ?: "unknown"}" to stationProgress(match, state, multiSta)
        }.getOrElse { "system_sta unavailable=${it.javaClass.simpleName}" to StationProgress.UNKNOWN }
        if (snapshot != previousStation) {
            previousStation = snapshot
            log(snapshot)
        }
        return progress
    }

    fun lost(cm: ConnectivityManager, lost: Network, bound: Boolean, source: String, at: Long) {
        val handle = lost.networkHandle
        val current = available?.takeIf { it.first == handle }
        val shouldSample = synchronized(this) {
            val alreadySeen = firstLoss?.first == handle
            firstLoss = handle to firstLossAt(handle, at)
            !alreadySeen
        }
        val releaseFirst = releasedAt?.let { it <= firstLossAt(handle, at) } == true
        val targetBeforeLoss = sawTargetStation
        val atMs = at / 1_000_000
        log("callback=lost source=$source handle=${lost.networkHandle} bound=$bound " +
            "since_submit_ms=${submittedAt?.let { atMs - it }} since_available_ms=${current?.let { atMs - it.second }} " +
            "app_release_before_loss=$releaseFirst", atMs)
        if (shouldSample) CoroutineScope(Dispatchers.IO).launch {
            lossSnapshot(cm, lost, "initial", releaseFirst, targetBeforeLoss)
            delay(1000)
            lossSnapshot(cm, lost, "after_1s", releaseFirst, targetBeforeLoss)
            delay(2000)
            lossSnapshot(cm, lost, "after_3s", releaseFirst, targetBeforeLoss)
        }
    }

    @Synchronized private fun firstLossAt(handle: Long, at: Long): Long =
        firstLoss?.takeIf { it.first == handle }?.let { minOf(at, it.second) } ?: at

    @Suppress("DEPRECATION")
    private fun lossSnapshot(cm: ConnectivityManager, lost: Network, phase: String,
        releaseFirst: Boolean, targetBeforeLoss: Boolean) {
        val state = runCatching {
            val station = wifi?.connectionInfo
            val visible = cm.allNetworks.mapNotNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
                val props = cm.getLinkProperties(network)
                val ipv4 = props?.linkAddresses?.filter { it.address is java.net.Inet4Address }?.map { it.toString() }
                "${network.networkHandle}/ssid_match=${ssidMatch((caps.transportInfo as? WifiInfo)?.ssid, target)}/ipv4=$ipv4/routes=${props?.routes?.size}"
            }
            val match = ssidMatch(station?.ssid, target)
            val handleVisible = cm.getNetworkCapabilities(lost) != null
            val category = lossCategory(releaseFirst, multiSta == false, targetBeforeLoss, match,
                station?.supplicantState, handleVisible)
            "classification=$category supplicant=${station?.supplicantState} sta_ssid_match=$match " +
                "single_sta=${multiSta == false} target_seen_connected=$targetBeforeLoss " +
                "lost_handle_visible=$handleVisible default_handle=${cm.activeNetwork?.networkHandle} visible_wifi=$visible"
        }.getOrElse { "snapshot_error=${it.javaClass.simpleName}" }
        log("loss_snapshot phase=$phase handle=${lost.networkHandle} $state")
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun scanCache(phase: String) {
        var observations = emptyList<WifiApSecurityEvidence.Scan>()
        val snapshot = runCatching {
            val scans = wifi?.scanResults ?: return@runCatching "read=unavailable target_seen=unknown"
            val matches = scans.filter { it.SSID == target }
            val newest = matches.maxOfOrNull { it.timestamp }
            observations = matches.map { WifiApSecurityEvidence.Scan(it.BSSID, it.timestamp, it.capabilities) }
            // Only protocol characteristics, never SSIDs, BSSIDs or raw vendor capability strings.
            "read=${if (scans.isEmpty()) "empty" else "ok"} entries=${scans.size} target_seen=${targetVisibility(scans.size, newest != null)} newest_age_ms=${newest?.let { (SystemClock.elapsedRealtime() - it / 1000).coerceAtLeast(0) }} " +
                "target_frequencies=${matches.map { it.frequency }.distinct().sorted()} " +
                "target_psk=${matches.any { it.capabilities.orEmpty().contains("PSK") }} target_sae=${matches.any { it.capabilities.orEmpty().contains("SAE") }}"
        }.getOrElse { "read=${if (it is SecurityException) "denied" else "error"} error=${it.javaClass.simpleName} target_seen=unknown" }
        // Failure callbacks can run after location was disabled or the cache was
        // cleared. Keep the earlier evidence until its original timestamp expires.
        synchronized(this) {
            securityScans = WifiApSecurityEvidence.merge(securityScans, observations, SystemClock.elapsedRealtimeNanos() / 1000L)
        }
        log("scan_cache phase=$phase $snapshot ap_security=$apSecurity exact_ap=${targetBssid != null}")
    }

    fun close() {
        runCatching { removeListener?.invoke() }.onFailure { log("failure_listener_remove_error=${it.javaClass.simpleName}") }
        removeListener = null
        failureEvidence.code?.let { log("failure_summary stage=${failureReason(it)} code=$it; framework category only, not peer rejection cause") }
        log("join_summary " + authorizationSummary(submittedAt != null, delivered, unavailable, failureStage))
        station()
        scanCache("end_request")
    }

    companion object {
        // Only an association failure can enable SAE. Merge its scan before
        // either retry gate wakes. Refusals and other profiles must not wait
        // for a scanResults Binder call to block a pending request.
        fun publishFailure(mayRetrySae: Boolean, stage: String, isCurrent: () -> Boolean,
            refresh: () -> Unit, publish: () -> Unit) {
            if (mayRetrySae && stage == "association") {
                refresh()
                if (isCurrent()) publish()
            } else {
                publish()
                refresh()
            }
        }

        fun targetVisibility(entries: Int, seen: Boolean) = if (entries == 0) "unknown" else seen.toString()

        // Neither onUnavailable nor delivery proves whether Android showed a dialog.
        fun authorizationSummary(submitted: Boolean, delivered: Boolean, unavailable: Boolean, stage: String?): String {
            val result = when {
                delivered -> "network_delivered"
                !submitted -> "not_submitted"
                stage != null && stage != "unknown" -> stage
                unavailable -> "unavailable"
                else -> "no_callback"
            }
            val approval = if (result == "user_reject") "rejected" else "unknown"
            return "result=$result approval=$approval approval_ui=unobservable"
        }

        /** Association evidence describes what changed, without attributing the 802.11 disconnect to either side. */
        fun lossCategory(releaseFirst: Boolean, singleSta: Boolean, targetBeforeLoss: Boolean, match: String,
            state: SupplicantState?, handleVisible: Boolean): String = when {
            releaseFirst -> "app_release"
            !singleSta || !targetBeforeLoss || handleVisible -> "undetermined"
            match == "false" && state == SupplicantState.COMPLETED -> "system_wifi_switch"
            state == SupplicantState.DISCONNECTED || state == SupplicantState.INACTIVE -> "hotspot_link_disconnected"
            else -> "undetermined"
        }

        fun visibilityHint(fine: Boolean?, location: Boolean?, shizukuReady: Boolean): String? = when {
            shizukuReady -> null
            location == false -> CarWifiFailure.LOCATION_DISABLED.message
            fine == false -> CarWifiFailure.SSID_HIDDEN.message
            else -> null
        }

        fun stationProgress(match: String, state: SupplicantState?, multiSta: Boolean?): StationProgress {
            if (match == "unknown" && state == SupplicantState.COMPLETED) return StationProgress.COMPLETED_HIDDEN
            if (match != "false" && when (state) {
                    SupplicantState.AUTHENTICATING, SupplicantState.ASSOCIATING, SupplicantState.ASSOCIATED,
                    SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE -> true
                    SupplicantState.COMPLETED -> match == "true"
                    else -> false
                }) return StationProgress.ACTIVE
            if (multiSta != false || state == null || state == SupplicantState.INVALID ||
                state == SupplicantState.UNINITIALIZED) {
                return StationProgress.UNKNOWN
            }
            return StationProgress.IDLE
        }

        fun ssidMatch(reportedSsid: String?, target: String): String {
            val name = reportedSsid?.removeSurrounding("\"")
            return if (name.isNullOrBlank() || name == WifiManager.UNKNOWN_SSID) "unknown" else (name == target).toString()
        }

        fun failureReason(code: Int): String = when (code) {
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> "association"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> "authentication"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> "ip_provisioning"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> "ap_not_found"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> "ap_no_response"
            6 -> "user_reject" // STATUS_LOCAL_ONLY_CONNECTION_FAILURE_USER_REJECT, public in API 36.
            else -> "unknown"
        }
    }
}
