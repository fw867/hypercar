package io.github.hypercar.bluetooth

import android.content.Context
import android.os.Binder
import android.os.SystemClock
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal const val DISCOVERABLE_WINDOW_SECONDS = 30
private const val BMW_SYSTEM_DISCOVERABLE_SECONDS = 120
private const val BMW_ACL_WINDOW_COOLDOWN_MS = 15_000L
internal const val DISCOVERABLE_RENEW_LIMIT = 3

/**
 * BMW ID8.5 can queue a fresh paired ACL while an earlier window is still open.
 * The watcher takes the ticket only once the current lease finishes.
 */
internal fun knownBondedCar(
    bonded: Boolean,
    peer: String,
    explicitTarget: String?,
    pairedBefore: Boolean,
    sessionCar: String?,
): Boolean {
    if (!bonded || peer.isBlank()) return false
    if (!explicitTarget.isNullOrBlank()) return explicitTarget.equals(peer, ignoreCase = true)
    if (pairedBefore) return true
    return !sessionCar.isNullOrBlank() && sessionCar.equals(peer, ignoreCase = true)
}

internal fun shouldDiscoverForCarAcl(
    autoConnect: Boolean,
    knownBonded: Boolean,
    iap2Started: Boolean,
    discoverableAlreadyOn: Boolean,
    profileId: String? = null,
    manualAttemptCurrent: Boolean = false,
): Boolean = (autoConnect || manualAttemptCurrent) && knownBonded && !iap2Started &&
    (!discoverableAlreadyOn || profileId == "bmw_id85")

internal typealias SystemDiscoverabilityPrompt = suspend (() -> Boolean, SystemDiscoverabilityRequest) -> Unit

/** The Activity owns a request once accepted; cancelling the watch cannot discard its result. */
internal class SystemDiscoverabilityRequest(
    private val onUnpresented: () -> Unit = {},
    val durationSeconds: Int = DISCOVERABLE_WINDOW_SECONDS,
    private val onResult: (Int?) -> Unit,
) {
    private enum class State { NEW, OWNED, FINISHED }
    private var state = State.NEW
    private var promptLaunched = false
    private val result = CompletableDeferred<Int?>()

    @Synchronized fun takeOwnership(): Boolean {
        if (state != State.NEW) return false
        state = State.OWNED
        return true
    }

    /** Includes the runtime permission dialog preceding the discoverability confirmation. */
    @Synchronized fun notePromptLaunched() {
        promptLaunched = true
    }

    /** null = unavailable/destroyed, 0 = rejected, positive = granted duration. */
    @Synchronized fun finish(seconds: Int?) {
        if (state == State.OWNED) complete(seconds)
    }

    @Synchronized fun abandonIfUnowned() {
        if (state == State.NEW) complete(null)
    }

    suspend fun await(): Int? = result.await()

    private fun complete(seconds: Int?) {
        state = State.FINISHED
        try {
            onResult(seconds)
            if (seconds == null && !promptLaunched) onUnpresented()
        } finally {
            result.complete(seconds)
        }
    }
}

/** One immutable snapshot distinguishes a deliberate restart from unrelated replacement. */
internal class DiscoverabilityHandoff(val origin: Long, val successor: Long? = null) {
    fun keepsWindow(windowAttempt: Long, liveAttempt: Long, live: Boolean): Boolean =
        origin == windowAttempt && (successor == null || (live && liveAttempt == successor))
}

internal enum class DiscoverabilityRoute { SHELL, SYSTEM_CONFIRMATION, SKIP }

internal fun discoverabilityRoute(shizukuReady: Boolean, immediatePreparation: Boolean,
                                  prepared: Boolean, hasForegroundPrompt: Boolean,
                                  fromAcl: Boolean = false): DiscoverabilityRoute = when {
    shizukuReady -> DiscoverabilityRoute.SHELL
    hasForegroundPrompt && (fromAcl || immediatePreparation && prepared) -> DiscoverabilityRoute.SYSTEM_CONFIRMATION
    else -> DiscoverabilityRoute.SKIP
}

