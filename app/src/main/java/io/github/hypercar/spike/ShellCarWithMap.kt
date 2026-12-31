package io.github.hypercar.spike

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.core.CarPlusHudPair
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.carui.InstrumentMapWindow
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.forDisplayLines
import io.github.hypercar.carui.instrumentMapFocus
import io.github.hypercar.carui.instrumentMapWindow
import io.github.hypercar.carui.ucarWindowHeader
import io.github.hypercar.carui.visibleInstrumentMapWindow
import io.github.hypercar.carui.visibleInstrumentMapWindows
import io.github.hypercar.carui.visibleMapSurface

internal fun carWithMapIdentity(id: Int, info: Any, carPlus: Boolean = false,
    diagnostic: MutableList<String>? = null, requirePowered: Boolean = false): CarWithMapIdentity? {
    fun field(name: String) = info.javaClass.getField(name).get(info)?.toString()
    if (id <= 0) return null
    if (requirePowered && field("state")?.toIntOrNull() == android.view.Display.STATE_OFF) return null
    val owner = field("ownerPackageName").orEmpty()
    val uid = field("ownerUid")
    if (diagnostic != null && diagnostic.size < 6) {
        val role = when (owner) {
            "" -> "none"
            CarWithSourceProvider.Xiaomi.packageName -> "carwith"
            CarWithSourceProvider.Oppo.packageName -> "ocar"
            "android" -> "system"
            "com.autonavi.minimap" -> "amap"
            else -> if (owner.startsWith("com.oplus.") || owner.startsWith("com.coloros.")) "vendor" else "other"
        }
        val uidClass = when (uid?.toIntOrNull() ?: -1) {
            1000 -> "system"
            in 10000..Int.MAX_VALUE -> "app"
            else -> "other"
        }
        diagnostic.add("$id/$role/$uidClass/t${field("type")}/${field("logicalWidth")}x${field("logicalHeight")}")
    }
    if (owner.isEmpty() && !carPlus) return null
    val display = CarWithMapIdentity.parse(arrayOf(id.toString(), field("uniqueId") ?: return null,
        field("name") ?: return null, uid ?: return null, owner,
        field("type") ?: return null, field("logicalWidth") ?: return null, field("logicalHeight") ?: return null), carPlus) ?: return null
    if (!carPlus || !display.carPlusOwner) return display
    val dpi = runCatching { field("logicalDensityDpi")?.toIntOrNull() }.getOrNull()?.takeIf { it in 72..960 }
    return if (dpi != null) display.copy(carPlusDpi = dpi) else display
}

private val windowOwner = Regex("""^\s*mOwnerUid=(\d+)\b.*?\s+package=([\w.]+)(?:\s|$)""")
private val windowDisplayId = Regex("""^\s*mDisplayId=(\d+)\b""")
private val windowIdentity = Regex("""^\s*Window #\d+ Window\{([0-9a-fA-F]+) u(\d+) """)
private val activityClass = Regex("""(?:[\w$]+)?(?:\.[\w$]+)+""")

private const val BAIDU_MINI = "com.baidu.hicar.minimap.MiniMapActivity"
private const val BAIDU_TASK = "com.baidu.BaiduMap/com.baidu.hicar."
private val mapSurfaceId = Regex("""(?:#(\d{1,20}))?\)/@0x([0-9a-fA-F]{1,16})\s*$""")
private val densityDpi = Regex("""\b(\d{1,5})dpi\b""")

private fun retiredMapLayer(line: String) =
    "mAnimatingExit=true" in line || "mDestroying=true" in line || "mRemoveOnExit=true" in line ||
        "mActivityRecord.visibleRequested=false" in line || "mLastHidden=true" in line ||
        "Surface: shown=false" in line || "mDrawState=" in line && "mDrawState=HAS_DRAWN" !in line

// A resize can replace the drawing surface without replacing the activity or
// window. Never carry a sample over that boundary. Exclude volatile layout seqs.
private fun surfaceKeyOf(line: String): String? {
    if (!line.substringAfter('=').startsWith("Surface(")) return null
    val match = mapSurfaceId.find(line)?.groupValues ?: return null
    if (match[2].all { it == '0' }) return null
    return match[1].ifEmpty { "0" } + "." + match[2]
}

private fun mapSurfaceKey(fields: List<String>, uid: Int, mini: Boolean): String? {
    var surface: String? = null
    var dpi: String? = null
    var drawn = false
    for (raw in fields) {
        val line = raw.trimStart()
        if (retiredMapLayer(line)) return null
        when {
            line.startsWith("mSurfaceController=") || line.startsWith("mSurface=") -> {
                val key = surfaceKeyOf(line) ?: return null
                if (surface != null && surface != key) return null
                surface = key
            }
            line.startsWith("mFullConfiguration=") -> dpi = densityDpi.find(line)?.groupValues?.get(1) ?: return null
            "mDrawState=" in line -> drawn = true
        }
    }
    if (!drawn || dpi == null) return null
    val role = if (mini) "m" else "c"
    return surface?.let { "$role.$uid.$dpi.$it" }
}

internal fun projectedWindowFocus(source: CarWithMapIdentity, displays: List<String>) = when {
    source.dedicatedMiniMap -> "away"
    source.mapProvider?.let { instrumentMapWindow(displays.asSequence(), source.id, it) }?.token == source.windowToken -> "focused"
    else -> "unknown"
}

private val otherTasks = MapProvider.entries.filter { it != MapProvider.AMAP && it != MapProvider.BAIDU }
    .map { it.packageName + "/" + it.mapActivity }
private fun otherMapTask(line: String) = BAIDU_TASK in line || ('/' in line && otherTasks.any { it in line })
private fun mapTask(line: String) = "com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity" in line || otherMapTask(line)

internal data class ProjectedWindows(val displays: List<String>, val windows: List<String>)

private fun String.isWindowHeader(): Boolean {
    val start = indexOfFirst { !it.isWhitespace() }
    return start >= 0 && startsWith("Window #", start)
}

// The common case has just one map in the complete snapshot. The caller still
// reads its DisplayInfo and verifies ownership after checking the window. Any
// competition (including a handset map) requires the full display arbitration.
internal fun amapWriteCandidates(source: CarWithMapIdentity, dump: ProjectedWindows,
    enumerate: () -> List<CarWithMapIdentity>): List<CarWithMapIdentity> {
    var maps = 0
    for ((index, line) in dump.windows.withIndex()) {
        if (!line.isWindowHeader()) continue
        if (" com.autonavi.minimap/" in line || " com.baidu.BaiduMap/" in line || otherMapTask(line)) {
            maps++
            if (maps > 1) return enumerate()
        } else if ('/' in line && " ${source.ownerPackage}/" !in line) {
            // Ignore unrelated handset apps only when this record proves display 0.
            // A missing, ambiguous or secondary ID still needs full arbitration.
            var handset = false
            for (i in index + 1 until dump.windows.size) {
                val field = dump.windows[i]
                if (field.isWindowHeader()) break
                if ("mDisplayId=" !in field) continue
                if (handset || windowDisplayId.find(field)?.groupValues?.get(1) != "0") return enumerate()
                handset = true
            }
            if (!handset) return enumerate()
        }
    }
    if (maps == 0) return emptyList()
    var focused = false
    for (line in dump.displays) {
        if ("mTopFullscreenOpaqueWindowState=" in line && mapTask(line) &&
            "Window{${source.amapWindowToken} " !in line) return enumerate()
        if ("mCurrentFocus=" !in line || "com.autonavi.minimap/" !in line && !otherMapTask(line)) continue
        if (focused || line.indexOf("mCurrentFocus=") != line.lastIndexOf("mCurrentFocus=")) return enumerate()
        focused = true
    }
    if (focused && instrumentMapWindow(dump.displays.asSequence(), source.id)?.token != source.amapWindowToken)
        return enumerate()
    return listOf(source.displayOnly())
}

