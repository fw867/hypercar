package io.github.hypercar.iap2

internal data class Iap2CallAccess(val phoneState: Boolean, val callPhone: Boolean, val manageOngoingCalls: Boolean) {
    val canDial get() = phoneState && callPhone
    val canManage get() = phoneState && manageOngoingCalls

    fun allows(command: Iap2CallCommand): Boolean = if (command is Iap2CallCommand.Dial) canDial else canManage
}

internal sealed interface Iap2CallCommand {
    data class Dial(val number: String) : Iap2CallCommand {
        override fun toString() = "Dial(redacted)"
    }
    data class Accept(val id: String?, val endAndAccept: Boolean) : Iap2CallCommand
    data class End(val id: String?) : Iap2CallCommand
    data class Hold(val id: String?, val held: Boolean) : Iap2CallCommand
    data class Mute(val muted: Boolean) : Iap2CallCommand
    data class Dtmf(val id: String?, val digit: Char) : Iap2CallCommand
    data object Swap : Iap2CallCommand

    companion object {
        fun handles(id: Int) = id in 0x415a..0x415d || id in 0x415f..0x4161

        fun parse(id: Int, body: ByteArray): Iap2CallCommand? {
            if (!handles(id) || body.size > 512) return null
            if (id == 0x415d) return Swap.takeIf { body.isEmpty() }
            val fields = Iap2Csm.parseParams(body).associate { it.id to it.value }
            if (fields.values.sumOf { it.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return null
            if (fields.keys.any { it !in when (id) {
                    0x415a -> 0..3
                    0x4160 -> 0..0
                    else -> 0..1
                } }) return null
            val action = fields[0]?.singleOrNull()?.toInt() ?: return null
            val target = fields[1]?.let { value ->
                value.iap2String()?.takeIf { it.isNotEmpty() } ?: return null
            }
            if (id == 0x4161) return DTMF_DIGITS.getOrNull(action)?.let { Dtmf(target, it) }
            if (action !in 0..1) return null
            return when (id) {
                0x415a -> if (action == 0 && (fields[2] == null || fields[2]?.singleOrNull() == 1.toByte()) &&
                    (fields[3] == null || fields[3]?.iap2String() != null))
                    target?.let(::normalizeDialNumber)?.let(::Dial) else null
                0x415b -> Accept(target, endAndAccept = action == 1)
                0x415c -> End(target).takeIf { action == 0 }
                0x415f -> Hold(target, held = action == 1)
                0x4160 -> Mute(action == 1)
                else -> null
            }
        }

        private const val DTMF_DIGITS = "0123456789*#"
        // Accept visual separators only. Never strip extensions, USSD, pauses or URI syntax.
        internal fun normalizeDialNumber(raw: String): String? {
            val out = StringBuilder()
            var group = -1
            var digits = 0
            for (c in raw) when (c) {
                in '0'..'9' -> {
                    if (++digits > 32) return null
                    out.append(c)
                }
                '+' -> if (out.isEmpty() && group < 0) out.append(c) else return null
                '(', '\uFF08' -> if (group < 0) group = digits else return null
                ')', '\uFF09' -> if (group in 0 until digits) group = -1 else return null
                ' ', '\u00A0', '\u202F', '\u2009', '\u3000' -> Unit
                '-', '\u2010', '\u2011' -> if (digits == 0) return null
                else -> return null
            }
            return out.toString().takeIf { group < 0 && digits > 0 }
        }

        private fun ByteArray.iap2String(): String? {
            if (size !in 2..129 || last() != 0.toByte() || dropLast(1).any { it == 0.toByte() }) return null
            return runCatching { decodeToString(endIndex = size - 1, throwOnInvalidSequence = true) }.getOrNull()
        }
    }
}

internal data class Iap2CallReport(
    val state: Iap2CallState,
    val id: String? = null,
    val number: String? = null,
    val name: String? = null,
    val direction: Int? = null,
    val service: Int? = null,
    val conference: Boolean? = null,
    val startedSeconds: Long? = null,
    val canHold: Boolean = false,
    val contact: Iap2ContactFields? = null,
) {
    fun wireBody(requested: Set<Int>): ByteArray {
        val fields = listOfNotNull(
            number?.takeIf { 0 in requested }?.let { Iap2Csm.string(0, it) },
            name?.takeIf { 1 in requested }?.let { Iap2Csm.string(1, it) },
            Iap2Csm.u8(2, state.wireValue),
            direction?.takeIf { 3 in requested }?.let { Iap2Csm.u8(3, it) },
            id?.takeIf { 4 in requested }?.let { Iap2Csm.string(4, it) },
            contact?.addressBookId?.takeIf { 6 in requested }?.let { Iap2Csm.string(6, it) },
            contact?.label?.takeIf { 7 in requested }?.let { Iap2Csm.string(7, it) },
            service?.takeIf { 8 in requested }?.let { Iap2Csm.u8(8, it) },
            conference?.takeIf { 9 in requested }?.let { Iap2Csm.u8(9, if (it) 1 else 0) },
            startedSeconds?.takeIf { 12 in requested }?.let { Iap2Csm.u64(12, it) },
        )
        return fields.fold(byteArrayOf(), ByteArray::plus)
    }
}

internal fun nextIap2CallReport(
    current: List<Iap2CallReport>, sent: Map<String?, Iap2CallReport>, initial: Boolean,
): Iap2CallReport? {
    if (current.none { it.id != null } && current.any { it.state != Iap2CallState.DISCONNECTED } &&
        sent.keys.any { it != null }) return null // A coarse sample cannot retire identified calls.
    val ended = sent.values.firstOrNull { old -> old.id != null && current.none { it.id == old.id } }
    if (ended != null) return Iap2CallReport(Iap2CallState.DISCONNECTED, id = ended.id)
    return current.firstOrNull { initial || sent[it.id] != it }
}
