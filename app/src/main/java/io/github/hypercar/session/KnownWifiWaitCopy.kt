package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.settings.PhoneMacSource

/**
 * 已知车机 Wi-Fi 已绑定、本轮还没有新的 iAP2、首扇可发现窗口已结束。
 * 本轮次数 = sessionStartCount - runConnect 记下的 baseline，与可发现窗口同一口径；
 * 进程里更早的 cafe 连入不算这一轮。
 * 宝马这不是蓝牙交棒完成：ctrl 邀请要等车机自己连入。
 * 奔驰不走那两句，进度只说还在等这轮 iAP2 上的 0x4301。
 */
internal object KnownWifiWaitCopy {
    const val BMW_NEW_DEVICE = "请在宝马「连接新设备」中搜索本机并选择 CarPlay"

    fun bmwPairingStep(step: String, suggest: Boolean): String = when {
        suggest && step == "等待车机开启 CarPlay" -> BMW_NEW_DEVICE
        !suggest && step == BMW_NEW_DEVICE -> "等待车机开启 CarPlay"
        else -> step
    }

    private const val GENERATED = "未收到车机邀请，请在高级设置填写本机蓝牙 MAC 后重连"
    private const val UNVERIFIED = "未收到车机邀请，请核对高级设置中的手动蓝牙 MAC 与本机地址是否一致"
    private const val MISMATCH = "手动蓝牙 MAC 与本机地址不一致，请在高级设置核对后重连"

    fun identityHint(source: PhoneMacSource, check: String): String? = when {
        source == PhoneMacSource.GENERATED -> GENERATED
        source != PhoneMacSource.EXPLICIT -> null
        check == "mismatch" -> MISMATCH
        check == "unavailable" -> UNVERIFIED
        else -> null
    }

    fun isIdentityHint(step: String) = step == GENERATED || step == UNVERIFIED || step == MISMATCH

    const val HERO = "车机尚未发起 iAP2，ctrl 邀请要等这次蓝牙连入"

    /** Negotiating step while Mercedes is still waiting for this round's 0x4301. */
    const val ENDPOINT_STEP = "等待车机这轮 iAP2 的 0x4301"

    fun invitationStep(wifiFailure: String?, defaultStep: String): String =
        wifiFailure?.let { "等待车机新邀请：$it" } ?: defaultStep

    fun invitationTimeout(wifiFailure: String?): String {
        val timeout = "同车 Wi-Fi 恢复等待邀请超时"
        return wifiFailure?.let { "$timeout：$it" } ?: timeout
    }

    fun waitsForHeadUnitEndpoint(profileId: String?): Boolean =
        profileId == HeadUnitProfiles.MERCEDES_MBUX.id

    fun endpointOpening(): String =
        "SESSION: 还在等车机这轮 iAP2 上的 0x4301；保持蓝牙监听与 Wi-Fi 广播，不预连记忆/扫描端口"

    fun endpointProgress(waitedSeconds: Long): String =
        "SESSION: 还在等车机这轮 iAP2 上的 0x4301，已等 ${waitedSeconds}s"

    /** BMW known-Wi-Fi line, including the per-round session count. Mercedes does not use this. */
    fun bmwBoundProgress(waitedSeconds: Long, sessionsThisRound: Int): String =
        "SESSION: 等待本轮车机 Wi-Fi ctrl 邀请，已等 ${waitedSeconds}s；" +
            "已绑定已知车机网络，宝马二次上车蓝牙常仅短窗口后交棒，" +
            "不以持续 iAP2 会话为成败（本轮蓝牙会话=$sessionsThisRound）"

    /** New cafe accepts since this connect round started. Earlier rounds stay in the process counter. */
    fun sessionsThisRound(sessionStartCount: Int, roundBaseline: Int): Int =
        (sessionStartCount - roundBaseline).coerceAtLeast(0)

    fun missingEndpointProgress(waitedSeconds: Long, acl: String, active: Boolean, starts: Int): String = when {
        active -> "SESSION: 蓝牙 iAP2 会话进行中，尚无可用的 0x5703/0x4301，已等 ${waitedSeconds}s，请在车机上点一次「Apple CarPlay/手机」"
        starts > 0 -> "SESSION: 本轮 iAP2 已启动 ${starts} 次，当前会话已结束，尚无可用的 0x5703/0x4301，继续等待重连（${waitedSeconds}s，$acl）"
        else -> "SESSION: 等待 iAP2 会话 ${waitedSeconds}s（$acl），请确认「Apple CarPlay」已为该设备启用，继续保持监听"
    }

    fun wakeStep(profileId: String, wifiBound: Boolean, sessionsThisRound: Int): String =
        if (profileId == HeadUnitProfiles.BMW_ID6.id && !wifiBound && sessionsThisRound == 0)
            "等待车机蓝牙 iAP2 协商"
        else "车机已回连，等待 CarPlay 邀请"

    fun awaitingHeadUnitIap2(
        wifiBound: Boolean,
        sessionStartCount: Int,
        roundBaseline: Int,
        discoverableWindowOver: Boolean,
    ): Boolean = wifiBound &&
        sessionsThisRound(sessionStartCount, roundBaseline) == 0 &&
        discoverableWindowOver

    fun progress(waitedSeconds: Long, sessionsThisRound: Int): String =
        "SESSION: $HERO，已等 ${waitedSeconds}s（本轮蓝牙会话=$sessionsThisRound）"

    /**
     * Known-Wi-Fi SESSION line. Mercedes always reports the missing 0x4301.
     * BMW keeps the handoff line until the discoverable window ends, then the ctrl-invite line.
     */
    fun boundProgress(
        profileId: String?,
        waitedSeconds: Long,
        sessionsThisRound: Int,
        awaitingHeadUnitIap2: Boolean,
    ): String = when {
        waitsForHeadUnitEndpoint(profileId) -> endpointProgress(waitedSeconds)
        awaitingHeadUnitIap2 -> progress(waitedSeconds, sessionsThisRound)
        else -> bmwBoundProgress(waitedSeconds, sessionsThisRound)
    }

    /** Step shown while Wi-Fi is bound. Null keeps the caller's generic wait, and clears [HERO]. */
    fun boundNegotiatingStep(profileId: String?, awaitingHeadUnitIap2: Boolean): String? = when {
        waitsForHeadUnitEndpoint(profileId) -> ENDPOINT_STEP
        awaitingHeadUnitIap2 -> HERO
        else -> null
    }
}
