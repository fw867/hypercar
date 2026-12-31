package io.github.hypercar.iap2

import android.content.Context
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.PhoneIdentitySnapshot
import io.github.hypercar.settings.SettingsStore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

/**
 * 蓝牙 iAP2 协商产出的「车机端点」——交给上层去连 AirPlay 的完整信息。
 *
 * @ssid 车机热点 SSID（0x5703 或 0x4301 无线组；null = 未拿到）
 * @passphrase 车机热点密码（同上；可能为空串——开放热点）
 * @airPlayPort AirPlay 控制端口（0x4301；0 = 未拿到，上层可用 mDNS 兜底）
 * @deviceIdentifier 车机设备标识（0x4301）
 * @publicKeyHex 车机公钥（0x4301，hex）
 * @sourceVersion 车机 AirPlay SDK 版本（0x4301，如 "950.7.1"）
 * @ipAddresses 车机在热点网内的地址列表（0x4301 无线组；**已 rstrip 全部尾部 NUL**）
 * @gateway 网关（iAP2 消息不携带；上层入网后从 DHCP/链路信息补）
 * @fromInvite 端点来自车机的 `GET /ctrl-int/1/connect` 邀请（取 TCP 对端地址 + 7000），
 *   不是 0x4301 —— 地址/端口是车机亲口说的，上层不必再花 3s 查 mDNS
 */
data class CarPlayEndpoint(
    val ssid: String?,
    val passphrase: String?,
    val airPlayPort: Int,
    val deviceIdentifier: String?,
    val publicKeyHex: String?,
    val sourceVersion: String?,
    val ipAddresses: List<String>,
    val gateway: String?,
    val fromInvite: Boolean = false,
    /** Cached/discovered endpoint used without this round's activation invitation. */
    val proactive: Boolean = false,
    val bluetoothHotspot: BluetoothHotspot? = null,
    /** Received directly in 0x5703 from a DENSO Outback in this handshake. */
    val densoOutbackWifi: Boolean = false,
    /** The advertised AirPlay route carries no Wi-Fi identity of its own. */
    val requiresBoundAirplayRoute: Boolean = false,
    val addressOnlyAirplayReport: Boolean = false,
    /** A route taken out of the deferred queue needs the new request's credential proof. */
    val requiresMatchingAirplayCredentials: Boolean = false,
    val airplayRouteBinding: AirplayRouteBinding? = if (requiresBoundAirplayRoute) AirplayRouteBinding() else null,
    /** A replay can retain the current credentials while advertising the previous hotspot's address. */
    val replayedWifiConfiguration: Iap2Messages.WifiConfiguration? = null,
    /** Queued reports expire on a same-socket DETECT, including copies made by the endpoint inbox. */
    val sourceGeneration: Iap2EndpointGeneration? = null,
    /** Security/channel from the same current iAP2 hotspot credentials, never from a route alone. */
    val wifiSecurityType: Int? = null,
    val wifiChannel: Int? = null,
    /** An incomplete wireless group still limits which credentials can carry its address. */
    val partialWirelessApReport: Boolean = false,
    /** The hotspot credentials in this report were received on Bluetooth in 0x5703. */
    val legacyWifiConfiguration: Boolean = false,
    /** A matching 0x4301 may carry 0x5703 evidence for pairing, never for legacy discovery. */
    val matchesLive5703: Boolean = false,
    /** The current 0x4301 explicitly declared transition mode, before history/route merging. */
    val declaresTransition: Boolean = false,
) {
    val verifiedAirplayNetworkHandle: Long? get() = airplayRouteBinding?.networkHandle
    internal fun matchesHotspotRequest(next: CarPlayEndpoint, associated: Boolean = false): Boolean =
        ssid?.let { name -> passphrase?.let { password ->
            (next.bluetoothHotspot == null || bluetoothHotspot?.bssid == next.bluetoothHotspot.bssid ||
                associated && next.bluetoothHotspot.bssid == null) &&
                io.github.hypercar.net.CarWifiRequestIdentity(name, password, wifiSecurityType)
                .matchesRequest(next.ssid, next.passphrase, next.wifiSecurityType, associated)
        } } == true
    internal fun changesHotspotCredentials(next: CarPlayEndpoint): Boolean =
        ssid != null && next.ssid != null && ssid != next.ssid ||
            passphrase != null && next.passphrase != null && (!io.github.hypercar.net.RawWpaKey.same(passphrase, next.passphrase) ||
                ssid != null && next.ssid != null && !matchesHotspotRequest(next))
    internal val sourceIsCurrent: Boolean get() = sourceGeneration?.isCurrent != false

    internal fun whileSourceCurrent(action: () -> Unit): Boolean =
        sourceGeneration?.runIfCurrent(action) ?: run { action(); true }

    /** Only this peer's current Wi-Fi parameters can start or replace an Android request. */
    internal fun canRequestHotspot(current: BluetoothHotspot?): Boolean =
        sourceIsCurrent && !fromInvite && !proactive && current != null && bluetoothHotspot == current && current.ssid == ssid
}

