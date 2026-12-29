package io.github.hypercar.net

import java.util.concurrent.atomic.AtomicReference

/** Admission for verified ctrl listeners. Event callbacks revoke without taking the advertiser or inbox lock. */
internal class CtrlNetworkProof<N : Any>(private val dispatchCancellation: ((() -> Unit) -> Unit) = { it() }) {
    class Ticket<N>(val network: N, val receiver: String?)
    class Connection(val cancel: () -> Unit)
    private data class State<N : Any>(val network: N? = null, val revision: Long = 0, val revokedAt: Long = 0,
        val credentialsRevokedAt: Long = 0, val departedAt: Map<N, Long> = emptyMap(), val ticket: Ticket<N>? = null,
        val connections: Set<Connection> = emptySet(), val receiverChanges: Int = 0)
    private val state = AtomicReference(State<N>())

    fun revision(): Long = state.get().revision

    /** A radio observation invalidates the listener, but the same joined credentials can be verified again. */
    fun revisionForBoundCredentials(network: N, credentialRevision: Long): Long? {
        val current = state.get()
        return current.revision.takeIf {
            current.receiverChanges == 0 && current.network == network &&
                credentialRevision >= current.credentialsRevokedAt &&
                credentialRevision >= (current.departedAt[network] ?: 0)
        }
    }

    fun select(network: N?) {
        val previous = state.getAndUpdate { current ->
            if (current.network == network) return@getAndUpdate current
            val revision = current.revision + 1
            val departed = current.network?.let { current.departedAt + (it to revision) } ?: current.departedAt
            current.copy(network = network, revision = revision, departedAt = departed, ticket = null, connections = emptySet())
        }
        if (previous.network != network) cancel(previous.connections)
    }

    fun revoke(network: N? = null) = revoke(network, revokeCredentials = true)

    fun revokeObservation(network: N) = revoke(network, revokeCredentials = false)

    private fun revoke(network: N?, revokeCredentials: Boolean) {
        val previous = state.getAndUpdate {
            if (network != null && it.network != network) it
            else {
                val revision = it.revision + 1
                it.copy(revision = revision, revokedAt = revision, ticket = null, connections = emptySet(),
                    credentialsRevokedAt = if (revokeCredentials) revision else it.credentialsRevokedAt)
            }
        }
        if (network == null || previous.network == network) cancel(previous.connections)
    }

    /** Neither the old receiver nor evidence read mid-change may admit a new registration or ACK. */
    fun changeReceiver(publish: () -> Unit) {
        val previous = state.getAndUpdate {
            it.copy(revision = it.revision + 1, revokedAt = it.revision + 1,
                credentialsRevokedAt = it.revision + 1, ticket = null,
                connections = emptySet(), receiverChanges = it.receiverChanges + 1)
        }
        try {
            cancel(previous.connections)
            publish()
        } finally {
            state.updateAndGet {
                it.copy(revision = it.revision + 1, revokedAt = it.revision + 1, credentialsRevokedAt = it.revision + 1,
                    receiverChanges = it.receiverChanges - 1)
            }
        }
    }

    fun confirm(network: N, revision: Long, receiver: String? = null): Boolean {
        while (true) {
            val current = state.get()
            if (current.receiverChanges != 0 || current.network != network || revision < current.revokedAt ||
                revision < (current.departedAt[network] ?: 0)) return false
            if (current.ticket != null && current.ticket.receiver.equals(receiver, ignoreCase = true)) return true
            val nextRevision = if (current.ticket == null) current.revision else current.revision + 1
            val next = current.copy(revision = nextRevision, revokedAt = if (current.ticket == null) current.revokedAt else nextRevision,
                credentialsRevokedAt = if (current.ticket == null) current.credentialsRevokedAt else nextRevision,
                ticket = Ticket(network, receiver), connections = emptySet())
            if (state.compareAndSet(current, next)) {
                cancel(current.connections)
                return true
            }
        }
    }

    fun ticket(network: N): Ticket<N>? = state.get().ticket?.takeIf { it.network == network }

    fun hasClient(network: N): Boolean {
        val current = state.get()
        return current.ticket?.network == network && current.connections.isNotEmpty()
    }

    fun isCurrent(ticket: Ticket<N>?): Boolean = ticket != null && state.get().ticket === ticket

    fun attach(ticket: Ticket<N>?, connection: Connection): Boolean {
        while (true) {
            val current = state.get()
            if (ticket == null || current.ticket !== ticket) return false
            if (state.compareAndSet(current, current.copy(connections = current.connections + connection))) return true
        }
    }

    fun detach(connection: Connection) {
        state.updateAndGet { if (connection in it.connections) it.copy(connections = it.connections - connection) else it }
    }

    /** Linearizes submission against select/revoke without holding a lock across Binder or socket I/O. */
    fun commit(ticket: Ticket<N>?, connection: Connection? = null): Boolean {
        val current = state.get()
        return ticket != null && current.ticket === ticket && (connection == null || connection in current.connections)
    }

    private fun cancel(connections: Set<Connection>) {
        if (connections.isNotEmpty()) dispatchCancellation { connections.forEach { it.cancel() } }
    }
}