internal enum class ShellDiscoverabilityStart { START, FALLBACK, SKIP }

internal class DiscoverabilityWindowReadiness(
    private val current: () -> Boolean,
    private val preparationReady: () -> Boolean,
    private val claimedAcl: String?,
    private val freshAcl: (String) -> Boolean,
    private val connectedAcl: (String) -> Boolean,
) {
    fun canStart(): Boolean = current() && (claimedAcl?.let(freshAcl) ?: preparationReady())

    // A slow shell call may outlast the ACL's admission deadline while the same link stays up.
    fun canConfirmAfterShellFailure(): Boolean = current() && (claimedAcl?.let(connectedAcl) ?: preparationReady())

    fun shellStart(): ShellDiscoverabilityStart = when {
        canStart() -> ShellDiscoverabilityStart.START
        claimedAcl != null && canConfirmAfterShellFailure() -> ShellDiscoverabilityStart.FALLBACK
        else -> ShellDiscoverabilityStart.SKIP
    }
}

private const val AUTO_BMW_KEY_PREFIX = "bt:auto:"
private val bluetoothAddress = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
private val bmwName = Regex("""(?:^|[^a-z])bmw(?![a-z])|宝马""", RegexOption.IGNORE_CASE)
internal fun isBmwBluetoothName(name: String?): Boolean = bmwName.containsMatchIn(name.orEmpty())

/** 手动启动在目标已配对且蓝牙监听就绪后直接开一轮；自动重连沿用原窗口策略。 */
internal class ReconnectDiscoverabilityPolicy(
    private val immediatePreparation: Boolean = false,
    suppressManualWindow: Boolean = false,
    private val allowSecondAclWindow: Boolean = false,
) {
    private var key: String? = null
    private var readyAt = 0L
    // The decision made at click time survives a restart whose setup outlasts the first window.
    private var attempted = immediatePreparation && suppressManualWindow
    private var restoreManualAfterStaleAcl = false
    private var firstAclPeer: String? = null
    private var firstAclObservedAt = 0L
    private var secondAclAttempted = false
    private var wakeArmed = false
    /** Session already started — no further discoverable windows this watch. */
    private var sessionClaimed = false
    /** The 30s window is open; another ACL must not start a second one. */
    private var windowOpen = false
    @Synchronized
    fun shouldAttempt(enabled: Boolean, networkKey: String?, servicesReady: Boolean, sessionStarted: Boolean, now: Long,
                      preparationKey: String? = null, leaseOpen: Boolean = false,
                      aclPreparationKey: String? = null, aclObservedAt: Long = now, leaseClosedAt: Long = 0L,
                      claimAclPreparation: () -> Boolean = { true }): Boolean {
        if (sessionStarted) {
            attempted = true
            wakeArmed = false
            sessionClaimed = true
            windowOpen = false
            return false
        }
        if (sessionClaimed) return false
        if (aclPreparationKey != null && enabled && !windowOpen && !leaseOpen &&
            (firstAclPeer == null || allowSecondAclWindow && !secondAclAttempted &&
                firstAclPeer.equals(aclPreparationKey, ignoreCase = true) && aclObservedAt >= leaseClosedAt &&
                aclObservedAt - firstAclObservedAt >= BMW_ACL_WINDOW_COOLDOWN_MS) && claimAclPreparation()) {
            if (firstAclPeer == null) {
                firstAclPeer = aclPreparationKey
                firstAclObservedAt = aclObservedAt
            } else {
                secondAclAttempted = true
            }
            // One edge replaces a companion wake waiting for the same window.
            wakeArmed = false
            restoreManualAfterStaleAcl = immediatePreparation && !attempted
            return accept()
        }
        val readyKey = preparationKey ?: networkKey?.takeIf { servicesReady }
        if (!enabled || readyKey == null) { key = null; return false }
        if (immediatePreparation && preparationKey != null && !attempted) return accept(leaseOpen || windowOpen)
        if (wakeArmed) {
            wakeArmed = false
            if (windowOpen || readyKey.startsWith(AUTO_BMW_KEY_PREFIX)) return false
            key = readyKey
            readyAt = now
            return accept(leaseOpen)
        }
        if (attempted || windowOpen) return false
        if (key != readyKey) { key = readyKey; readyAt = now; return false }
        if (now - readyAt < 5_000) return false
        return accept(leaseOpen)
    }

    @Synchronized
    fun noteWindowClosed(staleAclBeforeStart: Boolean = false): Boolean {
        windowOpen = false
        val manualRestored = staleAclBeforeStart && restoreManualAfterStaleAcl && !sessionClaimed
        if (manualRestored) attempted = false
        restoreManualAfterStaleAcl = false
        return manualRestored
    }

    @Synchronized
    fun discoverableWindowOpen(): Boolean = windowOpen

    private fun accept(alreadyOpen: Boolean = false): Boolean {
        attempted = true
        windowOpen = !alreadyOpen
        return !alreadyOpen
    }

    /** Companion wake while still waiting for invite/iAP2: allow one extra discoverable window. */
    @Synchronized
    fun armForWake(): Boolean {
        if (sessionClaimed || windowOpen || !attempted || immediatePreparation || wakeArmed) return false
        wakeArmed = true
        return true
    }
}

