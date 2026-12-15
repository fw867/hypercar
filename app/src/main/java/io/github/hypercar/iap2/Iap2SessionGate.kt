package io.github.hypercar.iap2

/** A standby RFCOMM can already be included in the session counter when it wakes CarPlay. */
internal class Hcp3AudioHandoff(
    private val attempt: Long,
    private val selection: RfcommCarSelection,
    activePeer: String?,
    standby: CarPlayEndpoint?,
    private val baseline: Int,
) {
    private val inheritedPeer = activePeer ?: standby?.takeIf {
        it.sourceGeneration?.let { source -> source.rfcommRegistration > 0 && source.isCurrent } == true
    }?.bluetoothHotspot?.peer

    fun protects(currentAttempt: Long, currentSelection: Long, receiver: String?, sessionStarts: Int): Boolean =
        attempt == currentAttempt && selection.generation == currentSelection &&
            io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(selection.target, receiver) &&
            (sessionStarts > baseline || inheritedPeer != null && inheritedPeer.equals(receiver, ignoreCase = true))
}

/** SDP ownership is independent of permission to start an iAP2 session. Old tickets never
 * become valid again when the user manually resumes or automatic cooldown expires. */
internal class Iap2SessionGate {
    private var enabled = true
    private var preparingInbound = false
    private var revision = 0L
    @Synchronized fun setEnabled(value: Boolean) {
        if (preparingInbound) {
            preparingInbound = false
            enabled = value
            if (!value) revision++
        } else if (enabled != value) {
            enabled = value
            revision++
        }
    }
    @Synchronized fun prepareInbound() {
        if (!enabled && !preparingInbound) {
            preparingInbound = true
            revision++
        }
    }
    @Synchronized fun diagnostics(): String = "enabled=$enabled preparingInbound=$preparingInbound revision=$revision"
    @Volatile var outboundPausedForWifi = false
    @Synchronized fun allowsOutbound(ticket: Long): Boolean = allows(ticket) && !outboundPausedForWifi

    /** Return whether the dial still owns its turn. HCP3 keeps audio protected between
     * RFCOMM retries. Never hold the session lock while waiting for profile proxies. */
    fun prepareOutboundProfiles(
        ticket: Long,
        current: () -> Boolean,
        preserveAudio: () -> Boolean,
        disconnect: (allowed: () -> Boolean) -> Unit,
    ): Boolean {
        fun mayDial() = !Thread.currentThread().isInterrupted && allowsOutbound(ticket) && current()
        fun mayDrop() = mayDial() && !preserveAudio()
        if (mayDrop()) disconnect(::mayDrop)
        return mayDial()
    }

    @Synchronized fun ticket(): Long? = revision.takeIf { enabled }
    @Synchronized fun inboundTicket(): Long? = revision.takeIf { enabled || preparingInbound }
    @Synchronized fun canHoldInbound(accepted: Long?): Boolean = preparingInbound && accepted == revision
    @Synchronized fun admitInbound(accepted: Long?): Long? = accepted?.takeIf { enabled && revision == it }
    @Synchronized fun allows(ticket: Long): Boolean = enabled && revision == ticket
}
