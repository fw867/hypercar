package io.github.hypercar.spike

/** Explicit handset-output preference. Transport activity is not a receiver playback report. */
internal class BmwCallOutput {
    @Volatile private var lastDown = -1L
    private var first = -1L
    private var previous = -1L
    private var renewed = -1L

    fun down(now: Long) { lastDown = now }

    fun microphone(now: Long): Long? {
        val down = lastDown
        if (down < 0 || now - down !in 0L..250L || previous < 0 || now - previous !in 0L..250L) {
            first = now
        }
        previous = now
        if (now - first < 120L || (renewed >= 0 && now - renewed < 40L)) return null
        renewed = now
        return now + 600L
    }
}
