package io.github.hypercar.spike

import java.util.concurrent.atomic.AtomicReference

internal enum class UplinkStart { CONFIRMED, EMPTY, MUSIC_FAILED, STOPPED }

/** One pre-READY negotiation. All tracks share the original phone rate and socket. */
internal class SamsungUplink(startedAt: Long, private val claimRecovery: () -> Boolean = { true }) {
    enum class Path { MONO, RETRY_MONO, MUSIC, FALLBACK_MONO }

    // Rust waits 2 s from its start byte. Reserve time for the final Telecom read and first PCM,
    // and avoid spending the last mono route window waiting on an unconfirmed MEDIA track.
    val deadline = startedAt + 1_500L
    val musicDeadline = deadline - 350L
    fun hasTime(now: Long) = now < deadline

    // Only the startup worker opens tracks. Record the actual attempt immediately before
    // opening it, so an expired preflight and an already-started fallback are distinct.
    @Volatile private var attempted = Path.MONO
    val needsMonoFallback get() = attempted == Path.MUSIC
    val monoRetried get() = attempted == Path.RETRY_MONO || attempted == Path.FALLBACK_MONO
    // A generic identity failure overrides Rust's NextRate with a same-rate retry.
    // An actual revoked lease takes precedence in recordDeniedLease.
    val startupDenial get() = if (monoRetried) "samsung_mono_retry_not_ready" else ShellCallAudio.OPEN_IDENTITY_UNCONFIRMED

    // Only classify failures before READY. Real controller/lease withdrawals
    // and the ordinary post-start stream retry keep their original meaning.
    fun endReason(reason: String): String = if (!monoRetried) reason else when (reason) {
        ShellCallAudio.CALL_NO_LONGER_ELIGIBLE -> "samsung_mono_retry_ineligible"
        ShellCallAudio.SAMSUNG_START_BUDGET -> "samsung_mono_retry_timeout"
        "samsung_route_unconfirmed" -> "samsung_mono_retry_unconfirmed"
        else -> reason
    }

    fun beginReplacement(path: Path, now: Long): Boolean {
        if (!hasTime(now)) return false
        val allowed = when (path) {
            Path.MONO -> false
            // The empty-route decision alone spends nothing. Only claim an
            // actual open after release, device lookup and fresh lease admission.
            Path.RETRY_MONO -> attempted == Path.MONO && claimRecovery()
            Path.MUSIC -> attempted == Path.RETRY_MONO && now < musicDeadline
            Path.FALLBACK_MONO -> needsMonoFallback
        }
        if (allowed) attempted = path
        return allowed
    }

    // Run only the audio operation inside the endpoint's audio lock. Retirement can
    // shut down the socket immediately but cannot finish with a stray track in flight.
    fun <T : Any> openReplacement(path: Path, endpoint: ShellCallEndpoint, slot: AtomicReference<T?>,
                                  now: () -> Long, release: (T) -> Unit, create: () -> T?): Boolean =
        endpoint.runAudioWhileAuthorized {
            val admitted = endpoint.runWhileAuthorized { slot.get() == null && beginReplacement(path, now()) }
            if (admitted != true) return@runAudioWhileAuthorized false
            val track = create() ?: return@runAudioWhileAuthorized false
            val installed = endpoint.runWhileAuthorized { hasTime(now()) && slot.compareAndSet(null, track) } == true
            if (!installed) release(track)
            installed
        } == true

    fun select(
        current: () -> Boolean,
        canRetry: () -> Boolean,
        start: (Path) -> UplinkStart,
    ): Path? {
        var path = Path.MONO
        while (current()) {
            val result = start(path)
            if (!current()) return null
            path = when (result) {
                UplinkStart.CONFIRMED -> return path
                UplinkStart.EMPTY -> when (path) {
                    Path.MONO -> if (canRetry()) Path.RETRY_MONO else return null
                    Path.RETRY_MONO -> Path.MUSIC
                    else -> return null
                }
                UplinkStart.MUSIC_FAILED -> if (path == Path.MUSIC) Path.FALLBACK_MONO else return null
                UplinkStart.STOPPED -> return null
            }
        }
        return null
    }

    companion object {
        // getRoutedDevices() is public from API 36. Never infer an empty list from a failed query.
        fun supported(manufacturer: String?, sdk: Int) =
            sdk in 36..37 && manufacturer.equals("samsung", ignoreCase = true)

        fun liveRoute(route: TelephonyMusic.Route, playing: Boolean) =
            if (playing) route else TelephonyMusic.Route.REJECTED

        // null means poll again. The primary and the full list can settle at different times.
        fun monoResult(route: TelephonyMusic.Route, primary: Int?, outputs: Int?, playing: Boolean,
                       fullyPrimed: Boolean, elapsed: Long): UplinkStart? = when {
            outputs == null || liveRoute(route, playing) == TelephonyMusic.Route.REJECTED -> UplinkStart.STOPPED
            route == TelephonyMusic.Route.CONFIRMED -> UplinkStart.CONFIRMED
            elapsed < 300L -> null
            primary == null && outputs == 0 && fullyPrimed -> UplinkStart.EMPTY
            else -> UplinkStart.STOPPED
        }
    }
}
