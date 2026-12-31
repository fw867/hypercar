package io.github.hypercar.iap2

/** Per-link counters and ticket/sequence pairs only. No packet contents or timers. */
internal class Iap2LinkDiagnostics(val log: (String) -> Unit) {
    private enum class Event {
        SYN_REJECT, SYN_FLAGS, REORDER, REORDER_DUPLICATE, REORDER_DRAIN, EAK_TX, EAK_RX, EAK_IGNORED,
        EAK_RETRY_QUEUED, EAK_RETRY_WRITTEN, EAK_RETRY_NOT_WRITTEN, HUD_ACK_TIMEOUT
    }

    private val counts = IntArray(Event.entries.size)
    private val pendingRetries = mutableMapOf<Long, Int>()
    private var peakDepth = 0

    private inline fun report(event: Event, detail: () -> String) {
        val count = ++counts[event.ordinal]
        // Keep the first few examples of each symptom. A persistent gap can repeat on every read.
        if (count > 4 && count.countOneBits() != 1) return
        try {
            log("${event.name.lowercase()} count=$count ${detail()}")
        } catch (_: Exception) {
            // A diagnostic consumer must never abort link processing.
        }
    }

    fun syn(payload: ByteArray?, sequence: Int, control: Int, decoded: Boolean) {
        // Only the strict v1 decoder decides what goes on the wire. The candidate
        // interpretation must not change raw session types, even on RFCOMM echoes.
        if (decoded && payload != null && (11 until payload.size step 3).none { payload[it] < 0 }) return
        report(if (decoded) Event.SYN_FLAGS else Event.SYN_REJECT) {
            val observation = Iap2SynObservation.inspect(payload ?: byteArrayOf())
            val reason = when {
                decoded -> "raw_kind_bit7"
                observation.structure != "ok" -> observation.structure
                observation.linkVersion != null && observation.linkVersion != 1 -> "unsupported_link_version"
                observation.sessions.any { it.rawKind == 0x80 } && observation.sessions.none { it.rawKind == 0 } -> "no_plain_control"
                else -> "invalid_offer"
            }
            "ctl=0x${control.toString(16)} seq=$sequence bytes=${payload?.size ?: 0} " +
                "strictDecoded=$decoded reason=$reason ${observation.summary()} action=observe-only"
        }
    }

    fun reorder(seq: Int, ack: Int, buffered: Set<Int>, duplicate: Boolean, noAck: Boolean) {
        peakDepth = maxOf(peakDepth, buffered.size)
        report(if (duplicate) Event.REORDER_DUPLICATE else Event.REORDER) {
            // Include all holes through the furthest buffered frame, even on an earlier duplicate.
            val gap = buffered.maxOf { (it - ack) and 255 } - buffered.size
            "seq=$seq ack=$ack expected=${(ack + 1) and 255} gap=$gap depth=${buffered.size} peak=$peakDepth noAck=$noAck"
        }
    }

    fun drain(ack: Int, delivered: Int, depth: Int) = report(Event.REORDER_DRAIN) {
        "ack=$ack released=$delivered depth=$depth peak=$peakDepth"
    }

    fun eakTx(ack: Int, reported: Int, depth: Int) = report(Event.EAK_TX) {
        "stage=queued ack=$ack reported=$reported depth=$depth"
    }

    fun eakRx(ack: Int, reported: Int, window: Int, candidates: Int) = report(Event.EAK_RX) {
        "ack=$ack reported=$reported window=$window candidates=$candidates"
    }

    fun ignored(ack: Int, reason: String) = report(Event.EAK_IGNORED) { "ack=$ack reason=$reason" }

    fun hudAckTimeout(message: Int, seq: Int, serial: Long, ack: Int?, outstanding: Int) =
        report(Event.HUD_ACK_TIMEOUT) {
            "id=0x${message.toString(16)} seq=$seq hud_serial=$serial peer_ack=${ack ?: "none"} outstanding=$outstanding"
        }

    fun queued(seq: Int, ticket: Long) {
        // Bound diagnostic memory even if a writer stops reporting completions.
        val tracked = ticket > 0 && pendingRetries.size < 512
        if (tracked) pendingRetries[ticket] = seq
        report(Event.EAK_RETRY_QUEUED) { "seq=$seq tracked=$tracked" }
    }

    fun completed(ticket: Long, written: Boolean) {
        // A late ACK may already have removed the packet and requested cancellation.
        // Only the writer knows whether it had started. Consume its completion once.
        if (pendingRetries.isEmpty()) return
        val seq = pendingRetries.remove(ticket) ?: return
        report(if (written) Event.EAK_RETRY_WRITTEN else Event.EAK_RETRY_NOT_WRITTEN) { "seq=$seq" }
    }

    fun finish(reason: String) {
        if (counts.none { it != 0 }) return
        pendingRetries.clear()
        val unknown = counts[Event.EAK_RETRY_QUEUED.ordinal] - counts[Event.EAK_RETRY_WRITTEN.ordinal] -
            counts[Event.EAK_RETRY_NOT_WRITTEN.ordinal]
        val totals = Event.entries.filter { counts[it.ordinal] != 0 }
            .joinToString(" ") { "${it.name.lowercase()}=${counts[it.ordinal]}" }
        try {
            log("summary reason=$reason peak=$peakDepth $totals" + if (unknown > 0) " eak_retry_unknown=$unknown" else "")
        } catch (_: Exception) {
            // Closing the transport takes priority over diagnostics.
        }
        counts.fill(0)
        peakDepth = 0
    }
}
