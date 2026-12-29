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
    private var honorVoice = false
    private var systemCarLife = false
    private var samsungTracks = false
    private var systemVideoMs: Long? = null
    private var honorMonitor: kotlinx.coroutines.Job? = null

    @Synchronized fun begin(attempt: Long, provider: CarWithSourceProvider? = null, mapOwner: String? = null,
                            systemCarLife: Boolean = false) {
        honorMonitor?.cancel()
        honorMonitor = null
        honorVoice = false
        this.systemCarLife = systemCarLife
        samsungTracks = false
        if (!systemCarLife) systemVideoMs = null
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
            honorMonitor?.cancel()
            honorMonitor = null
            owner = 0L
            provider = null
            mapOwner = null
            access = null
        }
        stopDialer(attempt)
    }

    @Synchronized fun current(attempt: Long) = attempt > 0 && owner == attempt

    @Synchronized fun configureTrackKeys(attempt: Long, engine: String?) {
        if (current(attempt)) samsungTracks = systemCarLife && engine == "com.samsung.android.carlink"
    }

    @Synchronized fun samsungTrackKeys(attempt: Long) = current(attempt) && samsungTracks

    @Synchronized fun configureHonor(attempt: Long, enabled: Boolean) {
        if (!current(attempt)) return
        honorVoice = systemCarLife && enabled
    }

    @Synchronized fun monitorHonor(attempt: Long, start: () -> kotlinx.coroutines.Job) {
        if (current(attempt) && honorVoice && honorMonitor == null) honorMonitor = start()
    }

    @Synchronized fun noteSystemVideo(attempt: Long, nowMs: Long) {
        if (current(attempt) && systemCarLife) systemVideoMs = nowMs
    }

    // Only a recent successful projection qualifies. Never bring up Settings on first use.
    @Synchronized fun systemReconnect(attempt: Long, nowMs: Long): Boolean =
        current(attempt) && systemCarLife && systemVideoMs?.let { nowMs - it in 0L..120_000L } == true

    // The real CMD dialer owns the deadline. Resolve outside the lock and recheck
    // its ticket immediately before submitting the intent, serialized with retirement.
    fun retrySystemManager(attempt: Long, pending: () -> Boolean, resolve: () -> (() -> Unit)?): Boolean {
        if (!pending()) return false
        synchronized(this) {
            if (!systemCarLife || !current(attempt) || startupRetryClaimed) return false
        }
        val submit = resolve() ?: return false
        synchronized(this) {
            // A ticket invalidated during resolution never opened a page.
            // Leave the single launch available after video and a fresh outage.
            if (!current(attempt) || !pending() || !claimReopen(attempt, startup = true)) return false
            submit()
            return true
        }
    }

    @Synchronized fun provider(attempt: Long): CarWithSourceProvider? =
        if (current(attempt)) provider else null

    @Synchronized fun mapOwner(attempt: Long, enabled: Boolean): String? =
        if (enabled && current(attempt)) mapOwner else null

    // A HUD-only observer can check a pinned CarWith/Car+ window, but cannot
    // grant mapOwner, capture a frame or advertise a type-111 stream.
    @Synchronized fun hudMapOwner(attempt: Long): String? = provider?.packageName?.takeIf {
        current(attempt) && !systemCarLife && (mapOwner == null || mapOwner == it)
    }

    private fun accessOwner(attempt: Long, hudOnly: Boolean) =
        if (hudOnly) hudMapOwner(attempt) else mapOwner(attempt, enabled = true)

    @Synchronized fun cachedMapAccess(attempt: Long, enabled: Boolean, revision: Long, broker: Any?,
                                      hudOnly: Boolean = false): MapAccess? =
        access?.takeIf { enabled && it.permissionRevision == revision && it.broker === broker &&
            it.owner == accessOwner(attempt, hudOnly) }

    // Reserve ordering before Binder IPC. Neither a late grant nor a late denial may
    // replace a newer result. Never hold the session lock while querying Shizuku.
    fun mapAccess(attempt: Long, enabled: Boolean, revision: Long = 0, hudOnly: Boolean = false,
                  query: () -> Any?): MapAccess? {
        val check = synchronized(this) {
            if (!current(attempt)) return null
            if (!enabled || accessOwner(attempt, hudOnly) == null) {
                // An inapplicable HUD-only request must not retire a video grant.
                if (hudOnly) return null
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
                return cachedMapAccess(attempt, true, revision, broker, hudOnly)
            }
            completedCheck = check
            val pkg = accessOwner(attempt, hudOnly) ?: return null
            if (broker == null) {
                retiredThrough = check
                access = null
                return null
            }
            cachedMapAccess(attempt, true, revision, broker, hudOnly)?.let { return it }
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
