package io.github.hypercar.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CarWifiFailure(val code: String, val message: String) {
    BIND_REFUSED("android_refused", "已连接车机热点，但 Android 拒绝为 HyperCar 绑定此网络"),
    BIND_EXCEPTION("android_exception", "Android 为 HyperCar 绑定车机网络时发生异常"),
    CHECK_EXCEPTION("android_exception", "Android 查询车机网络状态时发生异常"),
    CAPABILITIES_UNAVAILABLE("capabilities_unavailable", "Android 暂未提供车机热点的网络信息"),
    NOT_WIFI("not_wifi", "系统返回的网络不是 Wi-Fi"),
    AP_MISMATCH("access_point_mismatch", "当前 Wi-Fi 接入点与本轮车机热点不匹配"),
    UNVERIFIED_NETWORK("unverified_network", "无法确认当前网络属于本轮车机"),
    SSID_HIDDEN("ssid_hidden", "系统已连接 Wi-Fi，但看不到网络名称，无法确认是否为车机热点。请允许 HyperCar 使用精确位置，或启动 Shizuku 并授权 HyperCar 后重试。"),
    LOCATION_DISABLED("location_disabled", "系统已连接 Wi-Fi，但无法确认车机热点。请开启定位服务并允许 HyperCar 使用精确位置，或启动 Shizuku 并授权 HyperCar 后重试。"),
    NO_USABLE_ADDRESS("no_usable_address", "车机热点尚无可用的本地 IP 地址"),
    NO_INVITATION_ROUTE("no_invitation_route", "当前车机热点没有通往邀请地址的本地路由"),
    ACCESS_POINT_NOT_FOUND("ap_not_found", "Android 报告未找到本轮车机热点"),
    ACCESS_POINT_NO_RESPONSE("ap_no_response", "Android 报告车机热点未响应"),
    ASSOCIATION_FAILED("association", "Android 报告与车机热点关联失败"),
    AUTHENTICATION_FAILED("authentication", "Android 报告车机热点认证失败"),
    IP_PROVISIONING_FAILED("ip_provisioning", "Android 报告未能为车机热点分配 IP 地址"),
    USER_REJECTED("user_reject", "Android 报告用户拒绝了车机热点连接请求"),
}

/** onUnavailable covers refusal AND the system request timeout; it does not identify the cause. */
internal object SpecifierJoinFailure {
    /** One listener's evidence. Closing another request cannot complete this signal. */
    class Evidence {
        @Volatile var code: Int? = null
            private set
        private val reported = CompletableDeferred<Unit>()

        fun record(value: Int) {
            code = value
            reported.complete(Unit)
        }

        suspend fun awaitAfterUnavailable(remainingMs: Long = Long.MAX_VALUE): Int? {
            if (code == null) withTimeoutOrNull(minOf(remainingMs, 200L)) { reported.await() }
            return code
        }
    }

    private fun frameworkFailure(stage: String?): CarWifiFailure? = when (stage) {
        "ap_not_found" -> CarWifiFailure.ACCESS_POINT_NOT_FOUND
        "ap_no_response" -> CarWifiFailure.ACCESS_POINT_NO_RESPONSE
        "association" -> CarWifiFailure.ASSOCIATION_FAILED
        "authentication" -> CarWifiFailure.AUTHENTICATION_FAILED
        "ip_provisioning" -> CarWifiFailure.IP_PROVISIONING_FAILED
        "user_reject" -> CarWifiFailure.USER_REJECTED
        else -> null
    }

    fun reported(stage: String?): String? = frameworkFailure(stage)?.message

    // Only a submitted request can reach this path. An opaque onUnavailable is not proof of refusal.
    fun waitStage(frameworkStage: String?, wifiEnabled: Boolean, unavailable: Boolean): String? = when {
        !wifiEnabled || frameworkStage == "user_reject" -> null
        else -> frameworkFailure(frameworkStage)?.code ?: if (unavailable) "unavailable" else "timeout"
    }

    fun describeDirected(frameworkStage: String?, hintSuperseded: Boolean, hintExpired: Boolean): String = when {
        hintSuperseded -> "现场热点信道已更新"
        else -> frameworkFailure(frameworkStage)?.message
            ?: if (hintExpired) "未观察到车机热点的关联进展" else "定向入网未获系统网络"
    }

    fun describe(elapsedMs: Long, timeoutMs: Long, unavailable: Boolean, wifiEnabled: Boolean,
        frameworkStage: String? = null, visibilityHint: String? = null): String {
        val elapsed = elapsedMs.coerceAtLeast(0)
        val evidence = "耗时=${elapsed}ms，onUnavailable=$unavailable"
        val frameworkFailure = frameworkFailure(frameworkStage)
        return when {
            !wifiEnabled -> "Wi-Fi 开关已关闭（$evidence）；请开启 Wi-Fi 后重试"
            frameworkFailure != null -> frameworkFailure.message
            visibilityHint != null -> visibilityHint
            elapsed >= timeoutMs - 1_000 ->
                "车机 Wi-Fi 入网超时（$evidence）；请保持 HyperCar 在前台并确认系统连接提示，检查热点是否开启；可先在系统 Wi-Fi 中连接车机热点后重试"
            unavailable ->
                "系统未能完成车机 Wi-Fi 请求（$evidence）；可能被拒绝或连接失败，不能仅凭此回调判定原因；请在前台确认连接提示或先在系统 Wi-Fi 中连接车机热点"
            else -> "未取得车机 Wi-Fi 网络句柄（$evidence）；请确认热点连接后重试"
        }
    }
}
