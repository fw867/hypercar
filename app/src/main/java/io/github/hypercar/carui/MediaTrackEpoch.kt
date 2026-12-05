package io.github.hypercar.carui

/** A monotonic identity for track changes, including A -> B -> A on the same player. */
internal class MediaTrackEpoch {
    private var identity: List<Any?>? = null
    private var revision = 0L
    fun update(next: List<Any?>): Long {
        if (identity != next) {
            identity = next
            revision++
        }
        return revision
    }
}