/** An attempt may open more than one window, but shares the same renewal allowance. */
internal class DiscoverabilityRenewalBudget {
    private var remaining = DISCOVERABLE_RENEW_LIMIT

    fun hasRemaining(): Boolean = remaining > 0

    fun reserve(): Boolean {
        if (!hasRemaining()) return false
        remaining--
        return true
    }
}

internal enum class DiscoverableWindowResult { START_FAILED, CLOSED, RENEWAL_FAILED }

/** Reports the result only after the old token has been cleaned up. */
internal suspend fun runDiscoverableWindow(
    start: () -> Boolean,
    keepOpen: () -> Boolean,
    renew: (() -> Boolean)? = null,
    renewalBudget: DiscoverabilityRenewalBudget = DiscoverabilityRenewalBudget(),
    stop: suspend () -> Unit,
): DiscoverableWindowResult {
    try {
        if (!start()) return DiscoverableWindowResult.START_FAILED
        suspend fun waitForClose(seconds: Int): Boolean = withTimeoutOrNull(seconds * 1_000L) {
            while (keepOpen()) delay(250)
            true
        } == true
        while (true) {
            val canRenew = renew != null && renewalBudget.hasRemaining()
            val interval = if (canRenew) DISCOVERABLE_WINDOW_SECONDS - 5 else DISCOVERABLE_WINDOW_SECONDS
            if (waitForClose(interval) || !canRenew || !keepOpen()) return DiscoverableWindowResult.CLOSED
            if (!renewalBudget.reserve() || renew?.invoke() != true) {
                waitForClose(DISCOVERABLE_WINDOW_SECONDS - interval)
                return DiscoverableWindowResult.RENEWAL_FAILED
            }
        }
    } finally {
        withContext(NonCancellable) { stop() }
    }
}

/** Reservation excludes overlapping starts; it doesn't suppress a manual click until committed. */
internal class DiscoverabilityReservation {
    enum class Phase { IDLE, RESERVED, STARTED }

    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var lastWindowClosedAt = 0L
        private set

    @Synchronized fun acquire(): Boolean {
        if (phase != Phase.IDLE) return false
        phase = Phase.RESERVED
        return true
    }

    @Synchronized fun start() {
        check(phase == Phase.RESERVED)
        phase = Phase.STARTED
    }

