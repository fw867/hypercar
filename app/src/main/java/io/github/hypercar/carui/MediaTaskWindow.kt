package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.shellQuote
import kotlinx.coroutines.delay

private val shellExec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000) }

internal class MediaCardWindowState {
    var needsFullscreenReset = false
    var shortVideo: MediaTaskWindow.ExpandedShortVideo? = null
    var customFreeform = false
    var weChatTablet = false
    var projectedRegion: ProjectionRegion? = null

    suspend fun resetFullscreen(displayId: Int, exec: suspend (String) -> ExecResult = shellExec): Boolean {
        val restored = MediaTaskWindow.fullscreen(displayId, exec)
        if (restored) needsFullscreenReset = false
        return restored
    }

    suspend fun collapse(displayId: Int, exec: suspend (String) -> ExecResult = shellExec): Boolean {
        if (needsFullscreenReset && !resetFullscreen(displayId, exec)) return false
        val original = shortVideo?.restoreIgnoreOrientation
        if (original != null && !MediaTaskWindow.setIgnoreOrientationRequest(displayId, original, exec)) return false
        shortVideo = null
        customFreeform = false
        weChatTablet = false
        projectedRegion = null
        return true
    }
}

internal object MediaTaskWindow {
    private val rootRow = Regex("""RootTask id=(\d+).*\bdisplayId=(\d+)\b""")
    private val taskRow = Regex("""taskId=(\d+):\s+(\S+)\s+bounds=(\S+).*\bvisible=(true|false)\b""")
    private val windowMode = Regex("""\bmWindowingMode=(\w+)""")
    private val boundsPattern = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
    private val windowRow = Regex("""(?m)^[ \t]*Window #\d+ Window\{([\da-fA-F]+) u\d+ ([^/\s]+)/[^\r\n]*""")
    private val windowDisplay = Regex("""(?m)^[ \t]*mDisplayId=(\d+)\b""")
    private val windowTask = Regex("""(?m)^[ \t]*mDisplayId=\d+\b[^\r\n]*\btaskId=(\d+)\b""")
    private val windowFrame = Regex("""(?m)^[ \t]*Frames:.*?\bframe=(\[-?\d+,-?\d+]\[-?\d+,-?\d+])""")
    private val visibleWindow = Regex("""(?m)^[ \t]*isVisible=true\b""")
    private val inputWindow = Regex("""\bdisplayId=(\d+),.*?\bframe=(\[-?\d+,-?\d+]\[-?\d+,-?\d+]),""")
    data class Task(
        val id: Int, val bounds: String, val packageName: String, val displayId: Int,
        val rootId: Int, val visible: Boolean, val mode: String? = null,
    )

    fun tasks(stacks: String): List<Task> = parseStacks(stacks).orEmpty()

    private fun parseStacks(stacks: String): List<Task>? {
        val result = mutableListOf<Task>()
        var root = -1
        var display = -1
        var mode: String? = null
        for (line in stacks.lineSequence()) {
            val row = line.trimStart()
            if (row.startsWith("RootTask")) {
                val match = rootRow.find(row) ?: return null
                root = match.groupValues[1].toIntOrNull() ?: return null
                display = match.groupValues[2].toIntOrNull() ?: return null
                mode = windowMode.find(row)?.groupValues?.get(1)
            } else if (row.startsWith("configuration=")) {
                mode = windowMode.find(row)?.groupValues?.get(1) ?: mode
            } else if (row.startsWith("taskId")) {
                if (root < 0) return null
                val match = taskRow.find(row) ?: return null
                val id = match.groupValues[1].toIntOrNull() ?: return null
                val packageName = match.groupValues[2].substringBefore('/', missingDelimiterValue = "")
                result.add(Task(id, match.groupValues[3], packageName, display, root, match.groupValues[4] == "true", mode))
            }
        }
        return result.takeIf { root >= 0 }
    }

    fun visibleTask(stacks: String, displayId: Int, packageName: String): Task? =
        tasks(stacks).firstOrNull { it.displayId == displayId && it.packageName == packageName && it.visible }

