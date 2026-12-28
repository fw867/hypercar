package io.github.hypercar.carui

internal fun ReceiverUiState.permitsMapFocus(now: ReceiverUiState) =
    session == now.session && mediaVisibilityRevision == now.mediaVisibilityRevision &&
        now.screenOwned != false && !now.limits.blockMapApp

/** The shell calls back just before focusing. Even the check itself can outlive its budget. */
internal class MapFocusDeadline(val issued: Long) {
    fun fresh(now: Long) = now - issued in 0L..750L
    fun permits(now: () -> Long, current: () -> Boolean) =
        fresh(now()) && current() && fresh(now())
}

/** Evidence is local to one display. An IME client on another display is normal for an idle keyboard. */
internal data class LockedMapInput(
    val display: Int, val provider: MapProvider, val task: Int?, val window: String, val dispatcher: String,
    val request: String, val mapFrozen: Boolean?, val imeFrozen: Boolean?, val keyboardOnMap: Boolean,
    val imeShowing: Boolean?, val otherEditor: Boolean, val route: MapImeSnapshot.Route,
) {
    val summary get() = "wm=$window input=$dispatcher request=$request task=$task " +
        "mapFrozen=${mapFrozen ?: "unknown"} imeFrozen=${imeFrozen ?: "unknown"} " +
        "imeShowing=${imeShowing ?: "unknown"} otherEditor=$otherEditor mapKeyboard=$keyboardOnMap ${route.summary}"

    val lostFocus get() = display > 0 && task != null && task > 0 && mapFrozen == false &&
        imeFrozen == false && imeShowing == false && !otherEditor && route.allowsMapFocus(display) && dispatcher == "none" &&
        (window == "none" && (request == "none" || request in failedRequests) ||
            window == "map" && request in failedRequests)

    fun confirmedTask(next: LockedMapInput): Int? =
        task.takeIf { lostFocus && next == this }

    companion object {
        private val failedRequests = setOf("NO_WINDOW", "NOT_VISIBLE", "NOT_FOCUSABLE")
        private val header = Regex("""Display: mDisplayId=(\d+)\b""")
        private val activity = Regex("""ActivityRecord\{[^}]*?\bu\d+ ([\w.]+)/[\w.$]+ t(\d+)\b""")
        private val result = Regex(""" result='([A-Z_]+)'""")

        // Only a fixed package from the enum and a positive numeric display can enter the command.
        // Skip IMMS on a frozen/unknown keyboard. Never retain raw payloads or input history.
        fun probe(id: Int, provider: MapProvider): String {
            require(id > 0)
            return """
                frozen() {
                    case "$(cmd activity isfrozen "${'$'}1" 2>/dev/null)" in
                        true) echo true;; false) echo false;; *) echo unknown;;
                    esac
                }
                ime=$(settings get secure default_input_method)
                pkg=${'$'}{ime%%/*}
                case "${'$'}pkg" in *[!a-zA-Z0-9_.]*|""|.*) pkg="";; esac
                echo "mapFrozen=$(frozen ${provider.packageName})"
                dumpsys -t 1 window displays | grep -E 'Display: mDisplayId=|mCurrentFocus=|mImeInputTarget=|mInputMethodTarget=|mIsImeShowing='
                echo '#INPUT'
                dumpsys -t 1 input | sed -n '/^ *FocusedApplications:/,/^ *FocusRequests:/p; /^ *displayId=$id, name=.* result=/p' | grep -E '^ *(FocusedApplications:|FocusedWindows:|FocusRequests:|displayId=$id,)'
                if [ -n "${'$'}pkg" ] && [ "$(settings get secure default_input_method)" = "${'$'}ime" ]; then
                    state=$(frozen "${'$'}pkg")
                    if [ "${'$'}state" = false ]; then
                        dumpsys -t 1 input_method | grep -E '^[[:space:]]*(mCurClient|mShowRequested|mInputShown|mCurTokenDisplayId|mDisplayIdToShowIme|mCurDisplayId|mSelectedDisplayId)='
                    fi
                    if [ "$(settings get secure default_input_method)" = "${'$'}ime" ]; then echo "imeFrozen=${'$'}state"; fi
                fi
                echo '#END'
            """.trimIndent()
        }

        fun parse(id: Int, provider: MapProvider, dump: String): LockedMapInput {
            val wm = dump.substringBefore("#INPUT")
            val lines = wm.lineSequence().map { it.trim() }.toList()
            val fields = lines.dropWhile { header.find(it)?.groupValues?.get(1) != id.toString() }
                .drop(1).takeWhile { !header.containsMatchIn(it) }
            fun List<String>.field(key: String) = singleOrNull { it.startsWith("$key=") }?.substringAfter('=')
            val focus = fields.field("mCurrentFocus")
            val pkg = provider.packageName
            val window = when {
                focus == "null" -> "none"
                focus == null || !focus.startsWith("Window{") -> "unknown"
                " $pkg/" in focus -> "map"
                else -> "other"
            }
            val input = dump.substringAfter("#INPUT", "").lineSequence().map { it.trim() }.toList()
            val apps = input.indexOfFirst { it.startsWith("FocusedApplications:") }
            val windows = input.indexOfFirst { it.startsWith("FocusedWindows:") }
            val requests = input.indexOfFirst { it.startsWith("FocusRequests:") }
            val complete = apps >= 0 && windows > apps && requests > windows && input.lastOrNull() == "#END" &&
                input.count { it.startsWith("FocusedWindows:") } == 1 &&
                lines.count { header.find(it)?.groupValues?.get(1) == id.toString() } == 1
            fun section(start: Int, end: Int) = if (complete) input.subList(start + 1, end)
                .filter { it.startsWith("displayId=$id,") } else emptyList()
            val app = section(apps, windows).singleOrNull()?.let { activity.find(it) }
            val task = app?.takeIf { it.groupValues[1] == pkg }?.groupValues?.get(2)?.toIntOrNull()
            val focused = section(windows, requests)
            val dispatcher = when {
                !complete -> "unknown"
                focused.isEmpty() -> "none"
                focused.singleOrNull()?.contains(" $pkg/") == true -> "map"
                else -> "other"
            }
            val pending = section(requests, input.size)
            val request = if (complete && pending.isEmpty()) "none" else
                pending.singleOrNull()?.takeIf {
                    " $pkg/" in it || window == "none" && dispatcher == "none" && task != null &&
                        " name='<null>'" in it && result.find(it)?.groupValues?.get(1) == "NO_WINDOW"
                }
                    ?.let { result.find(it)?.groupValues?.get(1) }
                    ?.takeIf { it == "OK" || it in failedRequests } ?: "unknown"
            val imeFrozen = input.field("imeFrozen")?.toBooleanStrictOrNull()
            var panel: Int? = null
            val otherEditor = lines.any { line ->
                header.find(line)?.let { panel = it.groupValues[1].toIntOrNull() }
                // The lock screen keeps a target even when there is no active editor.
                // An actual IME, remote client/token or another app still vetoes focus.
                val target = line.startsWith("mImeInputTarget=Window{") || line.startsWith("mInputMethodTarget=Window{")
                val shade = panel == 0 && line.endsWith(" NotificationShade}")
                panel != id && (line == "mIsImeShowing=true" || target && !shade)
            }
            return LockedMapInput(id, provider, task, window, dispatcher, request,
                lines.field("mapFrozen")?.toBooleanStrictOrNull(), imeFrozen,
                imeFrozen == true && MapImeSnapshot.frozenOnMap(id, provider, wm),
                fields.field("mIsImeShowing")?.toBooleanStrictOrNull(), otherEditor, MapImeSnapshot.route(dump))
        }
    }
}

