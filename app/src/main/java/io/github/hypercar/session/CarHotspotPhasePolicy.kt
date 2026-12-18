package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles

/** T113 needs Bluetooth activation even if Android still has the last hotspot. */
internal object CarHotspotPhasePolicy {
    fun cacheResumeBlockReason(profileId: String): String? = when (profileId) {
        HeadUnitProfiles.LANTONDA_T113_ID -> "t113_waiting_for_live_credentials"
        HeadUnitProfiles.LINCOLN_ID -> "lincoln_waiting_for_live_credentials"
        else -> null
    }

    fun releaseLease(profileId: String, stopOrigin: String): Boolean =
        profileId == HeadUnitProfiles.LINCOLN_ID ||
            (profileId == HeadUnitProfiles.LANTONDA_T113_ID &&
                (stopOrigin == "app_stop" || stopOrigin == "app_retry")) ||
            (profileId == HeadUnitProfiles.AUDI_MIB3.id && stopOrigin == "app_stop")
}

/** One manual restart of the same bonded T113. Never carry a dial budget across ACLs. */
internal class T113Reconnect {
    companion object {
        const val SILENCE_MS = 8_000L
        const val RETRY_DELAY_MS = 3_000L
    }

    private var stoppedPeer: String? = null
    private var active: Round? = null

    @Synchronized fun stopped(profile: String?, origin: String, bondedPeer: String?) {
        active?.retire()
        active = null
        stoppedPeer = bondedPeer?.takeIf {
            profile == HeadUnitProfiles.LANTONDA_T113_ID && CarHotspotPhasePolicy.releaseLease(profile, origin)
        }
    }

    @Synchronized fun begin(profile: String, manual: Boolean, attempt: Long, now: Long) {
        active?.retire()
        active = stoppedPeer?.takeIf { manual && profile == HeadUnitProfiles.LANTONDA_T113_ID }
            ?.let { Round(attempt, it, now) }
        stoppedPeer = null
    }

    @Synchronized fun outbound(peer: String): Round? = active?.takeIf { it.peer.equals(peer, true) }

    @Synchronized fun credentials(attempt: Long, peer: String?, registration: Long?) {
        val round = active ?: return
        if (round.attempt == attempt && round.peer.equals(peer, true) &&
            registration != null && round.complete(registration)) active = null
    }

    @Synchronized fun acl(peer: String, connected: Boolean, at: Long, lastRegistration: () -> Long) {
        val old = outbound(peer) ?: return
        if (at < old.lastEdge || at == old.lastEdge && !connected) return
        old.lastEdge = at
        if (!connected) {
            old.retire()
            active = Round(old.attempt, old.peer, at, lastRegistration())
        }
    }

    // Only the outbound loop updates the failure count. A retired socket can only
    // change its own round, even when the next attempt uses the same MAC.
    class Round(val attempt: Long, val peer: String, started: Long, private var retiredThrough: Long = 0) {
        var lastEdge = started
        private var owner = 0L
        private var inbound = false
        private var retired = false
        private var completed = false
        private var failures = 0
        private var silentOutbound = false
        private var retryAt: Long? = null
        private var retryRegistration: Long? = null
        private var pendingRegistration: Long? = null
        private var cancelPending: (() -> Unit)? = null
        val waitingInbound: Boolean
            @Synchronized get() = retired || completed || inbound || silentOutbound || failures >= 2 || retryRegistration != null

        // Worker wakeups can arrive early. Only a real dial consumes the single retry.
        @Synchronized fun canDial(now: Long) = pendingRegistration == null && !waitingInbound && now >= (retryAt ?: 0L)

        @Synchronized fun beginDial(registration: Long, now: Long, cancel: () -> Unit = {}): Boolean {
            if (!canDial(now) || registration <= maxOf(retiredThrough, owner)) return false
            pendingRegistration = registration
            cancelPending = cancel
            if (retryAt != null) retryRegistration = registration
            return true
        }

        @Synchronized fun isRetry(registration: Long) = retryRegistration == registration

        @Synchronized fun dialCurrent(registration: Long) = pendingRegistration == registration

        @Synchronized fun releaseDial(registration: Long) {
            if (pendingRegistration != registration) return
            pendingRegistration = null
            cancelPending = null
        }

        // Never block the ACL receiver or inbound admission on BluetoothSocket.close().
        // The callback marks only this transport stopped and schedules its close.
        private fun cancelDial() {
            val registration = pendingRegistration ?: return
            val cancel = cancelPending
            releaseDial(registration)
            retiredThrough = maxOf(retiredThrough, registration)
            cancel?.invoke()
        }

        @Synchronized fun retire() {
            retired = true
            cancelDial()
        }

        @Synchronized fun owns(registration: Long) = !retired && registration > 0 && owner == registration

        @Synchronized fun complete(registration: Long): Boolean {
            if (!owns(registration)) return false
            completed = true
            return true
        }

        @Synchronized fun claimOutbound(registration: Long): Boolean {
            if (retired || completed || inbound || silentOutbound || failures >= 2 ||
                registration <= maxOf(retiredThrough, owner) ||
                pendingRegistration != null && pendingRegistration != registration ||
                retryAt != null && retryRegistration != registration) return false
            releaseDial(registration)
            owner = registration
            return true
        }

        // Reserve before launching the inbound thread. An outgoing connect() returning
        // in this interval must not win the now-vacant session slot.
        @Synchronized fun reserveInbound(registration: Long, previous: Long?): Boolean {
            if (retired || completed || registration <= retiredThrough || inbound && registration <= owner) return false
            if (previous != null && previous > retiredThrough && previous != owner) return false
            cancelDial()
            if (retryRegistration != null) silentOutbound = true
            owner = registration
            inbound = true
            return true
        }

        // An inbound reservation only borrows the dial slot until fresh credentials arrive.
        @Synchronized fun inboundEnded(registration: Long): Boolean {
            if (!inbound || completed || !owns(registration)) return false
            retiredThrough = maxOf(retiredThrough, registration)
            owner = 0
            inbound = false
            return !waitingInbound
        }

        @Synchronized fun connectFailed(registration: Long? = null) {
            if (registration != null && !dialCurrent(registration)) return
            if (!retired && !completed && !inbound) {
                if (retryAt != null) silentOutbound = true else failures++
            }
        }

        @Synchronized fun silent(registration: Long, timeoutAt: Long? = null): Boolean {
            if (completed || inbound || silentOutbound || !owns(registration)) return false
            if (retryAt != null && retryRegistration != registration) return false
            if (timeoutAt != null && retryAt == null) retryAt = timeoutAt + RETRY_DELAY_MS
            else silentOutbound = true
            return true
        }
    }

    class FirstByte(val round: Round) {
        private val pending = java.util.concurrent.atomic.AtomicBoolean(true)
        private var confirmAt: Long? = null
        fun received() { pending.set(false) }
        fun expire(elapsed: Long, written: Long): Boolean {
            if (elapsed < SILENCE_MS || written != 0L || !pending.get()) return false
            // Give a read completing at the deadline one pacer interval to publish.
            val confirm = confirmAt ?: (elapsed + 20).also { confirmAt = it }
            return elapsed >= confirm && pending.compareAndSet(true, false)
        }
    }
}