// Focus alone may still refer to the old card. Require a unique visible UCar
// window and reject a competing focused map in the other half of the dump.
internal fun matchesVisibleAmap(source: CarWithMapIdentity, candidates: List<CarWithMapIdentity>,
    dump: ProjectedWindows): Boolean {
    if (!source.xiaomiAmap || source.amapWindowToken == null) return false
    // The observer already resolved the package UID. Check the current window
    // owner against that value without another PackageManager IPC per sample.
    val uid = source.surfaceKey?.substringAfter('.')?.substringBefore('.')?.toIntOrNull()
    val (display, _) = visibleProjectedMap(candidates, dump.displays, dump.windows, writing = true) { pkg ->
        uid.takeIf { pkg == MapProvider.AMAP.packageName }
    } ?: return false
    return display == source
}

// On HyperOS "visible-apps" includes the display section followed by visible
// app windows. Keep the independent top-window evidence for switching races.
internal fun projectedWindows(inTime: () -> Boolean = { true },
    query: (String) -> List<String>?): ProjectedWindows? {
    fun section(name: String) = if (!inTime()) null else query(name)?.takeIf { result ->
        inTime() && result.none { "DUMP TIMEOUT" in it }
    }
    val lines = section("visible-apps") ?: return null
    return combinedWindows(lines) {
        // Some releases only include windows. Read both original sections afresh.
        val displays = section("displays") ?: return null
        val windows = section("windows") ?: return null
        ProjectedWindows(displays, windows)
    }
}

// Drop layout, decor and transition history before scanning the same display
// section for focus, IME and top-window evidence on both screens.
private fun projectedDisplayLines(lines: List<String>) = lines.filter {
    "Display: mDisplayId=" in it || "mCurrentFocus=" in it || "mImeWindow=" in it ||
        "type=ime" in it || "mTopFullscreenOpaqueWindowState=" in it
}

private inline fun combinedWindows(lines: List<String>, unsupported: () -> ProjectedWindows?): ProjectedWindows? {
    val boundary = lines.indexOfFirst { it.isWindowHeader() }
    if (boundary > 0 && lines.first().startsWith("WINDOW MANAGER DISPLAY CONTENTS")) {
        // Keep complete lines (including Xiaomi's joined display headers).
        val displays = projectedDisplayLines(lines.subList(0, boundary))
        // A partial dump may already contain a complete old card but omit
        // the competing fullscreen window. Require the end of the window list.
        val end = lines.indexOfLast { it.trimStart().startsWith("mGlobalConfiguration=") }
        if (end <= boundary || displays.none { "Display: mDisplayId=" in it } ||
            displays.none { "mCurrentFocus=" in it }) return null
        return ProjectedWindows(displays, lines.subList(boundary, end))
    }
    return unsupported()
}

internal sealed interface CarPlusDiscovery {
    class Video(val source: CarWithMapIdentity, val displays: List<String>) : CarPlusDiscovery
    class Hud(val pair: CarPlusHudPair) : CarPlusDiscovery
    class Away(val reason: String) : CarPlusDiscovery
}

// Cache only a short negative capability hint. Capture, post-capture and TCP
// verification must each observe a new snapshot, even on a static card.
internal class CarPlusCombinedQuery {
    private data class Backoff(val until: Long, val window: CarWithMapIdentity?)
    @Volatile private var backoff: Backoff? = null

    fun read(source: CarWithMapIdentity?, deadline: Long, now: () -> Long,
        query: (String) -> List<String>?,
        select: (List<String>, List<String>) -> Pair<CarWithMapIdentity, InstrumentMapWindow>?
    ): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
        val started = now()
        if ((source != null && !source.boundCarPlusMap) || started >= deadline) return null
        val wait = backoff
        if (wait != null && started < wait.until && (wait.window == null || wait.window == source)) return null
        // Include visible non-app windows as well. ColorOS may use a system
        // display with a separate Car+ host token alongside the UCar activity.
        val lines = try { query("visible") } catch (_: Exception) { null }
        fun expired(): Boolean {
            if (now() < deadline) return false
            // The original per-section reads may fit even on ROMs where the
            // combined dump times out. Back off only the optional fast path.
            backoff = Backoff(started + 2_000L, source)
            return true
        }
        if (expired()) return null
        var windowsOnly = false
        val dump = lines?.takeIf(::completeCarPlusDump)?.let { snapshot ->
            combinedWindows(snapshot) {
                // Only a complete windows-only response is evidence of a ROM limitation.
                val firstWindow = snapshot.indexOfFirst { it.isWindowHeader() }
                windowsOnly = firstWindow >= 0 &&
                    snapshot.indexOfLast { it.trimStart().startsWith("mGlobalConfiguration=") } > firstWindow &&
                    snapshot.none { "Display: mDisplayId=" in it }
                null
            }
        }
        if (expired()) return null
        val result = dump?.let { select(it.displays, it.windows) }
        if (expired()) return null
        // The compact dump can omit SurfaceController even though "windows"
        // reports it. Recheck missing fields, but never retry an explicit token
        // or layer change against another snapshot of this frame.
        if (result != null && source?.carPlusSplitHost != null) {
            val seen = result.first
            val omitted = (seen.carPlusMapLayer == null && source.carPlusMapLayer != null) ||
                (seen.carPlusHostLayer == null && source.carPlusHostLayer != null)
            if (omitted && seen.sameSplitWindows(source) &&
                (seen.carPlusMapLayer == null || seen.carPlusMapLayer == source.carPlusMapLayer) &&
                (seen.carPlusHostLayer == null || seen.carPlusHostLayer == source.carPlusHostLayer)) {
                backoff = Backoff(started + 2_000L, source)
                return null
            }
        }
        // A ROM may omit the host or the display section. Recheck with the
        // original full queries; never splice half a dump into another one.
        if (result == null) backoff = when {
            windowsOnly -> Backoff(started + 30_000L, null)
            dump == null || source == null -> Backoff(started + 2_000L, source)
            else -> Backoff(started + 250L, source) // IME, overlapping windows or a temporarily hidden host
        }
        return result
    }

    // Some ROMs omit the card's explicit null focus only in "visible".
    // Trust a complete video result immediately. Before downgrading to HUD,
    // select again from two fresh sections, never from a mixture of the two.
    fun discover(now: () -> Long, query: (String, Long) -> List<String>?,
        select: (List<String>, List<String>, (CarPlusHudPair) -> Unit, (String) -> Unit) ->
            Pair<CarWithMapIdentity, InstrumentMapWindow>?): CarPlusDiscovery {
        val start = now()
        val fast = start + 120L
        val deadline = start + 500L // below one observer interval, independent of frame reads
        var focus: List<String> = emptyList()
        val quick = read(null, fast, now, { query(it, fast) }) { displays, windows ->
            focus = displays
            select(displays, windows, {}, {})?.takeUnless { (source, _) ->
                // Only a full query can establish that this ROM does not
                // supply layer identities. Frame checks can then stay fast.
                source.carPlusSplitHost != null && (source.carPlusMapLayer == null || source.carPlusHostLayer == null)
            }
        }
        if (quick != null) return CarPlusDiscovery.Video(quick.first, focus)
        var stage = "display"
        val full = carPlusSections({ now() < deadline }) {
            if (it == "windows") stage = "window"
            query(it, deadline)
        } ?: return CarPlusDiscovery.Away(if (now() >= deadline) "dump_timeout stage=$stage" else "${stage}_dump_failed")
        var reason = "no_verified_carplus_window"
        var hud: CarPlusHudPair? = null
        val video = select(full.displays, full.windows, { hud = it }, { reason = it })
        if (now() >= deadline) return CarPlusDiscovery.Away("dump_timeout stage=selection")
        if (video != null) return CarPlusDiscovery.Video(video.first, full.displays)
        return hud?.let { CarPlusDiscovery.Hud(it) } ?: CarPlusDiscovery.Away(reason)
    }
}

