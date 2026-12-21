package io.github.hypercar.spike

import android.content.Context
import android.os.IBinder
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.carui.InstrumentMapWindow
import io.github.hypercar.carui.forDisplayLines
import io.github.hypercar.carui.instrumentMapWindow
import io.github.hypercar.carui.visibleInstrumentMapWindow
import io.github.hypercar.carui.visibleInstrumentMapWindows

internal fun carWithMapIdentity(id: Int, info: Any, carPlus: Boolean = false,
    diagnostic: MutableList<String>? = null): CarWithMapIdentity? {
    fun field(name: String) = info.javaClass.getField(name).get(info)?.toString()
    if (id <= 0) return null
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
    return CarWithMapIdentity.parse(arrayOf(id.toString(), field("uniqueId") ?: return null,
        field("name") ?: return null, uid ?: return null, owner,
        field("type") ?: return null, field("logicalWidth") ?: return null, field("logicalHeight") ?: return null), carPlus)
}

private val windowOwner = Regex("""^\s*mOwnerUid=(\d+)\b.*?\s+package=([\w.]+)(?:\s|$)""")
private val windowDisplayId = Regex("""^\s*mDisplayId=(\d+)\b""")
private val windowIdentity = Regex("""^\s*Window #\d+ Window\{([0-9a-fA-F]+) u(\d+) """)

