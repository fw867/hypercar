package io.github.hypercar.iap2

import io.github.hypercar.net.RawWpaKey
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * 无线 CarPlay 会话中「发送端（iPhone 角色）」视角的消息目录 + 参数编解码。
 *
 * 完整无线时序（对照 xcertplay Iap2WirelessControlClient 与 carplay-wifi-extractor
 * README 的抓包流程；本项目实测补充见 docs 与类注释）：
 *
 *  1. 蓝牙 RFCOMM 建链（两台设备需先完成系统级蓝牙配对）
 *  2. 链路层握手：marker FF55 → 双方 SYN/SYN|ACK（本项目手机为发起方）
 *  3. 手机 → 配件: StartIdentification(0x1D00)
 *     配件 → 手机: IdentificationInformation(0x1D01)   // 车机身份 + 能力清单
 *     手机 → 配件: IdentificationAccepted(0x1D02)
 *  4. MFi 认证（0xAA00 段，配件证明自己；手机侧可跳过校验）
 *  5. 手机 → 配件: 设备状态问候 0x4E0C/0x4E0A/0x4E0B/0x4E09（**必须紧跟 0xAA05**，
 *     BMW iD8.5/MGU-86 实测：发晚了车机 5.4s 拆链，见 §9j）
 *  6. EA 会话 0xEA00（param0=u8 协议号、param1=u16 会话号）
 *  7. 手机 → 配件: RequestAccessoryWiFiConfiguration(0x5702)
 *     配件 → 手机: AccessoryWiFiConfiguration(0x5703)   // 明文 TLV：SSID/密码/信道
 *  8. 手机 → 配件: CarPlayAvailability(0x4300) → 配件回 CarPlayStartSession(0x4301)
 *  9. AirPlay 主会话 —— 由上层（Rust 核心层）接管，iAP2 只负责产出端点
 */
object Iap2MessageIds {
    // Bluetooth OOB pairing is observed only. No exchange is initiated or answered.
    const val START_OOB_BT_PAIRING = 0x00B0 // phone -> accessory
    const val OOB_BT_PAIRING_ACCESSORY_INFORMATION = 0x00B1 // accessory -> phone
    const val OOB_BT_PAIRING_LINK_KEY_INFORMATION = 0x00B2 // phone -> accessory
    const val OOB_BT_PAIRING_COMPLETION_INFORMATION = 0x00B3 // accessory -> phone
    const val STOP_OOB_BT_PAIRING = 0x00B4 // phone -> accessory

    fun isOob(messageId: Int) = messageId in START_OOB_BT_PAIRING..STOP_OOB_BT_PAIRING

    // ---- 识别（Identification）----
    const val START_IDENTIFICATION = 0x1D00 // 手机 → 配件
    const val IDENTIFICATION_INFORMATION = 0x1D01 // 配件 → 手机
    const val IDENTIFICATION_ACCEPTED = 0x1D02 // 手机 → 配件
    const val IDENTIFICATION_REJECTED = 0x1D03 // 配件 → 手机

    // ---- 无线 CarPlay ----
    const val CARPLAY_AVAILABILITY = 0x4300 // 手机 → 配件：询问能否开始
    const val CARPLAY_START_SESSION = 0x4301 // 配件 → 手机：无线参数 + AirPlay 端点
    const val WIRELESS_CARPLAY_UPDATE = 0x4E0D // 手机 → 配件：无线可用性通知
    const val DEVICE_TRANSPORT_IDENTIFIER = 0x4E0E // 手机 → 配件：蓝牙/USB 标识通知

    // ---- 设备状态问候（真 iPhone 在 0xAA05 之后突发的一批消息）----
    const val DEVICE_INFORMATION_UPDATE = 0x4E09 // 手机 → 配件：设备名
    const val START_BLUETOOTH_CONNECTION_UPDATES = 0x4E03
    const val BLUETOOTH_CONNECTION_UPDATE = 0x4E04
    const val STOP_BLUETOOTH_CONNECTION_UPDATES = 0x4E05
    const val DEVICE_LANGUAGE_UPDATE = 0x4E0A // 手机 → 配件：语言
    const val DEVICE_TIME_UPDATE = 0x4E0B // 手机 → 配件：时间（u64 epoch + s16 tz + u8 dst）
    const val DEVICE_UUID_UPDATE = 0x4E0C // 手机 → 配件：关联同一设备的多条 iAP2 传输

    // ---- WiFi 配置交换 ----
    const val REQUEST_ACCESSORY_WIFI_CONFIGURATION = 0x5702 // 手机 → 配件
    const val ACCESSORY_WIFI_CONFIGURATION = 0x5703 // 配件 → 手机

    // ---- HID（接收端发 0x6800，触摸/HID 数据由 Rust 侧经 AirPlay 事件通道回传，
    //      iAP2 层不实现 0x68xx 出向，仅识别入向）----
    const val START_HID = 0x6800 // 配件 → 手机
    const val DEVICE_HID_REPORT = 0x6801 // 手机 → 配件：描述符定义的输出报告，不是 StartHID 通用 ACK
    const val ACCESSORY_HID_REPORT = 0x6802 // 配件 → 手机（触摸/旋钮事件）
    const val STOP_HID = 0x6803

    // ---- MFi 认证（单向：手机验证配件；发送端可跳过校验、自报成功）----
    const val MFI_REQUEST_CERTIFICATE = 0xAA00 // 手机 → 配件
    const val MFI_CERTIFICATE = 0xAA01 // 配件 → 手机（参数0=证书）
    const val MFI_REQUEST_CHALLENGE = 0xAA02 // 手机 → 配件（参数0=挑战 N 字节）
    const val MFI_RESPONSE = 0xAA03 // 配件 → 手机（参数0=签名）
    const val MFI_AUTHENTICATION_FAILED = 0xAA04 // 手机 → 配件（或配件拒绝挑战）
    const val MFI_AUTHENTICATION_SUCCEEDED = 0xAA05 // 手机 → 配件（自报结果）
    const val ACCESSORY_AUTHENTICATION_SERIAL_NUMBER = 0xAA06 // 配件 → 手机，认证序列号通知