/** A logical control generation on one physical RFCOMM socket. EOF alone leaves accepted reports usable. */
class Iap2EndpointGeneration internal constructor(
    internal val rfcommRegistration: Long = 0,
    private val publisher: () -> Boolean = { true },
    private val parent: Iap2EndpointGeneration? = null,
    private val pairingRecovery: java.util.concurrent.atomic.AtomicBoolean = parent?.pairingRecovery ?: java.util.concurrent.atomic.AtomicBoolean(),
    private val firstPairCurrent: () -> Boolean = { true },
    private val current: () -> Boolean = { true },
) {
    @Volatile private var retired = false
    // Never inherit a model from a cached endpoint, a parent link or mDNS.
    @Volatile private var id9U12Peer: String? = null
    internal fun invalidateId9Model() { id9U12Peer = null }
    internal fun identifyId9(peer: String?, ident: Iap2Messages.Identification) {
        id9U12Peer = peer?.takeIf { ident.id9U12 && ident.model == Iap2Messages.ID9_U12_MODEL }
    }
    internal fun confirmsId9U12(peer: String?): Boolean =
        !peer.isNullOrBlank() && peer.equals(id9U12Peer, ignoreCase = true) && canPublish

    @Volatile private var wildlanderPeer: String? = null
    @Volatile private var verifiedMfiKey: java.security.PublicKey? = null
    @Volatile private var discoverySuccessWritten = 0L
    internal fun markDiscoverySuccessWritten(attempt: Long) { discoverySuccessWritten = attempt }
    // An inbound socket may complete AA05 before the matching standby connection is adopted.
    @Volatile private var standbySuccess: java.util.concurrent.atomic.AtomicLong? = null
    internal fun markStandbySuccessWritten(owner: java.util.concurrent.atomic.AtomicLong) { standbySuccess = owner }
    internal fun authenticatedDiscoveryLink(attempt: Long): Boolean =
        attempt > 0 && (discoverySuccessWritten == attempt || standbySuccess?.get() == attempt) &&
            canPublish && verifiedMfiKey != null
    @Volatile internal var mfiVerifiedAtMs: Long? = null
        private set
    internal fun confirmMfi(key: java.security.PublicKey) {
        verifiedMfiKey = key
        mfiVerifiedAtMs = System.nanoTime() / 1_000_000
    }
    internal fun mfiKey(): java.security.PublicKey? =
        if (canPublish) verifiedMfiKey ?: parent?.mfiKey() else null
    internal fun claimPairingRecovery(): Boolean =
        canPublish && pairingRecovery.compareAndSet(false, true)
    internal val isCurrent: Boolean get() = !retired && current()
    internal val canPublish: Boolean get() = isCurrent && publisher()
    internal fun isFirstPairTargetCurrent(): Boolean = firstPairCurrent() && parent?.isFirstPairTargetCurrent() != false
    internal fun confirmWildlander(peer: String) { wildlanderPeer = peer }
    internal fun confirmedWildlander(): String? =
        if (isCurrent) wildlanderPeer ?: parent?.confirmedWildlander() else null

    @Synchronized internal fun retire() { retired = true }

    @Synchronized internal fun runIfCurrent(action: () -> Unit): Boolean {
        if (!isCurrent) return false
        if (parent != null) {
            var ran = false
            parent.runIfCurrent {
                if (isCurrent) {
                    action()
                    ran = true
                }
            }
            return ran
        }
        action()
        return true
    }

    internal fun unpublishedRoute() =
        Iap2EndpointGeneration(rfcommRegistration, current = { canPublish }, parent = this)
}

