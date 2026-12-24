package io.github.hypercar.iap2

import java.util.concurrent.atomic.AtomicReference

/** A queued command from a retired link must not consume the next link's tap. */
internal class Iap2DialQueue {
    private class Ticket(val current: () -> Boolean)
    private val pending = AtomicReference<Ticket?>()

    fun enqueue(current: () -> Boolean, post: (Runnable) -> Boolean, trace: (String) -> Unit, run: () -> Unit) {
        val ticket = Ticket(current)
        while (true) {
            val previous = pending.get()
            if (!current()) return trace("result=stale_session")
            if (previous?.current?.invoke() == true) return trace("result=already_queued")
            if (pending.compareAndSet(previous, ticket)) break
        }
        val accepted = post(Runnable {
            try {
                if (pending.get() === ticket && current()) run() else trace("result=stale_session")
            } finally {
                pending.compareAndSet(ticket, null)
            }
        })
        if (!accepted) pending.compareAndSet(ticket, null)
        trace(if (accepted) "result=queued" else "result=queue_rejected")
    }
}

/** Main thread only. Submission is not evidence of an outgoing call. Never retry on timeout. */
internal class Iap2DialTracker(
    private val clock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private class Attempt(
        val number: String, val submitted: Long, val wallStart: Long,
        val current: () -> Boolean, val trace: (String) -> Unit,
    ) {
        val newCallIds = mutableSetOf<String>()
    }

    private var waiting: Attempt? = null
    private var lastSubmission: Long? = null
    private var confirmedCallId: String? = null
    private var lastEnded = Long.MIN_VALUE

    fun submit(
        number: String, received: Long, current: () -> Boolean, unchanged: () -> Boolean,
        permissions: () -> Pair<Boolean, Boolean>, busy: () -> Boolean, emergency: (String) -> Boolean?,
        place: (String) -> Unit, afterTimeout: (Long, () -> Unit) -> Unit, trace: (String) -> Unit,
    ) {
        fun valid(): Boolean {
            val reason = when {
                clock() - received !in 0L until 1_000L -> "expired"
                !current() -> "stale_session"
                !unchanged() -> "call_changed"
                else -> return true
            }
            trace("result=$reason")
            return false
        }
        if (!valid()) return
        if (received <= lastEnded) return trace("result=call_changed")
        if (lastSubmission?.let { received - it < WINDOW_MS } == true) {
            return trace(if (waiting?.number == number || waiting == null) "result=duplicate" else "result=pending")
        }
        val (state, call) = permissions()
        if (!state || !call) return trace("result=permission phoneState=$state callPhone=$call")
        if (busy()) return trace("result=busy")
        when (emergency(number)) {
            true -> return trace("result=emergency_blocked")
            null -> return trace("result=emergency_check_unavailable")
            false -> Unit
        }
        // Emergency lookup can block while an incoming call is added to Telecom.
        // Its InCallService callback may still be queued behind this very task.
        if (!valid()) return
        if (busy()) return trace("result=busy_before_submit")
        if (!valid()) return
        val attempt = Attempt(number, clock(), wallClock(), current, trace)
        lastSubmission = attempt.submitted
        confirmedCallId = null
        waiting = attempt
        try {
            place(number)
            trace("result=submitted queueMs=${attempt.submitted - received}")
            afterTimeout(WINDOW_MS) {
                if (waiting === attempt) {
                    waiting = null
                    trace(if (current()) "result=unconfirmed" else "result=stale_session")
                }
            }
        } catch (e: Exception) {
            if (waiting === attempt) waiting = null
            trace("result=submit_error error=${e.javaClass.simpleName}")
        }
    }

    // Call creation uses epoch time. Use monotonic time for every deadline.
    // A late onCallAdded for an old call can have a new local ID after rebinding.
    fun callAdded(id: String, createdAt: Long) {
        val attempt = waiting ?: return
        if (createdAt <= attempt.wallStart || createdAt > wallClock()) return
        if (clock() - attempt.submitted in 0L until WINDOW_MS && attempt.current()) {
            attempt.newCallIds.add(id)
        }
    }

    fun observe(calls: List<Iap2CallReport>?) {
        // Only an explicit idle snapshot after a matching outgoing call ends the
        // guard early. A disconnected service, unrelated removal or timer cannot.
        if (confirmedCallId != null && calls != null && calls.isEmpty()) {
            confirmedCallId = null
            lastEnded = clock()
            lastSubmission = null
        }
        val attempt = waiting ?: return
        val elapsed = clock() - attempt.submitted
        if (elapsed !in 0L until WINDOW_MS || !attempt.current()) return
        val outgoing = calls?.singleOrNull {
            it.id in attempt.newCallIds && it.direction == 2 &&
                it.number?.let(Iap2CallCommand::normalizeDialNumber) == attempt.number
        } ?: return
        val result = when (outgoing.state) {
            Iap2CallState.SENDING, Iap2CallState.CONNECTING, Iap2CallState.ACTIVE -> "outgoing_observed"
            Iap2CallState.DISCONNECTED, Iap2CallState.DISCONNECTING -> "ended"
            else -> return
        }
        confirmedCallId = outgoing.id
        waiting = null
        attempt.trace("result=$result state=${outgoing.state} elapsedMs=$elapsed")
    }

    private companion object { const val WINDOW_MS = 5_000L }
}
