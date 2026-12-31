package io.github.hypercar.net

/** Keep the prior request published until Android has accepted and bound its replacement.
 * The caller serializes staging and publication with the session lock. */
internal class RawKeyHandoff<R : Any, N : Any> {
    private var owner: R? = null
    private var binding: N? = null
    @Volatile private var previousLost = false
    @Volatile var candidate: R? = null
        private set
    var submitted = false
        private set
    var preservedRequest = false
        private set

    fun stage(previous: R?, network: N?, next: R) {
        check(candidate == null && previous !== next)
        owner = previous
        binding = network
        candidate = next
    }

    fun previousIntact(request: R?, network: N?): Boolean =
        candidate != null && !previousLost && request === owner && network == binding

    // Called under the session lock only for a rejected replacement, including
    // preflight failures. A same-network bind failure never enters this path.
    // Android callbacks can still retire a delivery during the route checks.
    fun rejectReplacement(
        request: R?, network: N?, current: () -> Boolean, live: (N) -> Boolean,
        retire: () -> Unit, remember: (N) -> Unit, recheckCtrl: (() -> Unit)?,
    ) {
        if (network == null || candidate != null && !previousIntact(request, network)) return
        fun verified(): Boolean {
            if (!current()) return false
            val valid = live(network)
            if (!current()) return false
            if (!valid) retire()
            return valid
        }
        if (!verified()) return
        // A credential report revokes the old listener even if requestNetwork
        // was never submitted. Only submitted requests suppress new attempts.
        if (recheckCtrl != null) {
            recheckCtrl()
            if (!verified()) return
        }
        if (submitted) remember(network)
        preservedRequest = true
    }

    // Only the verified loss of this exact provisional lease permits the empty
    // slot. A disconnect, a target change or an unrelated cleanup never does.
    fun lostProvisional(request: R, network: N): Boolean {
        if (!previousIntact(request, network)) return false
        previousLost = true
        return true
    }

    fun current(request: R?, network: N?): Boolean {
        if (candidate == null) return false
        // The loss callback clears the request and binding in that order.
        // Submission checks may run during cleanup; publication holds the session lock.
        return if (previousLost) (request == null || request === owner) && (network == null || network == binding)
        else request === owner && network == binding
    }

    // A redacted BSSID can be proven only by the request delivering this
    // candidate. Even an identical netId does not transfer the old AP proof.
    fun apOwner(active: R?, network: N, owns: (R, N) -> Boolean): R? {
        val pending = candidate ?: return active
        return pending.takeIf { owns(it, network) }
    }

    fun noteSubmitted(request: R) {
        if (candidate === request) submitted = true
    }

    fun commit(next: R): R? {
        check(candidate === next)
        val previous = owner.takeUnless { previousLost }
        clear()
        return previous
    }

    fun discard(release: (R) -> Unit) {
        val pending = candidate ?: return
        clear()
        release(pending)
    }

    private fun clear() {
        submitted = false
        preservedRequest = false
        candidate = null
        owner = null
        binding = null
        previousLost = false
    }
}

/** The process binding changes synchronously, but credentials can arrive during the
 * Android call. Publish only after revalidation, never while holding the inbox across IPC.
 * The caller serializes process binding changes with autoConnectChanges. */
internal class RawKeyBinding<N : Any>(
    private val read: () -> N?,
    private val restore: (N?) -> Boolean,
    private val reportRollback: (String) -> Unit,
) {
    private enum class Rollback(val routeIntact: Boolean = false) {
        UNCHANGED(true), SAME_NETWORK(true), RESTORED(true),
        OWNER_CHANGED, BINDING_CHANGED, UNVERIFIED, CANDIDATE_DETACHED, ROLLBACK_FAILED,
    }

    // A changed credential vetoes publication, but the old owner still needs its
    // binding restored. Only a change of binding ownership vetoes rollback.
    fun bind(target: N, apply: () -> CarWifiFailure?, owns: () -> Boolean,
             onRouteLost: () -> Unit = {}, publish: () -> Boolean): CarWifiFailure? {
        val previous = try { read() } catch (_: RuntimeException) { return CarWifiFailure.CHECK_EXCEPTION }
        if (!owns()) return CarWifiFailure.UNVERIFIED_NETWORK
        var failure: CarWifiFailure? = null
        var checkRollback = true
        try {
            failure = apply()
            if (failure == null) {
                val current = try { read() } catch (_: RuntimeException) { return CarWifiFailure.CHECK_EXCEPTION }
                val ownerCurrent = owns()
                if (!ownerCurrent || current != target) {
                    // We already observed another route. Do not read again and
                    // mistake a later reuse of the same handle for our binding.
                    checkRollback = false
                    if (ownerCurrent && current != previous) onRouteLost()
                    reportRollback(when {
                        !ownerCurrent -> "owner_changed"
                        current == previous -> "unchanged"
                        else -> "binding_changed"
                    })
                    return CarWifiFailure.UNVERIFIED_NETWORK
                }
                if (publish()) {
                    checkRollback = false
                    return null
                }
            } else {
                checkRollback = failure == CarWifiFailure.BIND_EXCEPTION || failure == CarWifiFailure.BIND_REFUSED
            }
        } finally {
            if (checkRollback) {
                val result = rollback(previous, target, owns, onRouteLost)
                if (failure != CarWifiFailure.BIND_REFUSED || !result.routeIntact || result == Rollback.RESTORED)
                    reportRollback(result.name.lowercase())
                // WifiBindRecovery retries refusals and exceptions. Only retry
                // when the route we started from is still ours and verified.
                if (!result.routeIntact) failure = CarWifiFailure.UNVERIFIED_NETWORK
            }
        }
        return failure ?: CarWifiFailure.UNVERIFIED_NETWORK
    }

    // Android can change the route despite returning false or throwing. Check
    // the actual process binding and the session owner after every Binder call.
    private fun rollback(previous: N?, target: N, owns: () -> Boolean, onRouteLost: () -> Unit): Rollback {
        var restores = 0
        var detached = false
        var readFailed = false
        while (true) {
            val route = try { read() } catch (_: RuntimeException) {
                if (!owns()) return Rollback.OWNER_CHANGED
                if (!readFailed) { readFailed = true; continue }
                onRouteLost()
                return Rollback.UNVERIFIED
            }
            if (!owns()) return Rollback.OWNER_CHANGED
            if (route == previous) return when {
                previous == target -> Rollback.SAME_NETWORK
                restores == 0 -> Rollback.UNCHANGED
                else -> Rollback.RESTORED
            }
            if (route != target || detached || restores == 2 && previous == null) {
                onRouteLost()
                return when {
                    route == target -> Rollback.ROLLBACK_FAILED
                    detached && route == null -> Rollback.CANDIDATE_DETACHED
                    else -> Rollback.BINDING_CHANGED
                }
            }
            // Retry once, then unbind only our rejected candidate. Never
            // unbind a route that was already in use before the handoff.
            detached = restores == 2
            restores++
            try { restore(if (detached) null else previous) } catch (_: RuntimeException) {
                // The read above decides whether another attempt is safe.
            }
        }
    }
}
