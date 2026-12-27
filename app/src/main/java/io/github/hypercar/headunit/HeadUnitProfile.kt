package io.github.hypercar.headunit

import io.github.hypercar.settings.SettingsStore

/** Successive #345 controls. The normal setting uses the common availability fallback. */
enum class Hcp3Trial { NO_EA, KEEP_AUDIO, AUTO }

/**
 * 车机「档案」：把**品牌/型号特有的行为差异**集中到一个对象里。
 *
 * 为什么需要它：这套协议在不同车机上差异不小，而且大多是实测出来的——
 * BMW MGU-55 从不发 0x4301、不回 0xEA03；WinPlay 则校验 deviceID、端口固定 7000。
 * 以前这些差异散落在 `Iap2SenderSession`/`HyperCarRepo` 的常量和 if 里，
 * 每加一个品牌都要动主流程。现在：**新增品牌 = 新增一个档案文件 + 注册表一行**，
 * 会话层与传输层只读档案，不再出现品牌名。
 *
 * 约定：字段一律带默认值（由当前兼容策略决定），
 * 这样新加档案时只需覆盖确实不同的那几项。
 */
data class HeadUnitProfile(
    /** 稳定 id（写进 SharedPreferences，改名会丢设置）。 */
    val id: String,
    /** 显示名（设置页、引导卡）。 */
    val label: String,
    /** 型号补充说明（如 MGU-86 / MGU-55 / AirPlay 1）。 */
    val model: String,
    /** 一句话备注：这个档案凭什么这么配（写进设置页帮助文本）。 */
    val notes: String,

    /**
     * 是否已有对应接收端的连接实测记录或明确反馈。
     *
     * 尚无实测的档案在设置页显示「未实测」角标。
     */
    val verified: Boolean = true,

    /** 接收端会逐字符比对 AirPlay SETUP 的 deviceID 与本机蓝牙 MAC（WinPlay 会，BMW 不会）。 */
    val validatesDeviceId: Boolean = false,

    /** 是否发送 0x4300 CarPlayAvailability。 */
    val sendCarPlayAvailability: Boolean = false,

    /** 是否发起 0xEA00 EA 会话。 */
    val openEaSessions: Boolean = false,

    /** 是否发送 0x4E0E 设备传输标识。 */
    val sendTransportIdentifier: Boolean = false,

    /** 车机发 0xAE00 StartPowerUpdates 时回 0xAE01（真 iPhone 必回 3 条）。 */
    val replyPowerUpdates: Boolean = true,

    /**
     * 是否启用目标车机音频配置保护。仅处理已连接的配置文件，
     * 不调用设备级 disconnect；生效条件与节流由 CarProfileGuard/CarProfilePolicy 决定。
     * 宝马经用户实测未改善二次上车，当前关闭；其它档案按各自配置。
     */
    val dropProfilesBeforeIap2: Boolean = true,

    /**
     * [dropProfilesBeforeIap2] 生效时是否保留通话链路（HFP），只断媒体/低功耗音频。
     * 车机在通话链路被掐断时会连带拆掉蓝牙底层连接、把正在进行的 iAP2 通道一起带断；
     * 保留通话后，通话与方向盘按键由系统原生蓝牙链路处理，CarPlay 只承载画面与媒体声音。
     */
    val keepCallAudioProfile: Boolean = false,

    /** false = 不做主动 iAP2 出站拨号；音频配置保护由独立字段控制。 */
    val allowOutboundIap2: Boolean = true,

    /**
     * 被动档案（[allowOutboundIap2] = false）专用：车机蓝牙一连上，就由手机主动敲一次门
     * （最多 3 次，仍不通就停手，等它下次连上），其余时间只等车机连入、不轮询其它已配对设备。
     * 拨号前照旧先给「等车机自己连入」的宽限，所以对会主动连入的车机没有副作用。
     */
    val dialOnCarBluetoothLink: Boolean = false,

    /** 能力识别为 CarPlay 窗口未开放时是否主动结束；当前内置档案均为 false。 */
    val abortWhenCarPlayWindowClosed: Boolean = false,

    /** 端点端口策略：true = 先查 mDNS `_airplay._tcp`，false = 直接用 [fallbackAirplayPorts]。 */
    val preferMdnsAirplay: Boolean = true,

    /** Wait for this connection's ctrl invite or iAP2 endpoint; an open port is not activation. */
    val requireAirplayActivation: Boolean = false,

    /** Some receivers invite over the already joined Wi-Fi before supplying 0x5703. Requires an explicit target. */
    val advertiseOnCurrentWifi: Boolean = false,

    /** Require a recent ctrl invitation even if iAP2/mDNS already supplied an address. */
    val requireFreshCtrlInvite: Boolean = false,

    /** Keep control/iAP2 alive if screen SETUP is rejected; applies independently of the user experiment. */
    val useScreenResourceLifecycle: Boolean = false,

    /** MBUX-only authenticated screen-before-RECORD bootstrap. */
    val mbuxScreenBootstrap: Boolean = false,

    /** IDC23 and adapter session format. The native profile determines RECORD and type 110 order. */
    val id9ScreenBootstrap: Boolean = false,

    /** NBT Evo only: negotiate audio before the single successful RECORD. */
    val nbtAudioFirst: Boolean = false,

    /** mDNS 拿不到（或不用 mDNS）时的兜底端口，按顺序试连。 */
    val fallbackAirplayPorts: List<Int> = listOf(7000, 7001, 7100, 17000),

    /** 接收端 HID 像素空间（"WxH"）；null = 用 /info 回报或协商尺寸。 */
    val touchDisplay: String? = null,

    /** 首次连接引导里这个车机额外要提示的一句；null = 不提。 */
    val pairingHint: String? = null,

    /** 远程档案生效所需的最低 App versionCode，含本版本。 */
    val minVersionCode: Int? = null,

    val listing: HeadUnitListing = HeadUnitListing(),
    val translations: Map<String, HeadUnitTranslation> = emptyMap(),
    internal val compatibilityCaffTarget: String? = null,
    internal val hcp3Trial: Hcp3Trial = Hcp3Trial.AUTO,
    // Local, per-connection choice. Never read from the remote profile catalog.
    internal val corsairA2dp: Boolean = false,
) {
    internal val useCorsairA2dp: Boolean get() = id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID && corsairA2dp

    internal fun withCorsairAudio(enabled: Boolean): HeadUnitProfile =
        if (id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID && enabled)
            copy(corsairA2dp = true, dropProfilesBeforeIap2 = false, keepCallAudioProfile = true)
        else this

    internal val preserveAudioAfterRfcomm: Boolean get() =
        id == HeadUnitProfiles.AUDI_HCP3_ID && hcp3Trial != Hcp3Trial.NO_EA

    internal val allowAvailabilityFallback: Boolean get() =
        id != HeadUnitProfiles.AUDI_HCP3_ID || hcp3Trial == Hcp3Trial.AUTO

    internal val offersCompatibilityCaff: Boolean get() =
        id == HeadUnitProfiles.GENERIC.id || id == HeadUnitProfiles.AUDI_MHI2Q_ID || id == HeadUnitProfiles.MOTORCYCLE_ID ||
            HeadUnitProfiles.builtin.none { it.id == id }

    internal val usesLinkedDial: Boolean get() =
        id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID && dialOnCarBluetoothLink && !allowOutboundIap2

    internal fun withCompatibilityCaff(target: String?): HeadUnitProfile =
        if (target == null || !offersCompatibilityCaff) this
        else copy(allowOutboundIap2 = false, dropProfilesBeforeIap2 = false, dialOnCarBluetoothLink = false,
            compatibilityCaffTarget = target)

    /** A waiting listener only depends on the selected profile's connection settings. */
    internal fun matchesCoordinatorProfile(other: HeadUnitProfile?): Boolean {
        if (this == other) return true
        if (other == null) return false
        return copy(label = other.label, model = other.model, notes = other.notes, verified = other.verified,
            pairingHint = other.pairingHint, minVersionCode = other.minVersionCode,
            listing = other.listing, translations = other.translations) == other
    }

    internal val badgeKey: String get() = when {
        id == HeadUnitProfiles.MOTORCYCLE_ID -> id
        listing.brandId.isNotBlank() -> listing.brandId
        else -> "$id $label"
    }

    /** Pin ID6 to its own audio-first bootstrap; stale caches cannot mix receiver strategies.
     * Mercedes keeps the MB_D-PP reference policy, including MB_E-P models. */
    fun connectionPolicy(): HeadUnitProfile = when (id) {
        HeadUnitProfiles.CHERY_H3_ID -> copy(allowOutboundIap2 = false, dialOnCarBluetoothLink = false,
            dropProfilesBeforeIap2 = false, compatibilityCaffTarget = null, requireAirplayActivation = true,
            requireFreshCtrlInvite = false, preferMdnsAirplay = true, nbtAudioFirst = false,
            id9ScreenBootstrap = false, mbuxScreenBootstrap = false)
        HeadUnitProfiles.AUDI_HCP3_ID -> copy(openEaSessions = false, sendCarPlayAvailability = true,
            dropProfilesBeforeIap2 = true, compatibilityCaffTarget = null, nbtAudioFirst = false,
            mbuxScreenBootstrap = false, id9ScreenBootstrap = false)
        HeadUnitProfiles.WIRELESS_BOX_ID, HeadUnitProfiles.ZHIDUOJING_AIBOX_ID -> copy(id9ScreenBootstrap = true, mbuxScreenBootstrap = false,
            nbtAudioFirst = false, useScreenResourceLifecycle = true, requireAirplayActivation = true)
        // ID6 uses the targeted, one-shot BMW probe instead of the general outbound loop.
        "bmw_id6" -> copy(nbtAudioFirst = true, mbuxScreenBootstrap = false,
            id9ScreenBootstrap = false, useScreenResourceLifecycle = true, allowOutboundIap2 = false)
        "mercedes_mbux" -> copy(nbtAudioFirst = false, mbuxScreenBootstrap = false,
            id9ScreenBootstrap = false, useScreenResourceLifecycle = true)
        // #332 Crony opens RFCOMM itself. Catalog updates must not turn on a second dialer.
        HeadUnitProfiles.CITROEN_VISTEON_ID -> copy(
            allowOutboundIap2 = false, dropProfilesBeforeIap2 = false, compatibilityCaffTarget = null,
            sendCarPlayAvailability = true, openEaSessions = true, sendTransportIdentifier = true,
            replyPowerUpdates = true, requireAirplayActivation = true, useScreenResourceLifecycle = true,
            fallbackAirplayPorts = listOf(7000), requireFreshCtrlInvite = false, advertiseOnCurrentWifi = false,
            nbtAudioFirst = false, mbuxScreenBootstrap = false, id9ScreenBootstrap = false,
        )
        // Hangsheng can accept TCP on the retained AP before this CarPlay session is ready.
        HeadUnitProfiles.TOYOTA_WILDLANDER_ID -> copy(requireAirplayActivation = true,
            requireFreshCtrlInvite = false, fallbackAirplayPorts = listOf(7000), nbtAudioFirst = false,
            pairingHint = HeadUnitProfiles.TOYOTA_WILDLANDER_PAIRING_HINT,
            translations = if (pairingHint == HeadUnitProfiles.TOYOTA_WILDLANDER_PAIRING_HINT) translations
                else translations.mapValues { (_, text) -> text.copy(pairingHint = null) })
        // Corsair loses iAP2 when HFP is dropped. Even a stale catalog must keep
        // the call profile and must never switch this receiver to continuous dialing.
        HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID -> copy(
            allowOutboundIap2 = false, keepCallAudioProfile = true, nbtAudioFirst = false)
        HeadUnitProfiles.LINCOLN_ID -> copy(allowOutboundIap2 = false, dropProfilesBeforeIap2 = false,
            openEaSessions = false, sendCarPlayAvailability = true, sendTransportIdentifier = true,
            advertiseOnCurrentWifi = false, requireAirplayActivation = true, requireFreshCtrlInvite = false, nbtAudioFirst = false,
            mbuxScreenBootstrap = false, id9ScreenBootstrap = false)
        HeadUnitProfiles.HYUNDAI_CCNC_ID -> copy(allowOutboundIap2 = true, dropProfilesBeforeIap2 = false,
            openEaSessions = false, sendCarPlayAvailability = true, sendTransportIdentifier = true,
            replyPowerUpdates = true, advertiseOnCurrentWifi = false, requireAirplayActivation = true,
            requireFreshCtrlInvite = false, useScreenResourceLifecycle = true, fallbackAirplayPorts = listOf(7000),
            nbtAudioFirst = false, mbuxScreenBootstrap = false, id9ScreenBootstrap = false)
        else -> if (nbtAudioFirst) copy(nbtAudioFirst = false) else this
    }

    /** Current Mercedes media proposals reflect the implemented H.264/UDP sender. */
    val mbuxMediaCompat: Boolean get() = id == "mercedes_mbux"

    // Only synthesized routes use the MHI2Q port order. An advertised iAP2 or
    // mDNS endpoint and a verified single-dial route keep their original port.
    internal fun gatewayPorts(defaultPort: Int): List<Int> =
        if (id == HeadUnitProfiles.AUDI_MHI2Q_ID) fallbackAirplayPorts else listOf(defaultPort)

    // ctrl carries a host only. A matching live iAP2 report supplies the actual port.
    internal fun invitationPorts(reportedPort: Int?): List<Int> =
        if (id == HeadUnitProfiles.AUDI_MHI2Q_ID) {
            reportedPort?.takeIf { it in 1..65535 }?.let { listOf(it) } ?: gatewayPorts(7000)
        } else listOf(fallbackAirplayPorts.firstOrNull() ?: 7000)

    val protocolProfileId: String get() = when (id) {
        HeadUnitProfiles.MOTORCYCLE_ID -> "bmw_id85"
        HeadUnitProfiles.AUDI_MHI2Q_ID, HeadUnitProfiles.HONDA_HFT1_ID, HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID -> "generic"
        else -> id
    }
    val skipBluetoothHandoff: Boolean get() = id == HeadUnitProfiles.MOTORCYCLE_ID || id == HeadUnitProfiles.CHERY_H3_ID

    /** #340 also receives a fresh ctrl invite on the retained, verified hotspot without Bluetooth. */
    internal val usesBmwCtrlRecovery: Boolean get() = when (id) {
        HeadUnitProfiles.BMW_ID6.id, HeadUnitProfiles.BMW_ID85.id, HeadUnitProfiles.BMW_ID9.id,
        HeadUnitProfiles.WIRELESS_BOX_ID, HeadUnitProfiles.ZHIDUOJING_AIBOX_ID -> true
        else -> false
    }

    /** Issue #115: isolate the M2PRO audio SETUP rejection without changing screen arbitration. */
    val airplayAudioEnabled: Boolean get() = id != HeadUnitProfiles.MOTORCYCLE_ID

    fun screenResourceLifecycleEnabled(userEnabled: Boolean): Boolean =
        id == "mercedes_mbux" || useScreenResourceLifecycle || userEnabled
}