internal fun xiaomiMapDisplay(candidates: List<CarWithMapIdentity>, displays: List<String>,
    details: () -> List<String>, layerUid: (String) -> Int?): CarWithMapIdentity? {
    if (displays.any { "DUMP TIMEOUT" in it }) return null
    return visibleProjectedMap(candidates, displays, details(), layerUid = layerUid)?.first
}

/** A navigation task can move to a different display without changing its token.
 * A dedicated mini-map identifies the role. Shared displays also need proof of
 * a map activity, since a launcher and an app may both be on at the same size. */
internal fun visibleProjectedMap(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>, writing: Boolean = false, layerUid: (String) -> Int?): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    if (windows.any { "DUMP TIMEOUT" in it }) return null
    val hosts = candidates.filter { it.type == 5 && it.id > 0 && (it.ownerPackage == CarWithSourceProvider.Xiaomi.packageName ||
        it.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES) }
    if (hosts.isEmpty()) return null
    val headers = windows.indices.filter { windows[it].isWindowHeader() }
    val occupied = mutableSetOf<Int>()
    var selected: Pair<CarWithMapIdentity, InstrumentMapWindow>? = null
    for ((index, start) in headers.withIndex()) {
        val header = windows[start].trimEnd()
        val match = windowIdentity.find(header) ?: continue
        val component = header.substring(match.range.last + 1).removeSuffix("}:")
        if ('/' !in component) continue
        val pkg = component.substringBefore('/')
        val activity = component.substringAfter('/')
        val provider = MapProvider.entries.firstOrNull { it.packageName == pkg }
        val fields = windows.subList(start + 1, headers.getOrElse(index + 1) { windows.size })
        val id = fields.firstNotNullOfOrNull { windowDisplayId.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: if (provider != null) return null else continue
        val host = hosts.singleOrNull { it.id == id } ?: continue
        val xiaomi = host.ownerPackage == CarWithSourceProvider.Xiaomi.packageName
        if (provider == null && !host.dedicatedMiniMap) {
            // A separate launcher display is normal. A second visible app on
            // the selected map display makes a transition ambiguous.
            if (visibleMapSurface(fields)) occupied.add(id)
            continue
        }
        if (!visibleMapSurface(fields)) {
            if (fields.any { it.trim() == "isVisible=false" || it.trim() == "isOnScreen=false" }) continue
            return null
        }
        // Reject ambiguity while a task is moving between displays.
        if (selected != null) return null
        val title = header.substringAfter("Window #").substringAfter(' ').removeSuffix(":")
        val focus = instrumentMapFocus(displays.asSequence(), id) ?: return null
        val foreignFocus = focus != "mCurrentFocus=null" && focus != "mCurrentFocus=$title"
        if (foreignFocus && (provider != MapProvider.AMAP || mapTask(focus))) return null
        var onTop = false
        for (candidate in hosts) {
            var conflict = false
            val complete = forDisplayLines(displays.asSequence(), candidate.id) { raw ->
                val line = raw.trim()
                val top = line.startsWith("mTopFullscreenOpaqueWindowState=Window{")
                if (candidate.id == id) {
                    if (top) {
                        if (line.substringAfter('=') == title) onTop = true else conflict = true
                    }
                } else if (top || line.startsWith("mCurrentFocus=")) {
                    // Focus can lag discovery. Do not publish a frame while a
                    // second display reports a competing map in the write proof.
                    if (top || writing) {
                        if (mapTask(line) || " $pkg/" in line) conflict = true
                    } else if (provider != MapProvider.AMAP && otherMapTask(line)) conflict = true
                }
            }
            if (!complete || conflict) return null
        }
        if (writing && foreignFocus && !onTop) return null
        if (provider == MapProvider.AMAP) {
            // The outer loop already checks each record's visibility and rejects
            // a second visible map. Do not rescan the dump for the same header.
            val visible = ucarWindowHeader(header) ?: return null
            if (visible.userId != host.ownerUid / 100_000 || fields.any(::retiredMapLayer)) return null
            // Some system CarLife+ builds omit Surface details. Preserve the
            // token-only path there, but bind a reported surface across resize.
            val owners = fields.filter { it.trimStart().startsWith("mOwnerUid") }
            val owner = owners.singleOrNull()?.let { windowOwner.find(it)?.groupValues }
            if (owners.isNotEmpty() && owner == null) return null
            if (owner != null && owner[2] != pkg) return null
            val key = if (owner != null) {
                val uid = layerUid(pkg) ?: return null
                if (uid < 10000 || uid == host.ownerUid || uid / 100_000 != visible.userId ||
                    uid != owner[1].toIntOrNull()) return null
                mapSurfaceKey(fields, uid, false)
            } else null
            // Token-only compatibility is for builds omitting both surface
            // fields. A reported but invalid surface must never become legacy.
            if (key == null && (xiaomi || fields.any {
                val line = it.trimStart()
                line.startsWith("mSurfaceController") || line == "mSurface" ||
                    line.startsWith("mSurface=") || line.startsWith("mSurface ")
            })) return null
            selected = (if (xiaomi) host.copy(amapWindowToken = visible.token, surfaceKey = key)
                else host.copy(windowToken = visible.token,
                surfaceKey = key, layerPackage = pkg.takeIf { key != null })) to visible
            continue
        }
        val legacyBaidu = xiaomi && provider == MapProvider.BAIDU
        val mini = legacyBaidu && activity == BAIDU_MINI && host.dedicatedMiniMap
        val eligible = if (legacyBaidu) host.verifiedXiaomiHost() else host.acceptsLayer(pkg)
        if (!eligible) return null
        if (provider != null && activity != provider.mapActivity && !mini) return null
        if (provider == null && !activityClass.matches(activity)) return null
        val uid = layerUid(pkg) ?: return null
        if (uid < 10000 || uid == host.ownerUid ||
            host.ownerUid / 100_000 != uid / 100_000) return null
        val identity = match.groupValues
        val user = identity[2].toIntOrNull() ?: return null
        val owner = fields.firstNotNullOfOrNull { windowOwner.find(it)?.groupValues } ?: return null
        if (user != uid / 100_000 || owner[1].toIntOrNull() != uid || owner[2] != pkg) return null
        val window = InstrumentMapWindow(identity[1], user)
        if (title != "Window{${window.token} u$user $pkg/$activity}" || !header.endsWith(":")) return null
        val surface = mapSurfaceKey(fields, uid, mini) ?: return null
        selected = host.copy(windowToken = window.token, surfaceKey = surface,
            layerPackage = pkg.takeUnless { legacyBaidu }) to window
    }
    return selected?.takeUnless { it.first.id in occupied }
}

