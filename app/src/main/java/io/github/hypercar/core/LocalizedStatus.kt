package io.github.hypercar.core

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import io.github.hypercar.R
import io.github.hypercar.net.CarWifiFailure
import io.github.hypercar.yadea.YadeaInstrumentNetwork

@Composable
internal fun String.localizedStatus(): String {
    LocalConfiguration.current
    return localizedStatus(LocalContext.current)
}

/** Resolve existing diagnostic state at display time, including snapshots from before a locale change. */
internal fun String.localizedStatus(context: Context): String {
    return localizedStatus(StatusStrings(context::getString))
}

internal fun interface StatusStrings {
    fun getString(id: Int, vararg args: Any): String
}

internal fun String.localizedStatus(strings: StatusStrings): String = localizedStatus(strings, 0)

private fun String.localizedStatus(strings: StatusStrings, depth: Int): String =
    exactStatus(strings) ?: if (depth < 3) formattedStatus(strings, depth) else this

private fun String.exactStatus(strings: StatusStrings): String? {
    val resource = when (this) {
        "会话已结束" -> R.string.status_ended
        "等待 RECORD" -> R.string.status_record
        "等待资源协商" -> R.string.status_resources
        "等待控制就绪" -> R.string.status_control
        "主屏已交还车机" -> R.string.status_returned
        "等待车机交出主屏" -> R.string.status_ownership
        "等待视频 SETUP" -> R.string.status_setup
        "等待视频通道" -> R.string.status_video
        "等待首帧写出" -> R.string.status_first_frame
        "视频已写出 · 车机显示待确认" -> R.string.status_written
        "待获取" -> R.string.status_pending
        "未就绪" -> R.string.status_not_ready
        "通道就绪 · mainBuffered" -> R.string.status_buffered
        "通道就绪" -> R.string.status_ready
        "等待会话" -> R.string.status_session
        "等待车机首包" -> R.string.status_peer
        "尚无车机首包" -> R.string.status_no_packet
        "链路协商" -> R.string.status_link
        "设备识别" -> R.string.status_ident
        "认证交互" -> R.string.status_auth
        "等待发送完成" -> R.string.status_send
        "等待原生传输确认" -> R.string.status_barrier
        "传输就绪" -> R.string.status_transport
        "握手失败" -> R.string.status_failed
        "已停止" -> R.string.status_stopped
        "未知" -> R.string.status_unknown
        "重建中" -> R.string.status_rebuild
        "通道失败" -> R.string.status_channel_failed
        "等待画面归还" -> R.string.status_resume
        "等待主屏使用权" -> R.string.status_main
        "等待通道" -> R.string.status_channel
        "开启手机蓝牙" -> R.string.status_enable_bt
        "开启手机 Wi-Fi" -> R.string.status_enable_wifi
        "开启系统定位服务" -> R.string.status_enable_location
        "安装、启动 Shizuku 并授权 HyperCar" -> R.string.status_enable_shizuku
        "安装并启用系统 CarWith 或 Car+" -> R.string.status_enable_carwith
        "本轮车联启动入口已不可用" -> R.string.status_vehicle_projection_entry_unavailable
        "选择车机画面来源" -> R.string.status_source
        "允许悬浮窗权限，以便上车自动唤醒" -> R.string.status_enable_overlay
        "授予附近设备权限（蓝牙与 Wi-Fi）" -> R.string.status_perm_near
        "授予定位权限" -> R.string.status_perm_location
        "允许通知权限" -> R.string.status_perm_notification
        "授予麦克风权限" -> R.string.status_perm_mic
        "授予电话状态权限" -> R.string.status_perm_phone
        "跟随系统" -> R.string.status_system
        "浅色" -> R.string.status_light
        "深色" -> R.string.status_dark
        "流畅" -> R.string.status_smooth
        "操作时卡顿" -> R.string.status_stutter
        "非常卡顿" -> R.string.status_choppy
        "无法启动" -> R.string.status_cannot_start
        "CarPlay 车机" -> R.string.status_carplay
        "AP 扫描" -> R.string.phone_yadea_ap_mode
        "自绘界面" -> R.string.phone_yadea_self_draw
        "已连接仪表 AP，正在协商仪表画面…" -> R.string.phone_yadea_ap_connected
        "仪表 AP 密码为空" -> R.string.phone_yadea_ap_password_missing
        "请授予精确位置权限，再扫描仪表 AP。" -> R.string.phone_yadea_location_permission
        "请打开系统定位服务，再扫描仪表 AP。" -> R.string.phone_yadea_location_disabled
        "无法打开系统 Wi-Fi 服务" -> R.string.phone_yadea_wifi_unavailable
        "系统未返回新的 Wi-Fi 扫描结果，请重试。" -> R.string.phone_yadea_no_fresh_scan
        "系统暂未启动 Wi-Fi 扫描，请稍后重试。" -> R.string.phone_yadea_scan_not_started
        "系统拒绝读取 Wi-Fi 扫描结果，请检查定位权限。" -> R.string.phone_yadea_scan_access_denied
        "仪表 AP 名称或密码为空" -> R.string.phone_yadea_missing_ap_credentials
        "仪表 AP 连接已关闭" -> R.string.phone_yadea_ap_connect_closed
        "仪表 AP 请求已存在" -> R.string.phone_yadea_ap_request_active
        "系统未能连接仪表 AP，请确认 AP 已开启并重试" -> R.string.phone_yadea_ap_request_failed
        "请先结束当前 CarPlay 会话" -> R.string.phone_yadea_stop_carplay
        "雅迪仪表" -> R.string.status_yadea
        "手动 IP" -> R.string.status_manual
        "P2P 扫描" -> R.string.status_scan
        "检查 Shizuku" -> R.string.status_checking
        "解析本机蓝牙身份" -> R.string.status_identity
        "等待车机蓝牙 iAP2 协商" -> R.string.status_bt_wait
        "等待车机开启 CarPlay" -> R.string.status_wait_car
        io.github.hypercar.session.KnownWifiWaitCopy.BMW_NEW_DEVICE -> R.string.status_bmw_new_device
        "车机身份校验失败" -> R.string.phone_pairing_proof_failed
        "等车机 CarPlay（保持 iAP2，不拆链）" -> R.string.status_hold
        "静默加入车机热点" -> R.string.status_join
        "查找车机 AirPlay 服务" -> R.string.status_lookup
        "连接车机 AirPlay 端口" -> R.string.status_port
        "Rust 核心层协商 AirPlay 会话" -> R.string.status_airplay
        "等待车机更新 Wi-Fi 凭据" -> R.string.status_wifi_credentials
        "连接车机局域网，首次请确认系统提示" -> R.string.status_lan
        "未收到车机邀请，请核对高级设置中的手动蓝牙 MAC 与本机地址是否一致" -> R.string.status_bt_manual_unverified
        "手动蓝牙 MAC 与本机地址不一致，请在高级设置核对后重连" -> R.string.status_bt_manual_mismatch
        "未收到车机邀请，请在高级设置填写本机蓝牙 MAC 后重连" -> R.string.status_no_invite
        "蓝牙已交棒，等待车机 Wi-Fi 邀请" -> R.string.status_handoff
        "车机已回连，等待 CarPlay 邀请" -> R.string.status_reconnected
        "车机尚未发起 iAP2，ctrl 邀请要等这次蓝牙连入" -> R.string.status_wait_ctrl
        "等待车机这轮 iAP2 的 0x4301" -> R.string.status_wait_endpoint
        "目标车机已变化，请重新申请增强发现" -> R.string.status_discovery_changed
        "增强发现已授权，但系统观察更新失败，请查看诊断日志" -> R.string.status_discovery_error
        "增强发现已授权" -> R.string.status_discovery_granted
        "增强发现已授权，开启上车自动连接后生效" -> R.string.status_discovery_auto
        "未授权增强发现，所选目标车机仍已保存" -> R.string.status_discovery_denied
        "此功能需要 Android 13 及系统伴生设备支持" -> R.string.status_discovery_support
        "请先选择目标车机" -> R.string.status_choose_car
        "系统伴生设备服务不可用" -> R.string.status_cdm
        "系统授权正在处理中，请先完成或取消当前申请" -> R.string.status_already_waiting
        "增强发现授权超时，请确认车机蓝牙已开启后重试" -> R.string.status_expired
        "等待音频" -> R.string.status_wait_audio
        "手机扬声器" -> R.string.status_speaker
        "蓝牙媒体设备" -> R.string.status_bluetooth_audio
        "正在连接雅迪仪表…" -> R.string.status_yadea_connect
        "等待仪表协商尺寸和帧率…" -> R.string.status_yadea_size
        "已连接 Wi-Fi Direct，正在协商仪表画面…" -> R.string.status_wfd_ready
        "正在 Ping 仪表…" -> R.string.status_ping
        "正在连接投屏端口 TCP 8888…" -> R.string.status_tcp_connect
        "请在手机车联中打开 CarLife+ 无线连接，然后返回此页。" -> R.string.status_open_carlife
        "正在启动 CarWith…" -> R.string.status_start_carwith
        "正在启动 Car+…" -> R.string.status_start_car_plus
        "导航画面已断开，正在等待恢复…" -> R.string.status_wait_nav
        "导航来源已关闭" -> R.string.status_nav_closed
        "仪表网络已断开" -> R.string.status_network_lost
        "正在启动投屏…" -> R.string.status_start_project
        "请输入有效的仪表 IP 地址" -> R.string.status_invalid_ip
        "扫描会话已结束，请重新扫描仪表" -> R.string.status_scan_ended
        "未获取到 Wi-Fi Direct 接口" -> R.string.status_no_interface
        "未获取到 Wi-Fi Direct 本机地址" -> R.string.status_no_address
        "请先结束当前 CarPlay 会话" -> R.string.status_stop_carplay
        "仪表已响应 Ping。" -> R.string.status_reply
        "Ping 未收到回应，请核对仪表 IP 和手机 Wi-Fi。" -> R.string.status_no_reply
        "找不到通往该 IP 的 Wi-Fi 路由，请先接入仪表网络。" -> R.string.status_no_route
        "系统无法执行 Ping，请检查 Wi-Fi 后重试。" -> R.string.status_no_ping
        "投屏端口 TCP 8888 可以连接。" -> R.string.status_port_ok
        "投屏端口 TCP 8888 连接失败。" -> R.string.status_port_failed
        "CarWith 源端守候服务准备失败" -> R.string.status_carwith_failed
        "同车 Wi-Fi 恢复等待邀请超时" -> R.string.status_wifi_invite_timeout
        "同车 Wi-Fi 恢复已失效" -> R.string.status_wifi_expired
        "端点无可用 IP（0x5703 有凭据、0x4301 未给出地址）" -> R.string.status_no_ip
        "AirPlay 端点暂不可用；已失效旧缓存并重新发现，等待车机下一轮邀请" -> R.string.status_no_endpoint
        "旧 Wi-Fi 断开后未收到新的车机热点凭据" -> R.string.status_no_credentials
        "仓库还没有发布任何 Release" -> R.string.status_update_empty
        "检查失败" -> R.string.status_update_failed
        "GitHub API 限流（稍后再试）" -> R.string.status_rate_limit
        "应用上下文未就绪，稍后再试" -> R.string.status_reset_not_ready
        "请先断开连接，再重置配对身份" -> R.string.status_reset_disconnect
        "无效的车机地址，未清除配对信息" -> R.string.status_reset_invalid
        "已清除全部配对身份与记录，目标车机已设为未指定" -> R.string.status_reset_all
        "已清除该车机的配对身份与记录，目标车机已设为未指定" -> R.string.status_reset_target
        "已清除该车机的配对身份与记录，当前目标车机保持不变" -> R.string.status_reset_keep
        "已清除该车机的配对身份与记录" -> R.string.status_reset_one
        "系统默认" -> R.string.status_audio_default
        "手机听筒" -> R.string.status_earpiece
        "请先打开手机定位服务，再扫描 Wi‑Fi 直连设备" -> R.string.status_wifi_location
        "系统正在扫描 Wi‑Fi 直连设备，请稍后重试" -> R.string.status_wifi_busy
        "仪表的 Wi‑Fi 直连设备地址无效，请重新扫描" -> R.string.status_wifi_invalid
        "系统已有 Wi‑Fi 直连连接或正在协商，请先在系统中断开后重试" -> R.string.status_wifi_active
        "无法访问 Wi‑Fi 直连，请检查附近设备或位置权限" -> R.string.status_wifi_access
        "此手机不支持 Wi‑Fi 直连" -> R.string.status_wifi_support
        "当前系统不支持 Wi‑Fi 直连" -> R.string.status_wifi_unsupported
        "请先授予 Wi‑Fi 直连所需的附近设备或位置权限" -> R.string.status_wifi_permission
        "无法打开系统 Wi‑Fi 直连服务" -> R.string.status_wifi_service
        "无法初始化 Wi‑Fi 直连，请检查 Wi‑Fi 开关" -> R.string.status_wifi_init
        "Wi‑Fi 直连已关闭" -> R.string.status_wifi_closed
        "系统 Wi‑Fi 直连服务已断开，请重试" -> R.string.status_wifi_service_lost
        "当前未选择雅迪仪表 Wi‑Fi 直连" -> R.string.status_wifi_pick
        "请先打开手机 Wi‑Fi，再使用 Wi‑Fi 直连" -> R.string.status_wifi_enable
        "手机成为了 P2P 组主，请先让仪表开启直连，再重新连接" -> R.string.status_wifi_owner
        "P2P 组主与所选仪表不一致，请重新扫描连接" -> R.string.status_wifi_peer
        "连接仪表超时，未能确认仪表的 Wi‑Fi 直连地址" -> R.string.status_wifi_timeout
        "系统 Wi‑Fi 直连服务响应超时，请重试" -> R.string.status_wifi_service_timeout
        "没有匹配本车且可绑定的有效网络" -> R.string.status_no_network
        "没有匹配本车的有效网络" -> R.string.status_no_matching_network
        io.github.hypercar.net.WifiBindRecovery.VPN_HINT -> R.string.status_car_hotspot_bind_vpn
        CarWifiFailure.BIND_REFUSED.message -> R.string.status_car_hotspot_bind_refused
        CarWifiFailure.BIND_EXCEPTION.message -> R.string.status_car_hotspot_bind_exception
        CarWifiFailure.CHECK_EXCEPTION.message -> R.string.status_car_hotspot_check_exception
        CarWifiFailure.CAPABILITIES_UNAVAILABLE.message -> R.string.status_car_hotspot_network_details
        CarWifiFailure.NOT_WIFI.message -> R.string.status_car_hotspot_not_wifi
        CarWifiFailure.AP_MISMATCH.message -> R.string.status_car_hotspot_ap_mismatch
        CarWifiFailure.UNVERIFIED_NETWORK.message -> R.string.status_car_hotspot_unverified
        CarWifiFailure.SSID_HIDDEN.message -> R.string.status_car_hotspot_ssid_hidden
        CarWifiFailure.LOCATION_DISABLED.message -> R.string.status_car_hotspot_location_disabled
        CarWifiFailure.NO_USABLE_ADDRESS.message -> R.string.status_car_hotspot_no_usable_address
        CarWifiFailure.NO_INVITATION_ROUTE.message -> R.string.status_car_hotspot_no_invitation_route
        CarWifiFailure.ACCESS_POINT_NOT_FOUND.message -> R.string.status_car_hotspot_not_found
        CarWifiFailure.ACCESS_POINT_NO_RESPONSE.message -> R.string.status_car_hotspot_no_response
        CarWifiFailure.ASSOCIATION_FAILED.message -> R.string.status_car_hotspot_association_failed
        CarWifiFailure.AUTHENTICATION_FAILED.message -> R.string.status_car_hotspot_authentication_failed
        CarWifiFailure.IP_PROVISIONING_FAILED.message -> R.string.status_car_hotspot_ip_provisioning_failed
        CarWifiFailure.USER_REJECTED.message -> R.string.status_car_hotspot_user_reject
        "系统未找到车机" -> R.string.status_receiver_not_found
        "Wi‑Fi 直连清理期限已过或通道已关闭" -> R.string.status_wifi_cleanup
        "热点密码不足 8 位，无法按 WPA2 入网" -> R.string.status_wifi_password
        "当前请求的热点凭据或接入点已变化，需由会话替换旧请求" -> R.string.status_wifi_ap_changed
        "已连接同一车机热点，等待网络属性或地址就绪；不重复入网" -> R.string.status_wifi_wait_address
        "热点名称或密码无法构造有效入网请求；保留现有连接" -> R.string.status_wifi_bad_request
        "现场热点凭据已更新" -> R.string.status_wifi_credentials_updated
        "系统网络属性尚未就绪，保留已建立的车机热点连接" -> R.string.status_wifi_wait_properties
        "本轮热点请求已失效" -> R.string.status_wifi_request_expired
        "现场热点信道已更新" -> R.string.status_wifi_channel_updated
        "未观察到车机热点的关联进展" -> R.string.status_wifi_no_association
        "定向入网未获系统网络" -> R.string.status_wifi_no_handle
        "现场热点凭据已更新，取消旧请求" -> R.string.status_wifi_old_request
        "系统已返回 Wi-Fi 网络，但地址或局域网能力未就绪；请确认系统中的车机 Wi-Fi 连接状态" -> R.string.status_wifi_wait_lan
        "需授予「附近设备」权限才能连接车机局域网" -> R.string.status_wifi_nearby
        "需授予「定位」权限才能连接车机局域网" -> R.string.status_wifi_location_perm
        "需在系统里开启定位服务才能连接车机局域网" -> R.string.status_wifi_location_on
        "扫描 Wi‑Fi 直连设备超时，请重试" -> R.string.status_p2p_scan_timeout
        "连接仪表超时，请重试" -> R.string.status_p2p_connect_timeout
        "扫描 Wi‑Fi 直连设备失败：系统 Wi‑Fi 直连正忙" -> R.string.status_p2p_scan_busy
        "连接仪表失败：系统 Wi‑Fi 直连正忙" -> R.string.status_p2p_connect_busy
        "AirPlay 会话启动" -> R.string.status_airplay_start
        "AirPlay 协商开始" -> R.string.status_airplay_begin
        "核心层启动时 panic（详见日志）" -> R.string.status_core_start_panic
        "核心层内部异常（panic），请导出日志" -> R.string.status_core_panic
        "车机声明了副屏，但缺少可用主屏，已取消主屏 SETUP" -> R.string.status_no_main_display
        "SETUP 未返回 eventPort" -> R.string.status_no_event_port
        "交接请求取消或会话代次已失效" -> R.string.status_handoff_canceled
        else -> return null
    }
    return strings.getString(resource)
}