/**
 * 内置档案表。新增品牌：在这里加一个 `val`，并在 [all] 里注册。
 */
object HeadUnitProfiles {
    internal const val AUDI_MHI2Q_ID = "audi_mhi2q"
    internal const val AUDI_HCP3_ID = "audi_hcp3"
    internal const val WIRELESS_BOX_ID = "wireless_carplay_box"
    internal const val ZHIDUOJING_AIBOX_ID = "zhiduojing_aibox"
    internal fun isWirelessAdapter(id: String?) = id == WIRELESS_BOX_ID || id == ZHIDUOJING_AIBOX_ID
    internal const val MOTORCYCLE_ID = "motorcycle_generic"
    internal const val CITROEN_VISTEON_ID = "citroen_visteon"
    internal const val TOYOTA_WILDLANDER_ID = "toyota_wildlander"
    internal const val LINCOLN_ID = "lincoln_generic"
    internal const val LINCOLN_ZEPHYR_INBOUND_ID = "lincoln_zephyr_inbound"
    internal const val HONDA_HFT1_ID = "honda_hft1"
    internal const val HYUNDAI_CCNC_ID = "hyundai_ccnc"
    internal const val CHERY_H3_ID = "chery_cloudrive_h3"
    internal const val LANTONDA_T113_ID = "lantonda_t113"
    internal const val GM_CADILLAC_ID = "gm_cadillac"
    internal const val TOYOTA_WILDLANDER_PAIRING_HINT =
        "车机首次弹出互联选择时，请在 8 秒内点「Apple CarPlay」。超时后可从车机「更多应用 → 手机互联」重新开启。"


