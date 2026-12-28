package io.github.hypercar.carui

internal enum class VideoAudioPreference {
    UNCONFIRMED, OFF, ON;

    val enabled get() = this == ON

    fun change(enable: Boolean, agreed: Boolean = false): VideoAudioPreference = when {
        this == UNCONFIRMED && !(enable && agreed) -> UNCONFIRMED
        enable -> ON
        else -> OFF
    }

    companion object {
        fun saved(value: Boolean?) = when (value) {
            true -> ON
            false -> OFF
            null -> UNCONFIRMED
        }
    }
}

// Only a previously displayed short video can survive a restriction. The normal
// app list, launch checks, and touch policy stay restricted even with consent.
internal fun UiLimits.restrictsVideo(pkg: String, inMusicCard: Boolean) =
    ShortVideoApps.isSupported(pkg) && (inMusicCard && musicLists || !allowsProjection(pkg, null))

internal fun retainedVideoCard(
    previous: MusicApps.Entry?, fixed: String, limits: UiLimits, preference: VideoAudioPreference,
): MusicApps.Entry? = previous?.takeIf {
    preference.enabled && it.packageName == fixed && limits.restrictsVideo(fixed, inMusicCard = true)
}

// Maintaining an in-flight surface is independent of permission to start an
// activity or deliver input. In particular the viewport watcher must stay alive.
internal fun UiLimits.keepMediaSurface(
    pkg: String, dialer: String?, inMusicCard: Boolean, audio: VideoAudioPreference,
): Boolean = !inMusicCard || (!musicLists && allowsProjection(pkg, dialer)) ||
    (audio.enabled && ShortVideoApps.isSupported(pkg))

// A dismissal is a user decision, even if the receiver has already lifted the
// restriction by the time the click is delivered.
internal fun fixedVideoCard(mode: MusicCardMode, fixed: String) =
    mode == MusicCardMode.PROJECTION && ShortVideoApps.isSupported(fixed)

internal fun ReceiverUiState.retireVideoTask(
    ownerSession: Long, pkg: String, automatic: Boolean, audio: VideoAudioPreference,
) = session != ownerSession || (automatic && !audio.enabled && limits.restrictsVideo(pkg, true))

internal fun ReceiverUiState.automaticVideoCard(
    homeSession: Long, dismissed: Boolean, fixed: String, target: MusicApps.Entry?,
    previous: MusicApps.Entry?, audio: VideoAudioPreference,
): MusicApps.Entry? {
    if (session != homeSession || dismissed) return null
    return if (limits.restrictsVideo(fixed, true)) retainedVideoCard(previous, fixed, limits, audio)
        else target?.takeIf { it.packageName == fixed }
}

internal class VideoMusicHandoff(initial: NowPlaying) {
    private val initialPlayer = initial.packageName.takeIf { initial.playing }
    private val initialRun = initial.playbackRun

    // A fixed video card also yields to playback started outside the Dock (#583).
    // Consent only governs keeping video audio during a driving restriction.
    fun shouldYieldToMusic(now: NowPlaying, automatic: Boolean, audio: VideoAudioPreference) =
        (automatic || audio.enabled) && musicStarted(now)

    fun musicStarted(now: NowPlaying): Boolean =
        now.playing && MusicApps.isKnownPlayer(now.packageName) &&
            (now.packageName != initialPlayer || now.playbackRun != initialRun)
}
