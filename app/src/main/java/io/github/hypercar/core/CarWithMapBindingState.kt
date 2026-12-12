package io.github.hypercar.core

import io.github.hypercar.session.CarWithSourceProvider
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** Identity supplied by DisplayManager, never inferred from a numeric display ID alone. */
internal data class CarWithMapIdentity(
    val id: Int, val uniqueId: String, val name: String, val ownerUid: Int,
    val ownerPackage: String, val type: Int, val width: Int, val height: Int,
) {
    val xiaomiParent get() = ownerPackage == CarWithSourceProvider.Xiaomi.packageName && name == ownerPackage
    fun wire() = arrayOf(id.toString(), uniqueId, name, ownerUid.toString(), ownerPackage,
        type.toString(), width.toString(), height.toString())
    companion object {
        fun parse(fields: Array<String>?): CarWithMapIdentity? {
            if (fields == null || fields.size != 8) return null
            val id = fields[0].toIntOrNull() ?: return null
            val uid = fields[3].toIntOrNull() ?: return null
            val type = fields[5].toIntOrNull() ?: return null
            val w = fields[6].toIntOrNull() ?: return null
            val h = fields[7].toIntOrNull() ?: return null
            // Do not assume a fixed Car+ display name. The shell also verifies the unique
            // owner UID and the AMap UCar window before and after each filtered read.
            val validName = when (fields[4]) {
                CarWithSourceProvider.Xiaomi.packageName -> fields[2] == "com.xiaomi.ucar.minimap" || fields[2] == fields[4]
                CarWithSourceProvider.Oppo.packageName -> fields[2].isNotBlank()
                else -> false
            }
            if (id <= 0 || fields[1].isBlank() || !validName || uid < 10000 || type != 5 ||
                w !in 1..16384 || h !in 1..16384) return null
            return CarWithMapIdentity(id, fields[1], fields[2], uid, fields[4], type, w, h)
        }
    }
}

internal data class CarWithMapObservation(
    val source: CarWithMapIdentity?, val focused: Boolean?, val parentId: String?,
) {
    companion object {
        fun parse(fields: Array<String>?, provider: CarWithSourceProvider = CarWithSourceProvider.Xiaomi): CarWithMapObservation {
            if (provider == CarWithSourceProvider.Xiaomi && fields?.size == 2 && fields[0] == "focused" && fields[1].isNotBlank())
                return CarWithMapObservation(null, true, fields[1])
            if (fields?.size == 2 && fields[0] == "away") return CarWithMapObservation(null, false, null)
            // Older shell services return just the capture identity.
            val source = CarWithMapIdentity.parse(if (fields?.size == 9) fields.copyOfRange(0, 8) else fields)
                ?.takeIf { it.ownerPackage == provider.packageName }
            val parent = source?.takeIf { it.xiaomiParent || provider == CarWithSourceProvider.Oppo }?.uniqueId
            val focused = when (fields?.takeIf { it.size == 1 || it.size == 9 }?.last()) {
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

internal class CarWithMapBindingState<T : Any> {
    class Binding<T : Any>(val source: CarWithMapIdentity, val service: T) {
        val generation = generations.incrementAndGet()
    }
    private val lock = StampedLock()
    @Volatile var current: Binding<T>? = null
        private set
    fun update(source: CarWithMapIdentity, service: T): Binding<T> {
        val stamp = lock.writeLock()
        try {
            return current?.takeIf { it.source == source && it.service === service }
                ?: Binding(source, service).also { current = it }
        } finally { lock.unlockWrite(stamp) }
    }
    fun clear() {
        val stamp = lock.writeLock()
        try { current = null } finally { lock.unlockWrite(stamp) }
    }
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
