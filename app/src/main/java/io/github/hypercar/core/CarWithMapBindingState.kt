package io.github.hypercar.core

import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.StartupRequirements
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** Identity supplied by DisplayManager, never inferred from a numeric display ID alone. */
internal data class CarWithMapIdentity(
    val id: Int, val uniqueId: String, val name: String, val ownerUid: Int,
    val ownerPackage: String, val type: Int, val width: Int, val height: Int,
    val windowToken: String? = null,
    val carPlusHostToken: String? = null,
) {
    val xiaomiParent get() = ownerPackage == CarWithSourceProvider.Xiaomi.packageName && name == ownerPackage
    val carPlusOwner get() = isCarPlusOwner(ownerPackage, ownerUid)
    fun displayOnly() = copy(windowToken = null, carPlusHostToken = null)
    fun wire() = arrayOf(id.toString(), uniqueId, name, ownerUid.toString(), ownerPackage,
        type.toString(), width.toString(), height.toString()).let { fields ->
            when {
                carPlusHostToken != null -> fields + arrayOf(requireNotNull(windowToken), carPlusHostToken)
                windowToken != null -> fields + windowToken
                else -> fields
            }
        }
    companion object {
        private val token = Regex("[0-9a-fA-F]{1,16}")
        // ColorOS can omit the package on a system virtual display. Preserve that
        // distinction from "android" when comparing identities across captures.
        private fun isCarPlusOwner(pkg: String, uid: Int) = (pkg.isEmpty() && uid == 1000) ||
            pkg == "android" || pkg == "com.autonavi.minimap" ||
            pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.")

        fun parse(fields: Array<String>?, discoveringCarPlus: Boolean = false): CarWithMapIdentity? {
            if (fields == null || fields.size !in 8..10) return null
            val window = fields.getOrNull(8)
            // Anonymous displays have no package binding. Carry both verified
            // window identities through Binder, even if UCar survives a host switch.
            val host = fields.getOrNull(9)
            if ((fields[4].isEmpty() && window != null) != (host != null)) return null
            if (host != null && (!token.matches(host) || host == window)) return null
            val uid = fields[3].toIntOrNull() ?: return null
            // A delegated Car+ display is only a candidate until the shell binds a visible UCar window.
            val carPlus = isCarPlusOwner(fields[4], uid) && (discoveringCarPlus || window != null)
            if (window != null && (!carPlus && fields[4] !in StartupRequirements.SYSTEM_MAP_PACKAGES || !token.matches(window))) return null
            val id = fields[0].toIntOrNull() ?: return null
            val type = fields[5].toIntOrNull() ?: return null
            val w = fields[6].toIntOrNull() ?: return null
            val h = fields[7].toIntOrNull() ?: return null
            // Car+ and system CarLife+ display names vary. The shell also verifies the unique
            // owner UID and the AMap UCar window before and after each filtered read.
            val validName = when (fields[4]) {
                CarWithSourceProvider.Xiaomi.packageName -> fields[2] == "com.xiaomi.ucar.minimap" || fields[2] == fields[4]
                CarWithSourceProvider.Oppo.packageName, in StartupRequirements.SYSTEM_MAP_PACKAGES -> fields[2].isNotBlank()
                else -> carPlus && fields[2].isNotBlank()
            }
            if (id <= 0 || fields[1].isBlank() || !validName || uid < 0 ||
                uid < 10000 && !(carPlus && uid == 1000) || type != 5 ||
                w !in 1..16384 || h !in 1..16384) return null
            return CarWithMapIdentity(id, fields[1], fields[2], uid, fields[4], type, w, h, window, host)
        }
    }
}

