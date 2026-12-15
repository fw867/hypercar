package io.github.hypercar.iap2

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal const val IAP2_RECENTS = 1
internal const val IAP2_FAVORITES = 6
internal const val IAP2_PHONE_LIST_LIMIT = 20

internal data class Iap2PhoneListEntry(
    val number: String, val name: String, val type: Int = 0, val timestamp: Long = 0, val duration: Long = 0,
    val contact: Iap2ContactFields? = null,
)

/** Null means unavailable. An empty list is a successful read with no records. */
internal data class Iap2PhoneLists(
    val recents: List<Iap2PhoneListEntry>? = null, val favorites: List<Iap2PhoneListEntry>? = null,
)

internal class Iap2PhoneListSubscription(
    private val read: ((Set<Int>) -> Iap2PhoneLists)? = null,
    private val access: () -> Set<Int> = { if (read == null) emptySet() else setOf(IAP2_RECENTS, IAP2_FAVORITES) },
    private val submit: (Runnable) -> Unit = worker::execute,
) {
    private data class Request(
        val flags: Set<Int>, val groups: Map<Int, Set<Int>>, val counts: Map<Int, Int>, val combine: Boolean,
    )

    private data class Sample(val access: Set<Int>, val lists: Iap2PhoneLists)
    private data class Reply(val frame: Iap2Csm.Frame, val available: Set<Int>, val deadline: Long)
    private data class Encoded(val body: ByteArray, val hasContactFields: Boolean)

    private var request: Request? = null
    private var generation = 0L
    private var readingGeneration: Long? = null
    private var sample: Sample? = null
    private var nextReadAt = 0L
    private var nextCheckAt = 0L
    private var firstPollAt: Long? = null
    private var sent: ByteArray? = null
    private var observedAccess: Set<Int>? = null
    @Volatile private var queued: Reply? = null

    @Synchronized fun start(body: ByteArray): Boolean {
        val fields = Iap2Csm.parseParams(body)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return false
        val byId = fields.groupBy { it.id }
        val flags = LISTS.filterTo(linkedSetOf()) { it in byId }
        val groups = flags.mapNotNull { id ->
            val group = byId[id]?.singleOrNull()?.value ?: return@mapNotNull null
            val selectors = Iap2Csm.parseParams(group)
            if (selectors.any { it.value.isNotEmpty() } || selectors.size * Iap2Csm.PARAM_HEADER_BYTES != group.size)
                null else id to selectors.mapTo(mutableSetOf()) { it.id }
        }.toMap()
        fun count(id: Int): Int? {
            val bytes = byId[id]?.singleOrNull()?.value?.takeIf { it.size == 2 } ?: return null
            val limit = ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255)
            return if (limit == 0) IAP2_PHONE_LIST_LIMIT else limit.coerceAtMost(IAP2_PHONE_LIST_LIMIT)
        }
        val recentLimit = count(3)
        val combine = byId[4]?.singleOrNull()?.value?.singleOrNull()
        val favoriteLimit = count(8)
        // Limits and Combine select the availability flags only. Reads still require
        // an explicit, well-formed properties group (1 or 6) parsed above.
        if (recentLimit != null || combine == 0.toByte() || combine == 1.toByte()) flags.add(IAP2_RECENTS)
        if (favoriteLimit != null) flags.add(IAP2_FAVORITES)
        stop()
        request = Request(flags, groups, mapOf(IAP2_RECENTS to (recentLimit ?: IAP2_PHONE_LIST_LIMIT),
            IAP2_FAVORITES to (favoriteLimit ?: IAP2_PHONE_LIST_LIMIT)), combine = combine != 0.toByte())
        return true
    }

    @Synchronized fun stop() {
        generation++
        request = null
        sample = null
        sent = null
        queued = null
        observedAccess = null
        firstPollAt = null
        nextReadAt = 0L
        nextCheckAt = 0L
    }

    @Synchronized fun drain(now: Long): Iap2Csm.Frame? {
        val requested = request ?: return null
        val granted = refreshAccess()
        if (queued != null || now < nextCheckAt) return null
        nextCheckAt = now + if (sent == null) 0 else CHECK_MILLIS
        val allowed = granted.intersect(requested.groups.keys)
        if (sample?.let { it.access != granted } == true) {
            sample = null
            nextReadAt = 0L
        }
        val reader = read
        val began = firstPollAt ?: now.also { firstPollAt = it }
        if (reader != null && allowed.isNotEmpty()) {
            if (readingGeneration != generation && now >= nextReadAt) {
                val expected = generation
                readingGeneration = expected
                nextReadAt = now + REFRESH_MILLIS
                try {
                    submit(Runnable {
                        synchronized(this) {
                            if (generation != expected || refreshAccess() != granted) return@Runnable
                        }
                        val lists = runCatching { reader(allowed) }.getOrElse { Iap2PhoneLists() }
                        synchronized(this) {
                            if (generation != expected || refreshAccess() != granted) return@Runnable
                            readingGeneration = null
                            sample = Sample(granted, lists)
                        }
                    })
                } catch (_: RejectedExecutionException) {
                    readingGeneration = null
                    nextReadAt = now + CHECK_MILLIS
                }
            }
            if (sample == null && now - began < FIRST_READ_MILLIS) return null
        }
        val current = sample?.takeIf { it.access == granted }?.lists
        val recent = current?.recents?.takeIf { IAP2_RECENTS in allowed }
        val favorites = current?.favorites?.takeIf { IAP2_FAVORITES in allowed }
        val encoded = encode(requested, recent, favorites, IAP2_FAVORITES in granted)
        val body = encoded.body
        if (sent?.contentEquals(body) == true) return null
        val frame = Iap2Csm.Frame(0x4171, body)
        if (read != null) {
            val available = buildSet {
                if (recent != null) add(IAP2_RECENTS)
                if (favorites != null || encoded.hasContactFields) add(IAP2_FAVORITES)
            }
            queued = Reply(frame, available, now + REFRESH_MILLIS)
        } else sent = body
        return frame
    }

    @Synchronized fun guard(frame: Iap2Csm.Frame): Iap2QueuedControl {
        val reply = queued?.takeIf { it.frame === frame }
        if (reply == null) {
            // A revoked read must never fall through to an unguarded transport send.
            // The no-reader status-only reply is safe while that exact subscription still owns it.
            val expected = generation
            val current = { synchronized(this) {
                read == null && generation == expected && request != null && sent === frame.body
            } }
            return Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current,
                firstWriteDeadline = Long.MAX_VALUE)
        }
        val current = {
            synchronized(this) {
                val granted = refreshAccess()
                queued === reply && granted.containsAll(reply.available)
            }
        }
        return Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current,
            firstWriteDeadline = reply.deadline,
            onWritten = { finish(reply, written = true) }, onDiscarded = { finish(reply, written = false) })
    }

    /** Permission/receiver loss revokes prepared bytes and in-flight reads permanently. */
    private fun refreshAccess(): Set<Int> {
        val granted = access().toSet()
        if (observedAccess?.let { it != granted } == true) {
            generation++
            sample = null
            sent = null
            queued = null
            firstPollAt = null
            nextReadAt = 0L
            nextCheckAt = 0L
        }
        observedAccess = granted
        return granted
    }

    @Synchronized private fun finish(reply: Reply, written: Boolean) {
        if (queued !== reply) return
        if (written) sent = reply.frame.body
        else nextCheckAt = 0
        queued = null
    }

    private fun encode(request: Request, recent: List<Iap2PhoneListEntry>?, favorites: List<Iap2PhoneListEntry>?,
        mayShareContacts: Boolean): Encoded {
        var hasContactFields = false
        val body = buildList {
            for (id in LISTS) {
                if (id !in request.flags) continue
                val recents = id == IAP2_RECENTS
                val rows = if (recents) recent else favorites
                add(Iap2Csm.u8(if (recents) 0 else 5, if (rows == null) 0 else 1))
                if (rows == null) continue
                val selected = request.groups.getValue(id)
                val groups = if (recents && request.combine)
                    rows.groupBy { row -> (iap2ContactNumberKey(row.number) ?: row.number) to row.type }.values
                else rows.map(::listOf)
                var bytes = 0
                var count = 0
                for (entries in groups.take(request.counts.getValue(id))) {
                    val row = entries.first()
                    val contact = if (mayShareContacts) entries.map { it.contact }.distinct().singleOrNull() else null
                    val label = contact?.label?.takeIf { 3 in selected }
                    val addressBookId = contact?.addressBookId?.takeIf { 4 in selected }
                    val fields = Iap2Csm.u16(0, count) +
                        Iap2Csm.string(1, safeText(row.number, 48)) +
                        Iap2Csm.string(2, safeText(row.name.ifBlank { row.number }, 64)) +
                        (label?.let { Iap2Csm.string(3, it) } ?: byteArrayOf()) +
                        (addressBookId?.let { Iap2Csm.string(4, it) } ?: byteArrayOf()) + Iap2Csm.u8(5, 1) +
                        (if (!recents) byteArrayOf() else Iap2Csm.u8(6, row.type) +
                            (if (7 in selected) Iap2Csm.u64(7, row.timestamp) else byteArrayOf()) +
                            (if (8 in selected && entries.size == 1) Iap2Csm.u32(8, row.duration) else byteArrayOf()) +
                            Iap2Csm.u8(9, entries.size.coerceAtMost(255)))
                    val encoded = Iap2Csm.group(id, fields)
                    if (bytes + encoded.size > LIST_BYTE_BUDGET) break
                    add(encoded)
                    hasContactFields = hasContactFields || label != null || addressBookId != null
                    bytes += encoded.size
                    count++
                }
                add(Iap2Csm.u16(if (recents) 2 else 7, count))
            }
        }.fold(byteArrayOf(), ByteArray::plus)
        return Encoded(body, hasContactFields)
    }

    private fun safeText(value: String, limit: Int): String =
        value.filterNot(Char::isISOControl).take(limit).trimEnd { it.isHighSurrogate() }

    private companion object {
        val LISTS = listOf(IAP2_RECENTS, IAP2_FAVORITES)
        const val FIRST_READ_MILLIS = 1_500L
        const val CHECK_MILLIS = 250L
        const val REFRESH_MILLIS = 5_000L
        const val LIST_BYTE_BUDGET = 1_800
        val worker = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "iap2-phone-lists").apply { isDaemon = true }
        }
    }
}
