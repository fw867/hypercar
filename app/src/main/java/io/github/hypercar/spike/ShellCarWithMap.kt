package io.github.hypercar.spike

import android.content.Context
import android.os.IBinder
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.carui.instrumentMapWindow
import io.github.hypercar.carui.visibleInstrumentMapWindow

internal fun carWithMapIdentity(id: Int, info: Any): CarWithMapIdentity? {
    fun field(name: String) = info.javaClass.getField(name).get(info)?.toString()
    // Physical and system virtual displays can have no owner. They are normal entries
    // in the same enumeration as CarWith's displays.
    if (field("ownerPackageName") != "com.miui.carlink") return null
    return CarWithMapIdentity.parse(arrayOf(id.toString(), field("uniqueId") ?: return null,
        field("name") ?: return null, field("ownerUid") ?: return null, "com.miui.carlink",
        field("type") ?: return null, field("logicalWidth") ?: return null, field("logicalHeight") ?: return null))
}

/** One immutable window dump distinguishes a cached card from the active full map. */
internal fun activeCarWithMapDisplay(candidates: List<CarWithMapIdentity>, windows: List<String>,
    visibleWindows: () -> List<String> = { emptyList() }): CarWithMapIdentity? {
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

    private fun read(api: Class<*>, service: Any, id: Int): CarWithMapIdentity? {
        if (id <= 0) return null
        val info = api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(service, id) ?: return null
        return carWithMapIdentity(id, info)
    }

    private fun dedicatedOwner(context: Context, source: CarWithMapIdentity): Boolean {
        val pm = context.packageManager
        return pm.getApplicationInfo(source.ownerPackage, 0).uid == source.ownerUid &&
            pm.getPackagesForUid(source.ownerUid)?.singleOrNull() == source.ownerPackage
    }

    fun observe(context: Context): Array<String>? {
        val (api, service) = manager()
        // Android 13+ added includeDisabled; older releases expose the no-argument method.
        val ids = try { api.getMethod("getDisplayIds", Boolean::class.javaPrimitiveType).invoke(service, false) }
            catch (_: NoSuchMethodException) { api.getMethod("getDisplayIds").invoke(service) } as IntArray
        val matches = ids.asSequence().mapNotNull { read(api, service, it) }.filter { dedicatedOwner(context, it) }.toList()
        if (matches.isEmpty()) return null
        // One bounded query for all candidates, independent of frame capture and off the UI thread.
        val windows = ShellInstrumentMap.windowDump("displays") ?: return null
        val selected = activeCarWithMapDisplay(matches, windows) {
            ShellInstrumentMap.windowDump("windows").orEmpty()
        } ?: return null
        // A virtual display may have been destroyed/reused while the window snapshot was read.
        return selected.takeIf { read(api, service, it.id) == it && dedicatedOwner(context, it) }?.wire()
    }

    fun matches(context: Context, source: CarWithMapIdentity): Boolean {
        val (api, service) = manager()
        return read(api, service, source.id) == source && dedicatedOwner(context, source)
    }
}
