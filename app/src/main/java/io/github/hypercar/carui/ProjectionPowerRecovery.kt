package io.github.hypercar.carui

import android.view.Display
import kotlinx.coroutines.delay

/** One budget per attached display and screen cycle. A ROM can force OFF again after a successful call. */
internal class ProjectionPowerRecovery {
    private var cycle = -1L
    private var id = -1
    private var attempts = 0

    suspend fun restoreIfOff(displayId: Int, screenCycle: Long, state: () -> Int?,
                             current: () -> Boolean, request: (Int) -> String): String? {
        if (displayId <= 0 || state() != Display.STATE_OFF || !current()) return null
        if (cycle != screenCycle || id != displayId) {
            cycle = screenCycle
            id = displayId
            attempts = 0
        }
        var result: String? = null
        while (attempts < 3 && current() && state() == Display.STATE_OFF && current()) {
            attempts++
            result = request(displayId)
            // Acknowledgement alone doesn't tell us what the display group actually did.
            delay(60L * attempts)
        }
        if (result == null || !current()) return null
        val observed = state()
        if (!current()) return null
        return "displayId=$displayId attempts=$attempts $result state=$observed restored=${observed == Display.STATE_ON}"
    }
}
