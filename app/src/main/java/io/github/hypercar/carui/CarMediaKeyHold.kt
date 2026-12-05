package io.github.hypercar.carui

/** Pins repeated key events and the final release to the target selected on press. */
internal class CarMediaKeyHold {
    private data class Hold(val usage: Int, val source: String, val current: () -> Boolean,
        val down: (Int) -> Unit, val up: () -> Unit, var repeats: Int = 0)
    private var held: Hold? = null
    val active get() = held != null

    fun start(usage: Int, source: String, current: () -> Boolean, down: (Int) -> Unit, up: () -> Unit) {
        val previous = held
        if (previous?.usage == usage && previous.source == source && previous.current()) return
        stop()
        if (!current()) return
        held = Hold(usage, source, current, down, up)
        runCatching { down(0) }.onFailure { stop() }
    }

    fun repeat(): Boolean {
        val value = held ?: return false
        if (!value.current()) { stop(); return false }
        runCatching { value.down(++value.repeats) }.onFailure { stop() }
        return active
    }

    fun release(usage: Int, source: String) {
        if (held?.let { it.usage == usage && it.source == source } == true) stop()
    }

    fun stop() {
        val previous = held
        held = null
        if (previous != null) runCatching { previous.up() }
    }
}
