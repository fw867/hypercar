package io.github.hypercar.carui

/** Capture raw phone-state transitions before the UI StateFlow can conflate them. */
internal class CarCallEpoch(initialState: Int) {
    private var state: Int = initialState
    @Volatile var current: Any = Any()
        private set

    @Synchronized fun update(next: Int) {
        if (state != next) {
            state = next
            current = Any()
        }
    }
}