    @Synchronized fun release(now: Long = 0L) {
        if (phase == Phase.STARTED) lastWindowClosedAt = now
        phase = Phase.IDLE
    }
}

internal object ReconnectDiscoverability {
    internal fun automaticBmwPreparationKey(
        profileId: String, listening: Boolean, connectionAllowed: Boolean,
        successfulCars: Set<String>, bondedName: (String) -> String?,
    ): String? {
        if (profileId != "bmw_id85" || !listening || !connectionAllowed) return null
        // 历史名称可能是当时档案的默认标签；用同一地址的系统蓝牙名称识别宝马。
        val mac = successfulCars.asSequence()
            .map { it.substringBefore('|').trim().uppercase(java.util.Locale.ROOT) }
            .distinct()
            .filter { bluetoothAddress.matches(it) && isBmwBluetoothName(bondedName(it)) }
            .singleOrNull() ?: return null
        return "$AUTO_BMW_KEY_PREFIX$mac"
    }

    /** 仅准备被动接受蓝牙连接；不授权主动拨号、Wi-Fi 入网或 RTSP 建链。 */
    fun preparationKey(
        profileId: String, manual: Boolean, targetMac: String?, listening: Boolean,
        connectionAllowed: Boolean, successfulCars: Set<String>, bondedName: (String) -> String?,
    ): String? {
        if (!listening || !connectionAllowed || (!manual && profileId != "bmw_id85")) return null
        if (!targetMac.isNullOrBlank()) {
            val mac = targetMac.trim().uppercase(java.util.Locale.ROOT)
            return if (bluetoothAddress.matches(mac) && bondedName(mac) != null) "bt:$mac" else null
        }
        if (manual) {
            // “自动识别”只在历史成功车机中有唯一仍配对的候选时通用，不猜测其他蓝牙设备。
            val mac = successfulCars.asSequence()
                .map { it.substringBefore('|').trim().uppercase(java.util.Locale.ROOT) }
                .distinct()
                .filter { bluetoothAddress.matches(it) && bondedName(it) != null }
                .singleOrNull()
            if (mac != null) return "bt:$mac"
        }
        return automaticBmwPreparationKey(profileId, listening, connectionAllowed, successfulCars, bondedName)
    }

    /** 已配对车机重连直接使用现有蓝牙链路，不再请求 30 秒可发现；首次配对仍走系统确认。 */
    internal fun pairedReconnectWithoutDiscoverability(
        targetMac: String?,
        pairedCars: Set<String>,
        bondedAddresses: Collection<String>,
    ): Boolean {
        fun normalized(value: String?): String? =
            value?.trim()?.uppercase(java.util.Locale.ROOT)?.takeIf { bluetoothAddress.matches(it) }
        val paired = pairedCars.mapNotNull { normalized(it.substringBefore('|')) }.toSet()
        val bonded = bondedAddresses.mapNotNull(::normalized).toSet()
        val target = normalized(targetMac)
        return target != null && target in paired && target in bonded
    }

    @Volatile private var activePolicy: ReconnectDiscoverabilityPolicy? = null
    /** 首扇窗已结束，或这轮不会再开窗。不在这里再武装第二扇。 */
    @Volatile private var firstWindowFinished = false

    fun armForWake(): Boolean = activePolicy?.armForWake() == true

    /** A reservation prevents duplicate ACL edges, but is not yet a window to share. */
    fun discoverableWindowOpen(): Boolean = reservation.phase != DiscoverabilityReservation.Phase.IDLE ||
        activePolicy?.discoverableWindowOpen() == true

    /** Snapshot at the actual click, before an asynchronous restart. */
    fun windowOpenAtManualClick(): Boolean = reservation.phase == DiscoverabilityReservation.Phase.STARTED

    fun firstWindowOver(): Boolean = firstWindowFinished

    private val reservation = DiscoverabilityReservation()
    private val windowScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val aclWake = Channel<Unit>(Channel.CONFLATED)