    /** 宝马 iD8.5（MGU-86 / MGU-55）：真车实测过的那一套。 */
    val BMW_ID85 = HeadUnitProfile(
        id = "bmw_id85",
        label = "BMW",
        model = "ID7-ID8.5",
        listing = HeadUnitListing(brandId = "bmw", brandName = "宝马 BMW", platformName = "MGU",
            aliases = listOf("MGU-55", "MGU-86", "iDrive 7", "iDrive 8", "iDrive 8.5", "ID7", "ID8", "ID8.5")),
        notes = "由车机发起无线 CarPlay，按 MGU 流程从蓝牙交接到 Wi-Fi。",
        validatesDeviceId = false,
        // ↓ 这三项 2026-10-25 现场 A/B 恢复为 0.27 值：0.27 有 CarPlay 图标，停发后图标消失
        sendCarPlayAvailability = true,
        openEaSessions = true,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        // 2026-11-03 用户实测二次上车无改善，关闭 HFP/A2DP 主动断开以继续对照。
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = false,
        abortWhenCarPlayWindowClosed = false,
        preferMdnsAirplay = true,
        requireAirplayActivation = true,
        // Box video callbacks follow resource ownership independently of RECORD.
        useScreenResourceLifecycle = true,
        fallbackAirplayPorts = listOf(7000, 7001, 7100, 17000),
        touchDisplay = null,
        pairingHint = "在 iDrive 打开「移动设备 → 连接新设备」，选择手机名称并按提示确认。",
    )

