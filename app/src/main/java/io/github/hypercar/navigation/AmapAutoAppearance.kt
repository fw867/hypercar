package io.github.hypercar.navigation

import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.ReceiverUiState

/** Shared CarUI map appearance policy: explicit CarThemeMode overrides AUTO; AUTO prefers receiver then system. */
internal fun desiredMapNight(ui: ReceiverUiState, themeMode: CarThemeMode, systemNight: Boolean?): Boolean? {
    val receiverNight = ui.mapNight ?: ui.uiNight ?: ui.legacyNight
    return when (themeMode) {
        CarThemeMode.LIGHT -> false
        CarThemeMode.DARK -> true
        CarThemeMode.AUTO -> receiverNight ?: systemNight
    }
}

/** One Auto reader on the main looper. Map-specific appearance takes priority over the UI. */
internal class AmapAutoAppearance(
    private val session: Long,
    private val current: () -> Boolean,
    private val sendLamp: (Int) -> Boolean,
    private val queryMode: () -> Unit,
    private val sendDayNightMode: (Int) -> Boolean = { true },
) {
    private var sent: Boolean? = null
    private var sentExplicitMode: Boolean? = null
    private var mismatchRetriedFor: Boolean? = null
    private var initialQueryPending = true

    fun sync(
        ui: ReceiverUiState,
        themeMode: CarThemeMode = CarThemeMode.AUTO,
        systemNight: Boolean? = null,
        force: Boolean = false,
        forceDayNightMode: Boolean = false,
    ) {
        if (ui.session != session || !current()) return
        // Even a same-colour AUTO interval ends the previous explicit selection.
        if (themeMode == CarThemeMode.AUTO) sentExplicitMode = null
        val night = desiredMapNight(ui, themeMode, systemNight)
        val wantsExplicitMode = night != null && (themeMode != CarThemeMode.AUTO || forceDayNightMode)
        val nightChanged = night != null && sent != night
        val explicitThemeChanged = night != null && themeMode != CarThemeMode.AUTO && sentExplicitMode != night
        val changed = nightChanged || explicitThemeChanged
        if (nightChanged) mismatchRetriedFor = null
        if (!initialQueryPending && !changed && !force) return
        // Auto's headlamp protocol uses 0 for night and 1 for day.
        if (night != null) {
            if (!sendLamp(if (night) 0 else 1)) return
            // Explicit CarUI LIGHT/DARK or a 10019 mismatch overrides Auto's built-in sunset/sunrise clock.
            if (wantsExplicitMode) {
                if (sendDayNightMode(if (night) 2 else 1)) {
                    if (themeMode != CarThemeMode.AUTO) sentExplicitMode = night
                    // Suppress echoes only after both broadcasts were actually dispatched.
                    if (forceDayNightMode) mismatchRetriedFor = night
                }
            }
            sent = night
        }
        // A receiver with no appearance declaration can still read Auto's mode without changing it.
        if ((initialQueryPending || changed) && current()) {
            initialQueryPending = false
            queryMode()
        }
    }

    fun receive(
        ui: ReceiverUiState,
        key: Int,
        type: Int?,
        status: Int?,
        themeMode: CarThemeMode = CarThemeMode.AUTO,
        systemNight: Boolean? = null,
    ) {
        if (key == 10019 && (status == 37 || status == 38)) {
            if (ui.session != session) return
            val desired = desiredMapNight(ui, themeMode, systemNight) ?: return
            val reportedNight = status == 38
            if (reportedNight == desired) {
                mismatchRetriedFor = null
            } else if (mismatchRetriedFor != desired) {
                sync(ui, themeMode, systemNight, force = true, forceDayNightMode = true)
            }
            return
        }
        val requested = when (key) {
            10016 -> type == 0 // type 1 requests driving restrictions
            60020 -> true // system appearance
            10019 -> status == 1 // Auto finished starting after the first sync
            else -> false
        }
        if (requested) sync(ui, themeMode, systemNight, force = true)
    }
}
