package io.github.hypercar.navigation

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import org.json.JSONObject

/** Per-binding bounded transport. Large callbacks can carry a pipe or ordered base64 chunks. */
internal class LinkPayload(
    private val carPlus: () -> Boolean = { false },
    private val projected: () -> Boolean = { true },
) {
    data class Message(val text: String, val receivedAt: Long, val order: Long = 0, val completedOrder: Long = order,
                       val carPlusTransfer: CompletedTransfer? = null)
    class CompletedTransfer(val id: String, val completedAt: Long)
    private class Transfer(val size: Int, val chunks: Array<ByteArray?>, val started: Long, val order: Long,
                           var bytes: Int = 0)
    private val transfers = linkedMapOf<String, Transfer>()
    private val quarantined = linkedMapOf<String, Long>()
    private class Detail(val stamp: Message, val type: Int, val data: JSONObject?)
    private val pending = mutableListOf<Detail>()
    var discardedTurns = 0L
        private set
    // A selection or a failed decode can drop queued turns after accept().
    // Report once per envelope even if this is the binding's final callback.
    inline fun trackDiscardedTurns(report: (Long) -> Unit, process: () -> Unit) {
        val before = discardedTurns
        try {
            process()
        } finally {
            val dropped = discardedTurns - before
            if (dropped > 0L) report(dropped)
        }
    }

    private fun removePending(shouldRemove: (Detail) -> Boolean) {
        pending.removeAll { detail ->
            val remove = shouldRemove(detail)
            if (remove && detail.type == 4) discardedTurns++
            remove
        }
    }
    private data class LanePacket(val id: String, val size: Int, val hash: Int)
    private class LaneReceipt(val at: Long, val start: Long, val end: Long)
    private val recentLanes = linkedMapOf<LanePacket, LaneReceipt>()
    private var selectionOrder = 0L
    var laneRenewalAfter = Long.MIN_VALUE
        private set
    private var waitingSince: Long? = null
    private var rejectedOrder = Long.MIN_VALUE
    private var rejectedCompletion = Long.MIN_VALUE

    fun rejected(message: Message) = message.order == rejectedOrder && message.completedOrder == rejectedCompletion

    // Entries of one callback are dispatched consecutively. After discarding
    // the blocker, never let the tail of the same callback bypass it.
    private fun rejectBatch(message: Message): Boolean {
        // Two unnumbered callbacks share (0, 0) but need not belong to the same batch.
        if (message.order != 0L || message.completedOrder != 0L) {
            rejectedOrder = message.order
            rejectedCompletion = message.completedOrder
        }
        return false
    }

    // begin_transfer has no business type. Until an earlier envelope is decoded,
    // a turn or lane withdrawal could belong to the route it is replacing.
    private fun blocker(order: Long) = transfers.values.firstOrNull { it.order > selectionOrder && it.order < order }

    // Called only for an actual route change or stop. Repeating the current
    // selection must not unblock updates behind an unfinished replacement.
    fun selected(through: Long) {
        selectionOrder = maxOf(selectionOrder, through)
        removePending { it.stamp.order < selectionOrder }
        waitingSince = null
    }

    // A successful end frees its ID. Old chunks can then complete a new begin
    // with that ID. Remember only small fingerprints, never the route body.
    private fun replayedLaneEnvelope(message: Message, type: Int): Boolean {
        val transfer = message.carPlusTransfer ?: return false
        if (type != 14 && recentLanes.keys.none { it.id == transfer.id }) return false
        val key = LanePacket(transfer.id, message.text.length, message.text.hashCode())
        val previous = recentLanes[key]
        // Guard all entries in the old envelope, including a stop packaged with
        // the lanes. The selected plan's own callback belongs to the new route.
        if (previous != null && previous.start < selectionOrder && previous.end != selectionOrder &&
            message.completedOrder != selectionOrder && message.receivedAt - previous.at in 0..TRANSFER_MS) return true
        if (type != 14) return false
        recentLanes.remove(key)
        if (recentLanes.size >= MAX_RECENT_LANES) recentLanes.remove(recentLanes.keys.first())
        recentLanes[key] = LaneReceipt(transfer.completedAt, message.order, message.completedOrder)
        return false
    }

    fun dispatch(message: Message, type: Int, data: JSONObject?,
                 publish: (Message, Int, JSONObject?) -> Boolean): Boolean {
        if (rejected(message) || replayedLaneEnvelope(message, type)) return false
        if (transfers.isEmpty() || !isRouteDetail(type) || !projected()) return publish(message, type, data)
        val earlier = blocker(message.order)
        if (earlier != null) {
            // Overlapping starts share one budget. A lost end_transfer must
            // not silence projected guidance for the full transport lifetime.
            val start = waitingSince ?: earlier.started.also { waitingSince = it }
            if (message.receivedAt - start >= HUD_WAIT_MS) {
                discardFrom(earlier.order, message.receivedAt)
                if (message.completedOrder != message.order) return rejectBatch(message)
            } else {
                // Keep only small decoded details, never the enclosing route or FD payload.
                if (pending.size >= MAX_PENDING_DETAILS || message.text.length > MAX_DETAIL_CHARS) {
                    discardFrom(earlier.order, message.receivedAt)
                    return rejectBatch(message)
                }
                pending.add(Detail(message.copy(text = ""), type, data))
                return false
            }
        }
        return publish(message, type, data)
    }

    // Run after processing the entire completed envelope, including its own turn and lanes.
    fun drainReady(publish: (Message, Int, JSONObject?) -> Boolean) {
        if (pending.isEmpty()) return
        if (!projected()) { pending.clear(); waitingSince = null; return }
        pending.sortBy { it.stamp.order }
        while (pending.isNotEmpty() && blocker(pending.first().stamp.order) == null) {
            val detail = pending.removeAt(0)
            publish(detail.stamp, detail.type, detail.data)
        }
        if (pending.isEmpty()) waitingSince = null
    }

    // Chunks have no generation. After a failed transfer, a late chunk could
    // otherwise be relabelled by another begin with the same ID and byte count.
    fun discardFrom(order: Long, at: Long) {
        if (order <= selectionOrder || !projected()) return
        // An undecodable plan or the discarded details may include a withdrawal.
        // Keep the existing expiry, but only a later table may be renewed.
        laneRenewalAfter = maxOf(laneRenewalAfter, order)
        removePending { it.stamp.order > order }
        if (pending.isEmpty()) waitingSince = null
        transfers.entries.removeAll { (id, transfer) ->
            if (transfer.order < order) false
            else {
                quarantined[id] = at
                true
            }
        }
    }

    private fun discard(id: String, at: Long) {
        val transfer = transfers.remove(id) ?: return
        if (projected()) {
            quarantined[id] = at
            discardFrom(transfer.order, at)
        }
    }

    fun accept(raw: String, receivedAt: Long, order: Long = 0): Message? = runCatching {
        require(raw.length <= MAX_BYTES * 2)
        quarantined.entries.removeAll { receivedAt - it.value > TRANSFER_MS }
        if (waitingSince?.let { receivedAt - it >= HUD_WAIT_MS } == true) {
            blocker(order)?.let { discardFrom(it.order, receivedAt) }
        }
        while (transfers.isNotEmpty()) {
            val expired = transfers.entries.firstOrNull { receivedAt - it.value.started > TRANSFER_MS } ?: break
            discard(expired.key, receivedAt)
        }
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@runCatching Message(raw, receivedAt, order)
        val type = json.optString("type")
        if (type !in setOf("begin_transfer", "chunk_data", "end_transfer")) return@runCatching Message(raw, receivedAt, order)
        val id = json.getString("transferId")
        require(id.length in 1..100)
        if (id in quarantined) return@runCatching null
        // A late Binder callback must not modify a newer transfer reusing that id.
        if (transfers[id]?.let { receivedAt < it.started || order < it.order && projected() } == true)
            return@runCatching null
        when (type) {
            "begin_transfer" -> {
                // Chunks carry only the transfer ID. Once two starts overlap,
                // even a complete, correctly sized payload has no clear owner.
                if (id in transfers && projected()) {
                    discard(id, receivedAt)
                    return@runCatching null
                }
                transfers.remove(id)
                val size = if (json.has("totalSize")) json.getLong("totalSize") else json.getLong("total_size")
                val count = json.getLong("totalChunks")
                require(size in 1..MAX_BYTES.toLong() && count in 1..128)
                // Two superseded transfers must not keep the replacement plan out.
                // Never evict an unresolved transfer or a conflict to make room.
                require(transfers.size + quarantined.size < 8)
                if (transfers.size >= 2 && selectionOrder > 0 && projected()) {
                    transfers.entries.firstOrNull { it.value.order <= selectionOrder }?.let { discard(it.key, receivedAt) }
                }
                require(transfers.size < 2)
                transfers[id] = Transfer(size.toInt(), arrayOfNulls(count.toInt()), receivedAt, order)
                null
            }
            "chunk_data" -> {
                val t = transfers[id] ?: return@runCatching null
                val index = json.optLong("chunkIndex", -1L)
                val encoded = json.opt("data") as? String
                if (index < 0 || index >= t.chunks.size || encoded == null || encoded.length > 65536) {
                    discard(id, receivedAt); return@runCatching null
                }
                val bytes = try { Base64.getDecoder().decode(encoded) }
                catch (_: IllegalArgumentException) { discard(id, receivedAt); return@runCatching null }
                val old = t.chunks[index.toInt()]
                if (old != null) { if (!old.contentEquals(bytes)) discard(id, receivedAt); return@runCatching null }
                if (bytes.size > 32768 || t.bytes + bytes.size > t.size) {
                    discard(id, receivedAt); return@runCatching null
                }
                t.chunks[index.toInt()] = bytes; t.bytes += bytes.size
                null
            }
            else -> {
                val t = transfers[id] ?: return@runCatching null
                if (json.optString("status") != "success" || t.bytes != t.size || t.chunks.any { it == null }) {
                    discard(id, receivedAt)
                    return@runCatching null
                }
                transfers.remove(id)
                val out = ByteArrayOutputStream(t.size)
                t.chunks.forEach { out.write(it!!) }
                // A plan, turn or lane table may span a window switch or replan.
                // Completing its transfer does not turn it into a fresh sample.
                Message(out.toByteArray().toString(Charsets.UTF_8), t.started, t.order, order,
                    if (carPlus()) CompletedTransfer(id, receivedAt) else null)
            }
        }
    }.getOrNull()

    companion object {
        fun isRouteDetail(type: Int) = type == 4 || type == 5 || type == 12 || type == 13 || type == 14
        private const val MAX_PENDING_DETAILS = 16
        private const val MAX_RECENT_LANES = 16
        private const val MAX_DETAIL_CHARS = 65_536
        private const val HUD_WAIT_MS = 1_000L
        private const val TRANSFER_MS = 10_000L
        const val MAX_BYTES = 4 * 1024 * 1024
        fun read(input: InputStream): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                check(out.size() + n <= MAX_BYTES) { "Link payload exceeds limit" }
                out.write(buffer, 0, n)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }
    }
}
