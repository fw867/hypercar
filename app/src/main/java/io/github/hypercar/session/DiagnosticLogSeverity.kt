package io.github.hypercar.session

/** Shared by the bounded writer and the diagnostics page, including restored plain-text rows. */
internal object DiagnosticLogSeverity {
    // Inspect each field independently. "failed=0 error=42" still reports the second failure.
    private val emptyValue = Regex(
        """\s*+(?:(?:[:：=]|为)\s*+)?(?:0[xX]0+|0+(?:\.0+)?%?|false|null|none|n/a|na|ok|无|\[(?:none)?])(?=$|[\s,;，；。)}\]/]|[.](?!\d))""",
        RegexOption.IGNORE_CASE,
    )
    // Negotiating without an optional instrument display is a normal receiver capability.
    private val optionalDisplay = Regex("""rejected=(?:peer_did_not_enable_alt_screen|no_type111_display)(?=\s|$)""")
    private val failure = Regex(
        """(?<![a-zA-Z0-9_])(?:failed|rejected|error)(?![a-zA-Z0-9_])|Exception|(?:失败|异常|错误|(?<!原)(?<!默认)超时(?!时间|阈值|配置|设置))(?:次数|计数|数量|数|码)?""",
        RegexOption.IGNORE_CASE,
    )
    private val fatal = Regex("""\b(?:PANIC|FATAL|CRASH)\b""")

    // Producers only check a leading level. Avoid searching full media payloads on the hot path.
    fun leadingLevel(text: String): Char? {
        val line = text.trimStart()
        if (line.isEmpty()) return null
        val bracket = line[0] == '['
        val index = if (bracket) 1 else 0
        val level = line.getOrNull(index) ?: return null
        if (!bracket && level.uppercaseChar() in "EWID" && (line.length == 1 || line[1].isWhitespace()))
            return level.uppercaseChar()
        if (level !in "EWID") return null
        val next = line.getOrNull(index + 2)
        return when (line.getOrNull(index + 1)) {
            ']' -> level
            '/' -> level.takeUnless { next == '/' }
            ':' -> level.takeUnless { next == '/' || next == '\\' }
            else -> null
        }
    }

    fun isCritical(text: String): Boolean {
        if (text.startsWith("SESSION 失败:") || text.startsWith("CRASH|") ||
            text.startsWith("!!! CRASH") || "Fatal signal" in text) return true
        if ("PANIC" !in text && "FATAL" !in text && "CRASH" !in text) return false
        return hasFailure(text, fatal)
    }

    fun isFailure(text: String): Boolean {
        if ("无法" in text || "✗" in text || "❌" in text || "对端 EOF" in text || "timed out" in text) return true
        // Keep the high-frequency path free of pattern matching for ordinary media statistics.
        if ("失败" !in text && "异常" !in text && "错误" !in text && "超时" !in text &&
            "Exception" !in text && "failed" !in text && "rejected" !in text && "error" !in text &&
            "ERROR" !in text && "FAILED" !in text && "Error" !in text && "Failed" !in text &&
            "Rejected" !in text && "REJECTED" !in text) return false
        return hasFailure(text, failure)
    }

    private fun hasFailure(text: String, pattern: Regex): Boolean {
        var match = pattern.find(text)
        while (match != null) {
            val start = match.range.first
            val end = match.range.last + 1
            if (!emptyValue.matchesAt(text, end) &&
                !text.regionMatches(start - 3, "no ", 0, 3, ignoreCase = true) &&
                !text.regionMatches(start - 2, "没有", 0, 2) &&
                (start == 0 || text[start - 1] !in "无未") &&
                !(text.startsWith("CLUSTER: RTSP#") && optionalDisplay.matchesAt(text, start))
            ) return true
            match = match.next()
        }
        return false
    }
}
