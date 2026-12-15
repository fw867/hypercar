package io.github.hypercar.webcast

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 浏览器文本消息路由、视口重建判定、JSON 转义与 PIN 比较的纯 JVM 覆盖。 */
class BrowserCastProtocolTest {

    private fun kind(text: String): BrowserCastProtocol.Kind {
        val message = BrowserCastProtocol.parse(text)!!
        return BrowserCastProtocol.kind(message)
    }

    @Test fun keyPressAndKeyframeRequestAreDifferentKinds() {
        // P0 回归：按键消息不能再被关键帧分支吞掉。
        assertEquals(BrowserCastProtocol.Kind.KEY, kind("""{"t":"key","k":"home"}"""))
        assertEquals(BrowserCastProtocol.Kind.KEY, kind("""{"t":"key","k":"back"}"""))
        assertEquals(BrowserCastProtocol.Kind.KEYFRAME, kind("""{"t":"keyframe"}"""))
        assertFalse(BrowserCastProtocol.isKeyframeRequest("""{"t":"key","k":"home"}"""))
        assertTrue(BrowserCastProtocol.isKeyframeRequest("""{"t":"keyframe"}"""))
    }

    @Test fun otherMessagesRouteByTheirType() {
        assertEquals(BrowserCastProtocol.Kind.HELLO, kind("""{"t":"hello","w":1280,"h":720}"""))
        assertEquals(BrowserCastProtocol.Kind.LAG, kind("""{"t":"lag","ms":210}"""))
        assertEquals(BrowserCastProtocol.Kind.AUDIO_FAIL, kind("""{"t":"audioFail","codec":1}"""))
        assertEquals(BrowserCastProtocol.Kind.MUTE, kind("""{"t":"mute","on":true}"""))
        assertEquals(BrowserCastProtocol.Kind.DIAG, kind("""{"t":"diag","ct":1}"""))
        assertEquals(BrowserCastProtocol.Kind.LOG, kind("""{"t":"log","m":"x"}"""))
        assertEquals(BrowserCastProtocol.Kind.TOUCH, kind("""{"t":"touch","a":"down","x":0.5,"y":0.5}"""))
        assertEquals(BrowserCastProtocol.Kind.PING, kind("""{"t":"ping","ts":1}"""))
        assertEquals(BrowserCastProtocol.Kind.UNKNOWN, kind("""{"t":"whatever"}"""))
        assertEquals(BrowserCastProtocol.Kind.UNKNOWN, kind("""{}"""))
        assertNull(BrowserCastProtocol.parse("not json"))
        assertNull(BrowserCastProtocol.parse(""))
    }

    @Test fun keyframeRequestsAreRateLimited() {
        assertTrue(BrowserCastProtocol.allowKeyframe(nowMs = 1_000L, lastMs = 0L))
        assertFalse(BrowserCastProtocol.allowKeyframe(nowMs = 3_999L, lastMs = 1_000L))
        assertTrue(BrowserCastProtocol.allowKeyframe(nowMs = 4_000L, lastMs = 1_000L))
        // 缺口恢复路径要求更长冷却（5s）。
        assertFalse(BrowserCastProtocol.allowKeyframe(nowMs = 5_000L, lastMs = 1_000L, minIntervalMs = 5_000L))
        assertTrue(BrowserCastProtocol.allowKeyframe(nowMs = 6_000L, lastMs = 1_000L, minIntervalMs = 5_000L))
    }

    @Test fun diagBodyOnlyStripsEnvelope() {
        assertEquals(""""ct":12.5,"fz":0,"br":1""", BrowserCastProtocol.diagBody("""{"t":"diag","ct":12.5,"fz":0,"br":1}"""))
        assertEquals(""""ct":12.5""", BrowserCastProtocol.diagBody("""{"t": "diag", "ct":12.5}"""))
    }

    @Test fun lateFirstHelloAfterFallbackStillTriggersRebuild() {
        // 首连 hello 晚于 400ms：会话已按回退画布 960×540 启动，目标 1280×720 → 必须重建。
        assertTrue(BrowserCastViewport.shouldRebuild(0, 0, 960, 540, 1280, 720, 1280, 720))
        // 还没启动（running=0）：等启动直接读新视口，不需要重建。
        assertFalse(BrowserCastViewport.shouldRebuild(0, 0, 0, 0, 1280, 720, 1280, 720))
        // 已在目标画布上：不重建。
        assertFalse(BrowserCastViewport.shouldRebuild(1280, 720, 1280, 720, 1280, 720, 1280, 720))
        // 尺寸变化：重建。
        assertTrue(BrowserCastViewport.shouldRebuild(1280, 720, 1280, 720, 1080, 1920, 1080, 1920))
        // 回退画布恰好等于目标：不重建。
        assertFalse(BrowserCastViewport.shouldRebuild(0, 0, 960, 540, 1280, 720, 960, 540))
    }

    @Test fun jsonEscapingKeepsMessagesParseable() {
        assertEquals("""a\"b\\c\nd""", WebCastJson.quote("""a"b\c""" + "\n" + "d"))
        val raw = "建屏失败: \"quote\" & \\slash\\\n第二行\t\b\u0001"
        val error = JSONObject(WebCastJson.error(raw))
        assertEquals("error", error.getString("t"))
        assertEquals(raw, error.getString("m"))
        val audio = JSONObject(WebCastJson.audio("Opus \"96k\""))
        assertEquals("Opus \"96k\"", audio.getString("label"))
    }

    @Test fun pinComparisonIsExactAndRejectsEmptyExpected() {
        assertTrue(WebCastJson.pinEquals("123456", "123456"))
        assertFalse(WebCastJson.pinEquals("123456", "123457"))
        assertFalse(WebCastJson.pinEquals("123456", "12345"))
        assertFalse(WebCastJson.pinEquals("123456", "1234567"))
        assertFalse(WebCastJson.pinEquals("", "123456"))
        assertFalse(WebCastJson.pinEquals("", ""))
    }
}
