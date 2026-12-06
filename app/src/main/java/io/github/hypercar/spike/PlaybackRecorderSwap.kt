package io.github.hypercar.spike

/** Only the media reader creates and primes candidates. Closing waits for policy registration. */
internal class PlaybackRecorderSwap<R : Any>(initial: R, private val retire: (R) -> Unit) {
    private val lock = Any()
    @Volatile private var active: R? = initial
    private var pending: (() -> Boolean)? = null
    private var preparing: R? = null

    fun current(): R? = active

    fun request(isCurrent: () -> Boolean): Boolean = synchronized(lock) {
        if (active == null || pending != null) return false
        pending = isCurrent
        true
    }

    fun replace(create: () -> R, prepare: (R) -> Int?): Int? {
        val (old, admit) = synchronized(lock) {
            val current = active ?: return null
            val request = pending ?: return null
            pending = null
            current to request
        }
        fun isCurrent() = active === old && admit() && active === old
        if (!isCurrent()) return null
        // Creating an input can register its system policy before returning the recorder.
        // Keep registration and publication in the same transaction as route retirement.
        val candidate = synchronized(lock) {
            if (active !== old) return null
            create().also { next ->
                if (active !== old) {
                    retire(next)
                    return null
                }
                preparing = next
            }
        }
        try {
            if (!isCurrent()) return null
            val frames = prepare(candidate) ?: return null
            if (!isCurrent()) return null
            synchronized(lock) {
                if (active !== old || preparing !== candidate) return null
                active = candidate
                preparing = null
                retire(old)
            }
            return frames
        } finally {
            synchronized(lock) {
                if (preparing === candidate) {
                    preparing = null
                    retire(candidate)
                }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            val candidate = preparing
            val current = active
            preparing = null
            active = null
            pending = null
            try {
                candidate?.let(retire)
            } finally {
                current?.let(retire)
            }
        }
    }
}