// A card may have explicit null focus, but not missing focus or an opaque
// window belonging to a different activity. The host must own the focus.
private fun splitDisplayMatches(displays: List<String>, id: Int, title: String, card: Boolean): Boolean {
    var focused = false
    var conflict = false
    val complete = forDisplayLines(displays.asSequence(), id) { raw ->
        val line = raw.trim()
        if (line.startsWith("mCurrentFocus=")) {
            if (focused || (line != "mCurrentFocus=$title" && !(card && line == "mCurrentFocus=null")))
                conflict = true
            focused = true
        }
        if (line.startsWith("mTopFullscreenOpaqueWindowState=") &&
            line != "mTopFullscreenOpaqueWindowState=null" && line != "mTopFullscreenOpaqueWindowState=$title")
            conflict = true
    }
    return complete && focused && !conflict
}

// Only promote a HUD pair to video when both activity records are unambiguous.
// The caller has already authenticated the package UIDs and visibility. Some
// ColorOS builds omit SurfaceController, but an explicitly invalid layer fails.
// Empty means omitted. A null return must never be upgraded to video.
private fun splitWindowLayer(fields: List<String>): String? {
    var owner = false
    var display = false
    var layer: String? = null
    for (raw in fields) {
        val line = raw.trimStart()
        when {
            line.startsWith("mDisplayId=") -> {
                if (display) return null
                display = true
            }
            line.startsWith("mOwnerUid=") -> {
                if (owner) return null
                owner = true
            }
            line.startsWith("mSurfaceController=") || line.startsWith("mSurface=") -> {
                val key = surfaceKeyOf(line) ?: return null
                if (layer != null && layer != key) return null
                layer = key
            }
        }
    }
    return if (owner && display) layer.orEmpty() else null
}

// Some ColorOS launcher windows carry a private title instead of an activity.
// They still need the exact focus record, installed host UID and package.
private fun carPlusTitle(title: String, pkg: String): Boolean {
    val component = title.substringAfter(' ').substringAfter(' ').removeSuffix("}")
    if (component.isBlank() || '{' in component || '}' in component) return false
    return '/' !in component || component.startsWith("$pkg/") && activityClass.matches(component.substringAfter('/'))
}

// Prefer a Car+ host on the map display. A separate host is eligible only
// under the stricter two-display proof, never by display geometry alone.
internal fun carPlusMapWindow(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>, carUid: Int, amapUid: () -> Int? = { null },
    splitHud: ((CarPlusHudPair) -> Unit)? = null,
    splitVideo: Boolean = false,
    reject: (String) -> Unit = {}): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    fun denied(reason: String): Nothing? {
        reject(reason)
        return null
    }
    val (source, map) = systemMapWindow(candidates, displays, windows, reject) ?: return null
    if (!source.carPlusOwner || source.type != 5 || source.id <= 0 || carUid < 0 ||
        map.userId != carUid / 100_000) return denied("invalid_carplus_host")
    if (source.ownerPackage == CarWithSourceProvider.Oppo.packageName)
        return if (source.ownerUid == carUid) source to map else denied("carplus_uid_mismatch")

    // On an anonymous system display, also authenticate the owner of the exact
    // visible UCar token. A different AMap window cannot vouch for it.
    val anonymous = source.ownerPackage.isEmpty()
    val mapUid = if (anonymous) {
        amapUid()?.takeIf { it >= 10000 && it / 100_000 == map.userId }
            ?: return denied("amap_uid_unavailable")
    } else null
    // Match the full window description, not just a token which may have been
    // reused between the display and window dumps.
    var focus: String? = null
    if (anonymous) forDisplayLines(displays.asSequence(), source.id) { line ->
        if ("mCurrentFocus=" in line) focus = line.substringAfter("mCurrentFocus=").trim().takeUnless { it == "null" }
    }
    var focusedToken: String? = null
    var mapVerified = !anonymous
    var hostFailure: String? = null
    var hostElsewhere = false
    val sibling = if ((splitVideo || splitHud != null) && anonymous && candidates.size == 2)
        candidates.singleOrNull { it.id != source.id && it.id > 0 && it.type == 5 &&
            it.ownerPackage.isEmpty() && it.ownerUid == 1000 } else null
    val siblingFocus = sibling?.let { instrumentMapFocus(displays.asSequence(), it.id) }
        ?.substringAfter("mCurrentFocus=")?.trim()?.takeIf { it.startsWith("Window{") }
    var siblingToken: String? = null
    var mapTitle: String? = null
    var hostLayer: String? = null
    var mapLayer: String? = null
    var unsafeVideo = false
    val checkPair = splitVideo && siblingFocus != null && carUid != mapUid
    var competingActivity = false
    var hostIdentityMismatch = false
    val hostPackage = CarWithSourceProvider.Oppo.packageName
    val hosts = mutableSetOf<String>()
    val headers = windows.indices.filter { windows[it].trimStart().startsWith("Window #") }
    for ((index, start) in headers.withIndex()) {
        val identity = windowIdentity.find(windows[start])?.groupValues ?: continue
        val fields = windows.subList(start + 1, headers.getOrElse(index + 1) { windows.size })
        val display = fields.firstOrNull { "mDisplayId=" in it }
            ?.let { windowDisplayId.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        // The other screen can prove the host. It is never a pixel source.
        val onSibling = sibling != null && display == sibling.id
        if (!onSibling && display != source.id && (display == null || display <= 0 || hostPackage !in windows[start])) continue
        if (identity[2].toIntOrNull() != map.userId) {
            if (checkPair && (onSibling || display == source.id) && visibleMapSurface(fields)) unsafeVideo = true
            continue
        }
        val owner = fields.firstOrNull { "mOwnerUid=" in it }?.let { windowOwner.find(it)?.groupValues }
        val hostMatches = owner != null && owner[2] == hostPackage && owner[1].toIntOrNull() == carUid
        // A package prefix or a class name containing the host's name does not
        // make another visible activity part of the Car+ desktop.
        if (sibling != null && (display == source.id || onSibling) && '/' in windows[start] &&
            !(display == source.id && identity[1] == map.token) && !hostMatches && visibleMapSurface(fields))
            competingActivity = true
        if (checkPair && display == source.id && identity[1] != map.token &&
            (owner?.get(1)?.toIntOrNull() == mapUid || '/' in windows[start]) && visibleMapSurface(fields))
            unsafeVideo = true
        if (owner == null) continue
        if (display != source.id) {
            if (hostMatches) hostElsewhere = true
            if (hostMatches && onSibling &&
                siblingFocus != null && windows[start].trimEnd().endsWith(" $siblingFocus:") &&
                visibleMapSurface(fields) && fields.none(::retiredMapLayer)) {
                if (siblingToken != null) unsafeVideo = true
                siblingToken = identity[1]
                if (checkPair && siblingFocus.startsWith("Window{${identity[1]} u${map.userId} ") &&
                    siblingFocus.endsWith('}') && carPlusTitle(siblingFocus, hostPackage))
                    hostLayer = splitWindowLayer(fields)
            }
            continue
        }
        val focused = focus != null && windows[start].trimEnd().endsWith(" $focus:")
        if (identity[1] == map.token) {
            if (anonymous && owner[2] == "com.autonavi.minimap" && owner[1].toIntOrNull() == mapUid) {
                if (fields.any(::retiredMapLayer)) return denied("amap_window_retiring")
                if (checkPair) {
                    mapLayer = splitWindowLayer(fields)
                    if (mapVerified || ucarWindowHeader(windows[start]) != map || !visibleMapSurface(fields) ||
                        mapLayer == null) unsafeVideo = true
                    mapTitle = windows[start].trimEnd().substringAfter("Window #").substringAfter(' ').removeSuffix(":")
                }
                mapVerified = true
                if (focused) focusedToken = map.token
            }
            continue
        }
        if (!hostMatches) {
            if (owner[2] == hostPackage || owner[1].toIntOrNull() == carUid) hostIdentityMismatch = true
            continue
        }
        // #609: distinguish a hidden host from a missing host without a second dump.
        val failure = when {
            fields.none { it.trimStart().startsWith("mHasSurface=true isReadyForDisplay()=true") } -> "carplus_surface_unready"
            fields.none { it.trim() == "isVisible=true" } -> "carplus_host_hidden"
            fields.none { it.trim() == "isOnScreen=true" } -> "carplus_host_offscreen"
            anonymous && fields.any { "mObscured=true" in it } -> "carplus_host_obscured"
            anonymous && fields.any(::retiredMapLayer) -> "carplus_host_retiring"
            else -> null
        }
        if (failure != null) {
            hostFailure = failure
            continue
        }
        hosts.add(identity[1])
        if (focused) focusedToken = identity[1]
    }
    if (!mapVerified) return denied("unverified_amap_owner")
    if (hosts.isEmpty() && sibling != null && !competingActivity && hostFailure == null && !hostIdentityMismatch &&
        (focus == null || focusedToken == map.token)) {
        siblingToken?.let { token ->
            val pair = CarPlusHudPair(source.displayOnly(), sibling, map.token, token)
            val title = mapTitle
            if (hostLayer != null && mapLayer != null && !unsafeVideo && title != null && siblingFocus != null &&
                splitDisplayMatches(displays, source.id, title, card = true) &&
                splitDisplayMatches(displays, sibling.id, siblingFocus, card = false)) {
                pair.videoSource(mapLayer?.takeIf { it.isNotEmpty() }, hostLayer?.takeIf { it.isNotEmpty() })
                    ?.let { return it to map }
            }
            if (splitHud != null && pair.valid()) splitHud(pair)
        }
    }
    if (hosts.isEmpty()) return denied(hostFailure ?: when {
        hostIdentityMismatch -> "carplus_host_identity_mismatch"
        hostElsewhere -> "carplus_host_other_display"
        else -> "no_same_display_carplus_window"
    })
    if (!anonymous) return source to map

    // The two dumps can straddle a card/fullscreen transition. For an unfocused
    // map only accept its own visible Car+ host (or a display without input focus).
    if (focus != null && focusedToken == null) return denied("unverified_carplus_focus")
    if (focusedToken != map.token) {
        if (candidates.any { it.id != source.id && instrumentMapWindow(displays.asSequence(), it.id) != null })
            return denied("competing_amap_focus")
    }
    // Stable across reordered dumps. A focused launcher must vouch for itself.
    val host = focusedToken?.takeIf { it in hosts } ?: hosts.min()
    return source.copy(carPlusHostToken = host) to map
}