    suspend fun awaitLandscapeFullscreen(
        displayId: Int, packageName: String, width: Int, height: Int, stillOpen: () -> Boolean,
        exec: suspend (String) -> ExecResult = shellExec,
    ): Boolean {
        if (displayId <= 0 || height <= 0 || width <= height) return false
        repeat(4) { attempt ->
            if (!stillOpen()) return false
            val task = exec("am stack list").takeIf { it.ok }?.let { visibleTask(it.out, displayId, packageName) }
            if (!stillOpen()) return false
            if (task != null && (task.mode == null || task.mode == "fullscreen")) {
                val bounds = boundsPattern.matchEntire(task.bounds)?.groupValues?.drop(1)?.mapNotNull { it.toIntOrNull() }
                if (bounds?.size == 4 && bounds[2] - bounds[0] == width && bounds[3] - bounds[1] == height) return true
            }
            if (attempt < 3) delay(150)
        }
        return false
    }

    suspend fun resizeExpandedApp(
        displayId: Int, packageName: String, width: Int, height: Int, stillOpen: () -> Boolean,
        exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, stillOpen) },
    ): ProjectionRegion? {
        if (displayId <= 0 || height <= 0 || width <= height || !stillOpen()) return null
        val bounds = "[0,0][$width,$height]"
        val task = exec("am stack list").takeIf { it.ok }?.let { visibleTask(it.out, displayId, packageName) }
            ?: return null
        if (!stillOpen()) return null
        if (task.bounds != bounds && !exec("am task resize ${task.id} 0 0 $width $height").ok) return null
        var lastRegion: Pair<String, ProjectionRegion>? = null
        var lastUnfilledToken: String? = null
        var resizeRetries = 0
        repeat(8) { attempt ->
            if (!stillOpen()) return null
            val windows = exec("dumpsys window ${shellQuote(packageName)}").takeIf { it.ok }?.out
            if (!stillOpen()) return null
            val appWindow = windows?.let { visibleAppWindow(it, displayId, packageName) }
            val token = appWindow?.takeIf { it.frame == bounds }?.token
            val unfilled = appWindow?.takeIf { token == null }
            val previousUnfilledToken = lastUnfilledToken
            lastUnfilledToken = unfilled?.token
            if (unfilled != null && unfilled.token == previousUnfilledToken && resizeRetries < 2 && attempt < 7) {
                // OEM window management can reapply portrait bounds after a warm launch or the first resize.
                val liveTask = exec("am stack list").takeIf { it.ok }?.let { visibleTask(it.out, displayId, packageName) }
                if (!stillOpen()) return null
                if (liveTask != null && (unfilled.taskId == null || unfilled.taskId == liveTask.id)) {
                    resizeRetries++
                    lastUnfilledToken = null
                    exec("am task resize ${liveTask.id} 0 0 $width $height")
                }
            }
            val region = token?.let {
                val filter = shellQuote("name=$it $packageName/")
                val input = exec("dumpsys input | grep -F $filter").takeIf { result -> result.ok }?.out
                input?.let { displayRegion(it, displayId, width, height) }
            }
            if (!stillOpen()) return null
            // InputDispatcher reports display pixels after the window animation and vendor scaling.
            val observed = if (token != null && region != null) token to region else null
            if (observed != null && observed == lastRegion) return observed.second
            lastRegion = observed
            if (attempt < 7) delay(220)
        }
        return null
    }

    private data class AppWindow(val token: String, val frame: String, val taskId: Int?)

    private fun visibleAppWindow(windows: String, displayId: Int, packageName: String): AppWindow? =
        visibleAppWindows(windows, displayId, packageName).firstOrNull()

    private fun visibleAppWindows(windows: String, displayId: Int, packageName: String): Sequence<AppWindow> {
        val entries = windowRow.findAll(windows).toList()
        return entries.withIndex().asSequence().mapNotNull { (index, entry) ->
            if (entry.groupValues[2] != packageName) return@mapNotNull null
            val end = entries.getOrNull(index + 1)?.range?.first ?: windows.length
            val body = windows.substring(entry.range.last + 1, end)
            if (windowDisplay.find(body)?.groupValues?.get(1)?.toIntOrNull() != displayId ||
                !body.contains("ty=BASE_APPLICATION") || !visibleWindow.containsMatchIn(body)) return@mapNotNull null
            val frame = windowFrame.find(body)?.groupValues?.get(1) ?: return@mapNotNull null
            AppWindow(entry.groupValues[1], frame, windowTask.find(body)?.groupValues?.get(1)?.toIntOrNull())
        }
    }

    fun hasUsableTabletWindow(windows: String, displayId: Int, packageName: String, size: PhoneProjectionSize): Boolean {
        val inset = size.height / 32
        return visibleAppWindows(windows, displayId, packageName).any { window ->
            val frame = coordinates(window.frame, size.width, size.height) ?: return@any false
            if (frame.left > inset || frame.top > inset || frame.bottom < size.height - inset) return@any false
            // WeChat can show a full-width launcher or just its left conversation pane until a chat is tapped.
            frame.right >= size.width - inset || frame.width in size.width / 5..size.width / 2
        }
    }

    suspend fun awaitUsableTabletWindow(
        displayId: Int, packageName: String, size: PhoneProjectionSize, stillOpen: () -> Boolean,
        exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, stillOpen) },
    ): Boolean {
        repeat(6) { attempt ->
            if (!stillOpen()) return false
            val result = exec("dumpsys window ${shellQuote(packageName)}")
            if (!stillOpen() || result.code < 0) return false
            if (result.ok && hasUsableTabletWindow(result.out, displayId, packageName, size)) return true
            if (attempt < 5) delay(220)
        }
        return false
    }

    private fun coordinates(frame: String, width: Int, height: Int): ProjectionRegion? {
        val (left, top, right, bottom) = boundsPattern.matchEntire(frame)?.groupValues?.drop(1)
            ?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 } ?: return null
        if (left !in 0 until right || top !in 0 until bottom || right > width || bottom > height) return null
        return ProjectionRegion(left, top, right, bottom)
    }

    private fun displayRegion(input: String, displayId: Int, width: Int, height: Int): ProjectionRegion? {
        val frame = inputWindow.findAll(input).firstOrNull { it.groupValues[1].toIntOrNull() == displayId }
            ?.groupValues?.get(2) ?: return null
        return coordinates(frame, width, height)
    }

    suspend fun confirmLaunch(
        displayId: Int,
        packageName: String,
        stillOpen: () -> Boolean,
        readStacks: suspend () -> String? = { readStackList() },
        prepareWindow: suspend () -> Unit,
    ): Boolean {
        suspend fun taskVisible() = readStacks()?.let { visibleTask(it, displayId, packageName) } != null
        repeat(4) { attempt ->
            if (!stillOpen()) return false
            if (taskVisible()) {
                if (!stillOpen()) return false
                prepareWindow()
                // A launch result can precede a process exit or a splash activity handoff.
                delay(300)
                return stillOpen() && taskVisible() && stillOpen()
            }
            if (attempt < 3) delay(150)
        }
        return false
    }

    fun releaseCommands(
        previous: List<Task>?, current: List<Task>, displayId: Int, packageName: String,
        closeProjectedTasks: Boolean = false,
    ): List<String> {
        if (displayId <= 0 || previous == null && !closeProjectedTasks) return emptyList()
        val origins = previous.orEmpty().associateBy { it.id }
        return current.filter { it.displayId == displayId }.groupBy { it.rootId }.mapNotNull { (root, tasks) ->
            if (tasks.any { it.packageName != packageName }) return@mapNotNull null
            if (closeProjectedTasks) return@mapNotNull "am stack remove $root"
            val destinations = tasks.map { origins[it.id]?.displayId }.distinct()
            if (destinations.size != 1) return@mapNotNull null
            val destination = destinations.single()
            if (destination == null) "am stack remove $root"
            else if (destination != displayId) "am display move-stack $root $destination"
            else null
        }
    }

    suspend fun snapshot(): List<Task>? = readStackList()?.let(::parseStacks)

    suspend fun canRetryExitedApp(
        packageName: String, stillOpen: () -> Boolean, readTasks: suspend () -> List<Task>? = { snapshot() },
    ): Boolean {
        if (!stillOpen()) return false
        val tasks = readTasks() ?: return false
        return stillOpen() && tasks.none { it.packageName == packageName }
    }

    suspend fun restoreBeforeRelease(
        displayId: Int, packageName: String, previous: List<Task>?, restoreFullscreen: Boolean,
        originalOrientation: Boolean?, closeProjectedTasks: Boolean,
        expectedDestinations: MutableMap<Int, Int?> = mutableMapOf(),
        reportWindow: (String) -> Unit = {}, moveTasksBeforeReset: Boolean = false,
        exec: suspend (String) -> ExecResult,
    ): Boolean {
        // Unsupported wm commands are best effort. A lost broker prevents even attempting the handoff.
        var lostTransport: ExecResult? = null
        val shell: suspend (String) -> ExecResult = { command ->
            lostTransport ?: exec(command).also { if (it.code < 0) lostTransport = it }
        }
        suspend fun restoreTasks() =
            releaseTasks(displayId, packageName, previous, closeProjectedTasks, expectedDestinations, reportWindow, shell)

        if (moveTasksBeforeReset && !restoreTasks()) return false
        if (restoreFullscreen) fullscreen(displayId, shell)
        if (originalOrientation != null) setIgnoreOrientationRequest(displayId, originalOrientation, shell)
        return lostTransport == null && (moveTasksBeforeReset || restoreTasks())
    }

    private suspend fun releaseTasks(
        displayId: Int, packageName: String, previous: List<Task>?, closeProjectedTasks: Boolean,
        expectedDestinations: MutableMap<Int, Int?>, reportWindow: (String) -> Unit, exec: suspend (String) -> ExecResult,
    ): Boolean {
        if (previous == null && !closeProjectedTasks) return false
        suspend fun currentTasks() = exec("am stack list").takeIf { it.ok }?.let { parseStacks(it.out) }
        val current = currentTasks() ?: return false
        expectedDestinations.keys.retainAll(current.map { it.id }.toSet())
        val origins = previous.orEmpty().associateBy { it.id }
        for (task in current.filter { it.displayId == displayId && it.packageName == packageName }) {
            expectedDestinations[task.id] = if (closeProjectedTasks) null else origins[task.id]?.displayId
        }
        val commands = releaseCommands(previous, current, displayId, packageName, closeProjectedTasks)
        for (command in commands) {
            if (!exec(command).ok) return false
        }
        var lastExternal: Map<Int, Int>? = null
        repeat(4) { attempt ->
            val observed = if (attempt == 0 && commands.isEmpty()) current else currentTasks() ?: return false
            // A shared root cannot be moved or removed without affecting another task. Leave
            // such roots to Android's normal migration on removal of this public display.
            val actionable = releaseCommands(previous, observed, displayId, packageName, closeProjectedTasks)
            val unknownOnCard = observed.any { it.displayId == displayId && it.packageName.isEmpty() &&
                it.id in expectedDestinations }
            if (actionable.isEmpty() && !unknownOnCard) {
                val external = observed.filter { it.displayId != displayId && it.id in expectedDestinations &&
                    it.displayId != expectedDestinations[it.id] }.associate { it.id to it.displayId }
                // An independent move can supersede our command. Confirm the task stays off
                // this card before retiring it, without issuing a command on another display.
                if (external.isEmpty() || external == lastExternal) {
                    for (task in observed) {
                        val original = origins[task.id] ?: continue
                        if (task.id !in expectedDestinations || task.packageName != packageName ||
                            task.displayId != original.displayId || task.mode == null || original.mode == null) continue
                        // Fullscreen bounds can legitimately change when the phone rotates.
                        if (task.mode != original.mode || original.mode == "freeform" && task.bounds != original.bounds) {
                            reportWindow("task=${task.id} destination=${task.displayId} mode=${original.mode}->${task.mode} bounds=${original.bounds}->${task.bounds}")
                        }
                    }
                    return true
                }
                lastExternal = external
            } else {
                lastExternal = null
            }
            if (attempt < 3) delay(100)
        }
        return false
    }

    suspend fun expand(displayId: Int, packageName: String, width: Int, height: Int): Boolean {
        if (displayId <= 0 || width <= height) {
            return false
        }
        if (findTask(displayId, packageName) == null) {
            delay(150)
            if (findTask(displayId, packageName) == null) return false
        }
        if (!ShizukuTools.exec("wm set-display-windowing-mode -d $displayId 5", 2_000).ok) return false
        val task = findTask(displayId, packageName) ?: return false
        if (!ShizukuTools.exec("am task resize ${task.id} 0 0 $width $height", 2_000).ok) return false
        val mode = ShizukuTools.exec("wm get-display-windowing-mode -d $displayId", 2_000)
        return mode.ok && mode.out.contains("windowing mode=freeform") &&
            findTask(displayId, packageName)?.bounds == "[0,0][$width,$height]"
    }

    suspend fun prepareExpandedShortVideo(
        displayId: Int,
        exec: suspend (String) -> ExecResult = shellExec,
    ): ExpandedShortVideo {
        val original = readIgnoreOrientationRequest(displayId, exec)
        val orientation = when (original) {
            true -> true
            false -> setIgnoreOrientationRequest(displayId, true, exec)
            null -> false
        }
        val fullscreen = fullscreen(displayId, exec)
        // A setting command can succeed even when the following readback fails.
        return ExpandedShortVideo(orientation && fullscreen, original?.takeUnless { it })
    }

    data class ExpandedShortVideo(val ready: Boolean, val restoreIgnoreOrientation: Boolean?)

    suspend fun setIgnoreOrientationRequest(
        displayId: Int, ignore: Boolean,
        exec: suspend (String) -> ExecResult = shellExec,
    ): Boolean {
        if (displayId <= 0) return false
        runCatching { exec("wm set-ignore-orientation-request -d $displayId $ignore") }
        return readIgnoreOrientationRequest(displayId, exec) == ignore
    }

    private suspend fun readIgnoreOrientationRequest(
        displayId: Int, exec: suspend (String) -> ExecResult,
    ): Boolean? {
        if (displayId <= 0) return null
        val result = runCatching { exec("wm get-ignore-orientation-request -d $displayId") }.getOrNull()
        if (result?.ok != true) return null
        return when {
            result.out.contains("ignoreOrientationRequest true for displayId=$displayId") -> true
            result.out.contains("ignoreOrientationRequest false for displayId=$displayId") -> false
            else -> null
        }
    }

    suspend fun fullscreen(
        displayId: Int,
        exec: suspend (String) -> ExecResult = shellExec,
    ): Boolean = setDisplayWindowingMode(displayId, 1, "fullscreen", exec)

    suspend fun freeform(
        displayId: Int,
        exec: suspend (String) -> ExecResult = shellExec,
    ): Boolean = setDisplayWindowingMode(displayId, 5, "freeform", exec)

    private suspend fun setDisplayWindowingMode(
        displayId: Int, mode: Int, name: String, exec: suspend (String) -> ExecResult,
    ): Boolean {
        if (displayId <= 0) return false
        repeat(2) {
            runCatching { exec("wm set-display-windowing-mode -d $displayId $mode") }
            val result = runCatching { exec("wm get-display-windowing-mode -d $displayId") }.getOrNull()
            if (result?.ok == true && result.out.contains("windowing mode=$name")) return true
        }
        return false
    }

    private suspend fun findTask(displayId: Int, packageName: String): Task? =
        readStackList()?.let { visibleTask(it, displayId, packageName) }

    private suspend fun readStackList(): String? =
        ShizukuTools.exec("am stack list", 2_000).let { if (it.ok) it.out else null }
}
