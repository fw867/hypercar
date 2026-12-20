package io.github.hypercar.carui

/** A shell start may reach Activity.onCreate after am has returned, or after another start. */
internal class HomeRelaunchGate<T : Any> {
    class Request<T : Any>(val serial: Long, val display: Int, val eligible: () -> Boolean) {
        internal var claimed = false
        @Volatile var mounted: T? = null
            internal set
    }

    private var sequence = System.nanoTime()
    private var pending: Request<T>? = null

    @Synchronized fun issue(display: Int, eligible: () -> Boolean): Request<T>? {
        if (display <= 0 || !eligible()) return null
        return Request<T>(++sequence, display, eligible).also { pending = it }
    }

    @Synchronized fun claim(serial: Long, display: Int): Request<T>? {
        val request = pending ?: return null
        if (request.serial != serial || request.display != display || request.claimed) return null
        request.claimed = true
        return request.takeIf { it.eligible() }
    }

    // Activity creation can span a reconnect. Recheck after setContentView, before
    // exposing a window to the heartbeat, touch dispatch, or the keyframe callback.
    @Synchronized fun publish(request: Request<T>, display: Int, window: T, mount: (T) -> Unit): Boolean {
        if (request !== pending || !request.claimed || request.display != display) return false
        pending = null
        if (!request.eligible()) return false
        mount(window)
        request.mounted = window
        return true
    }

    @Synchronized fun retire(request: Request<T>) {
        if (pending === request) pending = null
    }
}