    val MOTORCYCLE = BMW_ID85.copy(
        id = MOTORCYCLE_ID,
        label = "通用摩托车",
        model = "突破者 M2PRO",
        listing = HeadUnitListing(category = HeadUnitCategory.MOTORCYCLE, brandId = "alienrider",
            brandName = "突破者 AlienRider", vehicleModels = listOf("M2PRO"), aliases = listOf("BREAK OUT")),
        notes = "沿用 BMW 连接流程。确认是 M2PRO 后，在主屏首帧后尝试蓝牙交接。CarWith 优先使用手机蓝牙耳机，音频被重定向时可通过耳机本地回放，不向车机发送音频。",
        pairingHint = "在车机上选择 Apple CarPlay，使用已有的手机配对连接。",
    )

    /** NBT Evo has its own stream order; never apply this to MGU or IDC23. */
    val BMW_ID6 = HeadUnitProfile(
        id = "bmw_id6", label = "BMW ID6", model = "NBT Evo",
        listing = HeadUnitListing(brandId = "bmw", brandName = "宝马 BMW", platformName = "NBT Evo",
            aliases = listOf("iDrive 6")),
        notes = "按 NBT Evo 的声明协商音频，音频与主屏就绪后激活会话。",
        sendCarPlayAvailability = true,
        openEaSessions = false, sendTransportIdentifier = false,
        dropProfilesBeforeIap2 = false, allowOutboundIap2 = false,
        requireAirplayActivation = true,
        useScreenResourceLifecycle = true, nbtAudioFirst = true,
        pairingHint = "适用于 NBT Evo，先在车机确认 Apple CarPlay 授权；MGU 和 IDC23 请使用各自配置。",
    )

    /** #340 shares the screen sequence only. Keep the adapter's own protocol and cache key. */
    val WIRELESS_BOX = HeadUnitProfile(
        id = WIRELESS_BOX_ID,
        label = "无线 CarPlay Box",
        model = "无线转接盒",
        listing = HeadUnitListing(category = HeadUnitCategory.GENERAL,
            aliases = listOf("无线盒子", "CarPlayBox", "Wireless CarPlay Box")),
        notes = "适配路先行 SmartBox（Angle）、masnuo CarPlayBox、Magic-Car-Link-1.00（JYBOX-60）等无线转接盒。使用 H.264 和实时音频，按盒子上报的屏幕尺寸适配。",
        verified = false,
        sendCarPlayAvailability = true,
        openEaSessions = true,
        sendTransportIdentifier = true,
        dropProfilesBeforeIap2 = false,
        requireAirplayActivation = true,
        useScreenResourceLifecycle = true,
        id9ScreenBootstrap = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = "将盒子接入车机的 CarPlay 接口，再选择盒子的蓝牙设备进行配对。",
    )

    // Share discovery and audio policy, but keep a separate pairing key and native startup path.
    val ZHIDUOJING_AIBOX = WIRELESS_BOX.copy(
        id = ZHIDUOJING_AIBOX_ID,
        label = "智多鲸 AIBox",
        model = "第四代无线转接盒",
        listing = HeadUnitListing(category = HeadUnitCategory.GENERAL,
            aliases = listOf("智多鲸", "AIBox", "AIBox-BT", "ZhiduoJing")),
        notes = "适用于智多鲸第四代无线转接盒。先建立视频连接，盒子归还主屏后再发送画面。其它盒子请优先使用通用无线转接盒档案。",
    )

