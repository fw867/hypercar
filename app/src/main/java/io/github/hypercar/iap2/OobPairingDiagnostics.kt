package io.github.hypercar.iap2

import io.github.hypercar.iap2.Iap2MessageIds.OOB_BT_PAIRING_ACCESSORY_INFORMATION
import io.github.hypercar.iap2.Iap2MessageIds.OOB_BT_PAIRING_COMPLETION_INFORMATION
import io.github.hypercar.iap2.Iap2MessageIds.OOB_BT_PAIRING_LINK_KEY_INFORMATION
import io.github.hypercar.iap2.Iap2MessageIds.START_OOB_BT_PAIRING
import io.github.hypercar.iap2.Iap2MessageIds.STOP_OOB_BT_PAIRING

/** One instance per control link. No transport, key provider, timer or pairing state changes. */
internal class OobPairingDiagnostics(transport: String, private val log: (String) -> Unit) {
    private val prefix = "iap2 OOB transport=$transport"
    private var declaration: Declaration? = null
    private var invalidLogged = false
    private var declarationOrder = 0L
    private data class Observation(val id: Int, val phase: String, val early: Boolean, val result: Int?)
    private val seen = mutableSetOf<Observation>()

    private data class Declaration(val tx: Set<Int>?, val rx: Set<Int>?, val components: Set<Int>) {
        val capability = when {
            tx == accessoryMessages && rx == phoneMessages -> "full"
            !tx.isNullOrEmpty() || !rx.isNullOrEmpty() -> "partial"
            tx == null || rx == null -> "unknown"
            else -> "none"
        }
    }

    fun reset() {
        declaration = null
        declarationOrder = 0L
        invalidLogged = false
        seen.clear()
    }

    fun identify(peer: Iap2Messages.Identification, order: Long) {
        // Ingress order can differ from delivery order after a gap or a split
        // packet on another reader. Coalesced messages share an order and stay in CSM order.
        if (order < declarationOrder) return
        declarationOrder = order
        if (!peer.validMessageLists || !peer.completeIdentification || !peer.consistentIdentityFields) {
            // The handshake may ignore a malformed update. Diagnostics can no longer
            // attribute later frames to the previous declaration or its component IDs.
            if (invalidLogged) return
            declaration = null
            seen.clear()
            invalidLogged = true
            log("$prefix capability=invalid source=0x1d01 previousCleared=true action=observe-only")
            return
        }
        invalidLogged = false
        // Even an identical service list can begin another round with a different result.
        seen.clear()
        // Never union different identification replies or retain their addresses.
        val current = Declaration(peer.declaredSendIds?.intersect(allMessages),
            peer.declaredReceiveIds?.intersect(allMessages), peer.bluetoothComponents.keys.toSet())
        if (declaration == current) return
        declaration = current
        log("$prefix capability=${current.capability} source=0x1d01 peerTx=${ids(current.tx)} " +
            "peerRx=${ids(current.rx)} btComponents=${current.components.size} action=observe-only")
    }

    /** Consume only OOB frames after normal link processing, including unexpected directions. */
    fun observe(frame: Iap2Csm.Frame, phase: String, order: Long): Boolean {
        val id = frame.messageId
        if (!Iap2MessageIds.isOob(id)) return false
        val early = order < declarationOrder
        // B3 contains only a peer result code. Without a request/transaction ID even a
        // complete B3 arriving after a new B1 cannot be attributed to that declaration.
        val completion = id == OOB_BT_PAIRING_COMPLETION_INFORMATION
        val code = if (completion) parameters(frame.body)?.singleOrNull { it.id == 0 }
            ?.takeIf { it.value.size == 1 }?.asU8() else null
        if (!seen.add(Observation(id, phase, early, code))) return true
        val current = declaration.takeUnless { early }
        val context = if (completion) "association=unverified" else
            "capability=${current?.capability ?: "unknown"} declaredTx=${current?.tx?.contains(id) ?: "unknown"}"
        val detail = when (id) {
            OOB_BT_PAIRING_ACCESSORY_INFORMATION -> {
                val params = parameters(frame.body)
                val component = params?.singleOrNull { it.id == 0 }?.asU16List()?.singleOrNull()
                if (component == null || params.singleOrNull { it.id == 1 }?.value?.size != 4) "malformed=true"
                else "componentId=$component componentKnown=${current?.components?.contains(component) ?: "unknown"}"
            }
            OOB_BT_PAIRING_COMPLETION_INFORMATION -> if (code == null) "malformed=true" else "peerResult=$code"
            // Never parse or stringify a link key, including malformed or unsolicited input.
            else -> "unexpectedDirection=true"
        }
        log("$prefix rx=${hex(id)} ${Iap2MessageIds.nameOf(id)} phase=$phase bytes=${frame.body.size} " +
            "$context $detail beforeIdentification=$early body=redacted action=observe-only")
        return true
    }

    private companion object {
        val accessoryMessages = setOf(OOB_BT_PAIRING_ACCESSORY_INFORMATION, OOB_BT_PAIRING_COMPLETION_INFORMATION)
        val phoneMessages = setOf(START_OOB_BT_PAIRING, OOB_BT_PAIRING_LINK_KEY_INFORMATION, STOP_OOB_BT_PAIRING)
        val allMessages = accessoryMessages + phoneMessages

        fun hex(id: Int) = "0x" + id.toString(16).padStart(4, '0')
        fun ids(values: Set<Int>?) = values?.sorted()?.joinToString(",", transform = ::hex)?.ifEmpty { "none" } ?: "unknown"

        // Bound diagnostic work even for an oversized or truncated TLV stream.
        fun parameters(body: ByteArray): List<Iap2Csm.Param>? {
            if (body.size > 128) return null
            return Iap2Csm.parseParams(body).takeIf { fields ->
                fields.sumOf { Iap2Csm.PARAM_HEADER_BYTES + it.value.size } == body.size
            }
        }
    }
}