    fun wakeFromAcl() { aclWake.trySend(Unit) }

    private val bmwInvitations = BmwInvitationDiscovery(reservation)
    val bmwInvitationOffer = bmwInvitations.offer

    suspend fun offerInvitationWindow(
        attempt: Long, current: () -> Boolean, waiting: () -> Boolean, prepared: () -> Boolean, log: (String) -> Unit,
        urgent: () -> Any? = { null },
        manualConfirmation: () -> Boolean = { false },
        bmwReconnectRecovery: Boolean = true,
        opportunity: (() -> Any?)? = null,
    ) {
        val job = currentCoroutineContext().job
        fun ready() = (!ShizukuTools.isReady || urgent() != null || manualConfirmation()) && prepared()
        bmwInvitations.offerWindow(attempt, current, waiting, ready = ::ready, urgent = urgent,
            immediate = manualConfirmation, opportunity = opportunity) { prompt, stillEligible ->
            log("BT-DISCOVERY: attempt=$attempt 前台请求短暂可发现，保持本轮邀请监听")
            try {
                confirmReservedWindow(prompt, { job.isActive && stillEligible() }, log,
                    durationSeconds = if (bmwReconnectRecovery) BMW_SYSTEM_DISCOVERABLE_SECONDS else DISCOVERABLE_WINDOW_SECONDS) != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("BT-DISCOVERY: 可发现确认失败：${error.message}，继续等待车机")
                true
            }
        }
    }

