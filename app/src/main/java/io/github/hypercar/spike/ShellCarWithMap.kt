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
    if (diagnostic != null && diagnostic.size < 6) {
        val role = when (val pkg = field("ownerPackageName")) {
            null -> "none"
            CarWithSourceProvider.Oppo.packageName -> "ocar"
            "android" -> "system"
            "com.autonavi.minimap" -> "amap"
            else -> if (pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.")) "vendor" else "other"
        }
        val uidClass = when (field("ownerUid")?.toIntOrNull() ?: -1) {
            1000 -> "system"
            in 10000..Int.MAX_VALUE -> "app"
            else -> "other"
        }
        diagnostic.add("$id/$role/$uidClass/t${field("type")}/${field("logicalWidth")}x${field("logicalHeight")}")
    }
    // Physical and system virtual displays can have no owner. They are normal entries
    // in the same enumeration as CarWith's displays.
    val owner = field("ownerPackageName") ?: return null
    return CarWithMapIdentity.parse(arrayOf(id.toString(), field("uniqueId") ?: return null,
        field("name") ?: return null, field("ownerUid") ?: return null, owner,
        field("type") ?: return null, field("logicalWidth") ?: return null, field("logicalHeight") ?: return null), carPlus)
}

private val carPlusWindowOwner = Regex("""^\s*mOwnerUid=(\d+)\b.*\bpackage=com\.oplus\.ocar(?:\s|$)""")
private val windowDisplayId = Regex("""^\s*mDisplayId=(\d+)\b""")

// A system virtual display alone is not proof of Car+ ownership. Require a window
// attributed by WindowManager to the installed Car+ UID on this very display.
internal fun carPlusMapWindow(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>, carUid: Int): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    val (source, map) = systemMapWindow(candidates, displays, windows) ?: return null
    if (!source.carPlusOwner || source.type != 5 || source.id <= 0 || carUid < 0 ||
        map.userId != carUid / 100_000) return null
    if (source.ownerPackage == CarWithSourceProvider.Oppo.packageName)
        return (source to map).takeIf { source.ownerUid == carUid }
    var display: Int? = null
    var owner: Int? = null
    var surface = false
    var visible = false
    var onScreen = false
    var inWindow = false
    for (line in windows) {
        if (line.trimStart().startsWith("Window #")) {
            inWindow = true
            display = null
            owner = null
            surface = false
            visible = false
            onScreen = false
        } else if (!inWindow) continue
        else if ("mDisplayId=" in line) display = windowDisplayId.find(line)?.groupValues?.get(1)?.toIntOrNull()
        else if ("mOwnerUid=" in line) owner = carPlusWindowOwner.find(line)?.groupValues?.get(1)?.toIntOrNull()
        else if (line.trimStart().startsWith("mHasSurface=true isReadyForDisplay()=true")) surface = true
        else if (line.trim() == "isVisible=true") visible = true
        else if (line.trim() == "isOnScreen=true") onScreen = true
        if (surface && visible && onScreen && display == source.id && owner == carUid) return source to map
    }
    return null
}

// A system launcher can retain focus on a cached virtual display. Require one visible
// UCar surface across this owner's displays and reject focus from a different window.
private fun systemMapWindow(candidates: List<CarWithMapIdentity>, displays: List<String>,
    windows: List<String>): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
    val ids = candidates.mapTo(mutableSetOf()) { it.id }
    val (id, visible) = visibleInstrumentMapWindows(windows, ids).singleOrNull() ?: return null
    val source = candidates.singleOrNull { it.id == id } ?: return null
    if (visible.userId != source.ownerUid / 100_000 ||
        instrumentMapWindow(displays.asSequence(), source.id) { visible } != visible) return null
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
        val app = context.packageManager.getApplicationInfo(source.ownerPackage, 0)
        app.uid == source.ownerUid && (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0 ||
            (source.ownerPackage == "com.autonavi.minimap" || source.ownerPackage == CarWithSourceProvider.Oppo.packageName) &&
                dedicatedOwner(context, source))
    }.getOrDefault(false)

    private fun verifiedCarPlusWindow(context: Context, hosts: List<CarWithMapIdentity>, displays: List<String>,
        windows: List<String>): Pair<CarWithMapIdentity, InstrumentMapWindow>? {
        val uid = context.packageManager.getApplicationInfo(CarWithSourceProvider.Oppo.packageName, 0).uid
        return carPlusMapWindow(hosts, displays, windows, uid)?.takeIf { trustedCarPlusHost(context, it.first) }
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

    fun observe(context: Context, owner: String): Array<String>? {
        val (api, service) = manager()
        val diagnostic = if (owner == CarWithSourceProvider.Oppo.packageName) mutableListOf<String>() else null
        val candidates = candidates(api, service, owner, diagnostic)
        val matches = if (diagnostic != null) candidates.filter { it.ownerPackage == owner }
            else candidates.filter { dedicatedOwner(context, it) }
        fun away(reason: String) = if (owner == CarWithSourceProvider.Xiaomi.packageName) arrayOf("away")
            else arrayOf("away", if (diagnostic == null) reason else
                "$reason displays=${diagnostic.joinToString(",").ifEmpty { "none" }} candidates=${candidates.size} direct=${matches.size}")
        if (candidates.isEmpty()) return away("no_virtual_display")
        if (matches.isEmpty() && diagnostic == null) return away("unverified_owner")
        // One bounded query for all candidates, independent of frame capture and off the UI thread.
        val windows = ShellInstrumentMap.windowDump("displays") ?: return null
        val details by lazy { ShellInstrumentMap.windowDump("windows").orEmpty() }
        val selected = if (diagnostic != null) {
            verifiedCarPlusWindow(context, candidates, windows, details)?.first ?: run {
                val ids = candidates.mapTo(mutableSetOf()) { it.id }
                val visible = visibleInstrumentMapWindows(details, ids).size
                return away("no_verified_carplus_window visibleMaps=$visible windowsRead=${details.isNotEmpty()}")
            }
        } else activeCarWithMapDisplay(matches, windows) { details }
        if (selected != null) {
            if (read(api, service, selected.id, selected.carPlusOwner) != selected.copy(windowToken = null) ||
                !selected.carPlusOwner && !dedicatedOwner(context, selected)) return null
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
        return (selected?.wire() ?: emptyArray()) + focus
    }

    fun matches(context: Context, source: CarWithMapIdentity): Boolean {
        val (api, service) = manager()
        if (source.carPlusOwner && source.windowToken == null) return false
        return read(api, service, source.id, source.carPlusOwner) == source.copy(windowToken = null) &&
            if (source.carPlusOwner) trustedCarPlusHost(context, source) else dedicatedOwner(context, source)
    }
}