internal data class CarWithMapObservation(
    val source: CarWithMapIdentity?, val focused: Boolean?, val parentId: String?,
) {
    companion object {
        fun parse(fields: Array<String>?, owner: String = CarWithSourceProvider.Xiaomi.packageName): CarWithMapObservation {
            if (owner == CarWithSourceProvider.Xiaomi.packageName && fields?.size == 2 && fields[0] == "focused" && fields[1].isNotBlank())
                return CarWithMapObservation(null, true, fields[1])
            if (fields?.size == 2 && fields[0] == "away") return CarWithMapObservation(null, false, null)
            // Both Car+ ownership modes and system CarLife+ bind to a specific UCar window.
            val system = owner in StartupRequirements.SYSTEM_MAP_PACKAGES
            val trackedCarPlus = owner == CarWithSourceProvider.Oppo.packageName
            val identitySize = when {
                trackedCarPlus && fields?.getOrNull(4) == "" -> 10
                system || trackedCarPlus -> 9
                else -> 8
            }
            val hasFocus = fields?.size == identitySize + 1
            val identity = if (hasFocus) fields?.copyOfRange(0, identitySize) else fields
            val source = CarWithMapIdentity.parse(identity)
                ?.takeIf {
                    if (trackedCarPlus) hasFocus && it.carPlusOwner && it.windowToken != null
                    else it.ownerPackage == owner && (!system || hasFocus && it.windowToken != null)
                }
            val parent = source?.takeIf { it.xiaomiParent || owner != CarWithSourceProvider.Xiaomi.packageName }?.uniqueId
            val focused = when (fields?.takeIf { it.size == 1 || hasFocus }?.last()) {
                "focused" -> true.takeIf { parent != null }
                "away" -> false
                else -> null
            }
            return CarWithMapObservation(source, focused, parent)
        }
    }
}

/** Written by the serialized observer. A missed sample withdraws permission without inventing a new page entry. */
internal class CarWithForegroundEntry {
    private var display: String? = null
    private var revision = 0L
    @Volatile var current = 0L
        private set

    fun observe(focused: Boolean?, parentId: String?) {
        if (focused == false) display = null
        if (focused != true || parentId.isNullOrBlank()) {
            current = 0
            return
        }
        if (display != parentId) {
            display = parentId
            revision++
        }
        current = revision
    }
}

/** Only one current observation. A retired Binder call may still occupy the other worker. */
internal class CarWithMapProbes {
    private val outstanding = mutableSetOf<Long>()
    private var current: Long? = null

    @Synchronized fun available() = current == null && outstanding.size < 2
    @Synchronized fun start(id: Long): Boolean {
        if (!available() || !outstanding.add(id)) return false
        current = id
        return true
    }
    @Synchronized fun retire(id: Long? = null) {
        if (id == null || current == id) current = null
    }
    @Synchronized fun finish(id: Long) {
        outstanding.remove(id)
        retire(id)
    }
}

internal class CarWithMapBindingState<T : Any> {
    class Binding<T : Any>(val source: CarWithMapIdentity, val service: T, val access: Any,
                           val generation: Long = generations.incrementAndGet())
    private val lock = StampedLock()
    @Volatile var current: Binding<T>? = null
        private set
    fun update(source: CarWithMapIdentity, service: T, access: Any = service): Binding<T> {
        val stamp = lock.writeLock()
        try {
            return current?.takeIf { it.source == source && it.service === service && it.access === access }
                ?: Binding(source, service, access).also { current = it }
        } finally { lock.unlockWrite(stamp) }
    }
    // A new encoder can open the same display after stopUI. Keep the advertised
    // card number but fence late capture failures and write permits from its predecessor.
    fun forEncoder(expected: Binding<T>): Binding<T>? {
        val stamp = lock.writeLock()
        try {
            if (current !== expected) return null
            return Binding(expected.source, expected.service, expected.access, expected.generation).also { current = it }
        } finally { lock.unlockWrite(stamp) }
    }

    fun clearIfCurrent(expected: Binding<T>? = null): Boolean {
        val stamp = lock.writeLock()
        try {
            if (expected != null && current !== expected) return false
            current = null
            return true
        } finally { lock.unlockWrite(stamp) }
    }

    fun clear() { clearIfCurrent() }
    fun isCurrent(binding: Binding<T>) = current === binding
    fun acquireWrite(binding: Binding<T>): Long {
        val stamp = lock.tryReadLock()
        if (stamp == 0L || current === binding) return stamp
        lock.unlockRead(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) { if (stamp != 0L) lock.unlockRead(stamp) }
    private companion object { val generations = AtomicLong() }
}
