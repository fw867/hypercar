package io.github.hypercar.session

/** One monitor lifetime. Keep only the radio values for this Network, never device or AP identifiers. */
internal class SessionNetworkTrace(private val attempt: Long, private val handle: Long, val source: String = "unknown") {
    enum class Event {
        ATTACHED, SCREEN_OFF, SCREEN_ON, APP_BACKGROUND, APP_FOREGROUND, ACCESS_BLOCKED, ACCESS_ALLOWED,
        TRANSPORT_END, MONITOR_LOST, SPECIFIER_LOST,
    }

    data class Snapshot(
        val sinceOffMs: Long?, val sinceEndMs: Long?, val sinceLossMs: Long?,
        val radioAgeMs: Long?, val rssi: Int?, val frequency: Int?,
        val sinceBackgroundMs: Long?, val blocked: Boolean?, val sinceBlockedMs: Long?,
    )

    private var observedAt = 0L
    private var sampleAt: Long? = null
    private var rssi: Int? = null
    private var frequency: Int? = null
    private var screenOffAt: Long? = null
    private var backgroundAt: Long? = null
    private var blocked: Boolean? = null
    private var blockedAt: Long? = null
    private var endedAt: Long? = null
    private var lostAt: Long? = null
    private var latestEngine = 0L
    private var logEpoch = 0L

    @Synchronized fun radio(at: Long, dbm: Int?, mhz: Int?) {
        if (at < observedAt) return
        observedAt = at
        val strength = dbm?.takeIf { it in -126..0 }
        val channel = mhz?.takeIf { it > 0 }
        if (strength == null && channel == null) return
        sampleAt = at
        rssi = strength
        frequency = channel
    }

    // Android may deliver onLost after the session releases its engine. Preserve the first
    // terminal timestamp then, but retire it when another engine takes the same network.
    @Synchronized fun record(attempt: Long, handle: Long, event: Event, at: Long, engine: Long = 0,
                             epoch: Long = 0): Snapshot? {
        if (attempt != this.attempt || handle != this.handle || (engine != 0L && engine < latestEngine) ||
            epoch < logEpoch) return null
        val newRecording = epoch != logEpoch
        if (newRecording || engine > latestEngine) {
            // The first engine can start after registration. Later engines must not inherit
            // an earlier connection's durations, even if Android reuses the Network handle.
            if (newRecording || latestEngine != 0L) {
                backgroundAt = null
                blockedAt = null
                blocked = null
            }
            if (newRecording) screenOffAt = null
            logEpoch = epoch
            latestEngine = maxOf(engine, latestEngine)
            endedAt = null
            lostAt = null
        }
        fun age(start: Long?) = start?.takeIf { it <= at }?.let { at - it }
        val sampleAge = age(sampleAt)
        val backgroundAge = age(backgroundAt)
        val blockedAge = age(blockedAt)
        val offAge = age(screenOffAt)
        val endAge = age(endedAt)
        val lossAge = age(lostAt)
        when (event) {
            Event.ATTACHED -> Unit
            Event.APP_BACKGROUND -> if (backgroundAt == null) backgroundAt = at else return null
            Event.APP_FOREGROUND -> backgroundAt = null
            Event.ACCESS_BLOCKED, Event.ACCESS_ALLOWED -> {
                val current = event == Event.ACCESS_BLOCKED
                if (blocked == current) return null
                blocked = current
                blockedAt = at.takeIf { current }
            }
            Event.SCREEN_OFF -> if (screenOffAt == null) screenOffAt = at
            Event.SCREEN_ON -> screenOffAt = null
            Event.TRANSPORT_END -> if (endedAt == null) endedAt = at else return null
            Event.MONITOR_LOST, Event.SPECIFIER_LOST -> lostAt = minOf(lostAt ?: at, at)
        }
        return Snapshot(offAge, endAge, lossAge, sampleAge, rssi.takeIf { sampleAge != null },
            frequency.takeIf { sampleAge != null }, backgroundAge, blocked, blockedAge)
    }
}
