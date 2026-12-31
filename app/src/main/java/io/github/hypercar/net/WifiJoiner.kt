package io.github.hypercar.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.SystemClock
import io.github.hypercar.session.AsyncLogcat as Log
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Local-only Wi-Fi request owned by HyperCar. Never save/connect a system-wide internet network.
 * Shizuku may enable Wi-Fi and select this app's matching request.
 * The NetworkCallback stays alive for the complete CarPlay session. */
class WifiJoiner(
    private val context: Context,
    private val initialAttempt: Long,
    private val diagnostic: (String) -> Unit = {},
    private val maySubmitRequest: () -> Boolean,
    private val onLossObserved: (attempt: Long, network: Network, atUptime: Long) -> Unit = { _, _, _ -> },
    private val requestReceiver: String? = null,
    private val sessionBound: (Network) -> Boolean = { false },
    private val onRequestLost: (Long, Network, lossCurrent: () -> Boolean, unbind: () -> Unit) -> Unit,
) {
    private class CredentialsSuperseded : kotlinx.coroutines.CancellationException()
    private fun diagnose(message: String) {
        Log.i(TAG, message)
        diagnostic("WIFI-JOIN: $message")
    }

    /** 入网结果。 */
    sealed interface JoinResult {
        /** 已连上并拿到 [network] 句柄（尚未绑进程，调用 [bindProcess] 后 socket/mDNS 才走它）。 */
        data class Joined(val network: Network, val recoveredByFullScan: Boolean = false) : JoinResult

        /** 失败（connect-network 被拒 / 轮询超时 / requestNetwork 未回调）。 */
        data object Failed : JoinResult

        /** 未向系统提交，预检或请求构造不支持此配置。 */
        data object Unsupported : JoinResult

        /** 已调用 requestNetwork，系统同步拒绝了原始密钥请求。 */
        data object RawRejected : JoinResult
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** 当前持有的网络回调（join 时注册，供 onLost 使用）。 */
    private abstract class SpecifierCallback(val trace: WifiJoinDiagnostics, val requestedBssid: String?, captureAp: Boolean) :
        ConnectivityManager.NetworkCallback(if (captureAp) FLAG_INCLUDE_LOCATION_INFO else 0) {
        var observedAp: Pair<Network, CarWifiApMemory.AccessPoint?>? = null
    }
    private val association = WifiRequestAssociation<SpecifierCallback, Network>(initialAttempt)

    /** 当前已绑定的网络（bindProcess 记录，供快路径与 onLost 解绑）。 */
    private val boundNetwork = AtomicReference<Network?>(null)
    @Volatile private var requestIdentity: CarWifiRequestIdentity? = null
    @Volatile internal var transitionSaeSubmitted = false
        private set
    internal val hotspotIdentity: CarWifiRequestIdentity? get() = requestIdentity
    private val selectionOwner = android.os.Binder()
    private val selectionToken = AtomicReference<String?>(null)
    private var hintRetryAllowed = false

    /** 串行化 bind/release（网络回调线程与调用方线程可能并发）。 */
    private val bindLock = Any()

    /** 当前绑定网络；未绑定返回 null。 */
    val currentNetwork: Network? get() = association.network() ?: boundNetwork.get()

    /**
     * 最近一次静默入网失败的原因（人话，供会话层写进导出日志）。
     *
     * 为什么要这个：specifier 路径的失败在界面上**完全没有痕迹**——系统连弹窗都不弹，
     * 只有 `onUnavailable` 回调（或 requestNetwork 直接抛异常）。没有这行原因，
     * 现场日志只有「静默入网失败，尝试直接绑定当前网络」，看不出到底是
     * 前台/权限/Wi-Fi 开关/热点不在范围内里的哪一种。
     */
    @Volatile
    var lastFailureReason: String? = null
        private set

    internal var channelFallbackFailed = false
        private set

    internal var lastRequestWaitStage: String? = null
        private set

    /** Wi-Fi 开关是否打开：specifier 请求在 Wi-Fi 关闭时会立刻 onUnavailable（无弹窗）。 */
    fun isWifiEnabled(): Boolean =
        runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.isWifiEnabled == true
        }.getOrDefault(false)

    /**
     * 加入车机热点并返回可用的 Network 句柄（尚未绑进程，调用 [bindProcess] 后才生效）。
     *
     * 始终走 app 专属 WifiNetworkSpecifier；Shizuku 可选择本应用的匹配请求。
     * 无 Shizuku 或 ROM 不支持静默选择时，首次可能需要系统确认。
     *
     * @param ssid 热点名（可能含空格/中文）。
     * @param psk  热点密码，或 64 位十六进制的 WPA2 原始密钥；空=开放热点；WEP 形态返回 [JoinResult.Unsupported]。
     */
    internal suspend fun joinCarHotspotSilently(ssid: String, psk: String,
        verifiedFallback: suspend (allowShell: Boolean) -> Network? = { null },
        alreadyAssociated: suspend () -> Network? = { null },
        credentialsCurrent: () -> Boolean = { true },
        submitRequest: (() -> Unit) -> Boolean = { request -> request(); true },
        submitSaeRequest: ((() -> Unit) -> Boolean)? = null,
        guardEverySubmission: Boolean = false,
        singleSubmission: Boolean = false,
        rememberedBssid: String? = null,
        securityType: Int? = null,
        channel: Int? = null,
        mayStartRequest: suspend () -> Boolean = { true },
        preferSuccessfulAp: Boolean = false,
        retryMissingAp: Boolean = false,
        preferFullScan: Boolean = false,
        channelTrial: WifiChannelHistory.Trial? = null,
        successfulAp: CarWifiApMemory.AccessPoint? = null,
        joinWaitMs: Long = SPECIFIER_WAIT_MS,
        deadlineMillis: Long? = null,
        channelCurrent: () -> Boolean = { true },
        associationInProgress: suspend () -> Boolean = { false },
        advertisedBssid: String? = null,
        onRequestSubmitted: ((String?, Int?, (() -> Boolean)?) -> Unit)? = null,
        deviceIdentifierHint: () -> String? = { null }): JoinResult {
        lastFailureReason = null
        channelFallbackFailed = false
        lastRequestWaitStage = null
        hintRetryAllowed = false
        // Password length alone cannot distinguish WEP from valid 10/13/26-character WPA2.
        if (isUnsupportedPassphrase(psk)) {
            lastFailureReason = "热点密码不足 8 位，无法按 WPA2 入网"
            return JoinResult.Unsupported
        }
        val security = supportedSecurity(context, securityType, psk)
        if (security == null) {
            lastFailureReason = "车机热点安全类型不支持（声明=${securityType ?: "legacy"}）"
            diagnose("security_unsupported declared=${securityType ?: "legacy"}")
            return JoinResult.Unsupported
        }
        val announcedAp = CarWifiApMemory.normalize(advertisedBssid)
        val existing = currentNetwork
        if (existing != null && ownsLiveRequest(existing) && !requiresDifferentHotspot(ssid)) {
            val observed = connectivityManager.getNetworkCapabilities(existing)?.transportInfo as? WifiInfo
            if (!matchesAdvertisedAp(existing, announcedAp, observed?.bssid) ||
                hotspotIdentityFor(existing)?.matchesRequest(ssid, psk, securityType) != true) {
                lastFailureReason = "当前请求的热点凭据或接入点已变化，需由会话替换旧请求"
                return JoinResult.Failed
            }
            if (ready(existing)) return JoinResult.Joined(existing)
            lastRequestWaitStage = "address_pending"
            lastFailureReason = "已连接同一车机热点，等待网络属性或地址就绪；不重复入网"
            return JoinResult.Failed
        }
        if (!canRequestHotspot(ssid, psk, securityType, announcedAp)) {
            if (RawWpaKey.matches(psk)) diagnose("raw_wpa_key_unsupported phase=preflight sdk=${android.os.Build.VERSION.SDK_INT}")
            lastFailureReason = "热点名称或密码无法构造有效入网请求；保留现有连接"
            return JoinResult.Unsupported
        }
        val blocked = SpecifierPermissions.degradeBlockReason(context)
        if (blocked != null) {
            lastFailureReason = blocked
            return JoinResult.Failed
        }
        if (ShizukuTools.isReady) withContext(Dispatchers.IO) {
            if (!isWifiEnabled()) ShizukuTools.exec("cmd wifi set-wifi-enabled enabled")
        }
        Log.i(TAG, "申请 HyperCar 专用局域网；不保存系统热点，不接管其它 App 默认网络")
        // Scan hints help ROMs that abandon SSID-only scans. They are optional evidence,
        // not proof that every SSID-only failure has the same cause.
        val declaredFrequency = CarWifiJoinPolicy.frequency(channel)
        val directed = if (preferSuccessfulAp) WifiApRetry.matchingSuccessfulAp(successfulAp, declaredFrequency) else null
        val hint = if (announcedAp == null && directed == null && ShizukuTools.isReady) withContext(Dispatchers.IO) {
            val grant = if (preferSuccessfulAp) ShizukuTools.currentGrant else null
            fun scanCurrent() = grant != null && grant === ShizukuTools.currentGrant &&
                (deadlineMillis == null || SystemClock.uptimeMillis() < deadlineMillis)
            WifiApHint.resolve(ssid, deviceIdentifierHint,
                scan = {
                    if (preferSuccessfulAp) ShizukuTools.readWifi(scanResults = true, current = ::scanCurrent).orEmpty()
                    else ShizukuTools.exec("cmd wifi list-scan-results", 3_000).out
                },
                startScan = {
                    if (!preferSuccessfulAp) ShizukuTools.exec("cmd wifi start-scan", 3_000)
                    else if (maySubmitRequest() && credentialsCurrent())
                        ShizukuTools.exec("timeout 2 cmd wifi start-scan", 3_000, ::scanCurrent)
                },
                now = SystemClock::elapsedRealtime,
                rememberedBssid = { rememberedBssid })?.takeIf { !preferSuccessfulAp || scanCurrent() }
        } else null
        currentCoroutineContext().ensureActive()
        if (!credentialsCurrent()) {
            lastFailureReason = "现场热点凭据已更新"
            return JoinResult.Failed
        }
        alreadyAssociated()?.let {
            diagnose("复核扫描期间已连接的车机热点，跳过 requestNetwork")
            return JoinResult.Joined(it)
        }
        if (ShizukuTools.isReady && maySubmitRequest() && credentialsCurrent()) withContext(Dispatchers.IO) {
            try {
                val shell = io.github.hypercar.spike.SpikeShell.connect(context)
                Log.i(TAG, "local-only shell: $shell")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnose("selection=system shell_setup_failed=${error.javaClass.simpleName}")
            }
        }
        diagnose("scan_hint=${hint != null} freq=${hint?.frequency ?: 0} age_s=${hint?.ageSeconds ?: -1.0} " +
            "remembered_ap=${CarWifiApMemory.normalize(rememberedBssid) != null} " +
            "remembered_ap_matched=${hint != null && hint.bssid == CarWifiApMemory.normalize(rememberedBssid)}; no AP address logged")
        requestIdentity = CarWifiRequestIdentity(ssid, psk, securityType, announcedAp)
        val admission = WifiApRetry.Admission({ maySubmitRequest() && credentialsCurrent() }, guardEverySubmission, submitRequest)
        val protocolFrequency = declaredFrequency.takeIf { android.os.Build.VERSION.SDK_INT >= 34 }
        var channelSubmitted = false
        var fallbackSubmitted = false
        val joinStarted = deadlineMillis?.minus(joinWaitMs) ?: SystemClock.uptimeMillis()
        var firstAttempt = true
        var usedHint = false
        val retryTraces = mutableListOf<WifiJoinDiagnostics>()
        val approvalPromptState = WifiApprovalPromptState()
        val fallbackDecision = WifiApRetry.FallbackDecision()
        val saeSubmit = submitSaeRequest?.takeIf {
            guardEverySubmission && !singleSubmission && !preferSuccessfulAp &&
                android.os.Build.VERSION.SDK_INT >= 34 && CarWifiJoinPolicy.transitionPassphrase(securityType, psk)
        }
        val transition = saeSubmit != null
        // Remember the full scan's own failure even when the profile does not
        // authorize another WPA2 scan after an AP miss.
        val fullScanFailure = if (transition || retryMissingAp && android.os.Build.VERSION.SDK_INT >= 34)
            WifiApRetry.FallbackDecision() else null
        diagnose("join_policy declared_security=${securityType ?: "legacy"} selected_security=$security declared_channel=${channel ?: 0} protocol_frequency=${protocolFrequency ?: 0} transition_retry=$transition")
        if (preferSuccessfulAp) diagnose("successful_ap_ready=${directed != null} " +
            "successful_ap_frequency_conflict=${successfulAp?.frequency?.let { declaredFrequency != null && it != declaredFrequency } == true}")
        suspend fun retrySae(target: WifiApRetry.Target, budget: WifiApRetry.Budget,
            failure: WifiApRetry.FallbackDecision, previous: WifiJoinDiagnostics,
            submitLive: (() -> Unit) -> Boolean): JoinResult {
            fun current() = admission.isCurrent() && channelCurrent() && currentNetwork == null &&
                !previous.delivered && isWifiEnabled() && CarWifiJoinPolicy.permitsSaeRetry(previous.apSecurity)
            var submitted = false
            val result = WifiApRetry.afterAssociationFailure<JoinResult>(failure, target, budget, SystemClock::uptimeMillis,
                ::current, busy = {
                    try {
                        associationInProgress().also { previous.log("sae_fallback target_associating=$it") }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        previous.log("sae_fallback skipped=station_check_failed error=${error.javaClass.simpleName}")
                        true
                    }
                }, stop = JoinResult.Failed) { same, remaining ->
                previous.log("sae_fallback prepare=1 target=${same.source} remaining_ms=${remaining.associationWaitMs}")
                // Keep the original transition identity for later 0x4301 comparisons.
                // Only the specifier changes. Never tear down a delivered Wi-Fi lease.
                joinViaSpecifier(ssid, psk, CarWifiJoinPolicy.Security.WPA3, same, verifiedFallback, credentialsCurrent,
                    submitRequest = { request ->
                        current() && SystemClock.uptimeMillis() < remaining.deadlineMillis &&
                            failure.submitSaeAfterAdmission(submitLive) {
                                request()
                                submitted = true
                            }
                    }, budget = remaining, preferSuccessfulAp = false, captureAp = false,
                    allowShellSelection = false, channelCurrent = channelCurrent, associationInProgress = associationInProgress,
                    retryDecision = null, channelTrial = null, approvalPromptState = approvalPromptState, keepRetryTrace = {})
            }
            val outcome = when {
                result is JoinResult.Joined -> "joined"
                submitted -> "failed"
                else -> "not_submitted"
            }
            val blocked = failure.blockedByStage()
            if (!submitted && blocked != null) {
                SpecifierJoinFailure.reported(blocked)?.let { lastFailureReason = it }
                lastRequestWaitStage = SpecifierJoinFailure.waitStage(blocked, isWifiEnabled(), true)
            }
            previous.log("sae_fallback outcome=$outcome submitted=$submitted stage=${lastRequestWaitStage ?: "none"} " +
                "remaining_ms=${(budget.deadlineMillis - SystemClock.uptimeMillis()).coerceAtLeast(0)}")
            return result
        }
        return try {
            WifiApRetry.join<JoinResult>(hint, joinWaitMs, { admission.isCurrent() && (!usedHint || channelCurrent()) },
                { currentNetwork != null },
                protocolFrequency = protocolFrequency, retryAllowed = { hintRetryAllowed && isWifiEnabled() },
                now = SystemClock::uptimeMillis, mayStartRequest = mayStartRequest, preferSuccessfulAp = preferSuccessfulAp,
                successfulAp = directed, declaredFrequency = if (preferSuccessfulAp) declaredFrequency else protocolFrequency,
                fullScanFailure = fullScanFailure.takeIf { retryMissingAp }, associationInProgress = {
                    val joining = associationInProgress()
                    val last = retryTraces.lastOrNull()
                    if (preferSuccessfulAp && last != null) {
                        val station = last.station()
                        val hold = station.blocksBmwFallback(joining, last.unavailable, last.delivered)
                        last.log("full_scan_recheck station=$station target_associating=$joining unavailable=${last.unavailable} skip_request=$hold")
                        if (hold && !joining && station == WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN) {
                            if (SpecifierJoinFailure.reported(last.failureStage) == null)
                                last.hiddenSsidHint(ShizukuTools.isReady)?.let { lastFailureReason = it }
                        }
                        hold
                    } else joining
                },
                advertisedBssid = announcedAp, preferFullScan = preferFullScan,
                deadlineMillis = deadlineMillis, singleSubmission = singleSubmission) { target, budget ->
                var fullScanSubmitted = false
                if (firstAttempt && preferFullScan && target.bssid == null && target.frequency == null)
                    diagnose("full_scan_first=1 reason=previous_channel_failure")
                val allowShellSelection = !budget.repeatedFullScan && (firstAttempt || !preferSuccessfulAp)
                val submit: (() -> Unit) -> Boolean = when {
                    budget.repeatedFullScan -> { request ->
                        checkNotNull(fullScanFailure).submit(requireMissingAp = true) {
                            channelCurrent() && currentNetwork == null && isWifiEnabled() && SystemClock.uptimeMillis() < budget.deadlineMillis &&
                                admission.submit(request)
                        }
                    }
                    !firstAttempt -> { request ->
                        fallbackDecision.submit {
                            channelCurrent() && currentNetwork == null && isWifiEnabled() &&
                                SystemClock.uptimeMillis() < budget.deadlineMillis && admission.submit(request)
                        }
                    }
                    else -> admission::submit
                }
                if (!firstAttempt) {
                    if (!budget.repeatedFullScan) diagnose("hint_fallback=${target.source} reason=hint_request_failed; no live association replaced")
                }
                firstAttempt = false
                val scoped = budget.scoped(target, preferSuccessfulAp)
                usedHint = usedHint || scoped
                val submitWithAp: (() -> Unit) -> Boolean = { request -> submit {
                    val unavailable = if (guardEverySubmission && onRequestSubmitted != null)
                        association.watchUnavailable() else null
                    request()
                    if (target.bssid == null && protocolFrequency != null) {
                        if (target.frequency == protocolFrequency) channelSubmitted = true
                        else if (target.frequency == null) {
                            fullScanSubmitted = true
                            fallbackSubmitted = channelSubmitted
                        }
                    }
                    onRequestSubmitted?.invoke(target.bssid, target.frequency.takeIf { android.os.Build.VERSION.SDK_INT >= 34 }, unavailable)
                } }
                val requestBudget = if (transition) budget.copy(transition = true) else budget
                val failure = requestBudget.failureDecision(target, scoped, fallbackDecision, fullScanFailure)
                var observed: WifiJoinDiagnostics? = null
                val joined = joinViaSpecifier(ssid, psk, security, target, verifiedFallback, credentialsCurrent, submitWithAp,
                    requestBudget,
                    preferSuccessfulAp, captureAp = preferSuccessfulAp || onRequestSubmitted != null,
                    allowShellSelection, channelCurrent, associationInProgress,
                    failure, channelTrial, approvalPromptState) { observed = it; retryTraces.add(it) }
                val trace = observed
                if (saeSubmit != null && joined === JoinResult.Failed && trace != null && failure?.canTrySae() == true) {
                    val evidence = trace.apSecurity
                    val supported = runCatching {
                        context.applicationContext.getSystemService(WifiManager::class.java)?.isWpa3SaeSupported == true
                    }.getOrDefault(false)
                    val eligible = supported && CarWifiJoinPolicy.permitsSaeRetry(evidence)
                    trace.log("sae_fallback eligible=$eligible " +
                        "cause=association ap_security=$evidence sae_supported=$supported")
                    if (eligible) {
                        // A non-null result, even Failed, ends this join. Do not go
                        // back to WPA2 or open a second SAE request on full scan.
                        return@join retrySae(target, budget, failure, trace, saeSubmit)
                    }
                }
                if (joined is JoinResult.Joined && preferSuccessfulAp && channelSubmitted && fullScanSubmitted &&
                    ownsLiveRequest(joined.network) && channelCurrent() && credentialsCurrent())
                    joined.copy(recoveredByFullScan = true) else retryOutcome(joined)
            } ?: run {
                // A reason can arrive after the short diagnostic grace and still veto fallback.
                // Only consult gates for current credentials and the current channel hint.
                if (credentialsCurrent() && (!usedHint || channelCurrent())) {
                    val blocked = fullScanFailure?.blockedByStage() ?: fallbackDecision.blockedByStage()
                    SpecifierJoinFailure.reported(blocked)?.let {
                        lastFailureReason = it
                        lastRequestWaitStage = SpecifierJoinFailure.waitStage(blocked, isWifiEnabled(), true)
                    }
                }
                channelFallbackFailed = preferSuccessfulAp && fallbackSubmitted && currentNetwork == null &&
                    retryTraces.none { it.delivered || it.hiddenCompletedObserved } && isWifiEnabled() && channelCurrent() && credentialsCurrent() &&
                    WifiChannelHistory.isMiss(lastRequestWaitStage, SystemClock.uptimeMillis() - joinStarted, joinWaitMs)
                JoinResult.Failed
            }
        } finally {
            if (approvalPromptState.finishJoin()) WifiApprovalPrompt.dismiss(context, approvalPromptState.tag)
            retryTraces.forEach { it.close() }
        }
    }

    /**
     * 公开 API `WifiNetworkSpecifier` 申请一个 **app 专属** WiFi 网络。
     *
     * 与系统「保存并连接」不同，这条路是进程隔离的点对点连接——正合我们 bindProcess 的用法，
     * 且不落系统已保存网络（避开 cardeck §13b「热点已保存反而连不上」的地雷）。
     *
     * 无可用 shell 选择器时，首次连接需要系统确认；批准按 App/AP 保存，不能承诺每次都静默。
     * 确认框由 SystemUI 呈现；**后台 FGS 拉起的首连不保证能弹出**——所以首次连接的推荐
     * 用法是：装好后先手动打开一次 App 完成首连确认，之后「上车自动连接」才会全程静默。
     * 拿不到句柄（框弹不出/用户拒绝/超时）一律返回 Failed，由调用方降级到「绑定当前网络」。
     */
    private suspend fun joinViaSpecifier(ssid: String, psk: String, security: CarWifiJoinPolicy.Security,
        target: WifiApRetry.Target, verifiedFallback: suspend (allowShell: Boolean) -> Network?,
        credentialsCurrent: () -> Boolean, submitRequest: (() -> Unit) -> Boolean, budget: WifiApRetry.Budget,
        preferSuccessfulAp: Boolean, captureAp: Boolean, allowShellSelection: Boolean, channelCurrent: () -> Boolean,
        associationInProgress: suspend () -> Boolean, retryDecision: WifiApRetry.FallbackDecision?,
        channelTrial: WifiChannelHistory.Trial?,
        approvalPromptState: WifiApprovalPromptState, keepRetryTrace: (WifiJoinDiagnostics) -> Unit): JoinResult =
        withContext(Dispatchers.IO) {
            lastRequestWaitStage = null
            val frequency = target.frequency.takeIf { android.os.Build.VERSION.SDK_INT >= 34 }
            val prepared = prepareRequest(ssid, psk, security, target.bssid, frequency)
            if (prepared == null) {
                val reason = if (RawWpaKey.matches(psk)) "raw_wpa_key_unsupported" else "specifier_unsupported"
                diagnose("$reason phase=prepare target=${target.source} sdk=${android.os.Build.VERSION.SDK_INT}")
                lastFailureReason = "热点名称或密码无法构造有效入网请求；保留现有连接"
                return@withContext JoinResult.Unsupported
            }
            val (specifier, request) = prepared
            if (target.bssid != null) Log.i(TAG, "local-only exact AP source=${target.source} scan_age_s=${target.ap?.ageSeconds}")
            if (RawWpaKey.matches(psk)) diagnose("raw_wpa_key_prepared target=${target.source} sdk=${android.os.Build.VERSION.SDK_INT}")

            var rejected = false
            val network = awaitSpecifierHandle(request, specifier, ssid, target, budget, verifiedFallback,
                credentialsCurrent, submitRequest, security, frequency, preferSuccessfulAp, captureAp, allowShellSelection,
                channelCurrent, associationInProgress, retryDecision, channelTrial, approvalPromptState,
                keepRetryTrace, onRequestRejected = { rejected = RawWpaKey.matches(psk) })
                ?: return@withContext if (rejected) JoinResult.RawRejected else JoinResult.Failed
            val caps = connectivityManager.getNetworkCapabilities(network)
            if (!CarWifiPolicy.canReuse(caps, ownsLiveRequest(network))) {
                // BMW system-network claims have already retired their own pending callback.
                if (!preferSuccessfulAp && !budget.transition) association.owner()?.let { cancelPendingRegistration(it) }
                if (caps == null) lastRequestWaitStage = "capabilities_pending"
                lastFailureReason = "系统网络属性尚未就绪，保留已建立的车机热点连接"
                return@withContext JoinResult.Failed
            }
            Log.i(TAG, "LOCAL-ONLY network=$network internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                "validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                "uidDefault=${connectivityManager.activeNetwork}")
            JoinResult.Joined(network)
        }

    /** 用 specifier 请求拿 Network 句柄；首连时系统确认框的等待时间也算在 [timeoutMs] 内。 */
    private suspend fun awaitSpecifierHandle(request: NetworkRequest, specifier: WifiNetworkSpecifier, ssid: String, target: WifiApRetry.Target, budget: WifiApRetry.Budget,
        verifiedFallback: suspend (allowShell: Boolean) -> Network?, credentialsCurrent: () -> Boolean,
        submitRequest: (() -> Unit) -> Boolean, security: CarWifiJoinPolicy.Security, frequency: Int?,
        preferSuccessfulAp: Boolean, captureAp: Boolean, allowShellSelection: Boolean, channelCurrent: () -> Boolean,
        associationInProgress: suspend () -> Boolean, retryDecision: WifiApRetry.FallbackDecision?,
        channelTrial: WifiChannelHistory.Trial?,
        approvalPromptState: WifiApprovalPromptState, keepRetryTrace: (WifiJoinDiagnostics) -> Unit,
        onRequestRejected: () -> Unit): Network? {
        val now = SystemClock.uptimeMillis()
        val timeoutMs = minOf(budget.associationWaitMs, budget.deadlineMillis - now)
        if (timeoutMs <= 0) return null
        val callbackDeadline = now + timeoutMs
        val scopedHint = budget.scoped(target, preferSuccessfulAp, frequency)
        val guarded = preferSuccessfulAp || budget.transition
        fun hintCurrent() = !(scopedHint || budget.transition) || channelCurrent()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Network?>(null)
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        // 立刻 onUnavailable 与「等到超时」是完全不同的病因，必须分开记
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = SystemClock.elapsedRealtime()
        val trace = WifiJoinDiagnostics(context, ssid, channelTrial, target.bssid,
            mayRetrySae = budget.transition && security == CarWifiJoinPolicy.Security.WPA2) {
            diagnose("initial_attempt=$initialAttempt $it")
        }
        val keepTrace = retryDecision != null
        if (keepTrace) keepRetryTrace(trace)
        val submitting = java.util.concurrent.atomic.AtomicBoolean(false)
        val waiting = java.util.concurrent.atomic.AtomicBoolean(true)
        val cb = object : SpecifierCallback(trace, CarWifiApMemory.normalize(target.bssid), captureAp) {
            private var sawCapabilities = false
            private var sawProperties = false
            override fun onAvailable(network: Network) {
                synchronized(bindLock) {
                    if (!association.available(this, network)) return
                    delivered.set(true)
                    result.set(network)
                    trace.available(network, specifierMatched = true)
                    latch.countDown()
                }
            }

            override fun onUnavailable() {
                if (!association.unavailable(this)) return
                trace.unavailable()
                unavailable.set(true)
                trace.log("callback=unavailable handle_present=${result.get() != null}")
                latch.countDown()
            }

            override fun onLost(network: Network) {
                val atUptime = SystemClock.uptimeMillis()
                val at = SystemClock.elapsedRealtimeNanos()
                val bound: Boolean
                val loss: WifiRequestAssociation.Delivery?
                if (budget.transition) {
                    // Serialize with commitTarget. Losing a candidate before it
                    // was bound must not tear down the session that is selecting
                    // a replacement (including the same recycled network ID).
                    synchronized(association) {
                        // A retained delivery can also be bound by the session's
                        // normal reuse path without calling bindProcess here.
                        bound = boundNetwork.get() == network || sessionBound(network)
                        loss = association.lostDelivery(this, network, boundFallback = bound)
                    }
                } else {
                    bound = boundNetwork.get() == network
                    loss = association.lostDelivery(this, network, boundFallback = bound)
                }
                if (loss == null) {
                    trace.ignoredLoss(network, at)
                    return
                }
                val attempt = loss.attempt
                result.compareAndSet(network, null)
                if (budget.transition && !bound && attempt == initialAttempt) {
                    trace.log("callback=lost phase=before_bind handle=${network.networkHandle}")
                    latch.countDown()
                    return
                }
                runCatching { onLossObserved(attempt, network, atUptime) }
                trace.lost(connectivityManager, network, bound, "specifier", at)
                onRequestLost(attempt, network, { association.ownsLoss(this, loss) }) {
                    synchronized(bindLock) {
                        if (association.ownsLoss(this, loss)) {
                            if (boundNetwork.get() == network) boundNetwork.set(null)
                            if (connectivityManager.boundNetworkForProcess == network)
                                connectivityManager.bindProcessToNetwork(null)
                        }
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo
                if (captureAp) synchronized(bindLock) {
                    if (association.owner() === this && association.owns(network)) {
                        val observed = CarWifiApMemory.observed(info?.bssid, info?.frequency)
                        observedAp = network to observed
                    }
                }
                if (association.owner() !== this || (sawCapabilities && !waiting.get())) return
                sawCapabilities = true
                trace.log("callback=capabilities handle=${network.networkHandle} wifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} " +
                    "ssid_match=${WifiJoinDiagnostics.ssidMatch(info?.ssid, ssid)} " +
                    "validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}")
            }

            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (association.owner() !== this || (sawProperties && !waiting.get())) return
                sawProperties = true
                trace.log("callback=link_properties handle=${network.networkHandle} " +
                    "v4_count=${props.linkAddresses.count { it.address is java.net.Inet4Address }} " +
                    "v6_count=${props.linkAddresses.count { it.address is java.net.Inet6Address }} routes=${props.routes.size}")
            }
        }
        trace.log("request timeout_ms=$timeoutMs exact_ap=${target.bssid != null} security=$security preferred_frequency=${frequency ?: 0} frequency_source=${if (frequency != null) target.source else "full_scan"}")
        trace.start(specifier, isCurrent = {
            submitting.get() && (retryDecision?.observingFailure() ?: (waiting.get() && association.owner() === cb))
        }, recordFailure = { retryDecision?.record(it) })
        // Without the shell selector the system must show its approval dialog.
        // ColorOS suppresses that dialog for background requesters, so surface
        // the app first (once per join); with Shizuku the shell selects silently
        // and no prompt is shown.
        val shellSelectionExpected = allowShellSelection && ShizukuTools.isReady &&
            io.github.hypercar.spike.SpikeShell.isConnected()
        try {
            // 系统确认框和关联/DHCP 共用这一个超时窗口，不是单独计时。
            // （该重载的 timeout 参数是 Int，需从 Long 转换）
            currentCoroutineContext().ensureActive()
            synchronized(bindLock) {
                if (!maySubmitRequest() || !credentialsCurrent() || !hintCurrent() || !association.register(cb)) {
                    waiting.set(false)
                    if (!keepTrace) trace.close()
                    if (lastFailureReason == null) lastFailureReason = "本轮热点请求已失效"
                    return null
                }
            }
            if (budget.deadlineMillis - SystemClock.uptimeMillis() <= 0) {
                association.cancelPending(cb)
                waiting.set(false)
                if (!keepTrace) trace.close()
                lastFailureReason = SpecifierJoinFailure.describe(timeoutMs, timeoutMs, false, isWifiEnabled())
                return null
            }
            // Only surface after the local gates and callback registration have
            // passed, and wait for MainActivity to resume before submitting:
            // startActivity is asynchronous, so an immediate requestNetwork can
            // still be treated as a background request. The final gate below
            // re-checks everything that could have changed during the wait.
            if (approvalPromptState.claim(
                    shellSelectionExpected = shellSelectionExpected,
                    mainActivityForeground = MainActivity.isResumed,
                    colorOsLike = WifiApprovalPrompt.isColorOsLike(),
                )) {
                val foregroundWaitMs = minOf(
                    1_500L,
                    (budget.deadlineMillis - SystemClock.uptimeMillis() - 1_000L).coerceAtLeast(0),
                )
                trace.log("approval_prompt ${WifiApprovalPrompt.surfaceAndAwaitForeground(context, ssid, foregroundWaitMs, approvalPromptState.tag)}")
                currentCoroutineContext().ensureActive()
            }
            synchronized(bindLock) {
                val conflictingAp = budget.transition && security == CarWifiJoinPolicy.Security.WPA3 &&
                    !CarWifiJoinPolicy.permitsSaeRetry(trace.apSecurity)
                if (conflictingAp) trace.log("sae_fallback skipped=conflicting_scan ap_security=${trace.apSecurity}")
                if (conflictingAp || !maySubmitRequest() || !credentialsCurrent() || !hintCurrent() || association.owner() !== cb ||
                    !submitRequest {
                        trace.log("request_submit_start")
                        val remaining = budget.deadlineMillis - SystemClock.uptimeMillis()
                        if (remaining <= 0) throw JoinDeadlineReached()
                        val androidWait = remaining.coerceIn(1, timeoutMs)
                        submitting.set(true)
                        connectivityManager.requestNetwork(request, cb, androidWait.toInt())
                        if (budget.transition && security == CarWifiJoinPolicy.Security.WPA3)
                            transitionSaeSubmitted = true
                        lastFailureReason = null
                        trace.submitted()
                        if (budget.repeatedFullScan) trace.log("full_scan_retry=1 reason=ap_not_found remaining_ms=$androidWait")
                    }) {
                    association.cancelPending(cb)
                    waiting.set(false)
                    if (budget.transition && trace.station() == WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN)
                        trace.hiddenSsidHint(ShizukuTools.isReady)?.let { lastFailureReason = it }
                    if (!keepTrace) trace.close()
                    if (lastFailureReason == null) lastFailureReason = "本轮热点请求已失效"
                    return null
                }
            }
        } catch (t: Throwable) {
            cancelPendingRegistration(cb)
            waiting.set(false)
            trace.log("request_exception=${t.javaClass.simpleName}")
            if (!keepTrace) trace.close()
            if (t is kotlinx.coroutines.CancellationException) throw t
            if (t is JoinDeadlineReached) {
                lastFailureReason = SpecifierJoinFailure.describe(timeoutMs, timeoutMs, false, isWifiEnabled())
                return null
            }
            lastFailureReason = requestFailure(t)
            if (platformRejected(submitting.get(), t)) onRequestRejected()
            return null
        }
        fun checkCredentials(): Boolean {
            if (!credentialsCurrent()) throw CredentialsSuperseded()
            return association.current(cb, initialAttempt)
        }
        suspend fun awaitFailure() = trace.awaitFailureAfterUnavailable(
            budget.deadlineMillis - SystemClock.uptimeMillis())
        var hintExpired = false
        var hintSuperseded = false
        var claimedSystem = false
        try {
            val shizukuReady = ShizukuTools.isReady
            val shellConnected = io.github.hypercar.spike.SpikeShell.isConnected()
            var shellArmed = false
            if (allowShellSelection && shizukuReady && shellConnected) {
                val token = trace.id
                selectionToken.set(token)
                val selected = io.github.hypercar.spike.SpikeShell.startWifiSelection(
                    selectionOwner, token, ssid, target.bssid.orEmpty(), android.os.Process.myUid(), target.protocolFrequency ?: 0)
                if (selected.startsWith("OK")) trace.log("selection=shell armed=true")
                else trace.log("selection=system shell_selector_unavailable=true")
                if (!selected.startsWith("OK") || association.owner() !== cb || selectionToken.get() != token) {
                    selectionToken.compareAndSet(token, null)
                    io.github.hypercar.spike.SpikeShell.stopWifiSelection(token)
                } else shellArmed = true
            } else trace.log("selection=system shizuku_ready=$shizukuReady shell_connected=$shellConnected " +
                "ssid_only_fallback=${!allowShellSelection} approval_ui=unobservable")
            // The shell selector was expected before requestNetwork, but final selection
            // fell back to the system dialog (either Shizuku/SpikeShell dropped mid-flight
            // or startWifiSelection returned an error): surface the app once as fallback.
            if (association.owner() === cb && approvalPromptState.claimSystemSelectionFallback(
                    shellSelectionExpected = shellSelectionExpected,
                    shellArmed = shellArmed,
                    mainActivityForeground = MainActivity.isResumed,
                    colorOsLike = WifiApprovalPrompt.isColorOsLike(),
                )) {
                val foregroundWaitMs = minOf(
                    1_000L,
                    (budget.deadlineMillis - SystemClock.uptimeMillis() - 1_000L).coerceAtLeast(0),
                )
                trace.log("approval_prompt_fallback ${WifiApprovalPrompt.surfaceAndAwaitForeground(context, ssid, foregroundWaitMs, approvalPromptState.tag)}")
                currentCoroutineContext().ensureActive()
            }
            var nextSample = SystemClock.elapsedRealtime() + 2_000
            var sawAssociation = false
            var awaitingVisibility = false
            var systemNetwork: Network? = null
            suspend fun awaitRequest(checkpoint: Long?) = VerifiedWifiWait.awaitCallback(
                (callbackDeadline - SystemClock.uptimeMillis()).coerceAtLeast(0), SystemClock::uptimeMillis,
                credentialsCurrent = { credentialsCurrent() && (hintCurrent() || association.network() != null) },
                poll = { latch.await(it, TimeUnit.MILLISECONDS) },
                hintCheckMillis = checkpoint, keepHint = {
                    val station = trace.station()
                    awaitingVisibility = scopedHint && station.ambiguous
                    val seen = association.network() != null || sawAssociation || station == WifiJoinDiagnostics.StationProgress.ACTIVE
                    val keep = if ((preferSuccessfulAp || budget.guardedFullScan) && scopedHint) {
                        // A public station snapshot on multi-STA may describe a different Wi-Fi.
                        // A registered shell picker that has yet to select this AP can corroborate idleness.
                        val canDetach = if (preferSuccessfulAp) {
                            if (station == WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN)
                                trace.hiddenSsidHint(ShizukuTools.isReady)
                            !station.protectBmwRequest
                        } else {
                            val awaitingChoice = !seen && shellArmed &&
                                io.github.hypercar.spike.SpikeShell.isWifiSelectionAwaitingChoice(trace.id)
                            CarWifiJoinPolicy.canReleaseDirectedRequest(station, shellArmed, awaitingChoice)
                        }
                        seen || !canDetach ||
                            withTimeoutOrNull((callbackDeadline - SystemClock.uptimeMillis()).coerceIn(0L, 500L)) {
                                associationInProgress()
                            } != false || association.network() != null
                    } else {
                        seen || station.ambiguous && !preferSuccessfulAp || scopedHint &&
                            withTimeoutOrNull((callbackDeadline - SystemClock.uptimeMillis()).coerceIn(0L, 500L)) {
                                associationInProgress()
                            } == true || association.network() != null
                    }
                    val check = if (target.protocolFrequency == null) "historical_ap_check" else "iap2_channel_check"
                    trace.log("$check station=$station observed_association=$sawAssociation keep_request=$keep")
                    keep
                }, lateDeliveryGraceMs = { if (awaitingVisibility || budget.guardedFullScan) 650L else 0L },
                recheckHintOnExpiry = budget.guardedFullScan || preferSuccessfulAp,
                useVerifiedSystemNetwork = probe@{
                    if (SystemClock.elapsedRealtime() < nextSample) return@probe false
                    nextSample = SystemClock.elapsedRealtime() + 2_000
                    val station = trace.station()
                    if (station == WifiJoinDiagnostics.StationProgress.ACTIVE) sawAssociation = true
                    if (!station.mayVerifyNetwork) return@probe false
                    if (association.network() != null || !credentialsCurrent() || !hintCurrent()) return@probe false
                    val candidate = verifiedFallback(false)?.takeIf { ready(it) } ?: return@probe false
                    currentCoroutineContext().ensureActive()
                    if (!credentialsCurrent() || !hintCurrent() || !cancelPendingRegistration(cb)) return@probe false
                    systemNetwork = candidate
                    claimedSystem = true
                    true
                },
            )
            suspend fun probe(): Network? {
                if (!guarded)
                    return association.network()?.takeIf { ready(it) } ?: verifiedFallback(true)?.takeIf { ready(it) }
                return VerifiedWifiWait.probeBeforeDeadline(callbackDeadline, SystemClock::uptimeMillis,
                    { association.networkFor(cb, initialAttempt) }, { ready(it) }) {
                    // The shell command is blocking. Do not start it near expiry.
                    verifiedFallback(callbackDeadline - SystemClock.uptimeMillis() > 3_000L)
                }
            }
            fun claim(candidate: Network): Network? {
                if (!guarded) return candidate
                return VerifiedWifiWait.claimCandidate(candidate, { association.networkFor(cb, initialAttempt) }) {
                    !delivered.get() && cancelPendingRegistration(cb).also { claimedSystem = it }
                }?.takeIf { it == candidate || ready(it) }
            }
            var callback = awaitRequest(budget.hintCheckMillis)
            // A shell-backed network probe may suspend. Check the public station
            // again after it returns, immediately before releasing a BMW hint.
            if (preferSuccessfulAp && callback == VerifiedWifiWait.CallbackWait.HINT_EXPIRED) {
                VerifiedWifiWait.await(0, SystemClock::uptimeMillis, ::checkCredentials, ::probe)?.let(::claim)?.let {
                    trace.log("verified=true handle=${it.networkHandle} phase=pre_detach")
                    return it
                }
                val station = trace.station()
                if (station.protectBmwRequest && !unavailable.get() && association.network() == null) {
                    trace.log("pre_detach station=$station keep_request=true")
                    if (station == WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN)
                        trace.hiddenSsidHint(ShizukuTools.isReady)
                    callback = awaitRequest(null)
                }
            }
            if (!credentialsCurrent()) throw CredentialsSuperseded()
            hintSuperseded = callback == VerifiedWifiWait.CallbackWait.SUPERSEDED
            hintExpired = callback == VerifiedWifiWait.CallbackWait.HINT_EXPIRED
            if (callback == VerifiedWifiWait.CallbackWait.SYSTEM_NETWORK) {
                val network = checkNotNull(systemNetwork)
                if (ready(network)) {
                    trace.log("verified=true handle=${network.networkHandle} source=existing_wifi phase=callback_wait")
                    return network
                }
                // The pending registration was already detached to claim this network.
                if (guarded) return null
            }
            // Do not unregister a potentially live request before checking the actual network.
            // A system Wi-Fi association alone is insufficient: fallback must pass the caller's
            // existing SSID/BSSID/address/route and local-only capability checks.
            val associated = association.network() != null
            val deadline = when {
                associated -> budget.deadlineMillis
                hintExpired -> SystemClock.uptimeMillis()
                else -> callbackDeadline
            }
            val remaining = VerifiedWifiWait.addressBudget(deadline - SystemClock.uptimeMillis(), associated)
            var verified = if ((scopedHint || budget.transition) && (hintExpired || hintSuperseded)) null
                else VerifiedWifiWait.await(remaining, SystemClock::uptimeMillis, ::checkCredentials, ::probe)
            if (verified == null && scopedHint && !(budget.transition && hintSuperseded) &&
                (hintExpired || hintSuperseded || unavailable.get() && !associated)) {
                var detached = false
                verified = VerifiedWifiWait.afterHint(budget.deadlineMillis, SystemClock::uptimeMillis, ::checkCredentials,
                    associated = { association.owner() === cb && association.network() != null },
                    detachPending = {
                        cancelPendingRegistration(cb).also { detached = it }
                    }, probe = {
                        // The final BMW probe above already ran. Do not reopen
                        // the gap before detach with another shell query.
                        if (preferSuccessfulAp && hintExpired && association.network() == null) null else probe()
                    })
                if (detached) {
                    if (unavailable.get() && !hintSuperseded) {
                        awaitFailure()
                        checkCredentials()
                        hintSuperseded = !hintCurrent()
                        if (!hintSuperseded && !delivered.get()) retryDecision?.detachedUnavailable()
                    }
                    lastFailureReason = SpecifierJoinFailure.describeDirected(trace.failureStage, hintSuperseded, hintExpired)
                    if (!hintSuperseded)
                        lastRequestWaitStage = SpecifierJoinFailure.waitStage(trace.failureStage, isWifiEnabled(), unavailable.get())
                    return null
                }
            }
            if (verified != null) {
                val selected = claim(verified) ?: return null
                trace.log("verified=true handle=${selected.networkHandle} source=${if (result.get() == selected) "request_callback" else "existing_wifi"} unavailable=${unavailable.get()}")
                return selected
            }
            if (unavailable.get() && !delivered.get() && !hintSuperseded) {
                awaitFailure()
                hintSuperseded = !hintCurrent()
            }
            checkCredentials()
        } catch (_: CredentialsSuperseded) {
            synchronized(bindLock) {
                // onAvailable may race the pending request's security update. A delivered
                // same-credential network makes that update non-destructive again.
                if (association.current(cb, initialAttempt) && association.network() != null && credentialsCurrent()) {
                    trace.log("security_update raced association; preserve delivered network")
                    return association.network()?.takeIf(::ready)
                }
                // The next live report will independently verify any network
                // that won the race. Do not bind or disconnect it on this report.
                if (association.owner() === cb) release(keepConnected = budget.transition, expectedAttempt = initialAttempt)
            }
            lastFailureReason = "现场热点凭据已更新，取消旧请求"
            return null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Cancelling CarPlay must not withdraw a Wi-Fi association already supplied by
            // the system. The session owner parks that request until actual network loss.
            cancelPendingRegistration(cb)
            throw cancelled
        } catch (error: Exception) {
            cancelPendingRegistration(cb)
            lastFailureReason = "入网状态复核异常：${error.javaClass.simpleName}"
            diagnose("verification exception=${error.javaClass.simpleName}")
            return null
        } finally {
            waiting.set(false)
            stopSelection(trace.id)
            if (!keepTrace) trace.close()
            hintRetryAllowed = !hintSuperseded && !(budget.transition && (claimedSystem || delivered.get())) &&
                CarWifiJoinPolicy.canRetryHint(trace.failureStage,
                timedOut = hintExpired || SystemClock.elapsedRealtime() - started >= timeoutMs,
                hintUnavailable = scopedHint && unavailable.get() && !delivered.get())
        }
        // Do not take a pre-detach snapshot or fall back to a possibly lost result.
        // onAvailable can win precisely while the callback timer expires.
        val network = if (guarded) {
            association.settlePending(cb, initialAttempt) { detached ->
                unregisterPending(detached)
                if (unavailable.get() && !delivered.get()) retryDecision?.detachedUnavailable()
            }
        } else association.network() ?: result.get()
        if (network == null || !ready(network)) {
            trace.log("verified=false candidate=${network != null} ${readiness(network)}")
            val visibilityHint = if (preferSuccessfulAp && network == null && !hintSuperseded &&
                isWifiEnabled() && trace.station() == WifiJoinDiagnostics.StationProgress.COMPLETED_HIDDEN)
                trace.hiddenSsidHint(ShizukuTools.isReady) else null
            // No association: release a pending request. An associated AP without a ready
            // address belongs to the Wi-Fi lifetime, rather than this failed CarPlay attempt.
            if (!guarded && cancelPendingRegistration(cb) && unavailable.get() && !delivered.get())
                retryDecision?.detachedUnavailable()
            val enabled = isWifiEnabled()
            lastRequestWaitStage = when {
                hintSuperseded -> null
                network != null && enabled -> "address_pending"
                else -> SpecifierJoinFailure.waitStage(trace.failureStage, enabled, unavailable.get())
            }
            lastFailureReason = when {
                network != null -> "系统已返回 Wi-Fi 网络，但地址或局域网能力未就绪；请确认系统中的车机 Wi-Fi 连接状态"
                hintSuperseded -> SpecifierJoinFailure.describeDirected(null, hintSuperseded = true, hintExpired = false)
                hintExpired -> SpecifierJoinFailure.describeDirected(trace.failureStage, hintSuperseded = false, hintExpired = true)
                else -> SpecifierJoinFailure.describe(
                    elapsedMs = SystemClock.elapsedRealtime() - started,
                    timeoutMs = timeoutMs,
                    unavailable = unavailable.get(),
                    wifiEnabled = enabled,
                    frameworkStage = trace.failureStage,
                    visibilityHint = visibilityHint,
                )
            }
            return null
        }
        return network
    }

    private class JoinDeadlineReached : Exception()

    private fun ready(network: Network, verifiedSystemHotspot: Boolean = false): Boolean =
        CarWifiPolicy.canReuse(connectivityManager.getNetworkCapabilities(network), verifiedSystemHotspot || ownsLiveRequest(network)) &&
            CarWifiPolicy.hasUsableAddress(connectivityManager.getLinkProperties(network))

    private fun readiness(network: Network?): String {
        val caps = network?.let(connectivityManager::getNetworkCapabilities)
        val addresses = network?.let(connectivityManager::getLinkProperties)?.linkAddresses.orEmpty()
        return "wifi=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true} " +
            "internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true} " +
            "validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true} " +
            "v4_count=${addresses.count { it.address is java.net.Inet4Address }} v6_count=${addresses.count { it.address is java.net.Inet6Address }}"
    }

    /**
     * 把进程 socket 绑到 [network]（mDNS/裸 socket 跟随进程默认网络，必须显式绑）。
     * 同一热点重复绑定走快路径：句柄未变时直接返回 true，不再重复 bind（避免无谓解绑/重绑抖动）。
     */
    fun ownsBinding(network: Network): Boolean = boundNetwork.get() == network

    internal fun deliveryOf(network: Network) = association.deliveryOf(network)
    internal fun settleTransition(candidate: Network?, verifiedStation: Network?) =
        association.settleForBinding(initialAttempt, candidate, verifiedStation, ::unregisterPending)

    internal fun currentTarget(target: WifiRequestAssociation.BindTarget<Network>): Boolean =
        association.currentTarget(target, initialAttempt)

    internal fun ownsTransitionRoute(target: WifiRequestAssociation.BindTarget<Network>): Boolean =
        association.ownsRoute(target, initialAttempt)

    internal fun restoreTransitionRoute(target: WifiRequestAssociation.BindTarget<Network>, previous: Network?): Boolean =
        synchronized(bindLock) {
            connectivityManager.boundNetworkForProcess == target.network && ownsTransitionRoute(target) &&
                connectivityManager.bindProcessToNetwork(previous)
        }

    internal fun commitTransition(target: WifiRequestAssociation.BindTarget<Network>): Boolean =
        association.commitTarget(target, initialAttempt, boundNetwork::set)
    internal fun monitorDelivery() = association.monitorDelivery()

    // onAvailable uses bindLock too. Never retire a replacement, even with the same netId.
    internal fun releaseExpired(token: WifiRequestAssociation.Delivery, unbind: Boolean = true): Boolean = synchronized(bindLock) {
        if (!association.unchangedSince(token)) return false
        release(keepConnected = false, expectedAttempt = null, unbind = unbind)
        true
    }

    fun ownsLiveRequest(network: Network): Boolean = association.owns(network)

    internal fun adopt(network: Network, attempt: Long, claimLease: () -> Boolean): Boolean =
        association.adopt(network, attempt, claimLease)

    internal fun monitorLost(attempt: Long, network: Network, watched: WifiRequestAssociation.Delivery? = null) =
        association.monitorLost(attempt, network, watched)

    /** Capture the request trace before either loss callback can detach it. */
    internal fun lossTraceFor(network: Network): WifiJoinDiagnostics? =
        association.owner()?.trace?.takeIf { it.observes(network) }

    internal fun hotspotIdentityFor(network: Network): CarWifiRequestIdentity? = synchronized(bindLock) {
        requestIdentity.takeIf { association.owns(network) }
    }

    internal fun wasStartedFor(attempt: Long, receiver: String): Boolean =
        initialAttempt == attempt && receiver.equals(requestReceiver, ignoreCase = true)

    internal fun matchesAdvertisedAp(network: Network, expected: String?, observed: String?): Boolean {
        // An endpoint publisher can hold the inbox lock while a pending request
        // awaits admission. Only delivered requests can supply extra AP proof.
        if (expected == null || !association.owns(network)) return CarWifiApMemory.matchesAdvertised(expected, observed)
        return synchronized(bindLock) {
            val owner = association.owner()?.takeIf { association.owns(network) }
            val actual = CarWifiApMemory.normalize(observed) ?: owner?.observedAp?.takeIf { it.first == network }?.second?.bssid
            CarWifiApMemory.matchesAdvertised(expected, actual, owner?.requestedBssid)
        }
    }

    internal fun observedApFor(network: Network): CarWifiApMemory.AccessPoint? = synchronized(bindLock) {
        if (association.owns(network)) association.owner()?.observedAp?.takeIf { it.first == network }?.second
        else null
    }

    fun requiresDifferentHotspot(ssid: String?): Boolean = requestIdentity?.requiresDifferentHotspot(ssid) == true

    fun requiresCredentialUpdate(ssid: String?, passphrase: String?, securityType: Int? = null): Boolean =
        requestIdentity?.requiresCredentialUpdate(ssid, passphrase, securityType, associated = currentNetwork != null) == true

    fun isReady(network: Network): Boolean = ready(network)

    private fun unregisterPending(detached: SpecifierCallback) {
        detached.trace.release("cancel_pending") { connectivityManager.unregisterNetworkCallback(detached) }
    }

    private fun cancelPendingRegistration(owner: SpecifierCallback): Boolean {
        val detached = association.cancelPending(owner, initialAttempt) ?: return false
        unregisterPending(detached)
        return true
    }

    /** Drop only the process route; the request must survive a short protocol recovery. */
    fun unbindProcess() = synchronized(bindLock) {
        val network = boundNetwork.get()
        if (network != null && connectivityManager.boundNetworkForProcess == network) {
            connectivityManager.bindProcessToNetwork(null)
        }
    }

    /** An available callback for these exact credentials proves ownership even if SSID is redacted. */
    fun ownsHotspot(network: Network, ssid: String?, passphrase: String?): Boolean =
        association.owns(network) &&
            requestIdentity?.matches(ssid, passphrase) == true

    internal fun bindProcess(
        network: Network,
        verifiedSystemHotspot: Boolean = false,
        attempt: Long = initialAttempt,
        transitionTarget: WifiRequestAssociation.BindTarget<Network>? = null,
        onFailure: (CarWifiFailure) -> Unit = {},
    ): Boolean = synchronized(bindLock) {
        val prefix = "attempt=$attempt initial_attempt=$initialAttempt handle=${network.networkHandle}"
        val ownedRequest = ownsLiveRequest(network)
        val readiness = try {
            val caps = connectivityManager.getNetworkCapabilities(network)
            when {
                caps == null -> CarWifiFailure.CAPABILITIES_UNAVAILABLE
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> CarWifiFailure.NOT_WIFI
                !CarWifiPolicy.canReuse(caps, verifiedSystemHotspot || ownedRequest) -> CarWifiFailure.UNVERIFIED_NETWORK
                !CarWifiPolicy.hasUsableAddress(connectivityManager.getLinkProperties(network)) -> CarWifiFailure.NO_USABLE_ADDRESS
                else -> null
            }
        } catch (error: RuntimeException) {
            diagnose("$prefix phase=bind_precheck result=android_exception exception=${error.javaClass.simpleName}")
            onFailure(CarWifiFailure.CHECK_EXCEPTION)
            return false
        }
        diagnose("$prefix phase=bind_precheck result=${readiness?.code ?: "ok"} owned_request=$ownedRequest verified_system_hotspot=$verifiedSystemHotspot")
        if (readiness != null) {
            onFailure(readiness)
            return false
        }
        if (transitionTarget != null && (network != transitionTarget.network || !currentTarget(transitionTarget))) {
            onFailure(CarWifiFailure.UNVERIFIED_NETWORK)
            return false
        }
        val ok = try {
            if (boundNetwork.get() == network && connectivityManager.boundNetworkForProcess == network) {
                diagnose("$prefix phase=bind result=already_bound")
                return true
            }
            connectivityManager.bindProcessToNetwork(network)
        } catch (error: RuntimeException) {
            diagnose("$prefix phase=bind result=android_exception exception=${error.javaClass.simpleName}")
            onFailure(CarWifiFailure.BIND_EXCEPTION)
            return false
        }
        // A transition bind remains provisional until the ctrl and credential
        // owners have checked the result of the Android call.
        if (ok && transitionTarget == null) boundNetwork.set(network)
        diagnose("$prefix phase=bind result=${if (ok) "ok" else "android_refused"}")
        if (!ok) onFailure(CarWifiFailure.BIND_REFUSED)
        ok
    }

    /** Ordinary cleanup keeps a delivered Wi-Fi request even if onAvailable just raced teardown. */
    fun release(keepConnected: Boolean = true): Network? = release(keepConnected, expectedAttempt = null)

    // A committed replacement or a rejected candidate can share a Network with
    // the surviving owner. Releasing that callback must not undo its binding.
    internal fun releaseWithoutUnbinding() = release(keepConnected = false, expectedAttempt = null, unbind = false)

    // Only close an empty request. A redelivery while waiting for the session
    // lock still owns its callback, even if Android reuses the same handle.
    internal fun retireIfUndelivered(): Boolean =
        release(keepConnected = true, expectedAttempt = null, unbind = false) == null

    private fun release(keepConnected: Boolean, expectedAttempt: Long?, unbind: Boolean = true): Network? = synchronized(bindLock) {
        association.finish(keepConnected, expectedAttempt) { callback ->
            requestIdentity = null
            stopSelection()
            callback?.let {
                it.trace.release(if (keepConnected) "idle" else "replace_or_stop") {
                    connectivityManager.unregisterNetworkCallback(it)
                }
            }
            val previous = boundNetwork.getAndSet(null)
            if (unbind && previous != null && connectivityManager.boundNetworkForProcess == previous) {
                connectivityManager.bindProcessToNetwork(null)
            }
        }
    }

    private fun stopSelection(token: String? = selectionToken.get()) {
        if (token == null || !selectionToken.compareAndSet(token, null)) return
        val summary = runCatching { io.github.hypercar.spike.SpikeShell.stopWifiSelection(token) }.getOrNull()
        diagnose("request_id=$token selection_result=${summary?.takeIf { it.startsWith("OK Wi-Fi selector released") } ?: "unavailable"}")
    }

    internal companion object {
        fun supportedSecurity(context: Context, declared: Int?, password: String): CarWifiJoinPolicy.Security? =
            CarWifiJoinPolicy.security(declared, password)?.takeUnless {
                it == CarWifiJoinPolicy.Security.WPA3 &&
                    context.applicationContext.getSystemService(WifiManager::class.java)?.isWpa3SaeSupported != true
            }

        // Only a transient failure may consume a channel/full-scan retry.
        fun retryOutcome(result: JoinResult): JoinResult? = result.takeUnless { it === JoinResult.Failed }

        fun platformRejected(invoked: Boolean, error: Throwable): Boolean = invoked &&
            (error is IllegalArgumentException || error is UnsupportedOperationException || error is SecurityException)

        fun requestFailure(error: Throwable) = "车机入网请求失败（${error.javaClass.simpleName}）"

        private fun prepareRequest(ssid: String, password: String, security: CarWifiJoinPolicy.Security,
                                   bssid: String?, frequency: Int?): Pair<WifiNetworkSpecifier, NetworkRequest>? {
            val raw = RawWpaKey.matches(password)
            if (raw && security != CarWifiJoinPolicy.Security.WPA2) return null
            return try {
                val built = WifiNetworkSpecifier.Builder().apply {
                    setSsid(ssid)
                    bssid?.let { setBssid(android.net.MacAddress.fromString(it)) }
                    if (android.os.Build.VERSION.SDK_INT >= 34 && frequency != null)
                        setPreferredChannelsFrequenciesMhz(intArrayOf(frequency))
                    when (security) {
                        CarWifiJoinPolicy.Security.OPEN -> Unit
                        CarWifiJoinPolicy.Security.WPA2 -> setWpa2Passphrase(if (raw) RawWpaKey.PLACEHOLDER else password)
                        CarWifiJoinPolicy.Security.WPA3 -> setWpa3Passphrase(password)
                    }
                }.build()
                val specifier = RawWpaKey.applyTo(built, password) ?: return null
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()
                specifier to request
            } catch (_: RuntimeException) { null }
        }

        fun canRequestHotspot(ssid: String?, passphrase: String?, declared: Int? = null, bssid: String? = null): Boolean {
            if (ssid.isNullOrBlank() || passphrase == null) return false
            if (passphrase.length >= 64) {
                if (!RawWpaKey.matches(passphrase)) return false
                val security = CarWifiJoinPolicy.security(declared, passphrase) ?: return false
                return prepareRequest(ssid, passphrase, security, CarWifiApMemory.normalize(bssid), null) != null
            }
            return try {
                WifiNetworkSpecifier.Builder().apply {
                    setSsid(ssid)
                    if (passphrase.isNotEmpty()) setWpa2Passphrase(passphrase)
                }.build()
                true
            } catch (_: IllegalArgumentException) { false }
        }
        internal fun isUnsupportedPassphrase(psk: String): Boolean = psk.isNotEmpty() && psk.length < 8
        const val TAG = "WifiJoiner"

        /** specifier 路径：首连要等用户点系统确认框，窗口给宽（60s）。 */
        const val SPECIFIER_WAIT_MS = 60_000L
    }
}
