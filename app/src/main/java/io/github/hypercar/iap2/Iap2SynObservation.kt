package io.github.hypercar.iap2

/** Diagnostic view only. Neither the candidate layout nor the masked kind enters negotiation. */
internal class Iap2SynObservation private constructor(
    val linkVersion: Int?,
    val extCount: Int?,
    val sessionCount: Int?,
    val structure: String,
    val sessions: List<Descriptor> = emptyList(),
) {
    class Descriptor(val id: Int, val rawKind: Int, val version: Int) {
        val kind get() = rawKind and 0x7f
        val unrel get() = rawKind and 0x80 != 0
    }

    fun summary(): String {
        val layout = when (linkVersion ?: -1) {
            0 -> "legacy"
            1 -> "v1"
            in 2..15 -> "extended"
            else -> "unknown"
        }
        val flags = if (sessions.size == sessionCount) sessions.count { it.unrel }.toString() else "?"
        val header = "linkVersion=${linkVersion ?: "?"} layout=$layout extCount=${extCount ?: "?"} " +
            "sessionCount=${sessionCount ?: "?"} unrel=$flags structure=$structure"
        if (sessions.isEmpty()) return header
        // Prefer flagged descriptors even if they occur late in a long table.
        val (flagged, regular) = sessions.partition { it.unrel }
        return header + " sessions=" + (flagged + regular).joinToString(",", limit = 6) {
            "${it.id}/rawKind=${it.rawKind}/kind=${it.kind}/v${it.version}/unrel=${if (it.unrel) 1 else 0}"
        }
    }

    companion object {
        private const val HEADER = 10
        private const val ENTRY = 3

        fun inspect(payload: ByteArray): Iap2SynObservation {
            fun u8(i: Int) = payload[i].toInt() and 255
            val version = payload.firstOrNull()?.toInt()?.and(255)
            if (version == null || payload.size < HEADER) return Iap2SynObservation(version, null, null, "short_header")
            if (version > 15) return Iap2SynObservation(version, null, null, "unknown_version")
            var offset = HEADER
            // The count describes bytes to skip, not a preview limit. Never log extension bytes.
            val extensions = when {
                version < 2 -> 0
                offset == payload.size -> return Iap2SynObservation(version, null, null, "missing_ext_count")
                else -> u8(offset++)
            }
            fun invalid(reason: String, count: Int? = null) = Iap2SynObservation(version, extensions, count, reason)
            val count = when (version) {
                0 -> 0
                1 -> {
                    if ((payload.size - HEADER) % ENTRY != 0) return invalid("partial_session")
                    (payload.size - HEADER) / ENTRY
                }
                else -> {
                    offset += extensions
                    if (offset > payload.size) return invalid("short_extensions")
                    if (offset == payload.size) return invalid("missing_session_count")
                    u8(offset++)
                }
            }
            if (count > 256) return invalid("too_many_sessions", count)
            val expected = offset + count * ENTRY
            if (payload.size < expected) return invalid("short_table", count)
            if (payload.size > expected) return invalid("trailing_data", count)

            val seen = mutableSetOf<Int>()
            val sessions = List(count) { i ->
                val pos = offset + i * ENTRY
                Descriptor(u8(pos), u8(pos + 1), u8(pos + 2))
            }
            val controls = sessions.count { it.kind == 0 }
            val issue = when {
                u8(1) !in 1..127 -> "invalid_window"
                ((u8(2) shl 8) or u8(3)) < 24 -> "invalid_packet_limit"
                sessions.any { !seen.add(it.id) } -> "duplicate_id"
                sessions.any { it.id == 0 && it.kind == 0 } -> "reserved_control"
                controls > 1 -> "multiple_controls"
                version != 0 && controls == 0 -> "missing_control"
                else -> "ok"
            }
            return Iap2SynObservation(version, extensions, count, issue, sessions)
        }
    }
}