    /** IDC23 uses its own handshake and screen setup order. */
    val BMW_ID9 = HeadUnitProfile(
        id = "bmw_id9",
        label = "BMW ID9",
        model = "IDC23（ID9）",
        listing = HeadUnitListing(brandId = "bmw", brandName = "宝马 BMW", platformName = "IDC23",
            aliases = listOf("iDrive 9")),
        notes = "支持 IPv6 端点，主屏与 HID 就绪后激活会话。",
        validatesDeviceId = false,
        sendCarPlayAvailability = true,
        openEaSessions = false,
        sendTransportIdentifier = false,
        replyPowerUpdates = true,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        preferMdnsAirplay = true,
        requireAirplayActivation = true,
        advertiseOnCurrentWifi = false,
        requireFreshCtrlInvite = false,
        useScreenResourceLifecycle = true,
        id9ScreenBootstrap = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = "先在车机确认 Apple CarPlay 授权，等待车机发起连接。",
    )

    /**
     * 通用（0.27 基线 / cardeck 同款）：不认识的车型先用它。
     *
     * 内容 = 0.27 在宝马 MGU-55 上跑通的序列（`0x4300` + `0xEA00` + `0x4E0E`、
     * 发 iAP2 前断 HFP/A2DP、先给车机 8s 主动连入的机会），与
     * `shaonialife/cardeck`（0.1.28）的通用流程逐项对照后取**并集**：
     *
     * - 两边都发的三条消息 → 全开；
     * - 两边都在出站前断 HFP/A2DP（cardeck `Iap2BluetoothClient` 的「只配对、不连接」）→ `true`；
     * - 0.27 有「档案 A 主动结束会话」、cardeck 没有 → 不保留（本仓库 0.28 起的现场结论也是
     *   拆链会让车机收起 CarPlay 图标，cardeck 同样从不拆链）；
     * - 0.27 端口写死 7000、cardeck 走 mDNS 并退 7000 → 取 cardeck 的：mDNS 优先、兜底只留
     *   `7000`（0.27 写死 7000 时老车机只回 `455 Method Not Valid In This State`）；
     * - 0xAE00 → 0xAE01 两边历史版本都不回，通用按真 iPhone 行为补上（3 条原样重放）。
     *
     * 与 0.27 的差异：档案 A 不拆链、端点改为 mDNS 优先（兜底仍是 7000）、补上 `0xAE01`。
     * 要严格复刻 0.27：`abortWhenCarPlayWindowClosed = true`、`preferMdnsAirplay = false`、
     * `replyPowerUpdates = false`，代码不用动。
     */
    val GENERIC = HeadUnitProfile(
        id = "generic",
        label = "通用（0.27）",
        model = "任意车机 / 未知车型",
        listing = HeadUnitListing(category = HeadUnitCategory.GENERAL),
        notes = "适用于未单独适配的车型。优先通过 mDNS 发现端点，找不到时尝试 7000 端口。",
        verified = true,
        sendCarPlayAvailability = true,
        openEaSessions = true,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        dropProfilesBeforeIap2 = true,
        abortWhenCarPlayWindowClosed = false,
        preferMdnsAirplay = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = "如果找不到「连接新设备」，请在车机的「移动设备」或「手机互联」菜单里查找。",
    )

    /** WinPlay（Windows 上的 AirPlay 接收端，联调/盒子用）。 */
    val WINPLAY = HeadUnitProfile(
        id = "winplay",
        label = "WinPlay",
        model = "PC AirPlay 接收端",
        listing = HeadUnitListing(category = HeadUnitCategory.RECEIVER, aliases = listOf("Windows", "DiPlay")),
        notes = "控制端口优先采用 mDNS 公告，接收端校验手机真实蓝牙 MAC。",
        validatesDeviceId = true,
        sendCarPlayAvailability = false,
        openEaSessions = false,
        sendTransportIdentifier = false,
        replyPowerUpdates = true,
        preferMdnsAirplay = true,
        fallbackAirplayPorts = listOf(17000, 7000),
        dropProfilesBeforeIap2 = false,
        // 历史 WinPlay 联调的触摸兜底；优先使用 /info 的 widthPixels/heightPixels，非宝马规格。
        touchDisplay = "2732x794",
        pairingHint = "先在 WinPlay 点「开始接收」，再让手机连（它不监听时连不上）",
    )

