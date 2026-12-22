package io.github.hypercar.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiagnosticsLogTest {
    @Test fun unprefixedFailuresAndRestoredCrashesShowAnErrorTagWithoutChangingTheText() {
        for (line in listOf(
            "SESSION 失败: 无法建立连接", "BT-DISCOVERY: 注册失败", "CLUSTER: 首帧超时",
            "RTSP#1 ERROR CSeq=3", "AUTH-SETUP: failed", "MEDIA: error=42",
            "NET: java.io.IOException", "RTSP#1 /info rejected=peer_did_not_enable",
            "VIDEO: failed=0 error=42", "错误数为 0，连接失败", "MEDIA: error=0.25",
            "AUDIO: error: 0x01", "WIFI: 未超时，认证失败",
            "CRASH| Fatal signal 11", "!!! CRASH（线程 main）", "PANIC at worker",
        )) {
            assertEquals(line, ParsedLogLine('E', line), parseLogLine(line))
        }
    }

    @Test fun optionalDisplayStatusDoesNotHideActualRejectionsOrOtherErrors() {
        val info = "CLUSTER: RTSP#1 /info rejected="
        val unsupported = info + "peer_did_not_enable_alt_screen"
        assertNull(parseLogLine(unsupported).level)
        assertNull(parseLogLine(info + "no_type111_display").level)
        assertEquals('E', parseLogLine(info + "initial_view_invalid_safe_area_rect").level)
        assertEquals('E', parseLogLine("$unsupported error=42").level)
        assertEquals('E', parseLogLine("[E] $unsupported").level)
    }

    @Test fun explicitLevelWinsOverKeywords() {
        assertEquals(ParsedLogLine('E', "Audio: lost"), parseLogLine("E/Audio: lost"))
        assertEquals(ParsedLogLine('E', "lost"), parseLogLine("[E] lost"))
        assertEquals('W', parseLogLine("W/Audio: 等待超时，准备重试").level)
        assertEquals('I', parseLogLine("[I] previous attempt failed").level)
        assertEquals('D', parseLogLine("D: 调试").level)
    }

    @Test fun normalPlaybackAndZeroErrorCountersStayNeutral() {
        for (line in listOf(
            "CARUI: 启动 ok display=43 flags=0xb88 rejected=[none]",
            "AUDIO: paused=false rejectedMediaSamples=0 owner=true",
            "NAV: error=0; failed=false rejected=0", "VIDEO: ERROR=0 FAILED=0",
            "MEDIA: error: 0 failed = false rejected: []",
            "NET: ERROR=0x0000, FAILED = 0.0", "VIDEO: error = null rejected=NA",
            "NET: 无异常，未超时，错误数为 0", "重连失败次数：0，超时设置 30s",
            "SESSION 失败次数=0", "NET: Error=0.0% 错误码为 0。", "AUDIO: no error", "PANIC=0 FATAL=false CRASH=0",
            "AUDIO: lastException=null", "LOG: E:\\Downloads\\logs", "E:/HyperCar/file", "E=0",
            "CORE: first IDR ready", "SPIKE: [CARUI-MAP] fps=30",
            "LOG: ⚠ 已折叠 5 条重复日志", "===== HyperCar 启动 =====",
        )) assertNull(line, parseLogLine(line).level)
    }
}