// A system launcher can retain focus on a cached virtual display. Require one visible
// UCar surface across this owner's displays and reject focus from a different window.
private fun systemMapWindow(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>, reject: (String) -> Unit = {}): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    val ids = candidates.mapTo(mutableSetOf()) { it.id }
    val maps = visibleInstrumentMapWindows(windows, ids) { reason ->
        reject("no_unique_amap_window visibleMaps=0 detail=$reason")
    }
    val (id, visible) = maps.singleOrNull() ?: run {
        if (maps.isNotEmpty()) reject("no_unique_amap_window visibleMaps=" + maps.size)
        return null
    }
    val source = candidates.singleOrNull { it.id == id } ?: return null
    if (visible.userId != source.ownerUid / 100_000 ||
        instrumentMapWindow(displays.asSequence(), source.id) { visible } != visible) {
        reject("amap_user_focus_or_ime_mismatch")
        return null
    }
    return source.copy(windowToken = visible.token) to visible
}

// With one focused UCar in the entire snapshot the current display is the
// only possible match. The caller still checks its live DisplayInfo at the
// capture/write boundary. Split cards always need a fresh inventory of both.
internal fun carPlusProofCandidates(source: CarWithMapIdentity, displays: List<String>, windows: List<String>,
    enumerate: () -> List<CarWithMapIdentity>): List<CarWithMapIdentity> {
    if (source.carPlusSplitHost != null || !source.boundCarPlusMap ||
        instrumentMapWindow(displays.asSequence(), source.id)?.token != source.windowToken) return enumerate()
    var found = false
    for (line in windows) {
        if (!line.isWindowHeader()) continue
        val window = ucarWindowHeader(line) ?: continue
        if (found || window.token != source.windowToken) return enumerate()
        found = true
    }
    return if (found) listOf(source.displayOnly()) else enumerate()
}

/** One immutable window dump distinguishes a cached card from the active full map. */
internal fun activeCarWithMapDisplay(candidates: List<CarWithMapIdentity>, windows: List<String>,
    layerUid: (String) -> Int? = { null },
    visibleWindows: () -> List<String> = { emptyList() }): CarWithMapIdentity? {
    if (candidates.any { it.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES }) {
        return visibleProjectedMap(candidates, windows, visibleWindows(), layerUid = layerUid)?.first
    }
    return activeAmapWindow(candidates, windows, visibleWindows)?.first
}

private fun activeAmapWindow(candidates: List<CarWithMapIdentity>, windows: List<String>,
    visibleWindows: () -> List<String>): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    val focused = candidates.mapNotNull { source ->
        instrumentMapWindow(windows.asSequence(), source.id)?.takeIf { it.userId == source.ownerUid / 100_000 }
            ?.let { source to it }
    }
    if (focused.isNotEmpty()) return focused.singleOrNull()
    val details by lazy(visibleWindows)
    return candidates.mapNotNull { source ->
        instrumentMapWindow(windows.asSequence(), source.id) {
            visibleInstrumentMapWindow(details, source.id)
        }?.takeIf { it.userId == source.ownerUid / 100_000 }?.let { source to it }
    }.singleOrNull()
}

private val focusedActivity = Regex("""\bmCurrentFocus=Window\{[0-9a-fA-F]+ u(\d+) ([\w.]+)/[\w.$]+\}""")

/** A visible map can supply pixels while the projected launcher still owns focus. */
internal fun carWithForeground(candidates: List<CarWithMapIdentity>,
    windows: List<String>): Boolean? {
    val parents = candidates.filter { it.xiaomiParent }
    if (parents.isEmpty()) return false
    val parent = parents.singleOrNull() ?: return null
    val user = parent.ownerUid / 100_000
    if (instrumentMapWindow(windows.asSequence(), parent.id)?.userId == user) return true
    var focus: MatchResult? = null
    val complete = forDisplayLines(windows.asSequence(), parent.id) { line ->
        if ("mCurrentFocus=" in line) focus = focusedActivity.find(line)
    }
    val activity = focus?.groupValues ?: return null
    return if (complete && activity[1].toIntOrNull() == user && activity[2] != "com.autonavi.minimap") false else null
}

