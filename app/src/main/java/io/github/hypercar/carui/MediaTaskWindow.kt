package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.shellQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

private val shellExec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000) }

internal fun ProjectionRegion.hasPlayerSideBars(size: PhoneProjectionSize): Boolean =
    size.width > size.height && top == 0 && bottom <= size.height && left > 1 &&
        right < size.width - 1 && kotlin.math.abs((left + right) * size.height - size.width * height) <= 2 * size.height

internal class MediaCardWindowState {
    var needsFullscreenReset = false
    // Only a landscape music pane may inherit the existing freeform player.
    fun reusePlayerMode(player: Boolean, inCard: Boolean, size: PhoneProjectionSize) =
        player && inCard && needsFullscreenReset && size.width > size.height
    var shortVideo: MediaTaskWindow.ExpandedShortVideo? = null
    var customFreeform = false
    var weChatTablet = false
    var projectedRegion: ProjectionRegion? = null

    // Some portrait players get a centered compatibility window even though the
    // task already matches the display. Change only this private display's mode.
    suspend fun fitPlayerCard(
        displayId: Int, packageName: String, size: PhoneProjectionSize, region: ProjectionRegion?,
        current: () -> Boolean,
        onOwned: () -> Unit = {},
        exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, current) },
    ): ProjectionRegion? {
        val reuse = needsFullscreenReset && region == null
        // Share window fitting only. Short videos retain their own fullscreen,
        // playback and dismissal policies, including orientation restoration.
        if (displayId <= 0 || !current() ||
            !(MusicApps.isKnownPlayer(packageName) || ShortVideoApps.isSupported(packageName)) ||
            size.width <= size.height || !reuse && region?.hasPlayerSideBars(size) != true) return region
        suspend fun ownedTask(): MediaTaskWindow.Task? {
            // The splash may disappear before the task becomes visible. Only wait for
            // ownership; never repeat a mode change or resize a replacement task.
            repeat(4) { attempt ->
                if (attempt > 0) delay(120L * attempt)
                if (!current()) return null
                val result = exec("am stack list")
                if (!result.ok) return null
                val tasks = MediaTaskWindow.parseStacks(result.out) ?: return@repeat
                if (!current()) return null
                if (tasks.count { it.displayId == displayId } == 1) {
                    MediaTaskWindow.exclusiveProjectedTask(tasks, displayId, packageName)?.let { return it }
                }
            }
            return null
        }
        val player = ownedTask() ?: return region
        onOwned()
        needsFullscreenReset = true
        if ((reuse || MediaTaskWindow.freeform(displayId, exec)) && current()) {
            // HyperOS may restore the last freeform bounds from the expanded pane.
            // Revalidate the display and task after the mode change before resizing it.
            val live = if (reuse) player else ownedTask()
            if (live != null && MediaTaskWindow.sameMusicTask(player, live) && current()) {
                val bounds = "[0,0][${size.width},${size.height}]"
                if (live.bounds == bounds ||
                    exec("am task resize ${live.id} 0 0 ${size.width} ${size.height}").ok) {
                    MediaTaskWindow.projectedAppRegion(displayId, packageName, size, current,
                        waitForFill = true, exec = exec)?.let { return it }
                }
            }
        }
        if (!current()) return region
        resetFullscreen(displayId, exec)
        return MediaTaskWindow.projectedAppRegion(displayId, packageName, size, current, exec = exec) ?: region
    }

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
        projectedRegion = null
        return true
    }
}

