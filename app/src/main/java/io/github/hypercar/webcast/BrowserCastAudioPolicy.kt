package io.github.hypercar.webcast

/**
 * 浏览器投屏音频档位策略（纯 JVM，可单测）。
 *
 * 2026-12-16 实测（Sony XQ-DQ72，自动档）：按视频 lag 每 3s 在 Opus 48/96/160 间来回切换，
 * 10 分钟重建音频 MediaCodec 9 次；每次重建有 ~100–300ms 断音，是「音频偶尔断断续续」的主因。
 * 音频带宽相对视频极小（48–160kbps vs 2.8Mbps），不值得按视频 lag 频繁升降档，因此：
 *  - 自动档 = Opus 96k；只在真实链路停顿（服务端写阻塞/积压切流）时降一档到 48k，20s 冷却；
 *  - 不自动升档（避免锯齿与反复重建编码器）；更低带宽由设置页「省流优先」显式选择（Opus 24k）；
 *  - 新浏览器接入时：当前档位仍落在设置允许范围内就沿用（不重启编码器），否则回到默认档。
 *
 * 2026-12-16 精简：移除 FLAC 与不可达的 Opus 160 / 省流 48k，阶梯只剩 OPUS_24(0)/48(1)/96(2)。
 */
internal data class BrowserCastAudioPreference(val range: IntRange, val defaultIndex: Int, val label: String)

internal object BrowserCastAudioPolicy {
    /** 链停顿降档冷却：给链路恢复留时间，避免连续降档/反复重建。 */
    const val DOWNGRADE_COOLDOWN_MS = 20_000L

    fun preference(setting: String): BrowserCastAudioPreference = when (setting) {
        "low" -> BrowserCastAudioPreference(0..0, 0, "省流优先")
        // 旧版本存过的 "lossless"（已移除）与未知值都回落到自动档。
        else -> BrowserCastAudioPreference(1..2, 2, "自动")
    }

    /**
     * 链路停顿时允许的新档位下标；不降/仍在冷却返回 null。
     *
     * @param currentIndex 当前实际音频档位在阶梯里的下标（0=24k 1=48k 2=96k）
     */
    fun downgradeIndex(
        range: IntRange,
        currentIndex: Int,
        nowMs: Long,
        lastAdjustMs: Long,
        cooldownMs: Long = DOWNGRADE_COOLDOWN_MS,
    ): Int? {
        if (currentIndex <= range.first) return null
        if (nowMs - lastAdjustMs < cooldownMs) return null
        return currentIndex - 1
    }

    /** 新浏览器接入：当前档位仍在设置范围内则沿用（不重建编码器）；否则回落默认档。 */
    fun alignIndex(preference: BrowserCastAudioPreference, currentIndex: Int): Int =
        if (currentIndex in preference.range) currentIndex else preference.defaultIndex
}
