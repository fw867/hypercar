package io.github.hypercar.carui

import android.view.Display
import kotlinx.coroutines.delay

/** Main-thread visibility changes invalidate even a pending hide → show Binder admission. */
internal class MediaPaneVisibility {
    @Volatile var token: Any? = null
        private set
    @Volatile var lastFrameAt = -1L

    fun show(visible: Boolean) {
        if (visible == (token != null)) return
        lastFrameAt = -1L
        token = if (visible) Any() else null
    }

    fun admission(receiver: ReceiverUiState): Admission? =
        token?.let { Admission(it, receiver.session, receiver.mediaVisibilityRevision) }

    inner class Admission(private val visible: Any, private val session: Long, private val revision: Long) {
        fun current(receiver: ReceiverUiState) = token === visible && session == receiver.session &&
            revision == receiver.mediaVisibilityRevision
    }
}

internal fun ReceiverUiState.allowsMediaPower(sessionId: Long, page: CarTouchPage.Stamp,
                                              pkg: String, dialer: String?, inMusicCard: Boolean) =
    session == sessionId && screenOwned != false && !page.map && route == null &&
        destination != CarUiDestination.MUSIC && destination != CarUiDestination.NOW_PLAYING &&
        (destination != CarUiDestination.PHONE || pkg == dialer) &&
        !(inMusicCard && limits.musicLists) && limits.allowsProjection(pkg, dialer)

/** One budget per attached display and screen cycle. A ROM can force OFF again after a successful call. */
internal class ProjectionPowerRecovery {
    private var cycle = -1L
    private var id = -1
    private var attempts = 0

    suspend fun restoreIfOff(displayId: Int, screenCycle: Long, state: () -> Int?,
                             current: () -> Boolean, request: (Int) -> String?): String? {
        if (displayId <= 0 || state() != Display.STATE_OFF || !current()) return null
        if (cycle != screenCycle || id != displayId) {
            cycle = screenCycle
            id = displayId
            attempts = 0
        }
        var result: String? = null
        while (attempts < 3 && current() && state() == Display.STATE_OFF && current()) {
            // A rejected admission did not dispatch anything. Keep the budget for the new pane.
            result = request(displayId) ?: return null
            attempts++
            if (!current()) return null
            // Acknowledgement alone doesn't tell us what the display group actually did.
            delay(60L * attempts)
        }
        if (result == null || !current()) return null
        val observed = state()
        if (!current()) return null
        return "displayId=$displayId attempts=$attempts $result state=$observed restored=${observed == Display.STATE_ON}"
    }
}