    /**
     * 奥迪 MIB3 档案：有实车连接反馈，兼容 mDNS 和晚到的端点。
     * 6318 可能只给 Wi-Fi 凭据，端点由 mDNS 发现；9310 的 0x4301 可能晚到。
     * 0x4300 / 0x4E0E 只发送，不等待 ACK；EA 仅打开车机声明的协议。
     * 音频配置保护不等于断开 RFCOMM，控制链路需保留以接收后续通知。
     * MFi 长度、触摸尺寸及端点继续按协商结果自适应，不按品牌固定。
     */
    val AUDI_MIB3 = HeadUnitProfile(
        id = "audi_mib3",
        label = "Audi MIB3",
        model = "MMI 6318 / 9310 / 3315",
        listing = HeadUnitListing(brandId = "audi", brandName = "奥迪 Audi", platformName = "MIB3"),
        notes = "保留蓝牙控制链路，支持通过 mDNS 发现端点和处理晚到的 0x4301。",
        validatesDeviceId = false,
        sendCarPlayAvailability = true,
        openEaSessions = true,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        preferMdnsAirplay = true,
        fallbackAirplayPorts = listOf(7000, 7001, 7100, 17000),
        touchDisplay = null,
        pairingHint = "在 MMI 中选择 Apple CarPlay 并确认手机；接受蓝牙与 Wi-Fi 提示，等待车机完成邀请",
    )
    // MIB2 High Qualcomm with luka-dev or kamgurgul. Keep generic iAP2 and explicit endpoint priority.
    val AUDI_MHI2Q = GENERIC.copy(
        id = AUDI_MHI2Q_ID,
        label = "Audi MHI2Q",
        model = "S4 B9 / MIB2 High Qualcomm",
        listing = HeadUnitListing(brandId = "audi", brandName = AUDI_MIB3.listing.brandName,
            platformName = "MHI2Q", vehicleModels = listOf("S4 B9"), aliases = listOf("MIB2Q", "luka-dev", "kamgurgul")),
        notes = "适用于安装 luka-dev 或 kamgurgul 补丁的 MHI2Q，实车待验证。优先使用车机通告，未发现端口时依次尝试 5000、7000。",
        verified = false,
        fallbackAirplayPorts = listOf(5000, 7000),
        pairingHint = AUDI_MIB3.pairingHint,
    )

    // #345 uses the new 4300/4301 exchange. Keep MIB3's legacy AP discovery tied to its own id.
    val AUDI_HCP3 = AUDI_MIB3.copy(
        id = AUDI_HCP3_ID,
        label = "Audi HCP3",
        model = "A5L / HCP3 (E3 1.2)",
        listing = HeadUnitListing(brandId = "audi", brandName = AUDI_MIB3.listing.brandName,
            platformName = "HCP3", vehicleModels = listOf("A5L"), aliases = listOf("CARIAD", "hcp3_e3_1_2")),
        notes = "新款奥迪大联屏。由车机启动无线 CarPlay，不主动打开 EA 私有会话。",
        verified = false,
        openEaSessions = false,
    )

    /** VW4131/VW4211 baseline; confirmed connecting by community feedback on 2026-11-07. */
    val VOLKSWAGEN = HeadUnitProfile(
        id = "volkswagen_mib",
        label = "大众 Volkswagen",
        model = "VW4131 / VW4211（ID.7 / 帕萨特 2025）",
        listing = HeadUnitListing(brandId = "volkswagen", brandName = "大众 Volkswagen", platformName = "MIB",
            vehicleModels = listOf("ID.7", "帕萨特 2025"), aliases = listOf("Passat 2025")),
        notes = "选定目标车机后，保持蓝牙和车机 Wi-Fi，等待本轮 CarPlay 邀请。",
        verified = true,
        sendCarPlayAvailability = true,
        openEaSessions = false,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        abortWhenCarPlayWindowClosed = false,
        preferMdnsAirplay = true,
        requireAirplayActivation = true,
        advertiseOnCurrentWifi = true,
        requireFreshCtrlInvite = true,
        fallbackAirplayPorts = listOf(7000, 7001, 7100, 17000),
        pairingHint = "先完成系统蓝牙配对，在「目标车机」选定这台大众车机；首次请手动连接车机 Wi-Fi，并在车机确认 Apple CarPlay。",
    )

    /** Issue #122 observed the C5 X Marelli receiver using 0x5703, a ctrl invite, and TCP 7000. */
    val CITROEN = HeadUnitProfile(
        id = "citroen_generic",
        label = "雪铁龙 Citroën 通用",
        model = "无线 CarPlay",
        listing = HeadUnitListing(
            brandId = "citroen", brandName = "雪铁龙 Citroën", platformName = "My Citroën / Marelli",
            vehicleModels = listOf("凡尔赛 C5 X"), aliases = listOf("Citroen", "C5X", "CARLINE_1"),
        ),
        notes = "参考凡尔赛 C5 X 连接日志。保留蓝牙，等待车机激活；未提供控制端口时尝试 7000。",
        verified = false,
        sendCarPlayAvailability = true,
        sendTransportIdentifier = true,
        dropProfilesBeforeIap2 = false,
        requireAirplayActivation = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = "先完成手机蓝牙配对并在 HyperCar 启动连接，再从车机的 Apple CarPlay 或 Mirror Screen 中选择这台手机。",
    )

    val CITROEN_VISTEON = HeadUnitProfile(
        id = CITROEN_VISTEON_ID,
        label = "雪铁龙 Citroën Visteon",
        model = "Crony 1.2",
        listing = HeadUnitListing(
            brandId = "citroen", brandName = "雪铁龙 Citroën", platformName = "Visteon / Crony 1.2",
            aliases = listOf("Citroen", "CITROEN_CAR", "Visteon Electronics India"),
        ),
        notes = "适用于 Visteon Crony 1.2。由车机发起蓝牙连接，iAP2 v1 先认证再识别。",
        pairingHint = "完成蓝牙配对，在 HyperCar 启动连接后，从车机的 Apple CarPlay 菜单选择这台手机。",
    ).connectionPolicy()