/** Read-only discovery. No virtual display, activity, surface or navigation task is created. */
internal object ShellCarWithMap {
    private fun manager(): Pair<Class<*>, Any> {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "display") as IBinder
        val api = Class.forName("android.hardware.display.IDisplayManager")
        val service = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        return api to service
    }

    private fun read(api: Class<*>, service: Any, id: Int, carPlus: Boolean = false,
        diagnostic: MutableList<String>? = null, requirePowered: Boolean = false): CarWithMapIdentity? {
        if (id <= 0) return null
        val info = api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(service, id) ?: return null
        return carWithMapIdentity(id, info, carPlus, diagnostic, requirePowered)
    }

    private fun dedicatedOwner(context: Context, source: CarWithMapIdentity): Boolean {
        val pm = context.packageManager
        return pm.getApplicationInfo(source.ownerPackage, 0).uid == source.ownerUid &&
            pm.getPackagesForUid(source.ownerUid)?.singleOrNull() == source.ownerPackage
    }

    private fun candidates(api: Class<*>, service: Any, owner: String, diagnostic: MutableList<String>? = null,
                           mapOnly: Boolean = true): List<CarWithMapIdentity> {
        val carPlus = owner == CarWithSourceProvider.Oppo.packageName
        // Android 13+ added includeDisabled; older releases expose the no-argument method.
        val ids = try { api.getMethod("getDisplayIds", Boolean::class.javaPrimitiveType).invoke(service, false) }
            catch (_: NoSuchMethodException) { api.getMethod("getDisplayIds").invoke(service) } as IntArray
        return ids.asSequence().mapNotNull { read(api, service, it, carPlus, diagnostic, requirePowered = mapOnly && !carPlus) }
            .filter { it.ownerPackage == owner || carPlus && it.carPlusOwner }.toList()
    }

    private fun trustedCarPlusHost(context: Context, source: CarWithMapIdentity): Boolean = runCatching {
        // No package to resolve for ColorOS system displays. Only accept a
        // window-bound identity, re-enumerated before and after the UID-filtered read.
        if (source.ownerPackage.isEmpty()) return@runCatching source.carPlusOwner &&
            source.id > 0 && source.type == 5 && source.windowToken != null && source.carPlusHostToken != null
        val app = context.packageManager.getApplicationInfo(source.ownerPackage, 0)
        app.uid == source.ownerUid && (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0 ||
            (source.ownerPackage == "com.autonavi.minimap" || source.ownerPackage == CarWithSourceProvider.Oppo.packageName) &&
                dedicatedOwner(context, source))
    }.getOrDefault(false)

    private fun verifiedCarPlusWindow(context: Context, hosts: List<CarWithMapIdentity>, displays: List<String>,
        windows: List<String>, splitHud: ((CarPlusHudPair) -> Unit)? = null,
        reject: (String) -> Unit = {}): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(CarWithSourceProvider.Oppo.packageName, 0).uid
        val selected = carPlusMapWindow(hosts, displays, windows, uid, amapUid = {
            runCatching { pm.getApplicationInfo("com.autonavi.minimap", 0).uid }.getOrNull()
        }, splitHud = splitHud, splitVideo = true, reject = reject) ?: return null
        if (!trustedCarPlusHost(context, selected.first)) {
            reject("unverified_carplus_host")
            return null
        }
        return selected
    }

    private fun layerUid(context: Context, pkg: String): Int? {
        val pm = context.packageManager
        val uid = try { pm.getApplicationInfo(pkg, 0).uid }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) { return null }
        return uid.takeIf { pm.getPackagesForUid(uid)?.singleOrNull() == pkg }
    }

    fun currentContentWindow(context: Context, source: CarWithMapIdentity, writing: Boolean = false,
        onWindowLost: () -> Unit): InstrumentMapWindow? {
        if (!source.contentWindow && !source.systemMapWindow) return null
        // The compatibility queries share one deadline. Missing a sample must
        // not turn a delayed answer into a window-loss notification.
        val deadline = SystemClock.elapsedRealtime() + if (writing) 240L else 120L
        fun inTime() = SystemClock.elapsedRealtime() < deadline
        val dump = if (source.systemMapWindow) {
            // ROMs without visible-apps must still prove both halves of this snapshot.
            val displays = systemWindowDump("displays", deadline) ?: return null
            if (!inTime()) return null
            ProjectedWindows(displays, systemWindowDump("windows", deadline) ?: return null)
        } else projectedWindows(::inTime) { ShellInstrumentMap.binderWindowDump(it, deadline) } ?: return null
        val (api, service) = manager()
        val owned = candidates(api, service, source.ownerPackage).filter { it.ownerUid == source.ownerUid }
        val selected = visibleProjectedMap(owned, dump.displays, dump.windows, writing) { layerUid(context, it) }
        if (SystemClock.elapsedRealtime() >= deadline) return null
        if (selected?.first == source) return selected.second
        onWindowLost()
        return null
    }

    private val carPlusCombined = CarPlusCombinedQuery()
    // Discovery may run concurrently with a frame. Share neither answers
    // nor a slow discovery's capability backoff with the frame verifier.
    private val carPlusDiscovery = CarPlusCombinedQuery()
    private val discoveryShell = CarPlusShellProof()

    private fun currentCarPlusPair(context: Context, source: CarWithMapIdentity, displays: List<String>, windows: List<String>):
        Pair<CarWithMapIdentity, InstrumentMapWindow>? {
        val hosts = carPlusProofCandidates(source, displays, windows) {
            val (api, service) = manager()
            candidates(api, service, CarWithSourceProvider.Oppo.packageName)
        }
        return verifiedCarPlusWindow(context, hosts, displays, windows)
    }

    private fun combinedCarPlusWindow(context: Context, source: CarWithMapIdentity, deadline: Long) =
        carPlusCombined.read(source, deadline, SystemClock::elapsedRealtime,
            { ShellInstrumentMap.binderWindowDump(it, deadline) },
            { displays, windows -> currentCarPlusPair(context, source, displays, windows) })

    private fun carPlusSection(section: String, deadline: Long, shell: CarPlusShellProof = carPlusShell,
        binderDeadline: Long = deadline) =
        carPlusProofDump({ SystemClock.elapsedRealtime() < deadline },
            { ShellInstrumentMap.binderWindowDump(section, binderDeadline) },
            { shell.read(deadline, SystemClock::elapsedRealtime) { ShellInstrumentMap.shellWindowDump(section, it) } })

    internal fun captureCarPlusWindow(context: Context, source: CarWithMapIdentity, direct: Boolean,
        onWindowLost: () -> Unit): InstrumentMapWindow? {
        // Preserve the independent dumpsys fallback for oversized Binder
        // sections, but never wait several seconds on each half of a sample.
        val deadline = SystemClock.elapsedRealtime() + if (direct) 120L else 240L
        return carPlusCaptureProof(source, { SystemClock.elapsedRealtime() < deadline },
            combined = { if (direct) combinedCarPlusWindow(context, source, deadline) else null },
            query = { section -> if (direct) carPlusSection(section, deadline)
                else carPlusShell.read(deadline, SystemClock::elapsedRealtime) { ShellInstrumentMap.shellWindowDump(section, it) } },
            select = { displays, windows -> currentCarPlusPair(context, source, displays, windows) },
            onWindowLost = onWindowLost)
    }

    fun matchesWindow(context: Context, source: CarWithMapIdentity): Boolean {
        if (source.boundCarPlusMap) {
            // The card can remain alive behind a fullscreen map. Re-select on
            // the verifier worker, with a single budget below the native 300 ms.
            val deadline = SystemClock.elapsedRealtime() + 240L
            val combined = combinedCarPlusWindow(context, source, deadline)
            if (combined != null) return combined.first == source && matches(context, source) &&
                SystemClock.elapsedRealtime() < deadline
            return carPlusWriteProof(source, { SystemClock.elapsedRealtime() < deadline },
                query = { carPlusSection(it, deadline) },
                select = { displays, windows -> currentCarPlusPair(context, source, displays, windows)?.first },
                stillBound = { matches(context, source) })
        }
        if (source.contentWindow || source.systemMapWindow)
            return currentContentWindow(context, source, writing = true) {} != null && matches(context, source)
        return currentXiaomiAmap(source, writing = true) {} && matches(context, source)
    }

    fun currentXiaomiAmap(source: CarWithMapIdentity, writing: Boolean, onWindowLost: () -> Unit): Boolean {
        if (!source.xiaomiAmap || source.amapWindowToken == null || source.surfaceKey == null) return false
        // A hidden card can survive a switch. Re-select among all CarWith displays
        // after encoding, without holding the native write permit or retiring a newer ticket.
        val deadline = SystemClock.elapsedRealtime() + if (writing) 240L else 120L
        val dump = projectedWindows({ SystemClock.elapsedRealtime() < deadline }) { section ->
            ShellInstrumentMap.queryWindow(true, { ShellInstrumentMap.binderWindowDump(section, deadline) },
                { systemShell.read(deadline, SystemClock::elapsedRealtime) { ShellInstrumentMap.shellWindowDump(section, it) } })
        } ?: return false
        val owned = amapWriteCandidates(source, dump) {
            val (api, service) = manager()
            candidates(api, service, source.ownerPackage).filter { it.ownerUid == source.ownerUid }
        }
        if (SystemClock.elapsedRealtime() >= deadline) return false
        val matches = matchesVisibleAmap(source, owned, dump)
        if (SystemClock.elapsedRealtime() >= deadline) return false
        if (!matches) onWindowLost()
        return matches
    }

    internal fun systemWindowDump(section: String, deadline: Long = SystemClock.elapsedRealtime() + 120L): List<String>? {
        return carPlusProofDump({ SystemClock.elapsedRealtime() < deadline },
            { ShellInstrumentMap.binderWindowDump(section, deadline) },
            { systemShell.read(deadline, SystemClock::elapsedRealtime) { ShellInstrumentMap.shellWindowDump(section, it) } })
    }

    fun currentSystemWindow(context: Context, source: CarWithMapIdentity, displays: List<String>,
        direct: Boolean, onWindowLost: () -> Unit): InstrumentMapWindow? {
        if (source.carPlusOwner) return null
        val (api, service) = manager()
        val owned = candidates(api, service, source.ownerPackage).filter { it.ownerUid == source.ownerUid }
        val windows = if (source.systemMapWindow) systemWindowDump("windows")
            else ShellInstrumentMap.windowDump("windows", direct)
        val selected = visibleProjectedMap(owned, displays, windows ?: return null) { layerUid(context, it) }
        if (selected == null || selected.first != source) {
            onWindowLost()
            return null
        }
        return selected.second
    }

    // Check the virtual display identity independently of foreground window checks.
    fun videoDisplayCheck(screen: VideoDisplay): () -> Boolean {
        val (api, service) = manager()
        val method = api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
        return check@{
            val info = method.invoke(service, screen.id) ?: return@check false
            fun field(name: String) = info.javaClass.getField(name).get(info)?.toString()
            field("type") == "5" && field("uniqueId") == screen.identity && field("name") == screen.name &&
                field("state")?.toIntOrNull() != android.view.Display.STATE_OFF &&
                field("ownerUid")?.toIntOrNull() == screen.uid && field("ownerPackageName").orEmpty() == screen.owner &&
                field("logicalWidth")?.toIntOrNull() == screen.width && field("logicalHeight")?.toIntOrNull() == screen.height
        }
    }

    fun videoFocus(context: Context, host: String, panelId: Int, panelPackage: String): VideoFocus {
        val (api, service) = manager()
        val screens = if (host.isEmpty()) {
            // The service also checks the actual VirtualDisplay instance in its media-card registry.
            val info = api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(service, panelId)
                ?: return VideoFocus.Blocked
            fun field(name: String) = info.javaClass.getField(name).get(info)?.toString()
            if (field("type") != "5" || field("name") != SpikeShell.MEDIA_CARD_DISPLAY_NAME) return VideoFocus.Blocked
            listOf(VideoDisplay(panelId, field("uniqueId") ?: return VideoFocus.Blocked,
                field("logicalWidth")!!.toInt(), field("logicalHeight")!!.toInt(),
                field("ownerPackageName").orEmpty(), field("ownerUid")!!.toInt(), SpikeShell.MEDIA_CARD_DISPLAY_NAME))
        } else {
            if (CarWithSourceProvider.values().none { it.packageName == host }) return VideoFocus.Blocked
            candidates(api, service, host, mapOnly = false).filter { source ->
                if (source.ownerPackage == host) {
                    (host != CarWithSourceProvider.Xiaomi.packageName || source.xiaomiParent) &&
                        dedicatedOwner(context, source)
                } else source.ownerUid == 1000 && source.ownerPackage in setOf("", "android")
            }.map { VideoDisplay(it.id, it.uniqueId, it.width, it.height, it.ownerPackage, it.ownerUid, it.name) }
        }
        if (screens.isEmpty()) return VideoFocus.Blocked
        return shortVideoFocus(host, panelPackage, screens,
            ShellInstrumentMap.windowDump("displays") ?: return VideoFocus.Blocked,
            ShellInstrumentMap.windowDump("windows") ?: return VideoFocus.Blocked) { pkg ->
            runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull()
        }
    }

    fun observe(context: Context, owner: String): Array<String>? {
        val (api, service) = manager()
        val carPlus = owner == CarWithSourceProvider.Oppo.packageName
        val diagnostic = if (carPlus || owner == CarWithSourceProvider.Xiaomi.packageName) mutableListOf<String>() else null
        val candidates = candidates(api, service, owner, diagnostic)
        val matches = if (carPlus) candidates.filter { it.ownerPackage == owner }
            else candidates.filter { dedicatedOwner(context, it) }
        fun away(reason: String) = arrayOf("away", if (diagnostic == null) reason else
                "$reason displays=${diagnostic.joinToString(",").ifEmpty { "none" }} candidates=${candidates.size} " +
                    "direct=${matches.size} ownerless=${candidates.count { it.ownerPackage.isEmpty() }}")
        if (candidates.isEmpty()) return away(if (!carPlus && !diagnostic.isNullOrEmpty())
            "no_carwith_candidate" else "no_virtual_display")
        if (matches.isEmpty() && !carPlus) return away("unverified_owner")
        fun carPlusReply(source: CarWithMapIdentity, displays: List<String>): Array<String> {
            if (!matchesDisplays(api, service, source)) return away("display_identity_changed")
            // A card can own input focus on its private screen while Car+ is
            // showing the launcher on the host. Don't announce fullscreen.
            val focused = source.carPlusSplitHost == null &&
                instrumentMapWindow(displays.asSequence(), source.id)?.userId == source.ownerUid / 100_000
            return source.wire() + if (focused) "focused" else "away"
        }
        fun hudReply(pair: CarPlusHudPair): Array<String> {
            if (read(api, service, pair.card.id, true, requirePowered = true) != pair.card ||
                read(api, service, pair.host.id, true, requirePowered = true) != pair.host)
                return away("display_identity_changed")
            return pair.wire()
        }
        if (carPlus) {
            val result = carPlusDiscovery.discover(SystemClock::elapsedRealtime, { section, deadline ->
                if (section == "visible") ShellInstrumentMap.binderWindowDump(section, deadline)
                else carPlusSection(section, deadline, discoveryShell, minOf(deadline, SystemClock.elapsedRealtime() + 120L))
            }) { displays, windows, hud, reject ->
                verifiedCarPlusWindow(context, candidates, displays, windows, hud, reject)
            }
            return when (result) {
                is CarPlusDiscovery.Video -> carPlusReply(result.source, result.displays)
                is CarPlusDiscovery.Hud -> hudReply(result.pair)
                is CarPlusDiscovery.Away -> away(result.reason)
            }
        }
        // One bounded query for all candidates, independent of frame capture and off the UI thread.
        val combined = if (owner == CarWithSourceProvider.Xiaomi.packageName)
            runCatching { projectedWindows { ShellInstrumentMap.binderWindowDump(it) } }.getOrNull() else null
        val windows = combined?.displays ?: ShellInstrumentMap.windowDump("displays") ?: return null
        val details by lazy {
            combined?.windows ?: ShellInstrumentMap.windowDump("windows").orEmpty()
        }
        val selected = if (owner == CarWithSourceProvider.Xiaomi.packageName) {
            xiaomiMapDisplay(matches, windows, { details }) { layerUid(context, it) }
        } else activeCarWithMapDisplay(matches, windows, { layerUid(context, it) }) { details }
        if (selected != null) {
            if (read(api, service, selected.id, selected.carPlusOwner, requirePowered = selected.requiresWindowProof) != selected.displayOnly())
                return null
            if (!selected.carPlusOwner && !dedicatedOwner(context, selected)) return null
        }
        if (selected?.contentWindow == true) return selected.wire() + projectedWindowFocus(selected, windows)
        if (owner != CarWithSourceProvider.Xiaomi.packageName) {
            if (selected == null) return away("no_unique_map_window")
            val focused = instrumentMapWindow(windows.asSequence(), selected.id)?.userId == selected.ownerUid / 100_000
            return selected.wire() + if (focused) "focused" else "away"
        }
        val focus = when (carWithForeground(matches, windows)) {
            true -> {
                if (selected == null) {
                    val parent = matches.single { it.xiaomiParent }
                    if (read(api, service, parent.id) != parent || !dedicatedOwner(context, parent)) return null
                    return arrayOf("focused", parent.uniqueId)
                }
                "focused"
            }
            false -> "away"
            null -> "unknown"
        }
        if (selected == null && focus == "away") return away("no_unique_map_window")
        return (selected?.wire() ?: emptyArray()) + focus
    }

    fun matches(context: Context, source: CarWithMapIdentity): Boolean {
        val (api, service) = manager()
        if (source.carPlusOwner && source.windowToken == null) return false
        return matchesDisplays(api, service, source) &&
            if (source.carPlusOwner) trustedCarPlusHost(context, source) else dedicatedOwner(context, source)
    }

    private fun matchesDisplays(api: Class<*>, service: Any, source: CarWithMapIdentity): Boolean {
        if (read(api, service, source.id, source.carPlusOwner, requirePowered = source.requiresWindowProof) != source.displayOnly())
            return false
        val host = source.carPlusSplitHost ?: return true
        return read(api, service, host.id, true, requirePowered = true) == host
    }

    // Discovery runs off the capture path. If the bounded Binder dump failed,
    // retry the entire section via dumpsys, never splice partial responses.
    private val carPlusShell = CarPlusShellProof()
    private val systemShell = CarPlusShellProof()
}

