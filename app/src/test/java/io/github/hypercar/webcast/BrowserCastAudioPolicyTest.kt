package io.github.hypercar.webcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 音频档位策略（2026-12-16 修「音频偶尔断断续续」）：
 * 只在真实链路停顿时降一档、有冷却、不自动升档；新浏览器接入沿用合法档位避免重启音频编码器。
 */
class BrowserCastAudioPolicyTest {

    @Test
    fun preferenceMapsSettings() {
        assertEquals(1..3, BrowserCastAudioPolicy.preference("auto").range)
        assertEquals(2, BrowserCastAudioPolicy.preference("auto").defaultIndex)
        assertEquals(4..4, BrowserCastAudioPolicy.preference("lossless").range)
        assertEquals(4, BrowserCastAudioPolicy.preference("lossless").defaultIndex)
        assertEquals(0..1, BrowserCastAudioPolicy.preference("low").range)
        assertEquals(0, BrowserCastAudioPolicy.preference("low").defaultIndex)
    }

    @Test
    fun downgradeOnlyWhenAboveRangeFloorAndRespectsCooldown() {
        val auto = BrowserCastAudioPolicy.preference("auto").range
        // 96k(2) → 48k(1)
        assertEquals(1, BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 2, nowMs = 100_000, lastAdjustMs = 0))
        // 已在最低档：不再降
        assertNull(BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 1, nowMs = 100_000, lastAdjustMs = 0))
        // 冷却期内：不降（避免连续重建编码器/锯齿）
        assertNull(BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 3, nowMs = 100_000, lastAdjustMs = 90_000))
        // 冷却结束：可降
        assertEquals(2, BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 3, nowMs = 120_000, lastAdjustMs = 90_000))
        // 无损/省流范围也受 floor 约束
        assertNull(BrowserCastAudioPolicy.downgradeIndex(4..4, currentIndex = 4, nowMs = 100_000, lastAdjustMs = 0))
        assertNull(BrowserCastAudioPolicy.downgradeIndex(0..1, currentIndex = 0, nowMs = 100_000, lastAdjustMs = 0))
    }

    @Test
    fun newClientKeepsCurrentModeWhenStillAllowed() {
        val auto = BrowserCastAudioPolicy.preference("auto")
        assertEquals("自动档 96k 仍合法：沿用，不重建音频编码器", 2, BrowserCastAudioPolicy.alignIndex(auto, 2))
        assertEquals("自动档 160k 仍合法：沿用", 3, BrowserCastAudioPolicy.alignIndex(auto, 3))
        assertEquals("当前档位超出新设置范围：回默认 96k", 2, BrowserCastAudioPolicy.alignIndex(auto, 4))
        assertEquals("未知/未初始化档位：回默认", 2, BrowserCastAudioPolicy.alignIndex(auto, -1))
        val lossless = BrowserCastAudioPolicy.preference("lossless")
        assertEquals("无损档仍合法：沿用 FLAC，不因刷新页面反复重建", 4, BrowserCastAudioPolicy.alignIndex(lossless, 4))
        assertEquals(4, BrowserCastAudioPolicy.alignIndex(lossless, 2))
    }
}
