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
        assertEquals(1..2, BrowserCastAudioPolicy.preference("auto").range)
        assertEquals(2, BrowserCastAudioPolicy.preference("auto").defaultIndex)
        assertEquals(0..0, BrowserCastAudioPolicy.preference("low").range)
        assertEquals(0, BrowserCastAudioPolicy.preference("low").defaultIndex)
        // 已移除的 lossless（FLAC）与未知值都回落到自动档，避免旧偏好让投屏无声。
        assertEquals(1..2, BrowserCastAudioPolicy.preference("lossless").range)
        assertEquals(2, BrowserCastAudioPolicy.preference("lossless").defaultIndex)
        assertEquals(1..2, BrowserCastAudioPolicy.preference("bogus").range)
    }

    @Test
    fun downgradeOnlyWhenAboveRangeFloorAndRespectsCooldown() {
        val auto = BrowserCastAudioPolicy.preference("auto").range
        // 96k(2) → 48k(1)
        assertEquals(1, BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 2, nowMs = 100_000, lastAdjustMs = 0))
        // 已在最低档（48k）：不再降
        assertNull(BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 1, nowMs = 100_000, lastAdjustMs = 0))
        // 冷却期内：不降（避免连续重建编码器/锯齿）
        assertNull(BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 2, nowMs = 100_000, lastAdjustMs = 90_000))
        // 冷却结束：可降
        assertEquals(1, BrowserCastAudioPolicy.downgradeIndex(auto, currentIndex = 2, nowMs = 120_000, lastAdjustMs = 90_000))
        // 省流档只有 24k(0)，没有更低档
        assertNull(BrowserCastAudioPolicy.downgradeIndex(0..0, currentIndex = 0, nowMs = 100_000, lastAdjustMs = 0))
    }

    @Test
    fun newClientKeepsCurrentModeWhenStillAllowed() {
        val auto = BrowserCastAudioPolicy.preference("auto")
        assertEquals("自动档 96k 仍合法：沿用，不重建音频编码器", 2, BrowserCastAudioPolicy.alignIndex(auto, 2))
        assertEquals("自动档 48k 仍合法：沿用", 1, BrowserCastAudioPolicy.alignIndex(auto, 1))
        assertEquals("当前档位超出新设置范围：回默认 96k", 2, BrowserCastAudioPolicy.alignIndex(auto, 3))
        assertEquals("未知/未初始化档位：回默认", 2, BrowserCastAudioPolicy.alignIndex(auto, -1))
        val low = BrowserCastAudioPolicy.preference("low")
        assertEquals("省流档 24k 合法：沿用", 0, BrowserCastAudioPolicy.alignIndex(low, 0))
        assertEquals("从自动档 96k 切到省流：回默认 24k", 0, BrowserCastAudioPolicy.alignIndex(low, 2))
    }
}
