package io.github.hypercar.webcast

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * 浏览器 → 手机文本消息的解析、分类与纯函数辅助（不依赖 Android，可在 JVM 单测覆盖）。
 *
 * 为什么不能用子串匹配：按键消息 `{"t":"key","k":"home"}` 与「请求关键帧」消息都含 `"key"`，
 * 一次 `contains("\"t\":\"key\"")` 就能把主页 / 返回 / 方向键全部吞掉（真实回归）。
 * 现在统一用 [JSONObject] 解析，按 `t` 精确分发；请求关键帧使用独立类型 `keyframe`。
 */
internal object BrowserCastProtocol {
    enum class Kind { HELLO, LAG, AUDIO_FAIL, MUTE, DIAG, LOG, KEYFRAME, KEY, TOUCH, PING, UNKNOWN }

    /** 服务端对 `keyframe` 请求的限流间隔。 */
    const val KEYFRAME_MIN_INTERVAL_MS = 3_000L

    fun parse(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    fun kind(message: JSONObject): Kind = when (message.optString("t")) {
        "hello" -> Kind.HELLO
        "lag" -> Kind.LAG
        "audioFail" -> Kind.AUDIO_FAIL
        "mute" -> Kind.MUTE
        "diag" -> Kind.DIAG
        "log" -> Kind.LOG
        "keyframe" -> Kind.KEYFRAME
        "key" -> Kind.KEY
        "touch" -> Kind.TOUCH
        "ping" -> Kind.PING
        else -> Kind.UNKNOWN
    }

    /** 同一窗口内只放行一次关键帧请求（间隔可定制：客户端 keyframe 3s、缺口恢复 5s）。 */
    fun allowKeyframe(nowMs: Long, lastMs: Long, minIntervalMs: Long = KEYFRAME_MIN_INTERVAL_MS): Boolean =
        lastMs == 0L || nowMs - lastMs >= minIntervalMs

    /** `diag` 日志正文：去掉 `{"t":"diag",` 前缀与结尾 `}`，保留字段顺序便于离线脚本解析。 */
    fun diagBody(raw: String): String = raw
        .removePrefix("{\"t\":\"diag\",")
        .removePrefix("{\"t\": \"diag\", ")
        .removeSuffix("}")

    fun isKeyframeRequest(raw: String): Boolean = parse(raw)?.let { kind(it) == Kind.KEYFRAME } ?: false
}

/** 视口重建判定（纯函数）：覆盖「首连回退画布后迟到 hello」与常规尺寸变化。 */
internal object BrowserCastViewport {
    /**
     * @param previousW/previousH 上一次收到的 hello 尺寸（0 表示还没收到过）
     * @param runningW/runningH 正在运行的会话实际使用的画布（0 表示会话未就绪）
     * @param newW/newH 本次 hello 上报的尺寸
     * @param desiredW/desiredH 按本次 hello 算出的目标画布
     */
    fun shouldRebuild(
        previousW: Int,
        previousH: Int,
        runningW: Int,
        runningH: Int,
        newW: Int,
        newH: Int,
        desiredW: Int,
        desiredH: Int,
    ): Boolean {
        val sizeChanged = previousW > 0 && previousH > 0 &&
            (kotlin.math.abs(newW - previousW) > 8 || kotlin.math.abs(newH - previousH) > 8)
        // 关键：previousW == 0（首连 hello 晚于 400ms 等待）时，如果会话已经按回退画布启动，
        // 只要运行中的画布与目标不一致就必须重建，不能因为「没有上一份尺寸」而跳过。
        val fallbackInUse = runningW > 0 && runningH > 0 &&
            (kotlin.math.abs(desiredW - runningW) > 8 || kotlin.math.abs(desiredH - runningH) > 8)
        return sizeChanged || fallbackInUse
    }
}

/** 手拼 JSON 的安全转义（纯 JVM；`WebCastHub` 下发 error / audio 文本时使用）。 */
internal object WebCastJson {
    fun quote(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') {
                    out.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
        return out.toString()
    }

    fun error(message: String): String = "{\"t\":\"error\",\"m\":\"" + quote(message) + "\"}"

    fun audio(label: String): String = "{\"t\":\"audio\",\"label\":\"" + quote(label) + "\"}"

    /** PIN 比较使用常量时间，避免计时侧信道；空 PIN 一律拒绝。 */
    fun pinEquals(expected: String, candidate: String): Boolean =
        expected.isNotEmpty() && MessageDigest.isEqual(candidate.toByteArray(), expected.toByteArray())
}
