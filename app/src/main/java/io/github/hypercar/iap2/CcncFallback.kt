package io.github.hypercar.iap2

/** One client thread owns the budget. A new ticket, target, bond or inbound starts a fresh grace period. */
internal class CcncFallback {
    data class Round(val ticket: Long, val selection: RfcommCarSelection, val attempt: Long,
                     val starts: Int, val linkRevision: Long)
    private var round: Round? = null
    private var deadline = 0L
    private var used = false

    fun remaining(key: Round, now: Long): Long {
        if (round != key) {
            round = key
            deadline = now + 8_000
            used = false
        }
        return (deadline - now).coerceAtLeast(0)
    }

    fun available(key: Round) = round == key && !used

    fun claim(key: Round, now: Long, servicePresent: Boolean, current: () -> Boolean): Boolean {
        if (!available(key) || now < deadline || !servicePresent || !current()) return false
        used = true
        return true
    }
}
