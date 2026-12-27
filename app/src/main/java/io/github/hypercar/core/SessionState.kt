package io.github.hypercar.core

import io.github.hypercar.headunit.ProfileBlockReason
import io.github.hypercar.settings.VideoReceiverTarget
import io.github.hypercar.settings.VideoSourceStatus

private const val LOG_KEEP_LINES = 1600

/**
 * 会话状态模型 —— UI（Compose）与 Orchestrator 之间的唯一契约。
 *
 * 本项目只保留 CarPlay 一条链路：蓝牙 iAP2 协商 → AirPlay 会话 → 屏幕/音频推流。
 * 车机上的画面由本机自绘界面（自采自编）产生。
 */
sealed interface LinkState {
    /** 未连接（首页大卡：待机态）。 */
    data object Idle : LinkState

    /** 协商进行中，[step] 为当前步骤的人话描述（秒连链路的可视化）。 */
    data class Negotiating(val step: String, val mfiRejected: Boolean = false) : LinkState

    /** 控制会话已激活；媒体通道需独立检查，不表示车机已显示或喇叭已出声。 */
    data class Connected(val carName: String, val sinceMillis: Long, val fallbackProfileId: String? = null) : LinkState

    /** 失败：[reason] 人话原因，[recoverable] 是否可自动重试。 */
    data class Failed(val reason: String, val recoverable: Boolean = true, val profileBlock: ProfileBlockReason? = null) : LinkState

    data object Stopping : LinkState
}

/** 视频通路统计（自绘界面自采自编，帧率 = 我们的编码帧率）。 */
data class VideoStats(
    val fps: Int = 0,
    val frames: Long = 0,
    val kbps: Long = 0,
    val resolution: String = "",
)

/** 音频通路统计。 */
data class AudioStats(
    val playing: Boolean = false,
    val ducking: Boolean = false,
)

data class ReceiverPairingRecovery(val attempt: Long, val receiver: String?, val name: String?) {
    companion object {
        internal fun isIdentityFailure(reason: String) =
            reason == "pair-verify M2 receiver signature mismatch" ||
                reason == "invalid receiver identity proof" || reason == "pair-setup: saved receiver public key mismatch"
    }
}

enum class HomeStartIssue { RETRYING, SHELL, DISPLAY }