/** One physical RFCOMM worker's current accepted endpoint. */
internal class Iap2RfcommEndpointState {
    @Volatile private var source: Iap2EndpointGeneration? = null

    val hasCurrentEndpoint: Boolean get() = source?.isCurrent == true

    fun accepted(endpoint: CarPlayEndpoint) {
        val generation = endpoint.sourceGeneration ?: return
        if ((!endpoint.ssid.isNullOrBlank() || endpoint.ipAddresses.isNotEmpty()) && generation.isCurrent) {
            source = generation
        }
    }
}

/** Copies of one address report share its first successful Network verification. */
class AirplayRouteBinding {
    private val verifiedNetwork = AtomicReference<Long?>(null)
    internal val networkHandle: Long? get() = verifiedNetwork.get()
    internal fun bind(networkHandle: Long): Boolean =
        verifiedNetwork.compareAndSet(null, networkHandle) || verifiedNetwork.get() == networkHandle
}

/** Resolve under the receiver's endpoint lock, then commit only if the report is accepted. */
class Iap2EndpointUpdate(
    val endpoint: CarPlayEndpoint,
    val commitDeferred: (CarPlayEndpoint) -> Unit,
    val commit: () -> Unit,
)
typealias Iap2EndpointProposal = () -> Iap2EndpointUpdate?

/**
 * iAP2 协商层对外门面（Orchestrator 的唯一入口）。
 *
 * 内部持有 [Iap2Bluetooth]（RFCOMM 出站 + 入站，谁先通谁跑会话），
 * 会话线程跑 [Iap2SenderSession] 完成识别/MFi/问候/EA/0x5703/0x4301 全序列，
 * 产出 [CarPlayEndpoint] 回调给上层（0x5703 凭据与 0x4301 端点各一次，
 * 保活期车机重发也会再次回调——上层自行忽略冗余）。
 *
 * 线程模型：所有蓝牙/协议工作都在 Iap2Bluetooth 的命名后台线程上
 * （accept/connect/session/link-reader/link-pacer），本类只做转发。
 * [deviceMacProvider] 是 suspend（Shizuku 解析真实蓝牙 MAC），在会话线程里
 * 经 runBlocking 桥接——绝不放进无主 Looper 上下文（那样的上下文里
 * `BluetoothManager.getAdapter()` 返回 null），因此这里固定用 applicationContext。
 */