private fun String.formattedStatus(strings: StatusStrings, depth: Int): String {
    // Ping can precede either a port probe or the actual session failure.
    for (ping in YadeaInstrumentNetwork.Ping.entries) {
        if (startsWith(ping.message) && length > ping.message.length) {
            return strings.getString(R.string.status_ping_failure_detail, ping.message.localizedStatus(strings, depth + 1),
                substring(ping.message.length).trimStart().localizedStatus(strings, depth + 1))
        }
    }
    for ((prefix, resource) in startupLists) {
        if (startsWith(prefix)) {
            val issues = removePrefix(prefix).split("；").joinToString(strings.getString(R.string.phone_issue_separator)) {
                it.exactStatus(strings) ?: it
            }
            return strings.getString(resource, issues)
        }
    }
    wifiFailure.matchEntire(this)?.let { match ->
        val resource = wifiFailureResources[match.groupValues[1]] ?: return@let
        return strings.getString(resource, match.groupValues[2], match.groupValues[3])
    }
    for (template in statusTemplates) {
        if (startsWith(template.prefix) && endsWith(template.suffix) &&
            length >= template.prefix.length + template.suffix.length) {
            val argument = substring(template.prefix.length, length - template.suffix.length)
            val detail = if (template.localizedArgument) argument.localizedStatus(strings, depth + 1) else argument
            return strings.getString(template.resource, detail)
        }
    }
    return this
}

