package io.github.hypercar.carui

/** One scan gesture keeps the same dispatch route through repeats and release. */
internal class CarMediaScanRoute(
    private val sessionDown: (Int) -> Boolean,
    private val sessionUp: () -> Unit,
    private val systemDown: (Int) -> Unit,
    private val systemUp: () -> Unit,
) {
    private var system: Boolean? = null

    fun down(repeat: Int) {
        if (system == null) {
            system = false
            if (runCatching { sessionDown(repeat) }.getOrDefault(false)) return
            // A Binder failure can happen after delivery; release that target before falling back.
            runCatching(sessionUp)
            system = true
        } else if (system == false) {
            check(sessionDown(repeat)) { "media scan rejected" }
            return
        }
        systemDown(repeat)
    }

    fun up() {
        val previous = system
        system = null
        when (previous) {
            true -> systemUp()
            false -> sessionUp()
            null -> Unit
        }
    }
}
