package io.github.hypercar.navigation

import io.github.hypercar.carui.ReceiverUiState

/** One Auto reader on the main looper. Map-specific appearance takes priority over the UI. */
internal class AmapAutoAppearance(
    private val session: Long,
    private val current: () -> Boolean,
    private val sendLamp: (Int) -> Boolean,
    private val queryMode: () -> Unit,
) {
    private var sent: Boolean? = null
    private var initialQueryPending = true

    fun sync(ui: ReceiverUiState, force: Boolean = false) {
        if (ui.session != session) return
        val night = ui.mapNight ?: ui.uiNight ?: ui.legacyNight
        val changed = night != null && sent != night
        if ((!initialQueryPending && !changed && !force) || !current()) return
        // Auto's headlamp protocol uses 0 for night and 1 for day.
        if (night != null) {
            if (!sendLamp(if (night) 0 else 1)) return
            sent = night
        }
        // A receiver with no appearance declaration can still read Auto's mode without changing it.
        if ((initialQueryPending || changed) && current()) {
            initialQueryPending = false
            queryMode()
        }
    }

    fun receive(ui: ReceiverUiState, key: Int, type: Int?, status: Int?) {
        val requested = when (key) {
            10016 -> type == 0 // type 1 requests driving restrictions
            60020 -> true // system appearance
            10019 -> status == 1 // Auto finished starting after the first sync
            else -> false
        }
        if (requested) sync(ui, force = true)
    }
}