    // ---- 配件订阅请求（认证后按通道回复，Stop 撤销未发应答）----
    const val START_NOW_PLAYING_UPDATES = 0x5000
    const val NOW_PLAYING_UPDATE = 0x5001
    const val STOP_NOW_PLAYING_UPDATES = 0x5002
    const val START_ROUTE_GUIDANCE_UPDATES = 0x5200
    const val START_VEHICLE_STATUS_UPDATES = 0xA100
    const val VEHICLE_STATUS_UPDATE = 0xA101
    const val STOP_VEHICLE_STATUS_UPDATES = 0xA102
    const val START_POWER_UPDATES = 0xAE00

    /** 0xAE01 电源状态上报（车机发 0xAE00 后手机回）。 */
    const val POWER_UPDATE = 0xAE01
    const val START_COMMUNICATIONS_UPDATES = 0x4157
    const val COMMUNICATIONS_UPDATE = 0x4158
    const val STOP_COMMUNICATIONS_UPDATES = 0x4159
    const val START_CALL_STATE_UPDATES = 0x4154
    const val CALL_STATE_UPDATE = 0x4155
    const val STOP_CALL_STATE_UPDATES = 0x4156

    const val START_LOCATION_INFORMATION = 0xFFFA
    const val LOCATION_INFORMATION = 0xFFFB
    const val STOP_LOCATION_INFORMATION = 0xFFFC

    // ---- ExternalAccessory 会话 ----
    const val EA_OPEN_SESSION = 0xEA00 // 手机 → 配件
    const val EA_CLOSE_SESSION = 0xEA01 // 手机 → 配件
    const val EA_SESSION_STATUS = 0xEA03 // 配件 → 手机

    // Unsolicited control messages should never trigger a pairing or credential dump.
    internal fun sensitiveBody(id: Int): Boolean =
        isOob(id) || id == IDENTIFICATION_INFORMATION ||
            id in MFI_REQUEST_CERTIFICATE..ACCESSORY_AUTHENTICATION_SERIAL_NUMBER ||
            id == CARPLAY_START_SESSION || id == ACCESSORY_WIFI_CONFIGURATION ||
            id in 0x4154..0x4156 || id in 0xfffa..0xfffc

    fun nameOf(messageId: Int): String =
        when (messageId) {
            START_OOB_BT_PAIRING -> "StartOOBBTPairing"
            OOB_BT_PAIRING_ACCESSORY_INFORMATION -> "OOBBTPairingAccessoryInformation"
            OOB_BT_PAIRING_LINK_KEY_INFORMATION -> "OOBBTPairingLinkKeyInformation"
            OOB_BT_PAIRING_COMPLETION_INFORMATION -> "OOBBTPairingCompletionInformation"
            STOP_OOB_BT_PAIRING -> "StopOOBBTPairing"
            0x4c00 -> "StartMediaLibraryInformation"
            0x4c01 -> "MediaLibraryInformation"
            0x4c02 -> "StopMediaLibraryInformation"
            0x4c03 -> "StartMediaLibraryUpdates"
            0x4c04 -> "MediaLibraryUpdate"
            0x4c05 -> "StopMediaLibraryUpdates"
            START_IDENTIFICATION -> "StartIdentification"
            IDENTIFICATION_INFORMATION -> "IdentificationInformation"
            IDENTIFICATION_ACCEPTED -> "IdentificationAccepted"
            IDENTIFICATION_REJECTED -> "IdentificationRejected"
            CARPLAY_AVAILABILITY -> "CarPlayAvailability"
            CARPLAY_START_SESSION -> "CarPlayStartSession"
            WIRELESS_CARPLAY_UPDATE -> "WirelessCarPlayUpdate"
            DEVICE_TRANSPORT_IDENTIFIER -> "DeviceTransportIdentifier"
            DEVICE_INFORMATION_UPDATE -> "DeviceInformationUpdate"
            DEVICE_LANGUAGE_UPDATE -> "DeviceLanguageUpdate"
            DEVICE_TIME_UPDATE -> "DeviceTimeUpdate"
            DEVICE_UUID_UPDATE -> "DeviceUUIDUpdate"
            REQUEST_ACCESSORY_WIFI_CONFIGURATION -> "RequestAccessoryWiFiConfiguration"
            ACCESSORY_WIFI_CONFIGURATION -> "AccessoryWiFiConfiguration"
            START_HID -> "StartHID"
            DEVICE_HID_REPORT -> "DeviceHIDReport"
            ACCESSORY_HID_REPORT -> "AccessoryHIDReport"
            STOP_HID -> "StopHID"
            MFI_REQUEST_CERTIFICATE -> "MFiRequestCertificate"
            MFI_CERTIFICATE -> "MFiCertificate"
            MFI_REQUEST_CHALLENGE -> "MFiRequestChallenge"
            MFI_RESPONSE -> "MFiResponse"
            MFI_AUTHENTICATION_FAILED -> "MFiAuthenticationFailed"
            MFI_AUTHENTICATION_SUCCEEDED -> "MFiAuthenticationSucceeded"
            ACCESSORY_AUTHENTICATION_SERIAL_NUMBER -> "AccessoryAuthenticationSerialNumber"
            EA_OPEN_SESSION -> "StartEASession"
            EA_CLOSE_SESSION -> "StopEASession"
            EA_SESSION_STATUS -> "EASessionStatus"
            START_NOW_PLAYING_UPDATES -> "StartNowPlayingUpdates"
            NOW_PLAYING_UPDATE -> "NowPlayingUpdate"
            STOP_NOW_PLAYING_UPDATES -> "StopNowPlayingUpdates"
            START_ROUTE_GUIDANCE_UPDATES -> "StartRouteGuidanceUpdates"
            START_VEHICLE_STATUS_UPDATES -> "StartVehicleStatusUpdates"
            VEHICLE_STATUS_UPDATE -> "VehicleStatusUpdate"
            STOP_VEHICLE_STATUS_UPDATES -> "StopVehicleStatusUpdates"
            START_POWER_UPDATES -> "StartPowerUpdates"
            START_COMMUNICATIONS_UPDATES -> "StartCommunicationsUpdates"
            COMMUNICATIONS_UPDATE -> "CommunicationsUpdate"
            STOP_COMMUNICATIONS_UPDATES -> "StopCommunicationsUpdates"
            START_CALL_STATE_UPDATES -> "StartCallStateUpdates"
            CALL_STATE_UPDATE -> "CallStateUpdate"
            STOP_CALL_STATE_UPDATES -> "StopCallStateUpdates"
            START_LOCATION_INFORMATION -> "StartLocationInformation"
            LOCATION_INFORMATION -> "LocationInformation"
            STOP_LOCATION_INFORMATION -> "StopLocationInformation"
            else -> "0x%04X".format(messageId)
        }
}