internal object MediaTaskWindow {
    private val rootRow = Regex("""RootTask id=(\d+).*\bdisplayId=(\d+)\b""")
    private val taskRow = Regex("""taskId=(\d+):\s+(\S+)\s+bounds=(\S+).*\bvisible=(true|false)\b""")
    private val topActivity = Regex("""\btopActivity=ComponentInfo\{([^/\s}]+)/(?:([^/\s}]+)\})?""")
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
        val topPackageName: String? = null, val topClassName: String? = null,
    ) {
        fun involves(packageName: String) = this.packageName == packageName || topPackageName == packageName
        fun belongsTo(packageName: String) = this.packageName == packageName && topPackageName == packageName
    }

    fun tasks(stacks: String): List<Task> = parseStacks(stacks).orEmpty()

    internal fun parseStacks(stacks: String): List<Task>? {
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
                val top = topActivity.find(row)
                result.add(Task(id, match.groupValues[3], packageName, display, root, match.groupValues[4] == "true", mode,
                    top?.groups?.get(1)?.value, top?.groups?.get(2)?.value))
            }
        }
        return result.takeIf { root >= 0 }
    }

    fun visibleTask(stacks: String, displayId: Int, packageName: String): Task? =
        tasks(stacks).firstOrNull { it.displayId == displayId && it.packageName == packageName && it.visible }

    private fun Task.sameWindow(other: Task) = id == other.id && rootId == other.rootId &&
        displayId == other.displayId && packageName == other.packageName &&
        (other.topPackageName == null || other.topPackageName == packageName)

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

    private const val EXPANDED_START_MS = 5_500L

    suspend fun resizeExpandedApp(
        displayId: Int, packageName: String, width: Int, height: Int, stillOpen: () -> Boolean,
        exec: (suspend (String) -> ExecResult)? = null,
    ): ProjectionRegion? {
        if (displayId <= 0 || height <= 0 || width <= height || !stillOpen()) return null
        // Task creation, window layout and input stabilization share a single cold-start budget.
        val start = TimeSource.Monotonic.markNow()
        return withTimeoutOrNull(EXPANDED_START_MS) {
            fun remaining() = EXPANDED_START_MS - start.elapsedNow().inWholeMilliseconds
            fun current() = isActive && remaining() > 0 && stillOpen()
            awaitExpandedApp(displayId, packageName, width, height, ::current) { command ->
                exec?.invoke(command) ?: ShizukuTools.exec(command, remaining().coerceIn(1L, 2_000L), ::current)
            }
        }
    }

    private suspend fun awaitExpandedApp(
        displayId: Int, packageName: String, width: Int, height: Int, stillOpen: () -> Boolean,
        exec: suspend (String) -> ExecResult,
    ): ProjectionRegion? {
        val bounds = "[0,0][$width,$height]"
        var retriesLeft = 2
        var original: Task? = null
        suspend fun resize(taskId: Int): Boolean {
            val result = exec("am task resize $taskId 0 0 $width $height")
            // A lost reply can precede the new layout. Only poll the window and input from here.
            if (result.unconfirmed) retriesLeft = 0
            return result.ok || result.unconfirmed
        }
        while (stillOpen()) {
            val stacks = exec("am stack list").takeIf { it.ok } ?: return null
            if (!stillOpen()) return null
            val task = visibleTask(stacks.out, displayId, packageName)
            if (task != null) {
                if (task.topPackageName != null && task.topPackageName != packageName) return null
                original = task
                if (task.bounds != bounds && !resize(task.id)) return null
                break
            }
            delay(220)
        }
        val initial = original ?: return null
        var lastRegion: Pair<String, ProjectionRegion>? = null
        var lastUnfilledToken: String? = null
        while (stillOpen()) {
            val windows = exec("dumpsys window ${shellQuote(packageName)}").takeIf { it.ok }?.out
            if (!stillOpen()) return null
            val appWindow = windows?.let { visibleAppWindow(it, displayId, packageName) }
            if (appWindow?.taskId != null && appWindow.taskId != initial.id) return null
            val token = appWindow?.takeIf { it.frame == bounds }?.token
            val unfilled = appWindow?.takeIf { token == null }
            val previousUnfilledToken = lastUnfilledToken
            lastUnfilledToken = unfilled?.token
            if (unfilled != null && unfilled.token == previousUnfilledToken && retriesLeft > 0) {
                // OEM window management can reapply portrait bounds after a warm launch or the first resize.
                val liveTask = exec("am stack list").takeIf { it.ok }?.let { visibleTask(it.out, displayId, packageName) }
                if (!stillOpen()) return null
                if (liveTask != null) {
                    if (!initial.sameWindow(liveTask)) return null
                    retriesLeft--
                    lastUnfilledToken = null
                    resize(liveTask.id)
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
            delay(220)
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

    suspend fun projectedAppRegion(
        displayId: Int, packageName: String, size: PhoneProjectionSize, stillOpen: () -> Boolean,
        waitForFill: Boolean = false,
        exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, stillOpen) },
    ): ProjectionRegion? {
        var previous: Pair<String, ProjectionRegion>? = null
        val attempts = if (waitForFill) 7 else 3
        repeat(attempts) { attempt ->
            if (!stillOpen()) return null
            val region = readProjectedAppRegion(displayId, packageName, size, stillOpen, exec)
            if (!stillOpen()) return null
            // HyperOS can keep reporting the old portrait crop during its animation,
            // then composite a 732×628 task as 512×440. Keep the actual input pixels.
            if (region != null && region == previous) {
                val input = region.second
                if (!waitForFill || kotlin.math.abs(input.width * size.height - input.height * size.width) <=
                    size.width + size.height) return input
            }
            previous = region
            if (attempt + 1 < attempts) delay(100)
        }
        return null
    }

    suspend fun watchProjectedAppRegion(
        displayId: Int, packageName: String, size: PhoneProjectionSize, initial: ProjectionRegion?,
        stillOpen: () -> Boolean, onChange: suspend (ProjectionRegion) -> ProjectionRegion,
        exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, stillOpen) },
    ) {
        var applied = initial
        var candidate: Pair<String, ProjectionRegion>? = null
        while (stillOpen()) {
            delay(if (candidate == null) 1_250 else 150)
            if (!stillOpen()) return
            val observed = readProjectedAppRegion(displayId, packageName, size, stillOpen, exec)
            if (!stillOpen()) return
            candidate = if (observed == null || observed.second == applied) null else if (candidate == observed) {
                applied = onChange(observed.second)
                null
            } else observed
        }
    }

    private suspend fun readProjectedAppRegion(
        displayId: Int, packageName: String, size: PhoneProjectionSize, stillOpen: () -> Boolean,
        exec: suspend (String) -> ExecResult,
    ): Pair<String, ProjectionRegion>? {
        if (!stillOpen()) return null
        val windows = exec("dumpsys window ${shellQuote(packageName)}").takeIf { it.ok } ?: return null
        if (!stillOpen()) return null
        val window = visibleAppWindow(windows.out, displayId, packageName) ?: return null
        val filter = shellQuote("name=${window.token} $packageName/")
        val input = exec("dumpsys input | grep -F $filter").takeIf { it.ok } ?: return null
        if (!stillOpen()) return null
        val region = displayRegion(input.out, displayId, size.width, size.height) ?: return null
        return window.token to region
    }

    suspend fun confirmLaunch(
        displayId: Int,
        packageName: String,
        stillOpen: () -> Boolean,
        readStacks: suspend () -> String? = { readStackList() },
        player: Boolean = false,
        prepareWindow: suspend () -> Unit,
    ): Boolean {
        suspend fun awaitVisible(attempts: Int): Boolean {
            repeat(attempts) { attempt ->
                if (!stillOpen()) return false
                if (readStacks()?.let { visibleTask(it, displayId, packageName) } != null) return stillOpen()
                if (attempt + 1 < attempts) delay(150)
            }
            return false
        }
        if (!awaitVisible(if (player) 8 else 4)) return false
        prepareWindow()
        // A player can briefly have no visible activity between its splash and main UI.
        // Poll the original display only, without another start, move or window change.
        delay(300)
        return awaitVisible(if (player) 4 else 1)
    }

    fun releaseCommands(
        previous: List<Task>?, current: List<Task>, displayId: Int, packageName: String,
        closeProjectedTasks: Boolean = false, keepNewTasksOnDisplay: Boolean = false,
        requireVerifiedTopForRemoval: Boolean = false,
    ): List<String> {
        if (displayId <= 0 || previous == null && !closeProjectedTasks) return emptyList()
        val origins = previous.orEmpty().associateBy { it.id }
        return current.filter { it.displayId == displayId }.groupBy { it.rootId }.mapNotNull { (root, tasks) ->
            if (tasks.any { it.packageName != packageName || closeProjectedTasks &&
                    it.topPackageName?.let { top -> top != packageName } == true }) return@mapNotNull null
            if (closeProjectedTasks) return@mapNotNull "am stack remove $root"
            val destinations = tasks.map { origins[it.id]?.displayId }.distinct()
            if (destinations.size != 1) return@mapNotNull null
            val destination = destinations.single()
            if (destination == null) {
                if (keepNewTasksOnDisplay || tasks.any { task ->
                        task.topPackageName?.let { it != packageName } ?: requireVerifiedTopForRemoval
                    }) null
                else "am stack remove $root"
            }
            // Older stack reports omit topActivity. Only restore such legacy tasks by
            // their original ID and package. Never move a known foreign top activity.
            else if (MusicApps.isKnownPlayer(packageName) && tasks.any { task ->
                    val original = origins[task.id]
                    original?.packageName != packageName ||
                        original.topPackageName?.let { it != packageName } == true ||
                        task.topPackageName?.let { it != packageName } == true
                }) null
            else if (destination != displayId) "am display move-stack $root $destination"
            else null
        }
    }

    suspend fun snapshot(exec: suspend (String) -> ExecResult = shellExec): List<Task>? = readTasks(exec)

    fun exclusiveProjectedTask(tasks: List<Task>, displayId: Int, packageName: String,
                               requireVisible: Boolean = true): Task? =
        tasks.filter { it.involves(packageName) }.singleOrNull()
            ?.takeIf { it.displayId == displayId && (!requireVisible || it.visible) && it.belongsTo(packageName) }

    // move-stack migrates every child. Never borrow a shared stack or an unrelated virtual display.
    fun reusableMusicTask(tasks: List<Task>, packageName: String, destination: Int, idleDisplay: Int): Task? {
        val task = tasks.singleOrNull { it.involves(packageName) } ?: return null
        return task.takeIf {
            destination > 0 && it.displayId != destination &&
                (it.displayId == 0 || idleDisplay > 0 && it.displayId == idleDisplay) &&
                it.rootId > 0 && it.id > 0 && it.belongsTo(packageName) &&
                tasks.count { sibling -> sibling.rootId == it.rootId } == 1
        }
    }

    fun sameMusicTask(before: Task, after: Task?) = after != null &&
        before.id == after.id && before.rootId == after.rootId && before.displayId == after.displayId &&
        after.belongsTo(before.packageName)

    fun canCloseDisplayTasks(displayId: Int, packageName: String, previous: List<Task>?, current: List<Task>?): Boolean {
        if (displayId <= 0 || previous == null || current == null) return false
        val original = previous.mapTo(mutableSetOf()) { it.id }
        return current.filter { it.displayId == displayId }.all { it.id !in original && it.belongsTo(packageName) }
    }

    /** Owned by one retired display, across attempts to restore and then release it. */
    class ReleaseGuard(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
        private var uncertain: List<Task>? = null
        private var retryAt = 0L

        fun noteUnknown(tasks: List<Task>, displayId: Int) {
            uncertain = tasks.filter { it.displayId == displayId }
            retryAt = nowMs() + 3_000L
        }

        fun mayWrite(tasks: List<Task>, displayId: Int): Boolean {
            val previous = uncertain ?: return true
            // A reused task or root id is not evidence that this lease owns the new task.
            return nowMs() >= retryAt && tasks.filter { it.displayId == displayId }.all { task ->
                previous.any { old -> old.id == task.id && old.rootId == task.rootId &&
                    old.packageName == task.packageName && old.topPackageName == task.topPackageName &&
                    old.topClassName == task.topClassName }
            }
        }
    }

    suspend fun closeMusicCard(
        displayId: Int, packageName: String, previous: List<Task>?,
        closeOnRemoval: () -> String, releaseDisplay: () -> String, report: (String) -> Unit,
        guard: ReleaseGuard = ReleaseGuard(),
        exec: suspend (String) -> ExecResult,
    ): Boolean {
        if (previous == null) return false
        val current = readTasks(exec) ?: return false
        if (current.none { it.displayId == displayId }) return releaseDisplay().startsWith("OK")
        if (guard.mayWrite(current, displayId) && canCloseDisplayTasks(displayId, packageName, previous, current)) {
            val result = closeOnRemoval()
            report(result)
            if (!result.startsWith("UNSUPPORTED ")) return result.startsWith("OK")
        }
        // Public displays can migrate their remaining tasks to the phone when removed.
        // Finish only exclusive roots created on this display and leave shared roots to Android.
        if (!releaseTasks(displayId, packageName, previous, closeProjectedTasks = false,
                expectedDestinations = mutableMapOf(), reportWindow = report,
                keepNewTasksOnDisplay = false, guard = guard, exec = exec, verifyRemovals = true)) return false
        val remaining = readTasks(exec) ?: return false
        if (remaining.any { it.displayId == displayId }) report("shared or unverified tasks left for Android to migrate")
        return releaseDisplay().startsWith("OK")
    }

    private suspend fun readTasks(exec: suspend (String) -> ExecResult): List<Task>? =
        exec("am stack list").takeIf { it.ok }?.let { parseStacks(it.out) }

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
        keepNewTasksOnDisplay: Boolean = false,
        guard: ReleaseGuard = ReleaseGuard(),
        exec: suspend (String) -> ExecResult,
    ): Boolean {
        // Unsupported wm commands are best effort. A lost broker prevents even attempting the handoff.
        var lostTransport: ExecResult? = null
        val shell: suspend (String) -> ExecResult = { command ->
            // A missing write reply can still be followed by a successful readback.
            lostTransport ?: exec(command).also { if (it.code < 0 && !it.unconfirmed) lostTransport = it }
        }
        suspend fun restoreTasks() =
            releaseTasks(displayId, packageName, previous, closeProjectedTasks, expectedDestinations, reportWindow,
                keepNewTasksOnDisplay, guard, shell)

        if (moveTasksBeforeReset && !restoreTasks()) return false
        if (restoreFullscreen) fullscreen(displayId, shell)
        if (originalOrientation != null) setIgnoreOrientationRequest(displayId, originalOrientation, shell)
        return lostTransport == null && (moveTasksBeforeReset || restoreTasks())
    }

    private suspend fun releaseTasks(
        displayId: Int, packageName: String, previous: List<Task>?, closeProjectedTasks: Boolean,
        expectedDestinations: MutableMap<Int, Int?>, reportWindow: (String) -> Unit,
        keepNewTasksOnDisplay: Boolean, guard: ReleaseGuard, exec: suspend (String) -> ExecResult, verifyRemovals: Boolean = false,
    ): Boolean {
        if (previous == null && !closeProjectedTasks) return false
        val current = readTasks(exec) ?: return false
        expectedDestinations.keys.retainAll(current.map { it.id }.toSet())
        val origins = previous.orEmpty().associateBy { it.id }
        for (task in current.filter { it.displayId == displayId && it.packageName == packageName }) {
            if (keepNewTasksOnDisplay && task.id !in origins) continue
            expectedDestinations[task.id] = if (closeProjectedTasks) null else origins[task.id]?.displayId
        }
        fun commandsFor(tasks: List<Task>) = releaseCommands(previous, tasks, displayId, packageName,
            closeProjectedTasks, keepNewTasksOnDisplay, requireVerifiedTopForRemoval = verifyRemovals)
        val commands = commandsFor(current)
        for (command in commands) {
            if (!guard.mayWrite(current, displayId)) break
            if (verifyRemovals && command.startsWith("am stack remove ") ||
                MusicApps.isKnownPlayer(packageName) && command.startsWith("am display move-stack ")) {
                val observed = readTasks(exec) ?: return false
                if (!guard.mayWrite(observed, displayId)) break
                if (command !in commandsFor(observed)) continue
            }
            val result = exec(command)
            if (result.unconfirmed) {
                guard.noteUnknown(current, displayId)
                break
            }
            if (!result.ok) return false
        }
        var lastExternal: Map<Int, Int>? = null
        repeat(4) { attempt ->
            val observed = if (attempt == 0 && commands.isEmpty()) current else readTasks(exec) ?: return false
            // A shared root cannot be moved or removed without affecting another task. Leave
            // such roots to Android's normal migration on removal of this public display.
            val actionable = commandsFor(observed)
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

    suspend fun expand(
        displayId: Int, packageName: String, width: Int, height: Int,
        current: () -> Boolean, exec: suspend (String) -> ExecResult,
    ): Boolean {
        if (displayId <= 0 || width <= height || !current()) return false
        suspend fun findTask() = exec("am stack list").takeIf { it.ok && current() }
            ?.let { visibleTask(it.out, displayId, packageName) }
        val original = findTask() ?: run {
            delay(150)
            if (!current()) return false
            findTask() ?: return false
        }
        if (original.topPackageName != null && original.topPackageName != packageName) return false
        if (!current() || !exec("wm set-display-windowing-mode -d $displayId 5").ok || !current()) return false
        val task = findTask() ?: return false
        if (!original.sameWindow(task) || !current()) return false
        val resize = exec("am task resize ${task.id} 0 0 $width $height")
        if ((!resize.ok && !resize.unconfirmed) || !current()) return false
        val mode = exec("wm get-display-windowing-mode -d $displayId")
        return mode.ok && mode.out.contains("windowing mode=freeform") && current() &&
            findTask()?.takeIf { original.sameWindow(it) }?.bounds == "[0,0][$width,$height]"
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
        suspend fun attempt(command: String) = try {
            exec(command)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        var write = true
        repeat(2) {
            val change = if (write) attempt("wm set-display-windowing-mode -d $displayId $mode") else null
            val result = attempt("wm get-display-windowing-mode -d $displayId")
            if (result?.ok == true && result.out.contains("windowing mode=$name")) return true
            // Retry a rejected write or a confirmed mismatch. A missing readback
            // alone is not evidence that the accepted change needs to run twice.
            write = change != null && !change.unconfirmed &&
                (!change.ok || result?.ok == true && result.out.contains("windowing mode="))
        }
        return false
    }

    private suspend fun readStackList(): String? =
        ShizukuTools.exec("am stack list", 2_000).let { if (it.ok) it.out else null }
}
