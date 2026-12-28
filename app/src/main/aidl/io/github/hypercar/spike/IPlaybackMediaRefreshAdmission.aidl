package io.github.hypercar.spike;

/** Caller checks that the specific playback operation is still current. */
interface IPlaybackMediaRefreshAdmission {
    boolean isCurrent();
}