    /** MB_D-PP reference policy replaces the unsuccessful MB_E-P-4 experiment; keep the saved ID. */
    val MERCEDES_MBUX = HeadUnitProfile(
        id = "mercedes_mbux",
        label = "奔驰 Mercedes-Benz",
        model = "MBUX（MB_D-PP / MB_E-P）",
        listing = HeadUnitListing(brandId = "mercedes", brandName = "奔驰 Mercedes-Benz", platformName = "MBUX"),
        notes = "保留蓝牙，画面和音频按车机声明协商，整轮会话只发送一次 RECORD。",
        validatesDeviceId = false,
        sendCarPlayAvailability = true,
        openEaSessions = false,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        abortWhenCarPlayWindowClosed = false,
        preferMdnsAirplay = true,
        requireAirplayActivation = true,
        advertiseOnCurrentWifi = false,
        requireFreshCtrlInvite = false,
        useScreenResourceLifecycle = true,
        mbuxScreenBootstrap = false,
        fallbackAirplayPorts = listOf(7000),
        touchDisplay = null,
        pairingHint = "在车机确认 Apple CarPlay，并按提示连接车机 Wi-Fi。",
    )

    /** Hangsheng starts AirPlay after a current iAP2 endpoint or a ctrl invitation. */
    val TOYOTA_WILDLANDER = GENERIC.copy(
        id = TOYOTA_WILDLANDER_ID,
        label = "丰田 Toyota",
        model = "威兰达（航盛）",
        notes = "适用于威兰达航盛 T1-5500。等待车机发送本轮 CarPlay 端点或邀请后连接。",
        verified = false,
        requireAirplayActivation = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = TOYOTA_WILDLANDER_PAIRING_HINT,
        listing = HeadUnitListing(brandId = "toyota", brandName = "丰田 Toyota", platformName = "航盛",
            vehicleModels = listOf("威兰达"), aliases = listOf("WILDLANDER", "Hangsheng")),
    )

    val LINCOLN = HeadUnitProfile(
        id = LINCOLN_ID,
        label = "林肯 Lincoln 通用",
        model = "无线 CarPlay",
        notes = "以延锋伟世通 SYNC4 为蓝本。保留蓝牙，等待车机发起 CarPlay。",
        verified = false,
        sendCarPlayAvailability = true,
        sendTransportIdentifier = true,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = false,
        requireAirplayActivation = true,
        fallbackAirplayPorts = listOf(7000),
        pairingHint = "在 HyperCar 启动连接，再在车机选择 Apple CarPlay 并确认手机的热点连接提示。",
        listing = HeadUnitListing(
            brandId = "lincoln", brandName = "林肯 Lincoln", platformName = "延锋伟世通 SYNC4",
            vehicleModels = listOf("航海家"), aliases = listOf("Nautilus", "Yanfeng Visteon", "SYNC 4"),
        ),
    )

    /**
     * 冒险家 SYNC+ 在 0x1D01 和 mDNS 自报 Lincoln Zephyr，握手仍使用 generic。
     * 保留 HFP，避免断开通话链路时连带拆掉 iAP2。每次 ACL 连接先等车机入站，
     * 没有建立会话才有限次主动拨号。其它林肯车型仍使用原被动档案。
     */
    val LINCOLN_ZEPHYR_INBOUND = GENERIC.copy(
        id = LINCOLN_ZEPHYR_INBOUND_ID,
        label = "林肯 Corsair",
        model = "SYNC+（德赛西威）无线 CarPlay · 加多宝苏曦适配",
        notes = "手机不持续拨号；蓝牙连上时自动只断媒体音频，保留通话链路（接打电话与方向盘按键走蓝牙原生链路，无需 Shizuku）；车机 8 秒内不连入就由手机敲一次门（最多 3 次）。",
        verified = false,
        allowOutboundIap2 = false,
        dialOnCarBluetoothLink = true,
        keepCallAudioProfile = true,
        pairingHint = "在 HyperCar 启动连接并保持等待；车机蓝牙连上后手机先等 8 秒，仍不连入就敲一次门；万一没连上，请在车机上点一次 Apple CarPlay。",
        listing = HeadUnitListing(
            brandId = "lincoln", brandName = "林肯 Lincoln", platformName = "SYNC+（德赛西威）",
            vehicleModels = listOf("Corsair"),
            aliases = listOf("SYNC+", "Lincoln Corsair", "Lincoln Zephyr", "冒险家", "Desay SV"),
        ),
    )

    val HONDA_HFT1 = GENERIC.copy(
        id = HONDA_HFT1_ID,
        label = "本田通用",
        model = "无线 CarPlay",
        notes = "以阿尔派 HFT1（8A250-30A）为蓝本。",
        verified = false,
        listing = HeadUnitListing(brandId = "honda", brandName = "本田 Honda",
            aliases = listOf("HFT1", "Alpine", "8A250-30A", "阿尔派")),
    )

