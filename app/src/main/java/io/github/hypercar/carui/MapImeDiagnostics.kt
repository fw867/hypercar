package io.github.hypercar.carui

import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun android.content.Context.mapInputLocked(): Boolean {
    val power = getSystemService(android.os.PowerManager::class.java) ?: return false
    if (!power.isInteractive) return true
    val guard = getSystemService(android.app.KeyguardManager::class.java) ?: return false
    return guard.isDeviceLocked || guard.isKeyguardLocked
}

/** One read-only observer per fullscreen visit. The input queue only posts a timestamp. */
internal class MapImeDiagnostics(private val mapDisplay: Int, private val interactive: () -> Boolean) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taps = Channel<Long>(Channel.CONFLATED)

    init {
        scope.launch {
            for (started in taps) {
                if (!HyperCarRepo.logRecording || !interactive()) continue
                val policy = SpikeShell.readDisplayImePolicy(mapDisplay)
                var lastTap = started
                var sample = 0
                do {
                    if (!interactive()) break
                    val dump = ShizukuTools.exec(DUMP, timeoutMs = 7_000) { isActive && interactive() }
                    if (!isActive || !HyperCarRepo.logRecording || !interactive()) break
                    val snapshot = MapImeSnapshot.parse(mapDisplay, dump.out)
                    val now = SystemClock.elapsedRealtime()
                    HyperCarRepo.log("MAP-IME: tap=$started sample=$sample elapsedMs=${now - started} " +
                        "mapDisplay=$mapDisplay imePolicy=$policy ${snapshot.summary}")
                    lastTap = taps.tryReceive().getOrNull() ?: lastTap
                    sample++
                    // IMMS can mark input shown before WM actually displays the keyboard.
                    val idleMs = now - lastTap
                    if (idleMs >= 5_000 || (sample >= 2 && snapshot.visible && idleMs >= 1_000)) break
                    delay(1_000)
                } while (isActive && HyperCarRepo.logRecording)
            }
        }
    }

    fun tap() {
        if (HyperCarRepo.logRecording) taps.trySend(SystemClock.elapsedRealtime())
    }

    fun close() {
        scope.cancel()
        taps.close()
    }

    private companion object {
        // Do not export the raw dump, editor contents, window titles or input history.
        val DUMP = """
            dumpsys -t 2 window displays | grep -E 'Display: mDisplayId=|mCurrentFocus=|mImeInputTarget=|mInputMethodTarget='
            echo '#IMMS'
            dumpsys -t 2 input_method | grep -E '^[[:space:]]*(mCurClient|mCurId|mCurImeId|mCurMethodId|mSelectedImeId|mShowRequested|mInputShown|mCurTokenDisplayId|mDisplayIdToShowIme|mCurDisplayId|mSelectedDisplayId)='
            echo '#WINDOWS'
            dumpsys -t 2 window windows | grep -E 'Window #[0-9]+ Window\{|mDisplayId=|ty=(INPUT_METHOD|2011)|isVisible='
        """.trimIndent()
    }
}

internal data class MapImeSnapshot(val summary: String, val visible: Boolean) {
    data class Route(val client: String, val token: String, val requested: String, val shown: String,
                     val showRequested: String, val ambiguous: Boolean) {
        val summary get() = "inputClientDisplay=$client imeTokenDisplay=$token imeRequestedDisplay=$requested " +
            "inputShown=$shown showRequested=$showRequested ambiguous=$ambiguous"

        // A hidden keyboard may still be bound to an editor on another display.
        fun allowsMapFocus(display: Int): Boolean {
            if (display <= 0 || ambiguous || shown != "false" || showRequested == "true") return false
            val id = display.toString()
            fun local(value: String) = value == id || value == "-1" || value == "unknown"
            return (client == id || client == "none") && local(token) && local(requested)
        }
    }

