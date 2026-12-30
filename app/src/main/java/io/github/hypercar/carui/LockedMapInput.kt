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

/** Media package names can originate in a user-selected app. Never interpolate an intent or a component. */
internal data class ProjectionInputTarget(val packageName: String, val map: MapProvider? = null) {
    init {
        require(packageName.length <= 255 && packagePattern.matches(packageName))
        require(map == null || map.packageName == packageName)
    }

    companion object {
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:[.][a-zA-Z][a-zA-Z0-9_]*)*")
        fun media(pkg: String) = if (pkg.length <= 255 && packagePattern.matches(pkg)) ProjectionInputTarget(pkg) else null
    }
}

/** Evidence is local to one display. An IME client on another display is normal for an idle keyboard. */
internal data class LockedMapInput(
    val display: Int, val target: ProjectionInputTarget, val task: Int?, val window: String, val dispatcher: String,
    val request: String, val mapFrozen: Boolean?, val imeFrozen: Boolean?, val keyboardOnMap: Boolean,
    val imeShowing: Boolean?, val otherEditor: Boolean, val route: MapImeSnapshot.Route,
    private val process: Int?, private val imeProcess: Int?,
    private val width: Int?, private val height: Int?, private val dispatchEnabled: Boolean?,
    private val dispatchFrozen: Boolean?,
) {
    val summary get() = "wm=$window input=$dispatcher request=$request task=$task " +
        "${if (target.map == null) "app" else "map"}Frozen=${mapFrozen ?: "unknown"} imeFrozen=${imeFrozen ?: "unknown"} " +
        "processFallback=${process != null} imeProcessFallback=${imeProcess != null} " +
        "imeShowing=${imeShowing ?: "unknown"} otherEditor=$otherEditor mapKeyboard=$keyboardOnMap ${route.summary} " +
        "dispatchEnabled=${dispatchEnabled ?: "unknown"} dispatchFrozen=${dispatchFrozen ?: "unknown"}"

    // Never export touch coordinates (the target may be a keyboard), or fall back to display 0.
    fun geometry(x: Float, y: Float): String {
        if (width == null || height == null || !x.isFinite() || !y.isFinite()) return "geometry=unknown"
        return "geometry=${width}x$height downInBounds=${x >= 0 && x < width && y >= 0 && y < height}"
    }

    val lostFocus get() = dispatchEnabled != false && dispatchFrozen != true &&
        display > 0 && task != null && task > 0 && mapFrozen == false &&
        imeFrozen == false && imeShowing == false && !otherEditor && route.allowsMapFocus(display) && dispatcher == "none" &&
        (window == "none" && (request == "none" || request in failedRequests) ||
            window == (if (target.map != null) "map" else "app") && request in failedRequests)

    fun confirmedTask(next: LockedMapInput): Int? =
        task.takeIf { lostFocus && next == this }

    companion object {
        private val failedRequests = setOf("NO_WINDOW", "NOT_VISIBLE", "NOT_FOCUSABLE")
        private val header = Regex("""Display: mDisplayId=(\d+)\b""")
        private val dimensions = Regex("""(?:^|\s)cur=(\d+)x(\d+)\b""")
        private val activity = Regex("""ActivityRecord\{[^}]*?\bu\d+ ([\w.]+)/[\w.$]+ t(\d+)\b""")
        private val result = Regex(""" result='([A-Z_]+)'""")

        private fun freeze(value: String?): Pair<Boolean?, Int?> {
            value?.toBooleanStrictOrNull()?.let { return it to null }
            // A PID change between otherwise identical samples also retires a focus repair.
            val parts = value?.split(':') ?: return null to null
            if (parts.size != 3 || parts[0] != "process") return null to null
            val pid = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null to null
            return parts[2].toBooleanStrictOrNull() to pid
        }

        // Skip IMMS on a frozen/unknown keyboard. Never retain raw payloads or input history.
        fun probe(id: Int, target: ProjectionInputTarget): String {
            require(id > 0)
            return """
                frozen() {
                    state=$(cmd activity isfrozen "${'$'}1" 2>/dev/null)
                    case "${'$'}state" in true|false) echo "${'$'}state"; return;; esac
                    # Android 14: inspect only the exact main process, never another user's
                    # process, a similarly named app, or a cached service in the same package.
                    pid=$(pidof "${'$'}1" 2>/dev/null)
                    case "${'$'}pid" in ""|*[!0-9]*) echo unknown; return;; esac
                    rows=$(dumpsys -t 1 activity processes "${'$'}1" 2>/dev/null | grep -E '\*APP\*| isFrozen=')
                    matched=no
                    state=unknown
                    while IFS= read -r line; do
                        case "${'$'}line" in
                            *'*APP*'*) case "${'$'}line" in
                                *" ${'$'}pid:${'$'}1/"*) matched=yes;;
                                *) matched=no;;
                            esac;;
                            *' isFrozen='*)
                                if [ "${'$'}matched" = yes ]; then
                                    case "${'$'}state:${'$'}line" in
                                        unknown:*' isFrozen=true') state=true;;
                                        unknown:*' isFrozen=false') state=false;;
                                        *) echo unknown; return;;
                                    esac
                                fi;;
                        esac
                    done <<END_FREEZE
                ${'$'}rows
                END_FREEZE
                    if [ "$(pidof "${'$'}1" 2>/dev/null)" = "${'$'}pid" ]; then echo "process:${'$'}pid:${'$'}state"; else echo unknown; fi
                }
                ime=$(settings get secure default_input_method)
                pkg=${'$'}{ime%%/*}
                case "${'$'}pkg" in *[!a-zA-Z0-9_.]*|""|.*) pkg="";; esac
                echo "mapFrozen=$(frozen ${target.packageName})"
                dumpsys -t 1 window displays | grep -E 'Display: mDisplayId=|mCurrentFocus=|mImeInputTarget=|mInputMethodTarget=|mIsImeShowing=|[[:space:]]cur=[0-9]+x[0-9]+'
                echo '#INPUT'
                dumpsys -t 1 input | sed -n '/^ *DispatchEnabled:/p; /^ *DispatchFrozen:/p; /^ *FocusedApplications:/,/^ *FocusRequests:/p; /^ *displayId=$id, name=.* result=/p' | grep -E '^ *(DispatchEnabled:|DispatchFrozen:|FocusedApplications:|FocusedWindows:|FocusRequests:|displayId=$id,)'
                if [ -n "${'$'}pkg" ] && [ "$(settings get secure default_input_method)" = "${'$'}ime" ]; then
                    state=$(frozen "${'$'}pkg")
                    if [ "${'$'}{state##*:}" = false ]; then
                        dumpsys -t 1 input_method | grep -E '^[[:space:]]*(mCurClient|mShowRequested|mInputShown|mCurTokenDisplayId|mDisplayIdToShowIme|mCurDisplayId|mSelectedDisplayId)='
                    fi
                    if [ "$(settings get secure default_input_method)" = "${'$'}ime" ]; then echo "imeFrozen=${'$'}state"; fi
                fi
                echo '#END'
            """.trimIndent()
        }

        fun parse(id: Int, provider: MapProvider, dump: String) =
            parse(id, ProjectionInputTarget(provider.packageName, provider), dump)

        fun parse(id: Int, target: ProjectionInputTarget, dump: String): LockedMapInput {
            val wm = dump.substringBefore("#INPUT")
            val lines = wm.lineSequence().map { it.trim() }.toList()
            val fields = lines.dropWhile { header.find(it)?.groupValues?.get(1) != id.toString() }
                .drop(1).takeWhile { !header.containsMatchIn(it) }
            fun List<String>.field(key: String) = singleOrNull { it.startsWith("$key=") }?.substringAfter('=')
            val focus = fields.field("mCurrentFocus")
            val pkg = target.packageName
            val role = if (target.map != null) "map" else "app"
            val window = when {
                focus == "null" -> "none"
                focus == null || !focus.startsWith("Window{") -> "unknown"
                " $pkg/" in focus -> role
                else -> "other"
            }
            val input = dump.substringAfter("#INPUT", "").trimEnd().lineSequence().map { it.trim() }.toList()
            val apps = input.indexOfFirst { it.startsWith("FocusedApplications:") }
            val windows = input.indexOfFirst { it.startsWith("FocusedWindows:") }
            val requests = input.indexOfFirst { it.startsWith("FocusRequests:") }
            val complete = apps >= 0 && windows > apps && requests > windows && input.lastOrNull() == "#END" &&
                input.count { it.startsWith("FocusedApplications:") } == 1 &&
                input.count { it.startsWith("FocusRequests:") } == 1 &&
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
                focused.singleOrNull()?.contains(" $pkg/") == true -> role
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
            val (frozen, process) = freeze(lines.field("mapFrozen"))
            val (imeFrozen, imeProcess) = freeze(input.field("imeFrozen"))
            val size = if (complete && id > 0) {
                fields.asSequence().flatMap { dimensions.findAll(it) }.singleOrNull()
            } else null
            fun dimension(index: Int) = size?.groupValues?.get(index)?.toIntOrNull()?.takeIf { it > 0 }
            fun flag(name: String) = input.singleOrNull { it.startsWith("$name:") }
                ?.substringAfter(':')?.trim()?.lowercase()?.toBooleanStrictOrNull()
            var panel: Int? = null
            val otherEditor = lines.any { line ->
                header.find(line)?.let { panel = it.groupValues[1].toIntOrNull() }
                // The lock screen keeps a target even when there is no active editor.
                // An actual IME, remote client/token or another app still vetoes focus.
                val editor = line.startsWith("mImeInputTarget=Window{") || line.startsWith("mInputMethodTarget=Window{")
                val shade = panel == 0 && line.endsWith(" NotificationShade}")
                panel != id && (line == "mIsImeShowing=true" || editor && !shade)
            }
            return LockedMapInput(id, target, task, window, dispatcher, request,
                frozen, imeFrozen,
                imeFrozen == true && target.map != null && MapImeSnapshot.frozenOnMap(id, target.map, wm),
                fields.field("mIsImeShowing")?.toBooleanStrictOrNull(), otherEditor, MapImeSnapshot.route(dump),
                process, imeProcess, dimension(1), dimension(2), flag("DispatchEnabled"), flag("DispatchFrozen"))
        }
    }
}

