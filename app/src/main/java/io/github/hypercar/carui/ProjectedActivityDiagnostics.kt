package io.github.hypercar.carui

internal object ProjectedActivityDiagnostics {
    private val displayHeader = Regex("""^\s*Display\s+#(\d+)\b""")
    private val activityHeader = Regex("""^\s*\*\s+Hist\s+#\d+:\s+ActivityRecord\{\S+\s+u\d+\s+(\S+)""")
    private val taskHeader = Regex("""^\s*\*\s+Task\{""")
    private val nowVisible = Regex("""\bnowVisible=(true|false)\b""")
    private val visibleRequested = Regex("""\bmVisibleRequested=(true|false)\b""")

    fun describe(dump: String, displayId: Int): String {
        val displayLines = dump.lineSequence()
            .dropWhile { displayHeader.find(it)?.groupValues?.get(1)?.toIntOrNull() != displayId }
            .drop(1)
            .takeWhile { !displayHeader.containsMatchIn(it) }
            .iterator()
        while (displayLines.hasNext()) {
            val component = activityHeader.find(displayLines.next())?.groupValues?.get(1) ?: continue
            var drawn = "unknown"
            var requested = "unknown"
            while (displayLines.hasNext()) {
                val line = displayLines.next()
                if (activityHeader.containsMatchIn(line) || taskHeader.containsMatchIn(line)) break
                nowVisible.find(line)?.let { drawn = it.groupValues[1] }
                visibleRequested.find(line)?.let { requested = it.groupValues[1] }
            }
            return "topActivity=$component nowVisible=$drawn visibleRequested=$requested"
        }
        return "topActivity=unknown visibility=unknown"
    }
}