// One handle per query. Timeout may race ProcessBuilder.start(), so registration
// after cancellation must also terminate the child, never a later query's process.
internal class WindowDumpCancellation {
    private var cancelled = false
    private var terminate: (() -> Unit)? = null

    @Synchronized fun register(stop: () -> Unit) {
        if (cancelled) stop() else terminate = stop
    }

    @Synchronized fun release() { terminate = null }

    fun cancel() {
        val stop = synchronized(this) {
            cancelled = true
            terminate.also { terminate = null }
        }
        stop?.invoke()
    }
}

/** A slow shell fallback cannot hold the write permit or queue work behind another dump. */
internal class CarPlusShellProof {
    private val worker = java.util.concurrent.ThreadPoolExecutor(0, 1, 10L,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "CarPlus-window").apply { isDaemon = true } })

    fun read(deadline: Long, now: () -> Long, query: (WindowDumpCancellation) -> List<String>?): List<String>? {
        if (now() >= deadline) return null
        val cancellation = WindowDumpCancellation()
        val future = try {
            worker.submit<List<String>?> { if (now() < deadline) query(cancellation) else null }
        } catch (_: java.util.concurrent.RejectedExecutionException) { return null }
        return try {
            val remaining = deadline - now()
            if (remaining <= 0L) null else future.get(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                ?.takeIf { now() < deadline }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.TimeoutException) {
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } finally {
            if (future.cancel(true)) runCatching { cancellation.cancel() }
        }
    }
}