    /** Once the Activity accepts the request it owns the reservation through the system result. */
    private suspend fun confirmReservedWindow(
        prompt: SystemDiscoverabilityPrompt, stillWaiting: () -> Boolean, log: (String) -> Unit,
        durationSeconds: Int = DISCOVERABLE_WINDOW_SECONDS,
        onUnpresented: () -> Unit = {},
    ): Int? {
        val request = SystemDiscoverabilityRequest(onUnpresented, durationSeconds) { seconds ->
            when {
                seconds == null -> {
                    reservation.release(SystemClock.elapsedRealtime())
                    log("BT-DISCOVERY: 未弹出系统可发现确认，继续等待车机")
                }
                seconds <= 0 -> {
                    reservation.release(SystemClock.elapsedRealtime())
                    log("BT-DISCOVERY: 未同意系统可发现请求，继续等待车机")
                }
                else -> {
                    reservation.start()
                    val expiresAt = SystemClock.elapsedRealtime() + seconds * 1_000L
                    windowScope.launch {
                        try {
                            delay((expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        } finally {
                            reservation.release(SystemClock.elapsedRealtime())
                        }
                    }
                    log("BT-DISCOVERY: 系统已允许蓝牙可发现 ${seconds}s，由系统到时关闭")
                }
            }
        }
        try {
            prompt(stillWaiting, request)
        } finally {
            request.abandonIfUnowned()
        }
        return request.await()
    }

    @Synchronized
    private fun mayStartShell(policy: ReconnectDiscoverabilityPolicy, job: Job): Boolean =
        activePolicy === policy && job.isActive && reservation.phase == DiscoverabilityReservation.Phase.RESERVED

    suspend fun watch(
        context: Context,
        attempt: Long,
        networkKey: () -> String?,
        servicesReady: () -> Boolean,
        sessionStarted: () -> Boolean,
        enqueueDiagnostic: (String) -> Unit,
        log: (String) -> Unit,
        preparationKey: () -> String? = { null },
        immediatePreparation: Boolean = false,
        systemPrompt: SystemDiscoverabilityPrompt? = null,
        discoverableStillUseful: () -> Boolean = { true },
        observeAclPreparation: () -> Pair<String, Long>? = { null },
        claimAclPreparation: (Pair<String, Long>) -> Boolean = { false },
        aclPreparationStillValid: (String) -> Boolean = { false },
        aclWindowStillCurrent: (String) -> Boolean = { false },
        aclFallbackStillConnected: (String) -> Boolean = { false },
        suppressManualWindow: Boolean = false,
        onForegroundUnavailable: () -> Unit = {},
        onAclForegroundUnavailable: () -> Unit = {},
        onShellAclForegroundUnavailable: () -> Unit = {},
        onPreparedForegroundUnavailable: (stillEligible: () -> Boolean) -> Unit = {},
        bmwReconnectRecovery: Boolean = false,
        pairedReconnect: Boolean = false,
        onRenewalFailed: (fromAcl: Boolean, windowStillCurrent: () -> Boolean) -> Unit = { _, _ -> },
    ) {
        if (pairedReconnect) {
            firstWindowFinished = true
            activePolicy = null
            log("BT-DISCOVERY: attempt=$attempt 已配对车机重连，跳过 30 秒可发现请求")
            return
        }
        val watchJob = currentCoroutineContext().job
        val policy = ReconnectDiscoverabilityPolicy(immediatePreparation, suppressManualWindow, bmwReconnectRecovery)
        val renewalBudget = DiscoverabilityRenewalBudget()
        var recoveryOffered = false
        var lastDecision: String? = null
        fun logDecision(state: String) {
            if (lastDecision == state) return
            lastDecision = state
            enqueueDiagnostic("BT-DISCOVERY: attempt=$attempt $state elapsedMs=${SystemClock.elapsedRealtime()}")
        }
        synchronized(this) {
            firstWindowFinished = false
            activePolicy = policy
        }
        try {
            while (watchJob.isActive) {
                if (sessionStarted() || activePolicy !== policy) return
                val shizukuReady = ShizukuTools.isReady
                val phase = reservation.phase
                if (phase == DiscoverabilityReservation.Phase.RESERVED) {
                    // An older watch that has not started yet isn't a window to share. Do not eat the manual request.
                    logDecision("lease=reserved")
                    delay(500)
                    continue
                }
                val network = networkKey()
                val preparation = preparationKey()
                val windowAlreadyOpen = phase == DiscoverabilityReservation.Phase.STARTED
                // The ACL edge also authorizes a user-confirmed window when shell access is unavailable.
                val acl = if (!windowAlreadyOpen) observeAclPreparation() else null
                val ready = servicesReady()
                val now = SystemClock.elapsedRealtime()
                val ownsReservation = !windowAlreadyOpen && reservation.acquire()
                if (!windowAlreadyOpen && !ownsReservation) {
                    delay(500)
                    continue
                }
                var claimedAcl: String? = null
                val shouldAttempt = policy.shouldAttempt(true, network, ready, false,
                    now, preparation, windowAlreadyOpen, acl?.first, acl?.second ?: now, reservation.lastWindowClosedAt) {
                    if (!ownsReservation || !watchJob.isActive || activePolicy !== policy || sessionStarted() ||
                        acl == null || !claimAclPreparation(acl)) false
                    else {
                        claimedAcl = acl.first
                        true
                    }
                }
                val aclPreparation = claimedAcl
                val fromAcl = aclPreparation != null
                if (!shouldAttempt && ownsReservation) reservation.release()
                logDecision("lease=${phase.name.lowercase()} policy_attempt=$shouldAttempt manual=$immediatePreparation " +
                    "manual_suppressed=$suppressManualWindow shell_ready=$shizukuReady system_prompt=${systemPrompt != null} " +
                    "wifi_bound=${network != null} services_ready=$ready target_ready=${preparation != null} acl_ready=$fromAcl")
                if (shouldAttempt) {
                    fun preparationReady(): Boolean = if (preparation != null) preparationKey() == preparation
                        else preparationKey() == null && servicesReady() && networkKey() == network
                    val readiness = DiscoverabilityWindowReadiness(
                        current = { watchJob.isActive && activePolicy === policy && !sessionStarted() },
                        preparationReady = ::preparationReady,
                        claimedAcl = aclPreparation,
                        freshAcl = aclPreparationStillValid,
                        connectedAcl = aclFallbackStillConnected,
                    )
                    var handedOff = false
                    val requestIssued = AtomicBoolean(false)
                    fun canConfirm(shellFailed: Boolean) = if (shellFailed) readiness.canConfirmAfterShellFailure()
                        else !ShizukuTools.isReady && readiness.canStart()
                    fun foregroundUnavailable(shellFailed: Boolean) {
                        if (!canConfirm(shellFailed)) return
                        if (fromAcl) {
                            if (shellFailed) onShellAclForegroundUnavailable() else onAclForegroundUnavailable()
                        } else if (shellFailed || immediatePreparation && preparation != null) {
                            onPreparedForegroundUnavailable { canConfirm(shellFailed) }
                        }
                        onForegroundUnavailable()
                    }
                    suspend fun confirmSystemWindow(shellFailed: Boolean) {
                        handedOff = true
                        val seconds = confirmReservedWindow(checkNotNull(systemPrompt),
                            { canConfirm(shellFailed) }, log,
                            if (bmwReconnectRecovery) BMW_SYSTEM_DISCOVERABLE_SECONDS else DISCOVERABLE_WINDOW_SECONDS) {
                            foregroundUnavailable(shellFailed)
                        }
                        if (fromAcl) requestIssued.set(true)
                        if (seconds != null && seconds > 0) {
                            withTimeoutOrNull(seconds * 1_000L) {
                                while (!sessionStarted() && (aclPreparation?.let(aclWindowStillCurrent) ?: preparationReady())) delay(250)
                            }
                        }
                    }
                    // Each failure branch leaves this window before the policy admits another edge.
                    suspend fun fallbackAfterShellFailure() {
                        if (!readiness.canConfirmAfterShellFailure()) return
                        if (fromAcl) requestIssued.set(true)
                        log("BT-DISCOVERY: attempt=$attempt shell 开窗失败，转系统可发现确认 acl=$fromAcl")
                        if (systemPrompt == null) foregroundUnavailable(shellFailed = true)
                        else confirmSystemWindow(shellFailed = true)
                    }
                    try {
                        when (discoverabilityRoute(shizukuReady, immediatePreparation,
                                preparation != null, systemPrompt != null, fromAcl)) {
                            DiscoverabilityRoute.SKIP -> {
                                log("BT-DISCOVERY: attempt=$attempt 未开窗，Shizuku 未就绪且无前台确认入口 acl=$fromAcl")
                                foregroundUnavailable(shellFailed = false)
                                continue
                            }
                            DiscoverabilityRoute.SYSTEM_CONFIRMATION -> {
                                confirmSystemWindow(shellFailed = false)
                                continue
                            }
                            DiscoverabilityRoute.SHELL -> Unit
                        }
                        val bind = SpikeShell.connect(context)
                        currentCoroutineContext().ensureActive()
                        if (!SpikeShell.isConnected()) {
                            log("BT-DISCOVERY: shell 绑定未完成：$bind")
                            fallbackAfterShellFailure()
                            continue
                        }
                        when (readiness.shellStart()) {
                            ShellDiscoverabilityStart.START -> Unit
                            ShellDiscoverabilityStart.FALLBACK -> {
                                fallbackAfterShellFailure()
                                continue
                            }
                            ShellDiscoverabilityStart.SKIP -> {
                                if (fromAcl) continue
                                return
                            }
                        }
                        val token = UUID.randomUUID().toString()
                        val owner = Binder()
                        var needsSystemFallback = false
                        // 窗口跟自己的 30 秒走，不跟这次连接协程。手动重试取消 watch 时，已经开着的窗口留着，不再开第二扇。
                        val window = windowScope.async {
                            try {
                                runDiscoverableWindow(
                                    start = start@{
                                        // The detached job may be dispatched after the old watch was cancelled.
                                        if (!mayStartShell(policy, watchJob)) return@start false
                                        val route = readiness.shellStart()
                                        if (route != ShellDiscoverabilityStart.START) {
                                            needsSystemFallback = route == ShellDiscoverabilityStart.FALLBACK
                                            return@start false
                                        }
                                        requestIssued.set(true)
                                        val result = SpikeShell.startBluetoothDiscoverable(owner, token, DISCOVERABLE_WINDOW_SECONDS)
                                        val source = when {
                                            preparation?.startsWith(AUTO_BMW_KEY_PREFIX) == true -> "ID8.5 匹配唯一已配对历史宝马/蓝牙监听"
                                            preparation != null -> "已配对目标/蓝牙监听"
                                            else -> "已配对车机 Wi-Fi/广播/监听"
                                        }
                                        val trigger = when {
                                            fromAcl -> "已配对车机 ACL 连上且本轮尚未 iAP2"
                                            immediatePreparation && preparation != null -> "手动启动，${source}就绪即开"
                                            else -> "${source}就绪后"
                                        }
                                        log("BT-DISCOVERY: $trigger：$result")
                                        val opened = result.startsWith("OK")
                                        needsSystemFallback = result.startsWith("ERR")
                                        if (opened) reservation.start()
                                        opened
                                    },
                                    keepOpen = {
                                        discoverableStillUseful() && (aclPreparation == null || aclWindowStillCurrent(aclPreparation))
                                    },
                                    renew = if (fromAcl || preparation != null || network != null) ({
                                        if (!watchJob.isActive || activePolicy !== policy || sessionStarted()) false
                                        else {
                                            val result = SpikeShell.renewBluetoothDiscoverable(token)
                                            log("BT-DISCOVERY: attempt=$attempt 续租：$result")
                                            result.startsWith("OK")
                                        }
                                    }) else null,
                                    renewalBudget = renewalBudget,
                                    stop = {
                                        // 旧轮次只清理本轮 token，不能关闭新窗口。
                                        if (requestIssued.get()) log("BT-DISCOVERY: ${SpikeShell.stopBluetoothDiscoverable(token)}")
                                    },
                                )
                            } finally {
                                reservation.release(SystemClock.elapsedRealtime())
                            }
                        }
                        handedOff = true
                        val outcome = window.await()
                        if (outcome == DiscoverableWindowResult.START_FAILED &&
                            needsSystemFallback && readiness.canConfirmAfterShellFailure() &&
                            reservation.acquire()) {
                            handedOff = false
                            fallbackAfterShellFailure()
                        }
                        val recoveryCurrent = {
                            watchJob.isActive && activePolicy === policy && !sessionStarted() &&
                                (aclPreparation?.let {
                                    aclWindowStillCurrent(it) && aclFallbackStillConnected(it)
                                } ?: preparationReady())
                        }
                        if (bmwReconnectRecovery && outcome == DiscoverableWindowResult.RENEWAL_FAILED &&
                            !recoveryOffered && recoveryCurrent()) {
                            recoveryOffered = true
                            onRenewalFailed(fromAcl, recoveryCurrent)
                        }
                    } finally {
                        if (!handedOff) reservation.release(SystemClock.elapsedRealtime())
                        // 窗已关，或这轮没能开成。进度据此停止把空窗写成交棒完成。
                        val manualRestored = policy.noteWindowClosed(staleAclBeforeStart = fromAcl && !requestIssued.get())
                        if (!manualRestored) synchronized(this) {
                            if (activePolicy === policy) firstWindowFinished = true
                        }
                    }
                    // Stay in the loop for a genuinely new ACL edge or companion wake.
                }
                withTimeoutOrNull(500) { aclWake.receive() }
            }
        } finally {
            synchronized(this) {
                if (activePolicy === policy) activePolicy = null
            }
        }
    }
}
