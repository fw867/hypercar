package io.github.hypercar.spike

import android.view.MotionEvent
import io.github.hypercar.carui.ShortVideoApps
import io.github.hypercar.carui.forDisplayLines
import io.github.hypercar.session.CarWithSourceProvider

internal data class VideoDisplay(val id: Int, val identity: String, val width: Int, val height: Int,
                                val owner: String, val uid: Int, val name: String)

internal sealed interface VideoFocus {
    data class Foreground(val display: VideoDisplay, val token: String, val pkg: String, val uid: Int,
                          val hostToken: String?)
    data class Music(val windows: Set<Foreground>, val phoneVideo: Boolean) : VideoFocus
    object Blocked : VideoFocus
    data class Target(val display: VideoDisplay, val token: String, val pkg: String, val uid: Int,
                      val hostToken: String?, val exclusive: Boolean,
                      val x: Float, val top: Float, val bottom: Float) : VideoFocus
}

private val focus = Regex("""\bmCurrentFocus=Window\{([\da-fA-F]+) u(\d+) ([\w.]+)/[\w.$]+\}""")
private val header = Regex("""^\s*Window #\d+ Window\{([\da-fA-F]+) u(\d+) """)
private val displayField = Regex("""^\s*mDisplayId=(\d+)\b""")
private val ownerField = Regex("""^\s*mOwnerUid=(\d+)\b.*?\s+package=([\w.]+)(?:\s|$)""")
private val bounds = Regex("""\bframe=\[(\d+),(\d+)]\[(\d+),(\d+)]""")

private data class Window(val title: String, val token: String, val display: Int, val pkg: String,
                          val uid: Int, val frame: List<Int>?)