/** One independent throttle per output. A new DOWN invalidates only delayed checks, never queued edges. */
internal class MapInputWatch {
    @Volatile private var latest = 0L
    private var nextProbe = 0L
    private var nextRecovery = 0L
    private var recovered = 0L
    private var nextSuccessLog = 0L
    private var nextFailureLog = 0L
    private var cycle = -1L

    @Synchronized fun begin(screenCycle: Long): Long {
        if (screenCycle != cycle) {
            cycle = screenCycle
            nextProbe = 0
            nextSuccessLog = 0
            nextFailureLog = 0
        }
        return ++latest
    }

    fun current(sequence: Long) = latest == sequence

    @Synchronized fun logEdge(now: Long, ok: Boolean): Boolean {
        if (now < (if (ok) nextSuccessLog else nextFailureLog)) return false
        if (ok) nextSuccessLog = now + 3_000 else nextFailureLog = now + 1_000
        return true
    }

    @Synchronized fun probe(sequence: Long, now: Long): Boolean {
        if (!current(sequence) || now < nextProbe) return false
        nextProbe = now + 3_000
        return true
    }

    @Synchronized fun recover(sequence: Long, now: Long): Boolean {
        if (!current(sequence) || recovered == sequence || now < nextRecovery) return false
        recovered = sequence
        nextRecovery = now + 15_000
        return true
    }
}
