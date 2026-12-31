package io.github.hypercar.net

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Pick a channel for each request and share one deadline across the initial join and fallback. */
internal object WifiApRetry {
    private const val HISTORICAL_CHECK_MS = 4_000L
    private const val PROTOCOL_CHECK_MS = 12_000L
    private const val MISSING_AP_BACKOFF_MS = 2_000L

    fun matchingSuccessfulAp(ap: CarWifiApMemory.AccessPoint?, declaredFrequency: Int?): CarWifiApMemory.AccessPoint? =
        ap?.takeIf { it.frequency != null && (declaredFrequency == null || it.frequency == declaredFrequency) }

    data class Budget(val associationWaitMs: Long, val deadlineMillis: Long, val hintCheckMillis: Long? = null,
        val repeatedFullScan: Boolean = false, val guardedFullScan: Boolean = false,
        val watchHintFailure: Boolean = false, val transition: Boolean = false) {
        fun scoped(target: Target, preferSuccessfulAp: Boolean, frequency: Int? = target.frequency) =
            (preferSuccessfulAp || watchHintFailure) && (target.bssid != null || frequency != null)

        fun failureDecision(target: Target, scoped: Boolean, hint: FallbackDecision,
            full: FallbackDecision?): FallbackDecision? = when {
            scoped -> hint
            !repeatedFullScan && target.bssid == null && target.frequency == null && full != null -> full
            transition -> FallbackDecision()
            else -> null
        }
    }

    data class Target(val ap: WifiApHint?, val protocolFrequency: Int? = null, val successfulAp: CarWifiApMemory.AccessPoint? = null,
        val advertisedBssid: String? = null) {
        val bssid: String? get() = advertisedBssid ?: successfulAp?.bssid ?: ap?.bssid
        val frequency: Int? get() = protocolFrequency ?: successfulAp?.frequency ?: ap?.takeIf {
            it.ageSeconds <= WifiApHint.MAX_SCAN_AGE_SECONDS && it.frequency in 2400..7125
        }?.frequency
        val source: String get() = when {
            advertisedBssid != null -> "iap2_ap"
            successfulAp != null -> "successful_ap"
            protocolFrequency != null -> "iap2"
            frequency != null -> "scan"
            else -> "full_scan"
        }
    }