/** UI 快照：Repo 每次变更推送给 Compose。 */
data class SessionSnapshot(
    /** Connection attempt rendered by the UI; stop actions must target this exact attempt. */
    val connectionAttemptId: Long = 0L,
    val pipeline: PipelineDiagnostics = PipelineDiagnostics(),
    val link: LinkState = LinkState.Idle,
    val video: VideoStats = VideoStats(),
    val videoSourceStatus: VideoSourceStatus? = null,
    val receiverVideoTarget: VideoReceiverTarget? = null,
    val audio: AudioStats = AudioStats(),
    val shizukuReady: Boolean = false,
    val targetCar: String? = null,

    // ---- 无 Shizuku 降级模式的引导状态（shizukuReady=true 时全部忽略）----
    /** 降级模式下连车机热点所需的运行时权限是否已授予（12/12L=定位，13+=附近设备）。 */
    val degradedPermissionGranted: Boolean = true,
    /** 降级模式下系统定位服务是否开启（仅 12/12L 相关；13+ 恒 true）。 */
    val degradedLocationOn: Boolean = true,
    /** 降级模式下是否已完成过一次前台首连（系统确认框已批准）。 */
    val degradedFirstConnectDone: Boolean = false,

    /** 调试日志记录开关（关 = 暂停写入环形缓冲，不丢既有内容）。 */
    val logRecording: Boolean = true,
    /** 最近一次导出的绝对路径（null = 尚未导出）。 */
    val lastExportPath: String? = null,
    /** 最近日志（环形缓冲，供「诊断」页展示，无需 adb）。 */
    val recentLogs: List<String> = emptyList(),
    val receiverPairingRecovery: ReceiverPairingRecovery? = null,
    private val carLifeRefusedAttempt: Long? = null,
    private val carLifeVideoAttempt: Long? = null,
    private val joviProbe: JoviProbe? = null,
    private val joviWaiting: Boolean = false,
    private val homeStartNotice: HomeStartNotice? = null,
    /** 最新一行的序号。清空或环形淘汰时不复用，重复文本也能独立定位。 */
    val lastLogId: Long = 0L,
    private val logClearId: Long = 0L,
) {
    internal fun clearLogsThrough(id: Long): SessionSnapshot =
        if (id <= logClearId) this else copy(logClearId = id, recentLogs = emptyList(), lastExportPath = null)

    internal fun appendLogs(lines: List<String>): SessionSnapshot = copy(
        recentLogs = (recentLogs + lines).takeLast(LOG_KEEP_LINES),
        lastLogId = lastLogId + lines.size,
    )

    private val PipelineDiagnostics.hasSourceFrame get() = sourceUnits > 0 || writtenFrames > 0

    // An ownership round can end and restart without changing the engine generation.
    class JoviProbe internal constructor(val attempt: Long, val generation: Long, val connection: LinkState.Connected)

    private val PipelineDiagnostics.showingVideo get() =
        active && recordAccepted && videoChannelReady && screenOwned != false && writtenFrames > 0 &&
            activationFailure == null && !videoProjectionFailed

    internal fun hasProjectedVideo(attempt: Long) =
        attempt > 0 && attempt == connectionAttemptId && link is LinkState.Connected && pipeline.showingVideo

    internal fun newJoviProbe(attempt: Long): JoviProbe? =
        if (attempt > 0 && attempt == connectionAttemptId && link is LinkState.Connected && pipeline.showingVideo)
            JoviProbe(attempt, pipeline.generation, link) else null

    private fun matches(probe: JoviProbe) = probe.attempt == connectionAttemptId &&
        probe.connection === link && probe.generation == pipeline.generation && pipeline.showingVideo

    internal fun beginJoviProbe(probe: JoviProbe) =
        if (matches(probe)) copy(joviProbe = probe, joviWaiting = false) else this

    internal fun ownsJoviProbe(probe: JoviProbe) = joviProbe === probe && matches(probe)

    internal fun withJoviWaiting(probe: JoviProbe, waiting: Boolean) =
        if (ownsJoviProbe(probe)) copy(joviWaiting = waiting) else this

    internal fun endJoviProbe(probe: JoviProbe) =
        if (joviProbe === probe) copy(joviProbe = null, joviWaiting = false) else this

    internal val showJoviHelp get() = joviWaiting && joviProbe != null && matches(joviProbe)

    class HomeStartNotice internal constructor(val attempt: Long, val connection: LinkState.Connected, val issue: HomeStartIssue)

    internal fun withHomeStartIssue(attempt: Long, connection: LinkState.Connected, issue: HomeStartIssue?) =
        if (attempt != connectionAttemptId || link !== connection) this
        else copy(homeStartNotice = issue?.let { HomeStartNotice(attempt, connection, it) })

    internal val homeStartIssue get() = homeStartNotice?.takeIf {
        it.attempt == connectionAttemptId && it.connection === link
    }?.issue

    internal val showCarLifeHelp: Boolean get() =
        carLifeRefusedAttempt == connectionAttemptId && link is LinkState.Connected &&
            pipeline.active && pipeline.recordAccepted && pipeline.videoChannelReady &&
            pipeline.screenOwned != false && !pipeline.hasSourceFrame

    internal fun withCarLifeRefusal(attempt: Long, source: String): SessionSnapshot {
        if (attempt <= 0 || attempt != connectionAttemptId || source != "system_carlife" ||
            (link !is LinkState.Negotiating && link !is LinkState.Connected) ||
            carLifeVideoAttempt == attempt || pipeline.active && pipeline.hasSourceFrame) return this
        return copy(carLifeRefusedAttempt = attempt)
    }

    // Sender counters reset on a new screen grant. A startup refusal is obsolete
    // once this source delivered a frame, even if the sender is replaced.
    internal fun withMediaStats(video: VideoStats, audio: AudioStats) = copy(
        video = video,
        audio = audio,
        carLifeRefusedAttempt = carLifeRefusedAttempt?.takeUnless { video.frames > 0 },
        carLifeVideoAttempt = if (video.frames > 0) connectionAttemptId else carLifeVideoAttempt,
    )

    internal fun withPipeline(next: PipelineDiagnostics): SessionSnapshot {
        val received = next.active && next.hasSourceFrame
        return copy(
            pipeline = next,
            joviProbe = joviProbe?.takeIf {
                matches(it) && next.showingVideo && next.generation == it.generation &&
                    next.rebuilds == pipeline.rebuilds && next.writtenFrames >= pipeline.writtenFrames
            },
            carLifeRefusedAttempt = carLifeRefusedAttempt?.takeIf {
                it == connectionAttemptId && next.active && !received &&
                    (!pipeline.active || pipeline.generation == next.generation)
            },
            carLifeVideoAttempt = if (received) connectionAttemptId else carLifeVideoAttempt,
        )
    }

    internal fun withMfiResult(attempt: Long, verified: Boolean): SessionSnapshot {
        if (attempt == 0L || connectionAttemptId != attempt || link !is LinkState.Negotiating ||
            link.mfiRejected == !verified) return this
        return copy(link = link.copy(mfiRejected = !verified))
    }

    internal val homeLink: LinkState get() =
        if (link is LinkState.Negotiating && !link.mfiRejected && link.step == "等待车机开启 CarPlay" &&
            receiverPairingRecovery?.attempt == connectionAttemptId) LinkState.Negotiating("车机身份校验失败")
        else link

    internal fun canResetPairing(recovery: ReceiverPairingRecovery): Boolean =
        (link is LinkState.Idle || link is LinkState.Failed) && recovery.receiver != null &&
            connectionAttemptId == recovery.attempt && receiverPairingRecovery == recovery

    internal fun receiverTargetFor(source: String): VideoReceiverTarget? =
        receiverVideoTarget?.takeIf { it.source == source && (link is LinkState.Connected || link is LinkState.Negotiating) }

    internal fun videoSourceStatusFor(source: String?, peer: String?): VideoSourceStatus? =
        videoSourceStatus?.takeIf {
            peer != null && peer.equals(it.peer, ignoreCase = true) && source == it.source && link is LinkState.Connected
        }

    internal fun clearVideoAssessment() = copy(videoSourceStatus = null, receiverVideoTarget = null,
        joviProbe = null, joviWaiting = false, homeStartNotice = null)
}
