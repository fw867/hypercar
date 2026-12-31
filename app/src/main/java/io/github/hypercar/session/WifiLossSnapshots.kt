package io.github.hypercar.session

import io.github.hypercar.iap2.RfcommClose
import io.github.hypercar.net.SessionSocketLease

/** Android loss and native termination share the first RFCOMM cutoff for this network and attempt. */
internal class WifiLossSnapshots<N>(val attempt: Long) {
    // May outlive the monitor briefly: a retained request can report onLost after transport teardown.
    @Volatile var networkTrace: SessionNetworkTrace? = null
    private data class RfcommBinding(val registration: Long, val firstPairTargetCurrent: () -> Boolean)
    private val snapshots = mutableMapOf<N, RfcommClose?>()
    private val rfcommBindings = mutableMapOf<N, RfcommBinding>()
    @Volatile private var lostNetworks = emptySet<N>()
    private var retired = false

    @Synchronized fun bindRfcomm(network: N, registration: Long, firstPairTargetCurrent: () -> Boolean = { true }) {
        if (retired || snapshots.containsKey(network)) return
        rfcommBindings.entries.removeAll { it.value.registration == registration }
        rfcommBindings[network] = RfcommBinding(registration, firstPairTargetCurrent)
    }

    @Synchronized fun boundRfcomm(network: N): Long? = rfcommBindings[network]?.registration

    /** A ctrl-only endpoint still belongs to the Bluetooth report that bound this WLAN. */
    @Synchronized fun socketLease(network: N): SessionSocketLease<N> {
        val binding = rfcommBindings[network]
        return SessionSocketLease(network).also { lease ->
            binding?.let { lease.bindRfcomm(it.registration, it.firstPairTargetCurrent) }
        }
    }

    @Synchronized fun observeNetworkLoss(network: N, current: () -> Boolean = { true }): Boolean {
        if (retired || !current()) return false
        lostNetworks = lostNetworks + network
        return true
    }

    // A new Android delivery can reuse the lost Network within this same attempt.
    // Only its owner may reopen that handle. Other networks keep their first cutoff.
    @Synchronized fun redelivered(network: N, current: () -> Boolean) {
        if (retired || network !in lostNetworks || !current()) return
        lostNetworks = lostNetworks - network
        snapshots.remove(network)
        rfcommBindings.remove(network)
    }

    fun observedNetworkLoss(network: N): Boolean = network in lostNetworks

    /** The caller only transfers ownership here. Keep socket and engine I/O outside this lock. */
    @Synchronized fun claimLiveNetwork(network: N, claim: () -> Unit): Boolean {
        if (retired || network in lostNetworks) return false
        claim()
        return true
    }

    @Synchronized fun first(network: N, current: () -> Boolean = { true }, capture: (Long?) -> RfcommClose?): RfcommClose? {
        if (retired || !current()) return null
        if (!snapshots.containsKey(network)) snapshots[network] = capture(rfcommBindings.remove(network)?.registration)
        return snapshots[network]
    }

    @Synchronized fun retire() {
        retired = true
        snapshots.clear()
        rfcommBindings.clear()
        lostNetworks = emptySet()
    }
}
