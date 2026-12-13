package io.github.hypercar.session

/** Local CarWith launches belong to the full connection attempt, across AirPlay engine restarts. */
internal class CarWithEntryGate(private val stopDialer: (Long) -> Unit) {
    private var owner = 0L
    private var provider: CarWithSourceProvider? = null
    private var mapOwner: String? = null
    class MapAccess(val owner: String, val broker: Any, val permissionRevision: Long)
    private var nextCheck = 0L
    private var completedCheck = 0L
    private var retiredThrough = 0L
    private var access: MapAccess? = null
    private var initialLaunchClaimed = false
    private var reopenClaimed = false
    private var startupRetryClaimed = false

    @Synchronized fun begin(attempt: Long, provider: CarWithSourceProvider? = null, mapOwner: String? = null) {
        owner = attempt
        this.provider = provider
        this.mapOwner = mapOwner
        completedCheck = ++nextCheck
        retiredThrough = completedCheck
        access = null
        initialLaunchClaimed = false
        reopenClaimed = false
        startupRetryClaimed = false
    }

    fun retire(attempt: Long) {
        synchronized(this) {
            if (owner == 0L || owner != attempt) return
            owner = 0L
            provider = null
            mapOwner = null
            access = null
        }
        stopDialer(attempt)
    }

    @Synchronized fun current(attempt: Long) = attempt > 0 && owner == attempt

    @Synchronized fun provider(attempt: Long): CarWithSourceProvider? =
        if (current(attempt)) provider else null

    @Synchronized fun mapOwner(attempt: Long, enabled: Boolean): String? =
        if (enabled && current(attempt)) mapOwner else null

    @Synchronized fun cachedMapAccess(attempt: Long, enabled: Boolean, revision: Long, broker: Any?): MapAccess? =
        access?.takeIf { enabled && current(attempt) && it.permissionRevision == revision && it.broker === broker }

    // Reserve ordering before Binder IPC. Neither a late grant nor a late denial may
    // replace a newer result. Never hold the session lock while querying Shizuku.
    fun mapAccess(attempt: Long, enabled: Boolean, revision: Long = 0, query: () -> Any?): MapAccess? {
        val check = synchronized(this) {
            if (!current(attempt)) return null
            if (!enabled || mapOwner == null) {
                completedCheck = ++nextCheck
                retiredThrough = completedCheck
                access = null
                return null
            }
            ++nextCheck
        }
        val broker = query()
        synchronized(this) {
            if (!current(attempt) || check <= retiredThrough) return null
            // A caller can arrive here with a result captured before a same-Binder regrant.
            if (access?.let { revision < it.permissionRevision } == true) return null
            if (check <= completedCheck) {
                // Concurrent checks of an unchanged grant are harmless, even if the
                // slower one was checking an offer or the first byte of a frame.
                return cachedMapAccess(attempt, true, revision, broker)
            }
            completedCheck = check
            val pkg = mapOwner ?: return null
            if (broker == null) {
                retiredThrough = check
                access = null
                return null
            }
            cachedMapAccess(attempt, true, revision, broker)?.let { return it }
            if (access != null) retiredThrough = check
            return MapAccess(pkg, broker, revision).also { access = it }
        }
    }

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
