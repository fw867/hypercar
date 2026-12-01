package io.github.hypercar.carui

internal object ProjectedActivityDiagnostics {
    private val displayHeader = Regex("""^\s*Display\s+#(\d+)\b""")
    private val activityHeader = Regex("""^\s*\*\s+Hist\s+#\d+:\s+ActivityRecord\{\S+\s+u\d+\s+(\S+)""")
    private val taskHeader = Regex("""^\s*\*\s+Task\{""")
    private val nowVisible = Regex("""\bnowVisible=(true|false)\b""")
    private val visibleRequested = Regex("""\bmVisibleRequested=(true|false)\b""")
    private val windowHeader = Regex("""(?m)^[ \t]*Window #\d+ Window\{""")
    private val windowDisplay = Regex("""(?m)^\s*mDisplayId=(\d+)\b""")
    private val windowVisibility = Regex("""(?m)^\s*isVisible=(true|false)\b""")
    private val windowTitle = Regex("""^\S+ u\d+ (.+?)\}:""")
    private val component = Regex("""[A-Za-z][\w]*(?:\.[\w]+)+/[\w.$]+""")
    private val windowOwner = Regex("""(?m)^\s*mOwnerUid=[^\n]*?\bpackage=([\w.]+)\b""")
    private val windowType = Regex("""\bty=([A-Z_0-9]+)\b""")

    /** WindowManager lists windows in descending Z order, including non-activity overlays. */
    fun describeWindow(dump: String, displayId: Int): String {
        for (window in windowHeader.splitToSequence(dump).drop(1)) {
            if (windowDisplay.find(window)?.groupValues?.get(1)?.toIntOrNull() != displayId) continue
            when (windowVisibility.find(window)?.groupValues?.get(1)) {
                "false" -> continue
                "true" -> Unit
                else -> break
            }
            val title = windowTitle.find(window)?.groupValues?.get(1).orEmpty()
            val label = when {
                component.matches(title) -> title
                title in setOf("KeyguardPresentation", "Keyguard", "NotificationShade", "StatusBar", "NavigationBar") -> title
                else -> "unnamed"
            }
            val owner = windowOwner.find(window)?.groupValues?.get(1) ?: "unknown"
            val type = windowType.find(window)?.groupValues?.get(1) ?: "unknown"
            return "topWindow=$label owner=$owner type=$type"
        }
        return "topWindow=unknown"
    }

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