/**
 * 0x1D01 / 0x5703 / 0x4301 / 0xEA00 的参数解析与构建 —— 全部为**纯函数**（object
 * 内独立可调用，便于补单测）。0x1D01 参数布局照 §5（字段 id → 含义）：
 *
 *  0=name, 1=modelIdentifier, 2=manufacturer, 3=serialNumber, 4=firmwareVersion,
 *  5=hardwareVersion, 6=发出的消息ID列表(u16[]), 7=接收的消息ID列表(u16[]),
 *  8=电源类型, 9=最大电流(mA), 10=EA协议组, 12=语言, 13=语言列表,
 *  16=USB传输组件(有线), 17=蓝牙传输组件(无线), 18=HID组件, 24=无线CarPlay组件(含SSID)。
 */
object Iap2Messages {
    // ---- 0x1D01 身份参数 id ----
    const val IDENT_NAME = 0
    const val IDENT_MODEL = 1
    internal const val ID9_U12_MODEL = "IDC23-U12-BMW-26-11"
    const val IDENT_MANUFACTURER = 2
    const val IDENT_SERIAL = 3
    const val IDENT_FIRMWARE = 4
    const val IDENT_HARDWARE = 5
    const val IDENT_SEND_IDS = 6 // 车机声明「它可发送」的 u16 清单
    const val IDENT_RECEIVE_IDS = 7 // 车机声明「它可接收」的 u16 清单
    const val IDENT_EA_GROUP_FIRST = 10 // EA 协议组起始 id（10/11/12 均可能）
    const val IDENT_EA_GROUP_LAST = 12
    private const val IDENT_BLUETOOTH_COMPONENT = 17

    /** 无线 CarPlay 传输组件（BMW 档案 B 才有；值里含热点 SSID 类信息）。 */
    const val IDENT_WIRELESS_CARPLAY_COMPONENT = 24

    // ---- 0x5703 WiFi 配置参数 id ----
    const val WIFI_SSID = 1
    const val WIFI_PASSPHRASE = 2
    const val WIFI_SECURITY_TYPE = 3
    const val WIFI_CHANNEL = 4

    // ---- 0x4301 CarPlayStartSession 参数 id ----
    const val START_SESSION_WIRELESS_GROUP = 1
    const val START_SESSION_AIRPLAY_PORT = 2
    const val START_SESSION_DEVICE_IDENTIFIER = 3
    const val START_SESSION_PUBLIC_KEY = 4
    const val START_SESSION_SOURCE_VERSION = 5

    /** 0x1D01 解析结果：身份 + 能力清单 + EA 协议。 */
    data class Identification(
        val name: String?,
        val model: String?,
        val manufacturer: String?,
        /** 车机声明「它会发送」的消息 ID；null = 未提供清单（未知，按保守策略等待）。 */
        val sendIds: Set<Int>?,
        /** 车机声明「它可接收」的消息 ID；null = 未提供清单。 */
        val receiveIds: Set<Int>?,
        /** ExternalAccessory 协议（(协议号, 协议名)）。 */
        val eaProtocols: List<EaProtocol>,
        /**
         * 是否声明了 **WirelessCarPlayTransportComponent（参数 id=0x18=24）**。
         *
         * 这是「车机当前愿意做无线 CarPlay」的组件级证据：BMW iD8.5 的档案 B 才带它
         * （component 名形如 `BMW 31726 Wifi`），档案 A 里没有（cardeck 2026-10-21
         * 两份 0x1D01 原始体对照定谳）。A/B 判定用它做第三判据。
         */
        val hasWirelessCarPlayComponent: Boolean,
        val hidComponents: List<HidComponent> = emptyList(),
        /** Null means the vehicle-status declaration was malformed. */
        val vehicleStatusFields: Set<Int>? = emptySet(),
        val acceptsRouteGuidance: Boolean? = null,
        val locationNmeaTypes: Set<Int> = emptySet(),
        val guidanceTextLimits: Map<Int, GuidanceTextLimits> = emptyMap(),
        internal val vehicleStatusStopSupported: Boolean? = null,
        internal val completeIdentification: Boolean = true,
        internal val declaredReceiveIds: Set<Int>? = receiveIds,
        internal val validMessageLists: Boolean = true,
        internal val id9U12: Boolean = false,
        internal val consistentIdentityFields: Boolean = true,
        internal val bluetoothComponents: Map<Int, String> = emptyMap(),
        // Preserve an explicitly empty list for diagnostics without changing the legacy handshake.
        internal val declaredSendIds: Set<Int>? = sendIds,
    ) {
        /** 车机是否声明会发某消息；null = 未提供清单（未知）。 */
        fun declaresSend(messageId: Int): Boolean? = sendIds?.contains(messageId)

        /** 车机是否声明能收某消息；null = 未提供清单（未知）。 */
        fun declaresReceive(messageId: Int): Boolean? = receiveIds?.contains(messageId)

        val requestsTransportIdentifier: Boolean
            get() = validMessageLists && declaresReceive(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER) == true
    }