internal fun completeCarPlusDump(lines: List<String>) =
    lines.any { it.isNotBlank() } && lines.none { "DUMP TIMEOUT" in it }

// An oversized Binder response can fail before the deadline. Otherwise a
// successful legacy capture would be rejected on every write on that ROM.
internal inline fun carPlusProofDump(inTime: () -> Boolean, binder: () -> List<String>?,
    shell: () -> List<String>?, noinline onTimeout: (() -> Unit)? = null): List<String>? {
    val direct = try { binder() } catch (_: Exception) { null }
    if (!inTime()) return null
    if (direct != null && completeCarPlusDump(direct)) return direct
    val fallback = shell()
    if (!inTime()) return null
    if (fallback != null && completeCarPlusDump(fallback)) return fallback
    if (onTimeout != null && (direct?.any { "DUMP TIMEOUT" in it } == true ||
            fallback?.any { "DUMP TIMEOUT" in it } == true)) onTimeout()
    return null
}

private inline fun carPlusSections(inTime: () -> Boolean, query: (String) -> List<String>?): ProjectedWindows? {
    if (!inTime()) return null
    val displays = query("displays")?.takeIf(::completeCarPlusDump) ?: return null
    if (!inTime()) return null
    val windows = query("windows")?.takeIf(::completeCarPlusDump) ?: return null
    return if (inTime()) ProjectedWindows(projectedDisplayLines(displays), windows) else null
}

// One budget per observation, including fallback. A timeout is a missed frame,
// not proof that the previous window has gone away.
internal inline fun carPlusCaptureProof(source: CarWithMapIdentity, inTime: () -> Boolean,
    combined: () -> Pair<CarWithMapIdentity, InstrumentMapWindow>?, query: (String) -> List<String>?,
    select: (List<String>, List<String>) -> Pair<CarWithMapIdentity, InstrumentMapWindow>?,
    onWindowLost: () -> Unit): InstrumentMapWindow? {
    if (!source.boundCarPlusMap || !inTime()) return null
    val selected = combined() ?: run {
        val dump = carPlusSections(inTime, query) ?: return null
        select(dump.displays, dump.windows)
    }
    if (!inTime()) return null
    if (selected != null && selected.first == source) return selected.second
    onWindowLost()
    return null
}

internal inline fun carPlusWriteProof(source: CarWithMapIdentity, inTime: () -> Boolean,
    query: (String) -> List<String>?, select: (List<String>, List<String>) -> CarWithMapIdentity?,
    stillBound: () -> Boolean): Boolean {
    if (!source.boundCarPlusMap) return false
    val dump = carPlusSections(inTime, query) ?: return false
    return select(dump.displays, dump.windows) == source && inTime() && stillBound() && inTime()
}