private fun visibleWindows(lines: List<String>): List<Window> {
    val starts = lines.indices.filter { lines[it].trimStart().startsWith("Window #") }
    return starts.mapIndexedNotNull { i, start ->
        val match = header.find(lines[start]) ?: return@mapIndexedNotNull null
        val fields = lines.subList(start + 1, starts.getOrNull(i + 1) ?: lines.size)
        if (fields.none { it.trim() == "isVisible=true" } || fields.none { it.trim() == "isOnScreen=true" } ||
            fields.none { "mHasSurface=true isReadyForDisplay()=true" in it } ||
            fields.any { "mObscured=true" in it }) return@mapIndexedNotNull null
        val id = fields.firstNotNullOfOrNull { displayField.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: return@mapIndexedNotNull null
        val owner = fields.firstNotNullOfOrNull { ownerField.find(it)?.groupValues } ?: return@mapIndexedNotNull null
        val uid = owner[1].toIntOrNull() ?: return@mapIndexedNotNull null
        if (uid / 100000 != match.groupValues[2].toIntOrNull()) return@mapIndexedNotNull null
        val frame = fields.firstNotNullOfOrNull { bounds.find(it)?.groupValues?.drop(1)?.mapNotNull(String::toIntOrNull) }
        Window(lines[start].substringAfter("Window #").substringAfter(' ').removeSuffix(":").trim(),
            match.groupValues[1], id, owner[2], uid, frame)
    }
}

// The phone's focused app and the selected music session are never projection evidence.
internal fun shortVideoFocus(host: String, panelPackage: String, displays: List<VideoDisplay>,
    displayDump: List<String>, windowDump: List<String>, uidOf: (String) -> Int?): VideoFocus {
    val self = host.isEmpty()
    val ordinary = mutableSetOf<VideoFocus.Foreground>()
    if (windowDump.any { "DUMP TIMEOUT" in it } || displayDump.any { "DUMP TIMEOUT" in it }) return VideoFocus.Blocked
    val windows = visibleWindows(windowDump)
    // The two dumps are not atomic. Either can see a phone activity first.
    // Its presence can only veto a global/session route, never authorize input.
    val phoneVideo = mutableSetOf<String>()
    forDisplayLines(displayDump.asSequence(), 0) { line ->
        focus.find(line)?.groupValues?.get(3)?.takeIf(ShortVideoApps::isSupported)?.let(phoneVideo::add)
    }
    windows.filter { it.display == 0 && ShortVideoApps.isSupported(it.pkg) }.mapTo(phoneVideo) { it.pkg }
    val hostUid = if (self) null else uidOf(host) ?: return VideoFocus.Blocked
    val targets = mutableListOf<VideoFocus.Target>()
    for (screen in displays) {
        if (screen.id <= 0 || screen.identity.isBlank() || screen.width <= 0 || screen.height <= 0) continue
        val hosts = windows.filter { it.display == screen.id && it.pkg == host && it.uid == hostUid }
        val focused = mutableListOf<MatchResult>()
        var noFocus = false
        forDisplayLines(displayDump.asSequence(), screen.id) { line ->
            if (line.trim() == "mCurrentFocus=null") noFocus = true
            focus.find(line)?.let(focused::add)
        }
        val visibleVideo = windows.any { it.display == screen.id && ShortVideoApps.isSupported(it.pkg) }
        val hostToken = when {
            self -> null // Only the caller's own, attached media display is supplied.
            screen.owner == host && screen.uid == hostUid -> null
            host == CarWithSourceProvider.Oppo.packageName && screen.uid == 1000 &&
                screen.owner in setOf("", "android") -> {
                // A launcher on another display cannot authorize this video or a music fallback.
                if (hosts.isEmpty() && (visibleVideo || focused.any { ShortVideoApps.isSupported(it.groupValues[3]) }))
                    return VideoFocus.Blocked
                hosts.firstOrNull()?.token ?: continue
            }
            else -> continue
        }
        if (focused.isEmpty() && !visibleVideo) {
            // Some launchers leave a secondary display unfocused. A visible host
            // window still proves normal projection, an empty display does not.
            if (noFocus) hosts.forEach { ordinary += VideoFocus.Foreground(screen, it.token, it.pkg, it.uid, hostToken) }
            continue
        }
        val activity = focused.singleOrNull() ?: return VideoFocus.Blocked
        val (token, user, pkg) = activity.destructured
        val window = windows.singleOrNull { it.display == screen.id && it.pkg == pkg &&
            it.token == token && it.title == activity.value.substringAfter('=') } ?: return VideoFocus.Blocked
        val uid = window.uid
        if (uid / 100000 != user.toIntOrNull() || !self && uid / 100000 != hostUid!! / 100000 ||
            self && panelPackage != pkg) return VideoFocus.Blocked
        if (!ShortVideoApps.isSupported(pkg)) {
            if (self || visibleVideo) return VideoFocus.Blocked
            ordinary += VideoFocus.Foreground(screen, token, pkg, uid, hostToken)
            continue
        }
        if (uid < 10000 || uidOf(pkg) != uid) return VideoFocus.Blocked
        val frame = window.frame?.takeIf { it.size == 4 } ?: return VideoFocus.Blocked
        val (l, t, r, b) = frame
        if (r > screen.width || b > screen.height || r - l < 48 || b - t < 96) return VideoFocus.Blocked
        targets += VideoFocus.Target(screen, token, pkg, uid, hostToken,
            pkg !in phoneVideo && windows.none { it.pkg == pkg && it.display != screen.id },
            (l + r) / 2f, t + (b - t) * .25f, t + (b - t) * .75f)
    }
    return when (targets.size) {
        0 -> if (ordinary.isEmpty()) VideoFocus.Blocked else VideoFocus.Music(ordinary, phoneVideo.isNotEmpty())
        1 -> targets.single()
        else -> VideoFocus.Blocked
    }
}

internal fun dispatchShortVideo(first: VideoFocus, current: () -> Boolean, observe: () -> VideoFocus,
    prepareSkip: (String, Boolean) -> Boolean, swipe: (VideoFocus.Target) -> Boolean): String {
    if (!current()) return "expired"
    if (first is VideoFocus.Music) {
        if (observe() != first || !current()) return "unconfirmed"
        return if (first.phoneVideo) "selected-music" else "music"
    }
    if (first !is VideoFocus.Target) return "unconfirmed"
    // Session lookup can block. Commit neither route until the same foreground is confirmed again.
    val prepared = prepareSkip(first.pkg, first.exclusive)
    if (!current() || observe() != first || !current()) return "unconfirmed"
    if (prepared) return "session"
    return if (current() && swipe(first)) "swipe" else "blocked"
}

// One focus check during the gesture, without enumerating every window for every MOVE.
internal fun stillFocused(target: VideoFocus.Target, displays: List<String>): Boolean {
    var found = false
    var ambiguous = false
    val complete = forDisplayLines(displays.asSequence(), target.display.id) { line ->
        if ("mCurrentFocus=" in line) {
            val fields = focus.find(line)?.groupValues
            if (found || fields == null || fields[1] != target.token || fields[2].toIntOrNull() != target.uid / 100000 ||
                fields[3] != target.pkg) ambiguous = true
            found = true
        }
    }
    return complete && found && !ambiguous
}

internal fun runVideoSwipe(target: VideoFocus.Target, next: Boolean, current: () -> Boolean,
    tick: () -> Unit, send: (Int, Float) -> Boolean,
    sameDisplay: () -> Boolean, sameWindow: () -> Boolean, focused: () -> Boolean = sameWindow): Boolean {
    val start = if (next) target.bottom else target.top
    val end = if (next) target.top else target.bottom
    // Losing the display is terminal, including for CANCEL. A second lookup in
    // finally could otherwise find a replacement already using that display ID.
    var detached = false
    fun attached(): Boolean {
        if (detached) return false
        detached = true
        if (!sameDisplay()) return false
        detached = false
        return true
    }
    if (target.display.id <= 0 || !current() || !attached() || !send(MotionEvent.ACTION_DOWN, start)) return false
    var completed = false
    try {
        for (i in 1..10) {
            tick()
            if (!current() || !attached()) return false
            if (i == 5 && (!focused() || !current() || !attached())) return false
            if (!send(MotionEvent.ACTION_MOVE, start + (end - start) * i / 10f)) return false
        }
        completed = current() && attached() && sameWindow() && current() && attached() && send(MotionEvent.ACTION_UP, end)
        return completed
    } finally {
        if (!completed && attached()) send(MotionEvent.ACTION_CANCEL, end)
    }
}
