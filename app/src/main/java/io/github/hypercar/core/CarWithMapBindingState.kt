package io.github.hypercar.core

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** Identity supplied by DisplayManager, never inferred from a numeric display ID alone. */
internal data class CarWithMapIdentity(
    val id: Int, val uniqueId: String, val name: String, val ownerUid: Int,
    val ownerPackage: String, val type: Int, val width: Int, val height: Int,
) {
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
            if (id <= 0 || fields[1].isBlank() || fields[2] !in setOf("com.xiaomi.ucar.minimap", "com.miui.carlink") ||
                fields[4] != "com.miui.carlink" || uid < 10000 || type != 5 ||
                w !in 1..16384 || h !in 1..16384) return null
            return CarWithMapIdentity(id, fields[1], fields[2], uid, fields[4], type, w, h)
        }
    }
}

internal data class CarWithMapObservation(
    val source: CarWithMapIdentity?, val focused: Boolean?, val parentId: String?,
) {
    companion object {
        fun parse(fields: Array<String>?): CarWithMapObservation {
            if (fields?.size == 2 && fields[0] == "focused" && fields[1].isNotBlank())
                return CarWithMapObservation(null, true, fields[1])
            // Older shell services return just the capture identity.
            val source = CarWithMapIdentity.parse(if (fields?.size == 9) fields.copyOfRange(0, 8) else fields)
            val parent = source?.takeIf { it.name == "com.miui.carlink" }?.uniqueId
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