    companion object {
        private val component = Regex("""[A-Za-z][\w]*(?:\.[\w]+)+/[\w.$]+""")
        private val displayHeader = Regex("""Display: mDisplayId=(\d+)""")
        private val clientDisplay = Regex("""\b(?:mSelfReportedDisplayId|selfReportedDisplayId|displayId)=(\d+)""")
        private val imeDisplayField = Regex("""(?m)^[ \t]*(mCurTokenDisplayId|mDisplayIdToShowIme|mCurDisplayId|mSelectedDisplayId)=(-?\d+)\b""")
        private val shown = Regex("""\bmInputShown=(true|false)\b""")
        private val showRequested = Regex("""\bmShowRequested=(true|false)\b""")
        private val windowHeader = Regex("""(?m)^[ \t]*Window #\d+ Window\{""")
        private val imeType = Regex("""\bty=(INPUT_METHOD|2011)\b""")
        private val windowDisplay = Regex("""\bmDisplayId=(\d+)\b""")
        private val visibility = Regex("""\bisVisible=(true|false)\b""")

        fun frozenOnMap(mapDisplay: Int, provider: MapProvider, dump: String): Boolean {
            if (mapDisplay <= 0 || provider != MapProvider.AMAP && provider != MapProvider.BAIDU) return false
            var active = false
            var focus: String? = null
            var target: String? = null
            var showing = false
            for (line in dump.lineSequence()) {
                val header = displayHeader.find(line)
                if (header != null) {
                    if (active) break
                    active = header.groupValues[1].toIntOrNull() == mapDisplay
                } else if (active) {
                    val value = line.substringAfter('=')
                    when (line.trimStart().substringBefore('=')) {
                        "mCurrentFocus" -> focus = value
                        "mImeInputTarget" -> target = value
                        "mIsImeShowing" -> showing = value == "true"
                    }
                }
            }
            return showing && focus != null && focus == target && focus.startsWith("Window{") &&
                component.find(focus)?.value?.substringBefore('/') == provider.packageName
        }

        fun route(imms: String): Route {
            val clients = imms.lineSequence().map { it.trim() }.filter { it.startsWith("mCurClient=") }.toList()
            val client = clients.singleOrNull().orEmpty()
            val ids = clientDisplay.findAll(client).map { it.groupValues[1] }.distinct().toList()
            val displays = imeDisplayField.findAll(imms).groupBy(
                { it.groupValues[1] in setOf("mCurTokenDisplayId", "mCurDisplayId") }, { it.groupValues[2] })
            val showing = shown.findAll(imms).map { it.groupValues[1] }.distinct().toList()
            val requested = showRequested.findAll(imms).map { it.groupValues[1] }.distinct().toList()
            return Route(if (client == "mCurClient=null") "none" else ids.singleOrNull() ?: "unknown",
                displays[true]?.firstOrNull() ?: "unknown", displays[false]?.firstOrNull() ?: "unknown",
                showing.singleOrNull() ?: "unknown", requested.singleOrNull() ?: "unknown",
                clients.size != 1 || ids.size > 1 || displays.values.any { it.distinct().size > 1 } ||
                    showing.size > 1 || requested.size > 1)
        }

        fun parse(mapDisplay: Int, dump: String): MapImeSnapshot {
            val displays = dump.substringBefore("#IMMS")
            val imms = dump.substringAfter("#IMMS", "").substringBefore("#WINDOWS")
            val windows = dump.substringAfter("#WINDOWS", "")
            fun imeValue(vararg keys: String): String {
                val value = imms.lineSequence().map { it.trim() }
                    .firstOrNull { line -> keys.any { line.startsWith("$it=") } }
                    ?.substringAfter('=') ?: return "unknown"
                return component.matchAt(value, 0)?.value ?: if (value.startsWith("null")) "none" else "unknown"
            }
            var id: Int? = null
            val displayFocus = mutableMapOf<Int, String>()
            var target = "unknown"
            for (line in displays.lineSequence()) {
                displayHeader.find(line)?.let { id = it.groupValues[1].toIntOrNull() }
                val focusDisplay = id ?: continue
                val field = line.trim().substringBefore('=')
                val value = line.substringAfter('=')
                val label = if (value.startsWith("null")) "none" else component.find(value)?.value ?: "unknown"
                when (field) {
                    "mCurrentFocus" -> displayFocus[focusDisplay] = label
                    "mImeInputTarget", "mInputMethodTarget" -> if (focusDisplay == mapDisplay) target = label
                }
            }
            val visibleIds = sortedSetOf<Int>()
            var hidden = false
            var incomplete = false
            for (window in windowHeader.split(windows).drop(1)) {
                if (!imeType.containsMatchIn(window) && !window.lineSequence().first().endsWith(" InputMethod}:")) continue
                val display = windowDisplay.find(window)?.groupValues?.get(1)?.toIntOrNull()
                when (visibility.find(window)?.groupValues?.get(1)) {
                    "true" -> if (display != null) visibleIds.add(display) else incomplete = true
                    "false" -> hidden = true
                    else -> incomplete = true
                }
            }
            val actual = when {
                visibleIds.isNotEmpty() -> visibleIds.joinToString(",")
                hidden && !incomplete -> "hidden"
                else -> "unknown"
            }
            val (inputDisplay, tokenDisplay, requestedDisplay, inputShown) = route(imms)
            val clientFocus = displayFocus[inputDisplay.toIntOrNull()] ?: "unknown"
            val mapFocus = displayFocus[mapDisplay] ?: "unknown"
            return MapImeSnapshot("mapFocus=$mapFocus imeTarget=$target inputClientDisplay=$inputDisplay clientFocus=$clientFocus " +
                "currentIme=${imeValue("mCurId", "mCurImeId")} selectedIme=${imeValue("mCurMethodId", "mSelectedImeId")} " +
                "inputShown=$inputShown keyboardDisplay=$actual imeTokenDisplay=$tokenDisplay imeRequestedDisplay=$requestedDisplay",
                visibleIds.isNotEmpty())
        }
    }
}