    suspend fun <T> join(hint: WifiApHint?, normalWaitMs: Long, current: () -> Boolean,
        associated: () -> Boolean, protocolFrequency: Int? = null, retryAllowed: () -> Boolean = { true },
        now: () -> Long = { System.nanoTime() / 1_000_000 },
        mayStartRequest: suspend () -> Boolean = { true },
        preferSuccessfulAp: Boolean = false, successfulAp: CarWifiApMemory.AccessPoint? = null,
        declaredFrequency: Int? = protocolFrequency,
        fullScanFailure: FallbackDecision? = null, associationInProgress: suspend () -> Boolean = { false },
        advertisedBssid: String? = null,
        preferFullScan: Boolean = false,
        deadlineMillis: Long? = null,
        singleSubmission: Boolean = false,
        attempt: suspend (Target, Budget) -> T?): T? {
        val started = now()
        val deadline = minOf(started + normalWaitMs, deadlineMillis ?: Long.MAX_VALUE)
        suspend fun admitted(): Boolean {
            if (!preferSuccessfulAp && deadlineMillis == null) return mayStartRequest()
            return withTimeoutOrNull(deadline - now()) { mayStartRequest() } == true && now() < deadline
        }
        val advertised = CarWifiApMemory.normalize(advertisedBssid)
        if (advertised != null) {
            if (!admitted()) return null
            // Search for the exact AP without imposing a potentially ambiguous channel number.
            return attempt(Target(null, advertisedBssid = advertised), Budget(deadline - now(), deadline))
        }
        // Only pin the AP on the first request if its scan agrees with the supplied channel.
        // An exact BSSID can otherwise go straight through Android's cached approval path.
        val confirmed = if (preferSuccessfulAp) matchingSuccessfulAp(successfulAp, declaredFrequency) else null
        val scanned = hint?.takeIf { declaredFrequency == null || it.frequency == declaredFrequency }
        // With just one submission there is no fallback to take over an early
        // hint timeout. Keep the request alive through the original deadline.
        if (singleSubmission) {
            if (!admitted()) return null
            // fromMemory only breaks ties among APs present in a fresh scan.
            val fresh = scanned?.takeIf { it.ageSeconds in 0.0..WifiApHint.MAX_SCAN_AGE_SECONDS }
            return attempt(Target(fresh), Budget(deadline - now(), deadline))
        }
        val first = if (preferSuccessfulAp && preferFullScan && confirmed == null && protocolFrequency != null)
            Target(null) else Target(scanned.takeIf { confirmed == null }, protocolFrequency, confirmed)
        val fallback = when {
            preferSuccessfulAp -> Target(null).takeIf { first.bssid != null || first.frequency != null }
            protocolFrequency != null -> Target(hint?.takeUnless { it.frequency == protocolFrequency })
            hint?.fromMemory == true -> Target(null)
            else -> null
        }
        val guardedFullScan = !preferSuccessfulAp && protocolFrequency != null && fallback?.ap == null
        val checkAfter = when {
            preferSuccessfulAp && first.bssid != null -> HISTORICAL_CHECK_MS
            preferSuccessfulAp && first.frequency != null -> minOf(PROTOCOL_CHECK_MS, normalWaitMs / 2)
            guardedFullScan -> minOf(PROTOCOL_CHECK_MS, normalWaitMs / 2)
            protocolFrequency != null && fallback?.ap != null -> PROTOCOL_CHECK_MS
            protocolFrequency == null && hint?.fromMemory == true -> HISTORICAL_CHECK_MS
            else -> null
        }
        val hintCheck = checkAfter?.let { started + it }?.takeIf { it < deadline }
        if (!admitted()) return null
        // Android applies the requestNetwork timeout before the app can inspect STA progress.
        attempt(first, Budget(deadline - started, deadline, hintCheck, guardedFullScan = guardedFullScan,
            watchHintFailure = fallback != null))?.let { return it }
        // A delivered request, including one still waiting for DHCP/capabilities, belongs
        // to the Wi-Fi lifetime. Do not withdraw or replace it to retry an AP hint.
        suspend fun remainingForRetry(allowed: () -> Boolean): Long {
            currentCoroutineContext().ensureActive()
            if (!current() || associated() || !allowed() || !admitted()) return 0
            currentCoroutineContext().ensureActive()
            if (!current() || associated() || !allowed()) return 0
            // A BMW station can start joining while the old request is being
            // retired or while the re-admission check is suspended.
            if (preferSuccessfulAp) {
                val probeMs = (deadline - now()).coerceIn(0L, 500L)
                if (withTimeoutOrNull(probeMs) { associationInProgress() } != false) return 0
                currentCoroutineContext().ensureActive()
                if (!current() || associated() || !allowed()) return 0
            }
            return (deadline - now()).coerceIn(0, normalWaitMs)
        }
        if (fallback != null) {
            if (guardedFullScan && withTimeoutOrNull((deadline - now()).coerceIn(0L, 500L)) { associationInProgress() } != false) return null
            val remaining = remainingForRetry(retryAllowed)
            if (remaining == 0L) return null
            attempt(fallback, Budget(remaining, deadline, guardedFullScan = guardedFullScan))?.let { return it }
            if (guardedFullScan) return null
        }
        val lastTarget = fallback ?: first
        if (fullScanFailure == null || lastTarget.bssid != null || lastTarget.frequency != null ||
            !fullScanFailure.mayAwaitMissingAp() || !current() || associated()) return null
        val remaining = deadline - now()
        if (remaining <= MISSING_AP_BACKOFF_MS) return null
        // Android reports the reason and onUnavailable independently. Keep the failed
        // request's listener through the backoff, including the final submission decision.
        val systemIdle = withTimeoutOrNull(remaining) {
            delay(MISSING_AP_BACKOFF_MS)
            // BMW checks again after mayStartRequest, within the remaining budget.
            current() && !associated() && fullScanFailure.canRepeatFullScan() &&
                (preferSuccessfulAp || !associationInProgress())
        } == true
        if (!systemIdle) return null
        val retryWait = remainingForRetry(fullScanFailure::canRepeatFullScan)
        if (retryWait == 0L) return null
        return attempt(Target(null), Budget(retryWait, deadline, repeatedFullScan = true))
    }