    data class GuidanceTextLimits(
        val currentRoad: Int?, val nextRoad: Int?, val instruction: Int?,
        val maneuverCapacity: Int? = null, val laneGuidanceCapacity: Int? = null,
    )

    data class HidComponent(val identifier: Int, val function: Int)

    data class EaProtocol(
        val protocolId: Int,
        val name: String,
    )

    /** 0x5703 解析结果（明文热点凭据）。 */
    data class WifiConfiguration(
        val ssid: String,
        val passphrase: String,
        val channel: Int,
        val securityType: Int,
        val securityTypeDeclared: Boolean = true,
        val bssid: String? = null,
    ) {
        internal fun matchesCredentials(next: WifiConfiguration): Boolean =
            io.github.hypercar.net.CarWifiRequestIdentity(ssid, passphrase, securityType)
                .matchesRequest(next.ssid, next.passphrase, next.securityType)
    }

    data class PartialWirelessAp(
        val ssid: String?,
        val passphrase: String?,
        val bssid: String?,
        val channel: Int?,
        val securityType: Int?,
    ) {
        internal fun agreesWith(current: WifiConfiguration): Boolean =
            (ssid == null || ssid == current.ssid) &&
                (passphrase == null || RawWpaKey.same(passphrase, current.passphrase)) &&
                (bssid == null || bssid == current.bssid) &&
                (channel == null || channel == current.channel ||
                    current.channel == 0 && (ssid != null || bssid != null)) &&
                (securityType == null || current.matchesCredentials(current.copy(securityType = securityType)))
    }

    /** 0x4301 解析结果（AirPlay 端点 + 可选的自带 AP 信息）。 */
    data class StartSession(
        val airPlayPort: Int,
        val deviceIdentifier: String?,
        val publicKeyHex: String?,
        val sourceVersion: String?,
        val ipAddresses: List<String>,
        /** 无线组内解析出的 AP（新协议车机的唯一凭据来源；旧协议为 null，用 0x5703）。 */
        val wirelessAp: WifiConfiguration?,
        val sdkVersion: String? = null,
        val mutualAuth: Boolean? = null,
        val airplayRouteBinding: AirplayRouteBinding? = if (wirelessAp == null) AirplayRouteBinding() else null,
        val replayedWifiConfiguration: WifiConfiguration? = null,
        val partialWirelessAp: PartialWirelessAp? = null,
    )

