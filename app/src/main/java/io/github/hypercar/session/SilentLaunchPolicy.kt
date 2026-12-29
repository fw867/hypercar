package io.github.hypercar.session

import android.content.Intent
import io.github.hypercar.core.LinkState

/** One launcher wake, independent of Activity resume and of the ordinary ACL/standby listeners. */
internal class SilentLaunchPolicy {
    companion object {
        const val SOURCE = "silent-launch"
        const val READY_WINDOW_MS = 10_000L
        const val POLL_MS = 500L

        fun launcherAction(action: String?, flags: Int, enabled: Boolean, restored: Boolean, home: Boolean, prompted: Boolean) = when {
            !enabled || action != Intent.ACTION_MAIN || (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0 ||
                restored || !prompted -> LauncherAction.IGNORE
            !home -> LauncherAction.NON_HOME
            else -> LauncherAction.ARM
        }

        // A previous car is never evidence for a newly selected or newly connected peer.
        fun paired(target: String?, acl: String?, records: Set<String>): Boolean =
            PairingEvidence.assessmentReceiver(target ?: acl, records) != null

        fun canStart(automaticAllowed: Boolean, link: LinkState, busy: Boolean, retrying: Boolean) =
            automaticAllowed && !busy && !retrying && (link is LinkState.Idle || link is LinkState.Failed)

        // A delayed Bluetooth wake can still supply an ACL edge to a live session.
        // Once that launch has ended it cannot spend another connection attempt.
        fun retiredWake(origin: Long?, lastLaunch: Long?, active: Boolean) =
            !active && origin != null && lastLaunch != null && origin < lastLaunch

        fun awaitReadiness(elapsed: Long, startup: StartupReadiness, grantChecked: Boolean = true): Decision = when {
            elapsed !in 0L..READY_WINDOW_MS -> Decision.SKIP
            // Only radio switches, location and the Shizuku grant can recover during this wake.
            // Keep source availability and permission rules identical to the final connection gate.
            !startup.copy(bluetoothEnabled = true, wifiEnabled = true, locationEnabled = true,
                shizukuReady = true).automaticReady -> Decision.SKIP
            startup.source == "car_ui" && !grantChecked && elapsed < READY_WINDOW_MS -> Decision.VERIFY_GRANT
            startup.source == "car_ui" && !grantChecked -> Decision.SKIP
            startup.automaticReady -> Decision.CONNECT
            elapsed == READY_WINDOW_MS -> Decision.SKIP
            else -> Decision.WAIT
        }
    }

    enum class LauncherAction { IGNORE, NON_HOME, ARM }
    enum class Decision { VERIFY_GRANT, WAIT, SKIP, CONNECT }

    class Request(val attempt: Long, val profile: String, val source: String, val started: Long)

    private var pending: Request? = null
    private var ordinaryRequests = 0

    // Normal wakes keep their own peer, ACL and retry evidence. Cover their entire
    // request, including the handoff from a retry timer into the connection coroutine.
    @Synchronized fun ordinaryStarted() {
        ordinaryRequests++
        pending = null
    }

    @Synchronized fun ordinaryFinished() { ordinaryRequests-- }

    @Synchronized fun arm(request: Request): Boolean {
        if (ordinaryRequests != 0 || pending != null) return false
        pending = request
        return true
    }

    @Synchronized fun owns(request: Request, attempt: Long, profile: String, source: String) =
        pending === request && request.attempt == attempt && request.profile == profile && request.source == source
    @Synchronized fun finish(request: Request) { if (pending === request) pending = null }
    @Synchronized fun cancel() { pending = null }
}