// A system virtual display alone is not proof of Car+ ownership. Require a window
// attributed by WindowManager to the installed Car+ UID on this very display.
internal fun carPlusMapWindow(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>, carUid: Int, amapUid: () -> Int? = { null },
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
    val hosts = mutableSetOf<String>()
    val headers = windows.indices.filter { windows[it].trimStart().startsWith("Window #") }
    for ((index, start) in headers.withIndex()) {
        val identity = windowIdentity.find(windows[start])?.groupValues ?: continue
        if (identity[2].toIntOrNull() != map.userId) continue
        val fields = windows.subList(start + 1, headers.getOrElse(index + 1) { windows.size })
        val display = fields.firstOrNull { "mDisplayId=" in it }
            ?.let { windowDisplayId.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        if (display != source.id) continue
        val owner = fields.firstOrNull { "mOwnerUid=" in it }?.let { windowOwner.find(it)?.groupValues } ?: continue
        val focused = focus != null && windows[start].trimEnd().endsWith(" $focus:")
        if (identity[1] == map.token) {
            if (anonymous && owner[2] == "com.autonavi.minimap" && owner[1].toIntOrNull() == mapUid) {
                mapVerified = true
                if (focused) focusedToken = map.token
            }
            continue
        }
        if (owner[2] != CarWithSourceProvider.Oppo.packageName || owner[1].toIntOrNull() != carUid) continue
        if (fields.any { it.trimStart().startsWith("mHasSurface=true isReadyForDisplay()=true") } &&
            fields.any { it.trim() == "isVisible=true" } && fields.any { it.trim() == "isOnScreen=true" } &&
            (!anonymous || fields.none { "mObscured=true" in it })) {
            hosts.add(identity[1])
            if (focused) focusedToken = identity[1]
        }
    }
    if (!mapVerified) return denied("unverified_amap_owner")
    if (hosts.isEmpty()) return denied("no_same_display_carplus_window")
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
    val maps = visibleInstrumentMapWindows(windows, ids)
    val (id, visible) = maps.singleOrNull() ?: run {
        reject("no_unique_amap_window visibleMaps=" + maps.size)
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

/** One immutable window dump distinguishes a cached card from the active full map. */
internal fun activeCarWithMapDisplay(candidates: List<CarWithMapIdentity>, windows: List<String>,
    visibleWindows: () -> List<String> = { emptyList() }): CarWithMapIdentity? {
    if (candidates.any { it.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES }) {
        return systemMapWindow(candidates, windows, visibleWindows())?.first
    }
    val focused = candidates.filter { source ->
        instrumentMapWindow(windows.asSequence(), source.id)?.userId == source.ownerUid / 100_000
    }
    if (focused.isNotEmpty()) return focused.singleOrNull()
    val details by lazy(visibleWindows)
    return candidates.filter { source ->
        instrumentMapWindow(windows.asSequence(), source.id) {
            visibleInstrumentMapWindow(details, source.id)
        }?.userId == source.ownerUid / 100_000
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
        diagnostic: MutableList<String>? = null): CarWithMapIdentity? {
        if (id <= 0) return null
        val info = api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(service, id) ?: return null
        return carWithMapIdentity(id, info, carPlus, diagnostic)
    }

    private fun dedicatedOwner(context: Context, source: CarWithMapIdentity): Boolean {
        val pm = context.packageManager
        return pm.getApplicationInfo(source.ownerPackage, 0).uid == source.ownerUid &&
            pm.getPackagesForUid(source.ownerUid)?.singleOrNull() == source.ownerPackage
    }

    private fun candidates(api: Class<*>, service: Any, owner: String, diagnostic: MutableList<String>? = null): List<CarWithMapIdentity> {
        val carPlus = owner == CarWithSourceProvider.Oppo.packageName
        // Android 13+ added includeDisabled; older releases expose the no-argument method.
        val ids = try { api.getMethod("getDisplayIds", Boolean::class.javaPrimitiveType).invoke(service, false) }
            catch (_: NoSuchMethodException) { api.getMethod("getDisplayIds").invoke(service) } as IntArray
        return ids.asSequence().mapNotNull { read(api, service, it, carPlus, diagnostic) }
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
        windows: List<String>, reject: (String) -> Unit = {}): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(CarWithSourceProvider.Oppo.packageName, 0).uid
        val selected = carPlusMapWindow(hosts, displays, windows, uid, amapUid = {
            runCatching { pm.getApplicationInfo("com.autonavi.minimap", 0).uid }.getOrNull()
        }, reject = reject) ?: return null
        if (!trustedCarPlusHost(context, selected.first)) {
            reject("unverified_carplus_host")
            return null
        }
        return selected
    }

    fun currentSystemWindow(context: Context, source: CarWithMapIdentity, displays: List<String>,
        onWindowLost: () -> Unit): InstrumentMapWindow? {
        val (api, service) = manager()
        val windows = ShellInstrumentMap.windowDump("windows") ?: return null
        val selected = if (source.carPlusOwner) {
            verifiedCarPlusWindow(context, candidates(api, service, CarWithSourceProvider.Oppo.packageName), displays, windows)
        } else {
            val owned = candidates(api, service, source.ownerPackage).filter { it.ownerUid == source.ownerUid }
            systemMapWindow(owned, displays, windows)
        }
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
            candidates(api, service, host).filter { source ->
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
        // One bounded query for all candidates, independent of frame capture and off the UI thread.
        val windows = ShellInstrumentMap.windowDump("displays")
            ?: return if (carPlus) away("display_dump_failed") else null
        val details by lazy { ShellInstrumentMap.windowDump("windows").orEmpty() }
        val selected = if (carPlus) {
            if (details.isEmpty() || details.any { "DUMP TIMEOUT" in it }) return away("window_dump_failed")
            var reason = "no_verified_carplus_window"
            verifiedCarPlusWindow(context, candidates, windows, details) { reason = it }?.first ?: return away(reason)
        } else activeCarWithMapDisplay(matches, windows) { details }
        if (selected != null) {
            if (read(api, service, selected.id, selected.carPlusOwner) != selected.displayOnly())
                return if (carPlus) away("display_identity_changed") else null
            if (!selected.carPlusOwner && !dedicatedOwner(context, selected)) return null
        }
        if (owner != CarWithSourceProvider.Xiaomi.packageName) {
            if (selected == null) return away("no_unique_amap_window")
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
        if (selected == null && focus == "away") return away("no_unique_amap_window")
        return (selected?.wire() ?: emptyArray()) + focus
    }

    fun matches(context: Context, source: CarWithMapIdentity): Boolean {
        val (api, service) = manager()
        if (source.carPlusOwner && source.windowToken == null) return false
        return read(api, service, source.id, source.carPlusOwner) == source.displayOnly() &&
            if (source.carPlusOwner) trustedCarPlusHost(context, source) else dedicatedOwner(context, source)
    }
}