private data class StatusTemplate(val prefix: String, val suffix: String, val resource: Int, val localizedArgument: Boolean = false)

private val startupLists = mapOf(
    "请先完成使用引导：" to R.string.status_complete_setup,
    "启动条件已变化：" to R.string.status_startup_changed,
)

// SpecifierJoinFailure reports the observed duration and Android callback alongside the cause.
private val wifiFailure = Regex("""([^（]+)（耗时=(\d+)ms，onUnavailable=(true|false)）；.+""")
private val wifiFailureResources = mapOf(
    "Wi-Fi 开关已关闭" to R.string.status_wifi_disabled,
    "车机 Wi-Fi 入网超时" to R.string.status_wifi_timeout_join,
    "系统未能完成车机 Wi-Fi 请求" to R.string.status_wifi_unavailable,
    "未取得车机 Wi-Fi 网络句柄" to R.string.status_wifi_no_receiver_handle,
)

private val statusTemplates = listOf(
    StatusTemplate("GitHub 返回 HTTP ", "", R.string.status_http_status),
    StatusTemplate("会话异常: ", "", R.string.status_session_error, localizedArgument = true),
    StatusTemplate("车机热点入网失败：", "", R.string.status_car_wifi_error, localizedArgument = true),
    StatusTemplate("车机热点重新入网失败：", "", R.string.status_car_rejoin_error, localizedArgument = true),
    StatusTemplate("等待车机新邀请：", "", R.string.status_waiting_for_invitation_after_wifi_failure, localizedArgument = true),
    StatusTemplate("同车 Wi-Fi 恢复等待邀请超时：", "", R.string.status_wifi_invite_timeout_with_failure, localizedArgument = true),
    StatusTemplate("无法打开系统确认：", "", R.string.status_system_confirm),
    StatusTemplate("关联未完成：", "", R.string.status_association_incomplete, localizedArgument = true),
    StatusTemplate("无法关联车机：", "", R.string.status_association_failed),
    StatusTemplate("重置失败，请重试：", "", R.string.status_reset_failed),
    StatusTemplate("无法启动雅迪前台服务：", "", R.string.status_yadea_foreground),
    StatusTemplate("无法启动投屏：", "", R.string.status_yadea_start),
    StatusTemplate("投屏中断：", "", R.string.status_yadea_lost, localizedArgument = true),
    StatusTemplate("本机未安装或未启用 ", "", R.string.status_yadea_uninstalled),
    StatusTemplate("等待 ", " 画面超时，请检查手机车联后重试", R.string.status_yadea_source_timeout),
    StatusTemplate("无法启动 ", " 导航来源", R.string.status_yadea_source_start),
    StatusTemplate("正在连接 ", " 的 Wi-Fi Direct…", R.string.status_wfd_peer),
    StatusTemplate("正在连接仪表 AP ", "…", R.string.phone_yadea_connecting_ap),
    StatusTemplate("连接仪表 AP 失败：", "", R.string.phone_yadea_ap_error),
    StatusTemplate("无法启动自绘界面：", "", R.string.phone_yadea_self_draw_error),
    StatusTemplate("正在连接投屏端口 TCP ", "…", R.string.phone_yadea_open_tcp),
    StatusTemplate("车机热点安全类型不支持（声明=", "）", R.string.status_wifi_security),
    StatusTemplate("requestNetwork 抛异常：", "", R.string.status_wifi_exception),
    StatusTemplate("入网状态复核异常：", "", R.string.status_wifi_check_exception),
    StatusTemplate("扫描 Wi‑Fi 直连设备失败（系统错误码 ", "）", R.string.status_p2p_scan_error),
    StatusTemplate("连接仪表失败（系统错误码 ", "）", R.string.status_p2p_connect_error),
    StatusTemplate("无法连接仪表投屏端口 TCP 8888（", "）", R.string.status_yadea_port_error),
)