class Iap2Coordinator(
    context: Context,
    /** 用户选定车机 MAC；null = 自动（连任意声明 iAP2 服务的已配对设备）。 */
    private val targetMac: () -> String?,
    private val preferredMac: () -> String? = { null },
    /** 本机真实蓝牙 MAC（Shizuku 解析，由上层注入；0x4300/0x4E0E 用）。 */
    private val deviceMacProvider: suspend () -> String?,
    private val profile: io.github.hypercar.headunit.HeadUnitProfile,
    private val canStartSession: () -> Boolean,
    /** 会话是否已在途（车机已应答）；出站敲门循环的第三道闸门，见 [Iap2Bluetooth]。 */
    private val sessionInFlight: () -> Boolean = { false },
    private val log: (String) -> Unit,
    private val onInboundSession: (String?, RfcommStamp, RfcommStamp) -> Unit = { _, _, _ -> },
    private val captureRfcommStamp: (Long) -> RfcommStamp = { RfcommStamp(0L, it) },
    private val onBluetoothStep: (RfcommStamp, BluetoothStep) -> Unit = { _, _ -> },
    private val carSelectionProvider: (() -> RfcommCarSelection?)? = null,
    private val wifiCredentialHistory: () -> Iap2WifiCredentialHistory = { Iap2WifiCredentialHistory() },
    /** 车机此刻是否在范围内（蓝牙链路已连上，或手机正连着它的 Wi-Fi）。 */
    private val carPresent: (String) -> Boolean,
    private val onMfiResult: (Long, Boolean, () -> Boolean) -> Unit = { _, _, _ -> },
    private val silentAttempt: () -> Long? = { null },
) {

    private val appContext = context.applicationContext

    @Volatile
    private var bluetooth: Iap2Bluetooth? = null

    @Volatile
    private var endpointCallback: ((Iap2EndpointProposal) -> Boolean)? = null

    private val phoneIdentity = PhoneIdentitySnapshot(
        nowMillis = android.os.SystemClock::elapsedRealtime,
        rememberHardwareMac = { revision, mac -> SettingsStore.savedPhoneMac.remember(revision, mac) },
        readId85HardwareMac = { SettingsStore.id85ObservedHardwareMac },
        rememberId85HardwareMac = { revision, mac -> SettingsStore.rememberId85ObservedHardwareMac(revision, mac) },
        onBudgetExpired = { log("BT-MAC: 查询总预算 ${it}ms 已耗尽，本轮使用稳定手机标识") },
    )

    val isRunning: Boolean get() = bluetooth?.isRunning == true
    internal val activeRegistration: Long? get() = bluetooth?.activeRegistration
    internal val activeEndpointSource get() = bluetooth?.activeEndpointSource
    internal fun markTrackBoundary() { bluetooth?.markTrackBoundary() }
    internal fun trackKeys(peer: String?, attempt: Long): Iap2TrackKeys? {
        val current = bluetooth ?: return null
        return current.trackKeys(peer, attempt)?.takeIf { bluetooth === current }
    }
    internal fun confirmsId9U12(peer: String?, attempt: Long) =
        bluetooth?.confirmsId9U12(peer, attempt) == true
    internal val endedRegistration: Long? get() = bluetooth?.endedRegistration
    val activePeerAddress: String? get() = bluetooth?.activePeerAddress
    val isSessionActive: Boolean get() = bluetooth?.isSessionActive == true
    val isListening: Boolean get() = bluetooth?.isListening == true
    internal fun discoveryListenerCheck(enqueueDiagnostic: (String) -> Unit): () -> Boolean {
        val gate = CarPlayDiscoveryGate(enqueueDiagnostic)
        return {
            val bt = bluetooth
            bt != null && bt.discoveryReady(gate) && bluetooth === bt
        }
    }

    val rfcommAccepting: Boolean get() = bluetooth?.rfcommAccepting == true

    /** 本次启动以来成功建过几轮 iAP2 会话（0 = 车机一次都没连进来）。 */
    val sessionStartCount: Int get() = bluetooth?.sessionStartCount ?: 0

    fun onTargetChanged() = bluetooth?.onTargetChanged()
    internal fun wakeOutboundForTarget() { bluetooth?.wakeOutboundForTarget() }

    internal fun completeFirstPair(registration: Long): Boolean = bluetooth?.completeFirstPair(registration) == true

    internal fun retireCafeHandoff(attempt: Long, reason: String, currentInvite: (() -> Boolean)? = null, peer: String? = null) {
        bluetooth?.retireCafeHandoff(attempt, reason, currentInvite, peer)
    }

    /**
     * 开始监听/出站；拿到或更新端点即回调（可能多次：0x5703 凭据一次、
     * 0x4301 端点一次、保活期重发再回调）。
     *
     * 可重复调用：已在运行时只更新回调，不重建蓝牙栈。
     */
    fun start(inboundAttempt: Long? = null, onEndpoint: (Iap2EndpointProposal) -> Boolean) =
        startTransport(true, onEndpoint, inboundAttempt)

    fun keepIdentityOnly() = startTransport(false, null)

    internal fun prepareInbound(attempt: Long, peer: String?) { bluetooth?.prepareInbound(attempt, peer) }

    internal fun claimStandbySteps(stamp: RfcommStamp, target: String?) {
        bluetooth?.claimStandbySteps(stamp, target)
    }

    internal fun cancelPreparedInbound(attempt: Long) { bluetooth?.cancelPreparedInbound(attempt) }

    fun diagnosticSummary(): String = bluetooth?.diagnosticSummary() ?: "transport=not-created"

    internal fun pollBmwProbe(probe: BmwCaffProbe, device: android.bluetooth.BluetoothDevice,
                             since: Long, ctrlReady: Boolean, targetAclOnline: (() -> Boolean?)?,
                             id6TargetCurrent: (() -> Boolean)?,
                             firstDetectCurrent: (() -> Boolean)?,
                             reconnect: BmwCaffProbe.ReconnectCheck? = null,
                             valid: () -> Boolean) {
        bluetooth?.pollBmwProbe(probe, device, since, ctrlReady, targetAclOnline, id6TargetCurrent, firstDetectCurrent, reconnect, valid)
    }

    fun pauseSessions(closeCurrent: Boolean = true) {
        bluetooth?.setSessionEnabled(false, "pauseSessions", closeCurrent)
        endpointCallback = null
    }

    private fun startTransport(allowSessions: Boolean, onEndpoint: ((Iap2EndpointProposal) -> Boolean)?,
                               inboundAttempt: Long? = null) {
        synchronized(this) {
            endpointCallback = onEndpoint
            bluetooth?.let { existing ->
                if (existing.isRunning) {
                    existing.setSessionEnabled(allowSessions, "startTransport-existing", inboundAttempt = inboundAttempt)
                    if (allowSessions) existing.setOutboundPausedForWifi(false)
                    existing.setCarPlayMarkerEnabled(true)
                    log(if (allowSessions) "IAP2: 已在运行，允许会话且保留 SDP 注册" else "IAP2: 仅保留 iPhone 身份声明，暂停会话与出站；SDP 已注册=${existing.isListening}")
                    return
                }
            }
            // 预解析真实 MAC：早失败早暴露（Shizuku 未就绪时占位值可能被真车拒绝）。
            // 一次性后台任务，不是长循环；解析结果由会话线程按需再取/重取。
            if (allowSessions) Thread({ prefetchDeviceMac() }, "iap2-mac-prefetch").apply {
                isDaemon = true
                start()
            }
            val bt =
                Iap2Bluetooth(
                    context = appContext,
                    targetProvider = targetMac,
                    preferredProvider = preferredMac,
                    bluetoothMacProvider = ::currentBluetoothMac,
                    profile = profile,
                    canStartSession = canStartSession,
                    sessionInFlight = sessionInFlight,
                    silentAttempt = silentAttempt,
                    log = log,
                    onEndpoint = { proposed -> endpointCallback?.invoke(proposed) == true },
                    onInboundSession = onInboundSession,
                    captureRfcommStamp = captureRfcommStamp,
                    onBluetoothStep = onBluetoothStep,
                    carSelectionProvider = carSelectionProvider,
                    wifiCredentialHistory = wifiCredentialHistory,
                    onMfiResult = onMfiResult,
                    onSessionEnded = { reason -> log("IAP2: 会话结束（$reason），继续监听/出站等待重连") },
                    carPresent = carPresent,
                )
            bluetooth = bt
            bt.setSessionEnabled(allowSessions, "startTransport-new")
            bt.setCarPlayMarkerEnabled(true)
            if (!bt.start()) {
                log("IAP2: 蓝牙启动失败（权限/开关），请检查后重试")
                bluetooth = null
            }
        }
    }

    /** 终态：关 RFCOMM 与监听（只在用户断开时调用）。 */
    fun stop() {
        synchronized(this) {
            bluetooth?.stop()
            bluetooth = null
        }
        endpointCallback = null
        phoneIdentity.invalidate()
    }

    internal fun invalidatePhoneIdentity(retired: RfcommClose?, keepListening: Boolean) {
        val bt = bluetooth
        if (profile.id == HeadUnitProfiles.BMW_ID85.id && bt != null)
            bt.invalidatePhoneIdentity(retired, phoneIdentity, keepListening)
        else phoneIdentity.invalidate()
    }

    /** Adopt an already active iAP2 identity; never resolve a different identity for AirPlay. */
    internal suspend fun identityForSession(receiver: String? = null) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        resolvePhoneIdentity(receiver ?: activePeerAddress)
    }

    /** Wi-Fi publication uses the verified receiver and never waits for the hardware lookup. */
    internal fun identityForReceiver(receiver: String?): PhoneIdentitySnapshot.Identity =
        phoneIdentity.pinWithoutLookup(receiver.takeIf { profile.id == HeadUnitProfiles.BMW_ID85.id },
            SettingsStore.savedPhoneMac::selection, { SettingsStore.stableDeviceId },
            id85 = profile.id == HeadUnitProfiles.BMW_ID85.id) { confirmationFor(receiver) }

    /** Call only after the engine confirms this receiver and its current AirPlay session. */
    internal fun rememberConfirmedPhoneIdentity(receiver: String, identity: PhoneIdentitySnapshot.Identity): Boolean =
        profile.id == HeadUnitProfiles.BMW_ID85.id && phoneIdentity.withReceiverIdentity(receiver, identity) {
            SettingsStore.savedPhoneMac.rememberForRevision(identity.settingsRevision) {
                SettingsStore.rememberConfirmedId85PhoneIdentity(receiver, identity.address, identity.source,
                    identity.controllerMatched || identity.address.equals(SettingsStore.id85ObservedHardwareMac, true))
            }
        }

    /** Wi-Fi is healthy. Suppress fresh outgoing dials while the car retires RFCOMM. */
    fun pauseOutboundForWifi() { bluetooth?.setOutboundPausedForWifi(true) }

    /** Resume outgoing Bluetooth iAP2 dials after a Wi-Fi CarPlay session ends. */
    fun resumeOutboundForWifi() { bluetooth?.setOutboundPausedForWifi(false) }

    internal fun captureSessionClose(): RfcommClose? = bluetooth?.captureSessionClose()

    internal fun captureWifiClose(registration: Long?): RfcommClose? =
        if (profile.protocolProfileId == "bmw_id85") registration?.let { bluetooth?.captureWifiClose(it) }
        else captureSessionClose()

    fun captureBluetoothLost(address: String): (() -> Unit)? = bluetooth?.captureBluetoothLost(address)

    // ---- 内部 ----

    /** Both prefetch and live handshakes use the injected provider and the same snapshot. */
    private fun confirmationFor(receiver: String?): PhoneIdentitySnapshot.CarConfirmation? =
        if (profile.id == HeadUnitProfiles.BMW_ID85.id && receiver != null) {
            SettingsStore.confirmedId85PhoneIdentity(receiver)?.let {
                PhoneIdentitySnapshot.CarConfirmation(receiver, it.address, it.source, it.controllerMatched)
            }
        } else null

    private suspend fun resolvePhoneIdentity(receiver: String?): PhoneIdentitySnapshot.Identity =
        if (profile.id == HeadUnitProfiles.BMW_ID85.id) {
            phoneIdentity.pinForReceiver(receiver, SettingsStore.savedPhoneMac::selection, deviceMacProvider,
                { SettingsStore.stableDeviceId }) { confirmationFor(receiver) }
        } else {
            phoneIdentity.pin(SettingsStore.savedPhoneMac::selection, deviceMacProvider) { SettingsStore.stableDeviceId }
        }

    private fun currentBluetoothMac(receiver: String?): PhoneIdentitySnapshot.Identity = runBlocking { resolvePhoneIdentity(receiver) }

    private fun prefetchDeviceMac() {
        runCatching { runBlocking {
            val prefetched = if (profile.id == HeadUnitProfiles.BMW_ID85.id)
                phoneIdentity.prefetchForId85(SettingsStore.savedPhoneMac::selection, deviceMacProvider)
            else phoneIdentity.prefetch(SettingsStore.savedPhoneMac::selection, deviceMacProvider)
            if (prefetched == null)
                log("IAP2: 待机预取未取得真实蓝牙地址，握手时按剩余查询预算解析")
        } }
            .onFailure { log("IAP2: 手机身份预解析未完成，握手时将重新解析") }
    }
}