    /**
     * 纯函数解析 0x1D01。
     *
     * **同一个参数 id 允许重复出现**：EA 协议组就是「一条协议一个 id=10 参数」。
     * BMW MGU-55 实测声明了 7 条 EA 协议（de.bmw.a4a.pairing/data/tc/ar/metadata/
     * mainline/bt，全部 id=10）。旧实现 `associateBy { it.id }` 把它们压成一条（只剩
     * 最后一个 de.bmw.a4a.bt），于是 0xEA00 只给最后那条协议开过会话——
     * de.bmw.a4a.pairing 这种「配对通道」根本没打开过（2026-10-24 实车日志定谳）。
     */
    fun parseIdentification(body: ByteArray): Identification {
        val params = Iap2Csm.parseParams(body)
        // 标量字段取首个出现值；重复 id 只对 EA 组有语义，不能整体 associateBy
        val firstById = params.groupBy { it.id }.mapValues { it.value.first() }
        val sendIds = firstById[IDENT_SEND_IDS]?.asU16List()?.takeIf { it.isNotEmpty() }?.toSet()
        val receiveIds = firstById[IDENT_RECEIVE_IDS]?.asU16List()?.takeIf { it.isNotEmpty() }?.toSet()
        // Service subscriptions distinguish a missing declaration from an explicitly empty one.
        val whole = params.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } == body.size
        fun declaredIds(id: Int) = params.singleOrNull { it.id == id }
            ?.takeIf { whole && it.value.size % 2 == 0 }?.asU16List()?.toSet()
        val sendDeclaration = declaredIds(IDENT_SEND_IDS)
        val receiveDeclaration = declaredIds(IDENT_RECEIVE_IDS)
        // Preserve the legacy handshake lists. Services consume only complete receive declarations.
        val declaredReceiveIds = when {
            !whole || (IDENT_RECEIVE_IDS in firstById && receiveDeclaration == null) -> emptySet()
            else -> receiveDeclaration
        }
        val routeGuidance = declaredReceiveIds?.contains(0x5201)
        val locationTypes = if (sendDeclaration?.contains(Iap2MessageIds.LOCATION_INFORMATION) == true &&
            receiveDeclaration?.containsAll(listOf(Iap2MessageIds.START_LOCATION_INFORMATION, Iap2MessageIds.STOP_LOCATION_INFORMATION)) == true) {
            params.singleOrNull { it.id == 22 }?.let { locationNmeaTypes(it.value) }.orEmpty()
        } else emptySet()
        val validMessageLists = whole &&
            (sendDeclaration != null || IDENT_SEND_IDS !in firstById) &&
            (receiveDeclaration != null || IDENT_RECEIVE_IDS !in firstById)
        val ea = ArrayList<EaProtocol>()
        // 按出现顺序（车机给的顺序就是它的优先级），不要再按 id 排序/去重
        for (param in params) {
            if (param.id !in IDENT_EA_GROUP_FIRST..IDENT_EA_GROUP_LAST) continue
            val sub = Iap2Csm.parseParams(param.value).groupBy { it.id }.mapValues { it.value.first() }
            val protocolId = sub[0]?.asU8() ?: continue
            val name = sub[1]?.asStringOrEmpty() ?: "?"
            ea += EaProtocol(protocolId, name)
        }
        return Identification(
            name = firstById[IDENT_NAME]?.asStringOrNull(),
            model = firstById[IDENT_MODEL]?.asStringOrNull(),
            manufacturer = firstById[IDENT_MANUFACTURER]?.asStringOrNull(),
            sendIds = sendIds,
            receiveIds = receiveIds,
            acceptsRouteGuidance = routeGuidance,
            declaredSendIds = sendDeclaration,
            declaredReceiveIds = declaredReceiveIds,
            locationNmeaTypes = locationTypes,
            guidanceTextLimits = if (whole) guidanceTextLimits(params) else emptyMap(),
            eaProtocols = ea,
            hasWirelessCarPlayComponent = firstById[IDENT_WIRELESS_CARPLAY_COMPONENT] != null,
            hidComponents = params.filter { it.id == 0x12 }.take(32).mapNotNull { component ->
                val fields = Iap2Csm.parseParams(component.value)
                if (fields.sumOf { it.value.size + 4 } != component.value.size) return@mapNotNull null
                val id = fields.singleOrNull { it.id == 0 }?.takeIf { it.value.size == 2 }?.asU16List()?.singleOrNull() ?: return@mapNotNull null
                val function = fields.singleOrNull { it.id == 2 }?.takeIf { it.value.size == 1 }?.asU8() ?: return@mapNotNull null
                HidComponent(id, function)
            }.groupBy { it.identifier }.values.filter { it.size == 1 }.map { it.single() },
            vehicleStatusFields = if (validMessageLists) vehicleStatusFields(params) else null,
            vehicleStatusStopSupported = receiveDeclaration?.contains(Iap2MessageIds.STOP_VEHICLE_STATUS_UPDATES),
            completeIdentification = whole,
            validMessageLists = validMessageLists,
            id9U12 = validMessageLists && params.singleOrNull { it.id == IDENT_MODEL }?.value
                ?.contentEquals((ID9_U12_MODEL + '\u0000').encodeToByteArray()) == true,
            bluetoothComponents = if (validMessageLists) bluetoothComponents(params) else emptyMap(),
            consistentIdentityFields = (IDENT_NAME..IDENT_MANUFACTURER).all { id ->
                val values = params.filter { it.id == id }.map { it.asStringOrNull()?.trim()?.lowercase(java.util.Locale.ROOT) }
                values.all { !it.isNullOrBlank() } && values.distinct().size <= 1
            },
        )
    }

    private fun bluetoothComponents(params: List<Iap2Csm.Param>): Map<Int, String> {
        val components = params.filter { it.id == IDENT_BLUETOOTH_COMPONENT }
        if (components.size > 32) return emptyMap()
        // MGU22 Identify_Bluetooth_Transport (0x15d5ec..0x15d67c): u16 field 0, MAC blob field 3.
        val addresses = mutableMapOf<Int, String>()
        for (component in components) {
            val fields = Iap2Csm.parseParams(component.value)
            if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != component.value.size) return emptyMap()
            val id = fields.singleOrNull { it.id == 0 }?.asU16List()?.singleOrNull() ?: return emptyMap()
            val mac = fields.singleOrNull { it.id == 3 }?.value?.takeIf {
                it.size == 6 && it[0].toInt() and 1 == 0 && it.any { octet -> octet != 0.toByte() }
            } ?: return emptyMap()
            if (addresses.put(id, mac.joinToString(":") { "%02X".format(it) }) != null) return emptyMap()
        }
        return addresses
    }

    private fun vehicleStatusFields(params: List<Iap2Csm.Param>): Set<Int>? {
        val components = params.filter { it.id == 21 }
        if (components.isEmpty()) return emptySet()
        val component = components.singleOrNull() ?: return null
        val fields = Iap2Csm.parseParams(component.value)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != component.value.size) return null
        val selectors = fields.filter { it.id in VEHICLE_STATUS_SELECTORS }
        val ids = selectors.map { it.id }.toSet()
        if (ids.size != selectors.size || selectors.any { it.value.isNotEmpty() }) return null
        return ids
    }

    private fun guidanceTextLimits(params: List<Iap2Csm.Param>): Map<Int, GuidanceTextLimits> =
        params.asSequence().filter { it.id == 30 }.mapNotNull { component ->
            val fields = Iap2Csm.parseParams(component.value)
            if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != component.value.size) return@mapNotNull null
            val id = fields.singleOrNull { it.id == 0 }?.takeIf { it.value.size == 2 }
                ?.asU16List()?.singleOrNull() ?: return@mapNotNull null
            fun limit(field: Int) = fields.singleOrNull { it.id == field }?.takeIf { it.value.size == 2 }
                ?.asU16List()?.singleOrNull()
            id to GuidanceTextLimits(limit(2), limit(4), limit(5), limit(6), limit(8))
        }.groupBy({ it.first }, { it.second }).mapNotNull { (id, limits) ->
            limits.singleOrNull()?.let { id to it }
        }.toMap()

    private fun locationNmeaTypes(body: ByteArray): Set<Int> {
        val fields = Iap2Csm.parseParams(body)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return emptySet()
        if (fields.singleOrNull { it.id == 0 }?.value?.size != 2) return emptySet()
        val name = fields.singleOrNull { it.id == 1 } ?: return emptySet()
        if (name.value.lastOrNull() != 0.toByte() || name.asStringOrNull().isNullOrBlank()) return emptySet()
        // Component flags 17/18/20 select GGA, RMC and PASCD respectively.
        return listOf(17, 18, 20).mapNotNull { id ->
            (id - 16).takeIf { fields.singleOrNull { it.id == id }?.value?.isEmpty() == true }
        }.toSet()
    }

    /** 纯函数解析 0x5703：SSID/密码/安全类型/信道（地址类字段一律 rstrip 全部尾部 NUL）。 */
    fun parseWifiConfiguration(body: ByteArray): WifiConfiguration? {
        val fields = Iap2Csm.parseParams(body)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return null
        val params = fields.filter { it.id in 0..WIFI_CHANNEL }.groupBy { it.id }
        // Identical copies are harmless, but singleton fields must never be combined across conflicting values.
        fun text(field: Iap2Csm.Param): String? = runCatching {
            field.value.decodeToString(throwOnInvalidSequence = true).trimEnd('\u0000')
        }.getOrNull()?.takeUnless { '\u0000' in it }
        fun uniqueText(id: Int): String? {
            val values = params[id]?.map {
                val value = text(it) ?: return null
                if (id == WIFI_PASSPHRASE) RawWpaKey.canonical(value) else value
            }?.distinct() ?: return null
            return values.singleOrNull()
        }
        fun uniqueByte(id: Int, default: Int): Int? {
            val values = params[id]?.map { it.value.singleOrNull()?.toInt()?.and(0xff) ?: return null }
                ?.distinct() ?: return default
            return values.singleOrNull()
        }
        if ((params[0]?.distinct()?.size ?: 0) > 1) return null
        val ssid = uniqueText(WIFI_SSID)?.takeIf { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 32 } ?: return null
        // 0x5703: none, WEP, or WPA2/WPA3 transition. Values 3/4 belong to 0x4301.
        val security = uniqueByte(WIFI_SECURITY_TYPE, 0)?.takeIf { it in 0..2 } ?: return null
        val securityDeclared = WIFI_SECURITY_TYPE in params
        val passphrase = if (WIFI_PASSPHRASE !in params && securityDeclared && security == 0) ""
            else uniqueText(WIFI_PASSPHRASE) ?: return null
        if (security != 0 && passphrase.isEmpty()) return null
        val channel = uniqueByte(WIFI_CHANNEL, 0) ?: return null
        return WifiConfiguration(
            ssid = ssid, passphrase = passphrase, securityType = security, channel = channel,
            securityTypeDeclared = securityDeclared,
        )
    }

    /**
     * 纯函数解析 0x4301。顶层：#1=无线组（内嵌 AP 信息 + 地址）、#2=AirPlay 端口、
     * #3=deviceIdentifier、#4=公钥、#5=sourceVersion。
     *
     * 新协议无线组与 CarPlay Addendum 的 AccessoryWiFiConfigurationInformation 同构
     * （0/1=SSID/密码、2=信道、3=IP、4=安全类型）。另一种观察到的布局与5703一致，
     * 依字段形态区分，不能把整个消息机械地偏移一位；6=SDKVersion、8=mutualAuth仅作诊断。
     */
    fun parseStartSession(body: ByteArray): StartSession? {
        val fields = Iap2Csm.parseParams(body)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return null
        val scalars = fields.filter { it.id in 2..6 || it.id == 8 }.groupBy { it.id }
        val params = scalars.mapValues { (id, values) ->
            val distinct = when (id) {
                START_SESSION_AIRPLAY_PORT, 8 -> values.distinct()
                else -> values.distinctBy { it.asStringOrNull() }
            }
            distinct.singleOrNull() ?: return null
        }
        val groups = fields.filter { it.id == START_SESSION_WIRELESS_GROUP }.map { field ->
            val group = Iap2Csm.parseParams(field.value)
            if (group.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != field.value.size) return null
            group
        }
        val layouts = groups.map(::wirelessLayout)
        val knownLayouts = layouts.filterNotNull().distinct()
        val wireless = groups.mapIndexed { index, group ->
            val layout = layouts[index] ?: knownLayouts.singleOrNull()
            // Field 4 can be either channel or security. A frame declaring both layouts
            // must disambiguate this field locally before contributing the group's addresses.
            if (layout == null && knownLayouts.size > 1 && group.any { it.id == 4 && it.value.size == 1 }) return null
            val fallback = if (hasTextBssid(group)) WirelessLayout.WIFI_CONFIGURATION else WirelessLayout.STANDARD
            decodeStartSessionWirelessGroup(group, layout ?: fallback) ?: return null
        }
        // Compare explicit fields, including those in groups without complete credentials.
        val ssids = wireless.mapNotNull { it.ssid }.distinct()
        val passphrases = wireless.mapNotNull { it.passphrase }.distinct()
        val bssids = wireless.mapNotNull { it.bssid }.distinct()
        val channels = wireless.mapNotNull { it.channel }.distinct()
        val securityTypes = wireless.mapNotNull { it.securityType }.distinct()
        if (listOf(ssids, passphrases, bssids, channels, securityTypes).any { it.size > 1 }) return null
        // Require at least one complete credential pair from its original group.
        val accessPoint = wireless.firstNotNullOfOrNull { it.configuration }?.copy(
            channel = channelOrDefault(channels.singleOrNull()),
            securityType = securityTypes.singleOrNull() ?: 0,
            securityTypeDeclared = securityTypes.isNotEmpty(),
            bssid = bssids.singleOrNull(),
        )
        val partialAp = if (accessPoint == null &&
            (ssids.isNotEmpty() || passphrases.isNotEmpty() || bssids.isNotEmpty() ||
                channels.any { it in 1..196 } || securityTypes.isNotEmpty())) {
            PartialWirelessAp(ssids.singleOrNull(), passphrases.singleOrNull(), bssids.singleOrNull(),
                channels.singleOrNull()?.takeIf { it in 1..196 }, securityTypes.singleOrNull())
        } else null
        // 地址字段：定长 NUL 填充，必须 rstrip 全部尾部 0x00（见 Iap2Csm.asStringOrNull 注释）
        //
        // 2026-10-25 WinPlay 现场：0x4301 原始体里**同时**有 IPv4（"192.168.137.1"）和
        // IPv6 link-local（fe80::…），但 IPv4 不在无线组的 id==3 上——只按 id==3 取会只剩
        // fe80，而 fe80 在 Android 上不带 scope 直接 connect 必然 EINVAL，表现为
        // 「地址拿到了却连不上」（连续两版日志都是这个死法）。
        // 改成：**内外层都扫**，只认"长得像地址"的字符串，并把 IPv4 排到最前。
        // MAC 形如 "C2:BF:BE:E1:85:C0" 也会满足「冒号 >= 2」，必须排除（deviceIdentifier 就是它）
        val ipv4Re = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        // 只认**私有网段 / 链路本地**地址：车机热点必然是这两类；
        // 这条过滤能挡掉参数里长得像 IP 的版本号（如 "1.0.0.0"）和公网地址。
        fun isPrivateIpv4(s: String): Boolean {
            val p = s.split('.').mapNotNull { it.toIntOrNull() }
            if (p.size != 4 || p.any { it !in 0..255 }) return false
            return p[0] == 10 ||
                (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 192 && p[1] == 168) ||
                (p[0] == 169 && p[1] == 254)
        }
        fun isLocalIpv6(s: String): Boolean {
            val l = s.lowercase()
            // fe80::/10 链路本地、fc00::/7 唯一本地（ULA）
            return l.startsWith("fe8") || l.startsWith("fe9") || l.startsWith("fea") ||
                l.startsWith("feb") || l.startsWith("fc") || l.startsWith("fd")
        }
        val candidates = wireless.flatMap { it.addressFields } +
            fields.filter { it.id != START_SESSION_WIRELESS_GROUP && it.id !in scalars }
        val literals = candidates.asSequence().mapNotNull { it.asStringOrNull()?.trim() }
            .filter { ipv4Re.matches(it) || (it.count { c -> c == ':' } >= 2 && it.length <= 45 && !wirelessMac.matches(it)) }
            .distinct().sortedBy { if (ipv4Re.matches(it)) 0 else 1 }.toList()
        val raw = literals.filter { if (ipv4Re.matches(it)) isPrivateIpv4(it) else isLocalIpv6(it) }
        // 过滤后为空就退回"只是排除 MAC"的宽口径：宁可多一个候选，也不要一个地址都没有
        val addresses = raw.ifEmpty { literals }
        return StartSession(
            airPlayPort = params[START_SESSION_AIRPLAY_PORT]?.asU32()?.takeIf { it in 1..65535 } ?: 0,
            deviceIdentifier = params[START_SESSION_DEVICE_IDENTIFIER]?.asStringOrNull(),
            publicKeyHex = params[START_SESSION_PUBLIC_KEY]?.asStringOrNull()?.trim()?.take(64)
                ?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdefABCDEF" } },
            sourceVersion = params[START_SESSION_SOURCE_VERSION]?.asStringOrNull(),
            ipAddresses = addresses,
            wirelessAp = accessPoint,
            partialWirelessAp = partialAp,
            sdkVersion = params[6]?.asStringOrNull()?.takeIf { it.isNotBlank() && it.all { c -> c.code in 32..126 } }?.take(128),
            mutualAuth = params[8]?.value?.singleOrNull()?.let { it != 0.toByte() },
        )
    }

    /** Decode the standard wireless layout or the observed Wi-Fi-configuration layout
     * by field shape. SSID/password strings may legally contain colons or resemble IPs. */
    fun parseWirelessAp(group: List<Iap2Csm.Param>): WifiConfiguration? =
        decodeStartSessionWirelessGroup(group, wirelessLayout(group) ?: WirelessLayout.STANDARD)?.configuration

    private enum class WirelessLayout { STANDARD, WIFI_CONFIGURATION }

    private data class StartSessionWirelessGroup(
        val configuration: WifiConfiguration?,
        val ssid: String?,
        val passphrase: String?,
        val bssid: String?,
        val channel: Int?,
        val securityType: Int?,
        val addressFields: List<Iap2Csm.Param>,
    )

    private fun wirelessText(field: Iap2Csm.Param?): String? {
        val value = field?.value ?: return null
        if (value.lastOrNull() != 0.toByte()) return null
        val decoded = runCatching { value.decodeToString(throwOnInvalidSequence = true).trimEnd('\u0000') }
            .getOrNull() ?: return null
        return decoded.takeIf { it.none { c -> c.code < 32 || c.code == 127 } }
    }

    private val wirelessMac = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    private fun wirelessBssid(field: Iap2Csm.Param?): String? {
        val value = field?.value ?: return null
        val address = if (value.size == 6) value.joinToString(":") { "%02X".format(java.util.Locale.ROOT, it.toInt() and 255) }
        else wirelessText(field)
        return io.github.hypercar.net.CarWifiApMemory.normalize(address)
    }

    private fun hasTextBssid(group: List<Iap2Csm.Param>) =
        group.any { it.id == 0 && wirelessText(it)?.matches(wirelessMac) == true }

    private fun wirelessLayout(group: List<Iap2Csm.Param>): WirelessLayout? {
        // Standard field 2 carries a binary channel. A nonempty string in this
        // field, a numeric field 3, or a BSSID in field 0 identifies the other layout.
        if (group.any { it.id == 2 && it.value.singleOrNull()?.let { value -> value != 0.toByte() } == true })
            return WirelessLayout.STANDARD
        if (group.any { it.id == 0 && it.value.size == 6 && wirelessText(it) == null ||
                it.id == 2 && !wirelessText(it).isNullOrEmpty() || it.id == 3 && it.value.size == 1 })
            return WirelessLayout.WIFI_CONFIGURATION
        if (hasTextBssid(group)) {
            if (group.any { it.id == 3 && !wirelessText(it).isNullOrEmpty() }) return WirelessLayout.STANDARD
            if (group.any { it.id == 5 && !wirelessText(it).isNullOrEmpty() }) return WirelessLayout.WIFI_CONFIGURATION
        }
        return WirelessLayout.STANDARD.takeIf {
            group.any { field -> field.id == 0 && field.value.size != 6 && wirelessText(field)?.let { !wirelessMac.matches(it) } == true }
        }
    }

    private fun channelOrDefault(channel: Int?): Int = channel?.takeIf { it in 1..196 } ?: 0
    private fun decodeStartSessionWirelessGroup(group: List<Iap2Csm.Param>, layout: WirelessLayout): StartSessionWirelessGroup? {
        val fields = group.groupBy { it.id }
        val layoutB = layout == WirelessLayout.WIFI_CONFIGURATION
        val passwordField = if (layoutB) 2 else 1
        // Textual and binary fields can share a number across layouts. Compare
        // textual values without padding and compare binary values by content.
        val credentialFields = (0..2).associateWith { id ->
            val values = fields[id].orEmpty().distinctBy { field ->
                if (layoutB && id == 0) wirelessBssid(field) ?: field
                else if (id == passwordField) wirelessText(field)?.let(RawWpaKey::canonical) ?: field
                else wirelessText(field) ?: field
            }
            if (values.size > 1) return null
            values.singleOrNull()
        }
        val numeric = group.filter { it.value.size == 1 }.groupBy({ it.id }, { it.value[0].toInt() and 255 })
            .mapValues { (_, values) -> values.distinct() }
        // A: 0=SSID 1=password 2=channel 3=IP 4=security.
        // B: 0=BSSID 1=SSID 2=password 3=security 4=channel.
        val channelField = if (layoutB) 4 else 2
        val securityField = if (layoutB) 3 else 4
        // Standard 0x4301 declares 3/4. Retain deployed 0/2 extensions and the
        // alternate layout, where field 3 can also carry the legacy WEP value.
        if (fields[securityField].orEmpty().any { field ->
                field.value.singleOrNull()?.let {
                    val value = it.toInt() and 0xff
                    value in 0..4 && (layoutB || value != 1)
                } != true
            }) return null
        if (numeric[channelField].orEmpty().size > 1 || numeric[securityField].orEmpty().size > 1) return null
        val ssid = credentialFields[if (layoutB) 1 else 0]?.let {
            wirelessText(it)?.takeIf { name -> name.isNotBlank() && name.toByteArray(Charsets.UTF_8).size <= 32 }
                ?: return null
        }
        val passphrase = credentialFields[passwordField]?.let { RawWpaKey.canonical(wirelessText(it) ?: return null) }
        val channel = numeric[channelField]?.singleOrNull()
        val security = numeric[securityField]?.singleOrNull()
        val bssid = if (layoutB) wirelessBssid(credentialFields[0]) else null
        val configuration = if (ssid != null && passphrase != null)
            WifiConfiguration(ssid, passphrase, channelOrDefault(channel), security ?: 0, security != null, bssid) else null
        return StartSessionWirelessGroup(configuration, ssid, passphrase, bssid, channel, security,
            group.filter { it.id !in 0..2 })
    }

    // ---- 出向消息构建 ----

    /** EA00: protocol u8, session identifier u16. */
    fun eaOpenSession(protocolId: Int, sessionId: Int): ByteArray =
        Iap2Csm.u8(0, protocolId) + Iap2Csm.u16(1, sessionId)

    /** 0x4300: nested field 0 is availability, not a transport type. */
    fun carPlayAvailability(bluetoothMac: String, includeWiredGroup: Boolean = false): ByteArray {
        val wireless = Iap2Csm.group(1, Iap2Csm.u8(0, 1), Iap2Csm.string(1, bluetoothMac))
        if (!includeWiredGroup) return wireless
        return Iap2Csm.group(0, Iap2Csm.u8(0, 1), Iap2Csm.string(1, wiredTransportIdentifier(bluetoothMac))) + wireless
    }

    fun deviceTransportIdentifier(bluetoothMac: String): ByteArray =
        Iap2Csm.string(0, bluetoothMac) + Iap2Csm.string(1, wiredTransportIdentifier(bluetoothMac))

    /** Compatibility encodings only. Never change the native ID9/Lincoln identifier. */
    internal fun alternateAvailability(mac: String, dual: Boolean): ByteArray? {
        if (!mac.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) ||
            mac == "02:00:00:00:00:00" || mac == "00:00:00:00:00:00") return null
        val identifier = "00008110" + mac.replace(":", "").uppercase(Locale.ROOT) + "0000"
        val flat = Iap2Csm.u8(0, 1) + Iap2Csm.string(1, identifier)
        return if (dual) Iap2Csm.group(0, flat) + carPlayAvailability(mac.lowercase(Locale.ROOT)) else flat
    }

    // The projected device's logical wired identifier is shared by 0x4300 and 0x4E0E.
    private fun wiredTransportIdentifier(bluetoothMac: String): String {
        val source = "HyperCar:iAP2:4300:group0:" + bluetoothMac.trim().uppercase(java.util.Locale.ROOT)
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.US_ASCII)).take(12)
            .joinToString("") { "%02X".format(java.util.Locale.ROOT, it.toInt() and 0xff) }
    }

    // The wire reports the device language even when HyperCar has an app-specific locale.
    @Volatile internal var systemLanguage: Locale? = null

    fun deviceLanguage(locale: Locale = systemLanguage ?: Locale.getDefault()): ByteArray {
        val language = locale.language
        return if (language.length in 2..3 && language.all { it in 'a'..'z' }) Iap2Csm.string(0, language)
        else byteArrayOf()
    }

    fun deviceTime(time: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): ByteArray {
        val rules = zone.rules
        return Iap2Csm.u64(0, time.epochSecond) +
            Iap2Csm.s16(1, rules.getOffset(time).totalSeconds / 60) +
            Iap2Csm.u8(2, rules.getDaylightSavings(time).toMinutes().toInt())
    }


}
