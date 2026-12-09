package io.github.hypercar.session

/** Local CarWith launches belong to the full connection attempt, across AirPlay engine restarts. */
internal class CarWithEntryGate(private val stopDialer: (Long) -> Unit) {
    private var owner = 0L
    private var provider: CarWithSourceProvider? = null
    private var initialLaunchClaimed = false
    private var reopenClaimed = false
    private var startupRetryClaimed = false

    @Synchronized fun begin(attempt: Long, provider: CarWithSourceProvider? = null) {
        owner = attempt
        this.provider = provider
        initialLaunchClaimed = false
        reopenClaimed = false
        startupRetryClaimed = false
    }

    fun retire(attempt: Long) {
        synchronized(this) {
            if (owner == 0L || owner != attempt) return
            owner = 0L
            provider = null
        }
        stopDialer(attempt)
    }

    @Synchronized fun current(attempt: Long) = attempt > 0 && owner == attempt

    @Synchronized fun provider(attempt: Long): CarWithSourceProvider? =
        if (current(attempt)) provider else null

    @Synchronized fun claimInitialLaunch(attempt: Long): Boolean {
        if (!current(attempt) || initialLaunchClaimed) return false
        initialLaunchClaimed = true
        return true
    }

    @Synchronized fun claimReopen(attempt: Long, startup: Boolean = false): Boolean {
        if (!current(attempt)) return false
        if (startup) {
            if (startupRetryClaimed) return false
            startupRetryClaimed = true
        } else {
            if (reopenClaimed) return false
            reopenClaimed = true
        }
        return true
    }

    suspend fun launch(attempt: Long, shell: suspend () -> Boolean, fallback: () -> Unit,
                       canFallback: () -> Boolean = { true }): Boolean {
        if (!current(attempt)) return false
        if (shell()) return true
        // Serialize only the intent submission with retirement, never the wait for Shizuku.
        synchronized(this) {
            if (!current(attempt) || !canFallback()) return false
            fallback()
            return true
        }
    }
}