    /** Issue #401 experimental profile for Hyundai Mobis ccNC (IONIQ 5 N). */
    val HYUNDAI_CCNC = HeadUnitProfile(
        id = HYUNDAI_CCNC_ID,
        label = "现代 Hyundai ccNC",
        model = "IONIQ 5 N / ccNC",
        notes = "以 IONIQ 5 N（Mobis ccNC）为蓝本的实验档案。保留 HFP/A2DP、由手机主动发起 iAP2，并在会话 SETUP 前执行 MFi SAP（/auth-setup）。",
        verified = false,
        validatesDeviceId = false,
        sendCarPlayAvailability = true,
        openEaSessions = false,
        sendTransportIdentifier = true,
        replyPowerUpdates = true,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        abortWhenCarPlayWindowClosed = false,
        preferMdnsAirplay = true,
        requireAirplayActivation = true,
        advertiseOnCurrentWifi = false,
        requireFreshCtrlInvite = false,
        useScreenResourceLifecycle = true,
        fallbackAirplayPorts = listOf(7000),
        touchDisplay = null,
        pairingHint = "先完成系统蓝牙配对并在「目标车机」选定该车机，再在 HyperCar 启动连接；首次请在车机添加设备界面确认配对。",
        listing = HeadUnitListing(
            brandId = "hyundai", brandName = "现代 Hyundai", platformName = "ccNC",
            vehicleModels = listOf("IONIQ 5 N"), aliases = listOf("Ioniq5 N", "Mobis", "Hyundai Mobis", "NE1KNAS"),
        ),
    )

    val GM_CADILLAC = GENERIC.copy(
        id = GM_CADILLAC_ID,
        label = "凯迪拉克 Cadillac 通用",
        model = "无线 CarPlay",
        notes = "以 2024 款凯迪拉克 CT4（GM / Cinemo）为蓝本。保留 HFP/A2DP，由手机主动建立 iAP2。",
        verified = false,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        requireAirplayActivation = true,
        touchDisplay = "1280x720",
        pairingHint = "在 HyperCar 启动连接，再在凯迪拉克车机的移动设备菜单中选择连接新设备。",
        listing = HeadUnitListing(
            brandId = "cadillac", brandName = "凯迪拉克 Cadillac", platformName = "GM / Cinemo",
            vehicleModels = listOf("CT4"), aliases = listOf("myCadillac", "E2LB"),
        ),
    )

    val CHERY_H3 = GENERIC.copy(
        id = CHERY_H3_ID,
        label = "奇瑞 Cloudrive H3",
        model = "Cloudrive H3",
        listing = HeadUnitListing(brandId = "chery", brandName = "奇瑞 Chery", platformName = "Cloudrive H3",
            aliases = listOf("瑞萨 H3", "Renesas H3", "Cloudrive")),
        notes = "仅等待车机蓝牙入站，保留蓝牙通话和音乐。认证并入网后优先等待车机邀请。",
        pairingHint = "请在车机端添加新设备，选择 Apple CarPlay，并保持手机蓝牙和 Wi-Fi 开启。",
        verified = false,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = false,
        requireAirplayActivation = true,
    )

    val LANTONDA_T113 = GENERIC.copy(
        id = LANTONDA_T113_ID,
        label = "联安通达 T113",
        model = "NFCK 系列",
        notes = "后装 Linux 主机首选。通过蓝牙获取热点凭据后等待车机邀请。支持 ColorOS Car+ 画面源。",
        verified = true,
        sendCarPlayAvailability = true,
        openEaSessions = false,
        sendTransportIdentifier = false,
        dropProfilesBeforeIap2 = false,
        allowOutboundIap2 = true,
        requireAirplayActivation = true,
        fallbackAirplayPorts = listOf(7000),
        touchDisplay = "1280x720",
        pairingHint = "先在系统蓝牙中配对车机，再选择对应的目标设备。使用 ColorOS 手机时可选 Car+ 画面源。断开后点「连接」重新获取热点凭据。",
        listing = HeadUnitListing(
            brandId = "lantonda", brandName = "联安通达 Lantonda", platformName = "T113 · 后装 Linux 主机首选",
            aliases = listOf("LATDSRM", "T113_CP", "NFCK", "T113i_DA", "联安通达", "T113 / NFCK"),
        ),
    )

    /** 内置档案（出厂就有的，断网也一定在）。宝马排第一：它是默认档案。 */
    val builtin: List<HeadUnitProfile> =
        listOf(BMW_ID85, BMW_ID6, BMW_ID9, GENERIC, WIRELESS_BOX, ZHIDUOJING_AIBOX, MOTORCYCLE, WINPLAY, AUDI_MHI2Q, AUDI_MIB3, AUDI_HCP3, VOLKSWAGEN,
            CITROEN, CITROEN_VISTEON, MERCEDES_MBUX, TOYOTA_WILDLANDER, LINCOLN, LINCOLN_ZEPHYR_INBOUND, HONDA_HFT1,
            HYUNDAI_CCNC, GM_CADILLAC, CHERY_H3, LANTONDA_T113)

    /**
     * 全部可用档案 = 内置 + 远程（GitHub 下发的 `profiles/headunits.json`）。
     *
     * 远程同 id 会**覆盖**内置（修内置的错不用发版），远程独有的追加在后面。
     * 没拉过/拉失败就是纯 [builtin]，行为与以前完全一致。
     */
    val all: List<HeadUnitProfile>
        get() = catalog().profiles

    internal fun catalog(): RemoteProfiles.Catalog = RemoteProfiles.mergeCatalog(builtin, RemoteProfiles.cached())

    internal fun selection(): RemoteProfiles.Selection =
        catalog().select(SettingsStore.headUnitProfileId.ifBlank { BMW_ID85.id })

    /** 按 id 取档案；未知/空值回落到宝马（默认车型）。 */
    fun byId(id: String?): HeadUnitProfile =
        all.firstOrNull { it.id == id } ?: BMW_ID85

    /** 当前设置里选中的档案。 */
    fun current(): HeadUnitProfile = byId(SettingsStore.headUnitProfileId)
}