/** One independent throttle per output. A new DOWN invalidates only delayed checks, never queued edges. */
internal class MapInputWatch {
    @Volatile private var latest = 0L
    private var nextCompletion = 0L
    private var nextProbe = 0L
    private var nextRecovery = 0L
    private var recovered = 0L
    private var nextSuccessLog = 0L
    private var nextDownLog = 0L
    private var nextFailureLog = 0L
    private var cycle = -1L

    @Synchronized fun begin(screenCycle: Long): Long {
        if (screenCycle != cycle) {
            cycle = screenCycle
            nextCompletion = 0
            nextProbe = 0
            nextSuccessLog = 0
            nextDownLog = 0
            nextFailureLog = 0
        }
        return ++latest
    }

    fun current(sequence: Long) = latest == sequence

    @Synchronized fun sampleDown(sequence: Long, now: Long): Boolean {
        if (!current(sequence) || now < nextDownLog) return false
        nextDownLog = now + 3_000
        return true
    }

    @Synchronized fun logEdge(now: Long, ok: Boolean): Boolean {
        if (now < (if (ok) nextSuccessLog else nextFailureLog)) return false
        if (ok) nextSuccessLog = now + 3_000 else nextFailureLog = now + 1_000
        return true
    }

    @Synchronized fun sampleUp(sequence: Long, now: Long): Boolean {
        if (!current(sequence) || now < nextCompletion) return false
        nextCompletion = now + 3_000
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