    /** A framework failure and the submission that would replace its request share one lock. */
    class FallbackDecision {
        private var blockingStage: String? = null
        private var submitted = false
        private var detachedUnavailable = false
        private var missingAp = false
        private var associationFailed = false

        @Synchronized fun record(stage: String) {
            if (submitted) return
            if (!CarWifiJoinPolicy.canRetryHint(stage, timedOut = true)) blockingStage = stage
            if (stage != "unknown") missingAp = stage == "ap_not_found"
            associationFailed = stage == "association"
        }

        @Synchronized fun detachedUnavailable() { detachedUnavailable = true }
        @Synchronized fun observingFailure(): Boolean = !submitted
        @Synchronized fun blockedByStage(): String? = blockingStage
        @Synchronized fun mayAwaitMissingAp(): Boolean = detachedUnavailable && blockingStage == null && !submitted
        @Synchronized fun canRepeatFullScan(): Boolean = mayAwaitMissingAp() && missingAp
        @Synchronized fun canTrySae(): Boolean = mayAwaitMissingAp() && associationFailed

        // A definitive refusal may follow onUnavailable while the STA check or
        // foreground prompt is pending. Serialize the final check with record().
        @Synchronized fun submitSae(request: () -> Boolean): Boolean {
            if (!canTrySae()) return false
            submitted = true
            return request()
        }

        // Keep listening for late WPA2 failures while the caller checks Android
        // and waits for the ctrl/inbox locks. Claim the retry only at the write.
        fun submitSaeAfterAdmission(admit: (() -> Unit) -> Boolean, request: () -> Unit): Boolean {
            if (!canTrySae()) return false
            var sent = false
            admit {
                submitSae {
                    request()
                    sent = true
                    true
                }
            }
            return sent
        }

        @Synchronized fun submit(requireMissingAp: Boolean = false, request: () -> Boolean): Boolean {
            if (blockingStage != null || submitted || requireMissingAp && !canRepeatFullScan()) return false
            return request().also { submitted = it }
        }
    }

    /** Only the detached WPA2 request may authorize its own SAE replacement. A
     * terminal result (including failure) stops the ordinary channel retry loop. */
    suspend fun <T : Any> afterAssociationFailure(
        failed: FallbackDecision, target: Target, budget: Budget,
        now: () -> Long, current: () -> Boolean, busy: suspend () -> Boolean,
        stop: T, attempt: suspend (Target, Budget) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        if (!failed.canTrySae() || !current()) return stop
        val check = (budget.deadlineMillis - now()).coerceIn(0L, 500L)
        if (check == 0L || withTimeoutOrNull(check) { busy() } != false) return stop
        currentCoroutineContext().ensureActive()
        if (!failed.canTrySae() || !current()) return stop
        val remaining = budget.deadlineMillis - now()
        if (remaining <= 0) return stop
        // Retain the AP constraint and channel. Never widen the network match
        // or start another hint timer while changing authentication.
        return attempt(target, Budget(remaining, budget.deadlineMillis, transition = true))
    }

    /** All network requests in this join share the same automatic ACL admission. */
    class Admission(private val current: () -> Boolean, private val recheck: Boolean = false,
                    private val claim: (() -> Unit) -> Boolean) {
        private var admitted = false
        fun isCurrent(): Boolean = admitted && current()
        fun submit(request: () -> Unit): Boolean {
            if (!current()) return false
            if (!admitted || recheck) return claim(request).also { if (it) admitted = true }
            request()
            return true
        }
    }
}
