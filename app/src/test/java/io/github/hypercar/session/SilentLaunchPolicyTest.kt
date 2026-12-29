package io.github.hypercar.session

import android.content.Intent
import io.github.hypercar.bluetooth.DiscoverabilityRoute
import io.github.hypercar.bluetooth.discoverabilityRoute
import io.github.hypercar.core.LinkState
import io.github.hypercar.session.SilentLaunchPolicy.Decision
import io.github.hypercar.session.SilentLaunchPolicy.LauncherAction
import io.github.hypercar.settings.ProjectionTarget
import org.junit.Assert.*
import org.junit.Test

class SilentLaunchPolicyTest {
    private val car = "12:34:56:78:9A:BC"
    private val other = "AA:BB:CC:DD:EE:FF"
    private val ready = StartupReadiness("carwith", carPlusInstalled = true, overlayAllowed = true)

    @Test fun onlyFreshHomeLauncherDeliveriesArmAfterOnboarding() {
        fun arm(action: String? = Intent.ACTION_MAIN, flags: Int = 0, enabled: Boolean = true, restored: Boolean = false,
                home: Boolean = true, prompted: Boolean = true) =
            SilentLaunchPolicy.launcherAction(action, flags, enabled, restored, home, prompted) == LauncherAction.ARM
        assertTrue(arm())
        assertFalse(arm(enabled = false))
        assertTrue(arm(flags = Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(arm(flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(arm(action = null))
        assertFalse(arm(action = "io.github.hypercar.SHOW_PROJECTION"))
        assertFalse(arm(restored = true))
        assertFalse(arm(home = false))
        assertFalse(arm(prompted = false))
    }

    @Test fun onlyAnEligibleLauncherWakeLogsTheNonHomeTabSkip() {
        fun nonHome(enabled: Boolean = true, restored: Boolean = false, flags: Int = 0) =
            SilentLaunchPolicy.launcherAction(Intent.ACTION_MAIN, flags, enabled, restored, home = false, prompted = true)
        assertEquals(LauncherAction.NON_HOME, nonHome())
        assertEquals(LauncherAction.IGNORE, nonHome(enabled = false))
        assertEquals(LauncherAction.IGNORE, nonHome(restored = true))
        assertEquals(LauncherAction.IGNORE, nonHome(flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
    }

    @Test fun neverUseAnotherCarsHistoryForFirstPairing() {
        val history = setOf("$car|Stored car|1234")
        assertFalse(SilentLaunchPolicy.paired(null, null, emptySet()))
        assertFalse(SilentLaunchPolicy.paired(other, car, history))
        assertFalse(SilentLaunchPolicy.paired(null, other, history))
        assertFalse(SilentLaunchPolicy.paired(null, null, setOf("invalid|name|42")))
        assertTrue(SilentLaunchPolicy.paired(car.lowercase(), null, history))
        assertTrue(SilentLaunchPolicy.paired(null, car, history))
        assertTrue(SilentLaunchPolicy.paired(null, null, history))
    }

    @Test fun pausedDisabledOrRecoveringAutomaticConnectionsStayUntouched() {
        fun allowed(enabled: Boolean = true, paused: Boolean = false, link: LinkState = LinkState.Idle,
                    busy: Boolean = false, retrying: Boolean = false) =
            SilentLaunchPolicy.canStart(AutomaticConnectionPolicy.mayStart(false, enabled, paused), link, busy, retrying)
        assertTrue(allowed())
        assertTrue(allowed(link = LinkState.Failed("offline")))
        assertFalse(allowed(enabled = false))
        assertFalse(allowed(paused = true))
        assertFalse(allowed(retrying = true))
        assertFalse(allowed(busy = true))
        assertFalse(allowed(link = LinkState.Negotiating("waiting")))
        assertFalse(allowed(link = LinkState.Connected("car", sinceMillis = 1L)))
        assertFalse(allowed(link = LinkState.Stopping))
    }

    @Test fun lockedLaunchWaitsForRadiosButCannotBypassAutomaticPermissions() {
        val end = SilentLaunchPolicy.READY_WINDOW_MS
        val waiting = ready.copy(bluetoothEnabled = false)
        assertEquals(Decision.WAIT, SilentLaunchPolicy.awaitReadiness(end - 1, waiting))
        assertEquals(Decision.WAIT, SilentLaunchPolicy.awaitReadiness(0, ready.copy(wifiEnabled = false)))
        assertEquals(Decision.WAIT, SilentLaunchPolicy.awaitReadiness(0, ready.copy(locationEnabled = false)))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(end, waiting))
        assertEquals(Decision.CONNECT, SilentLaunchPolicy.awaitReadiness(end, ready))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(end + 1, ready))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(0, ready.copy(overlayAllowed = false)))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(0, ready.copy(missingPermissions = listOf("BT"))))
        val self = ready.copy(source = "car_ui")
        assertEquals(Decision.WAIT, SilentLaunchPolicy.awaitReadiness(0, self))
        assertEquals(Decision.CONNECT, SilentLaunchPolicy.awaitReadiness(500, self.copy(shizukuReady = true)))
    }

    @Test fun missingProvidersAndPermissionsSkipBeforeAnyGrantWait() {
        val self = ready.copy(source = "car_ui")
        for (startup in listOf(self.copy(missingPermissions = listOf("BT")), self.copy(overlayAllowed = false),
                ready.copy(carPlusInstalled = false), ready.copy(source = "unknown"), ready.copy(source = null))) {
            assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(0, startup.copy(wifiEnabled = false),
                grantChecked = false))
        }
        for (startup in listOf(ready, ready.copy(carPlusInstalled = false, carWithInstalled = true),
                ready.copy(source = "system_carlife", carPlusInstalled = false))) {
            assertEquals(Decision.CONNECT, SilentLaunchPolicy.awaitReadiness(0, startup, grantChecked = false))
        }
    }

    @Test fun grantVerificationSharesTheOriginalWakeDeadlineAndChecksFreshReadiness() {
        val self = ready.copy(source = "car_ui")
        val granted = self.copy(shizukuReady = true)
        val end = SilentLaunchPolicy.READY_WINDOW_MS
        assertEquals(Decision.VERIFY_GRANT, SilentLaunchPolicy.awaitReadiness(0, self, grantChecked = false))
        assertEquals(Decision.VERIFY_GRANT, SilentLaunchPolicy.awaitReadiness(0, granted, grantChecked = false))
        assertEquals(Decision.WAIT, SilentLaunchPolicy.awaitReadiness(500, self, grantChecked = true))
        assertEquals(Decision.CONNECT, SilentLaunchPolicy.awaitReadiness(end, granted, grantChecked = true))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(end, granted, grantChecked = false))
        assertEquals(Decision.SKIP, SilentLaunchPolicy.awaitReadiness(end + 1, granted, grantChecked = true))
    }

    @Test fun duplicateIntentAndLateCleanupCannotReplaceTheOwner() {
        val policy = SilentLaunchPolicy()
        fun request() = SilentLaunchPolicy.Request(7L, "bmw_id85", "carwith", 10L)
        val old = request()
        val next = request()
        assertTrue(policy.arm(old))
        assertFalse(policy.arm(next))
        assertTrue(policy.owns(old, 7L, "bmw_id85", "carwith"))
        assertFalse(policy.owns(old, 8L, "bmw_id85", "carwith"))
        assertFalse(policy.owns(old, 7L, "bmw_id9", "carwith"))
        assertFalse(policy.owns(old, 7L, "bmw_id85", "car_ui"))
        policy.cancel()
        assertFalse(policy.owns(old, 7L, "bmw_id85", "carwith"))
        assertTrue(policy.arm(next))
        policy.finish(old)
        assertTrue(policy.owns(next, 7L, "bmw_id85", "carwith"))
        policy.finish(next)
        assertFalse(policy.owns(next, 7L, "bmw_id85", "carwith"))
    }

    @Test fun launcherTicketExpiresOnTargetOrAutomaticModeChange() {
        val epoch = ProjectionTargetEpoch()
        val target = ProjectionTarget.CarPlay
        assertNull(epoch.captureServiceStart(ProjectionTarget.Browser, 3L))
        assertNull(epoch.captureServiceStart(ProjectionTarget.Yadea, 3L))
        val ticket = epoch.captureServiceStart(target, 3L)
        assertTrue(epoch.allowsServiceStart(ticket, target, 3L))
        assertFalse(epoch.allowsServiceStart(ticket, target, 4L))
        epoch.advanceCarSelection()
        assertFalse(epoch.allowsServiceStart(ticket, target, 3L))
        val next = epoch.captureServiceStart(target, 3L)
        epoch.advance()
        assertFalse(epoch.allowsServiceStart(next, target, 3L))
    }

    @Test fun aclWakeWinsWhileLockedLauncherIsWaitingAndOldCleanupIsHarmless() {
        val policy = SilentLaunchPolicy()
        val locked = SilentLaunchPolicy.Request(7L, "bmw_id85", "car_ui", 10L)
        val next = SilentLaunchPolicy.Request(8L, "bmw_id85", "car_ui", 22L)
        assertTrue(policy.arm(locked))
        policy.ordinaryStarted()
        assertFalse(policy.owns(locked, 7L, "bmw_id85", "car_ui"))
        assertFalse(policy.arm(next))
        policy.ordinaryFinished()
        assertTrue(policy.arm(next))
        policy.finish(locked)
        assertTrue(policy.owns(next, 8L, "bmw_id85", "car_ui"))
    }

    @Test fun timerHandOffAndSimultaneousCompanionKeepLaunchBlockedUntilBothFinish() {
        val policy = SilentLaunchPolicy()
        val request = SilentLaunchPolicy.Request(4L, "bmw_id85", "carwith", 700L)
        policy.ordinaryStarted() // Retry timer submitted its request, but the coroutine has not run yet.
        policy.ordinaryStarted() // Companion wake on the same car.
        assertFalse(policy.arm(request))
        policy.ordinaryFinished()
        assertFalse(policy.arm(request))
        policy.ordinaryFinished()
        assertTrue(policy.arm(request))
    }

    @Test fun delayedBluetoothServiceMayJoinLiveAttemptButNotRestartFailedLaunch() {
        val epoch = ProjectionTargetEpoch()
        val edge = epoch.observeAcl(car, 101L)
        val ticket = checkNotNull(epoch.captureServiceStart(ProjectionTarget.CarPlay, 1L,
            source = edge, wakeAttempt = 4L))
        assertNull(epoch.captureServiceStart(ProjectionTarget.CarPlay, 1L, wakeAttempt = 4L)?.wakeAttempt)
        assertTrue(epoch.allowsServiceStart(ticket, ProjectionTarget.CarPlay, 1L))
        assertFalse(SilentLaunchPolicy.retiredWake(ticket.wakeAttempt, null, false))
        assertFalse(SilentLaunchPolicy.retiredWake(ticket.wakeAttempt, 5L, true))
        assertTrue(SilentLaunchPolicy.retiredWake(ticket.wakeAttempt, 5L, false))
        assertTrue(SilentLaunchPolicy.retiredWake(ticket.wakeAttempt, 6L, false))
        assertFalse(SilentLaunchPolicy.retiredWake(5L, 5L, false))
        assertFalse(SilentLaunchPolicy.retiredWake(null, 5L, false))
    }

    @Test fun automaticLaunchKeepsShellAndExplicitManualConfirmationAvailable() {
        assertEquals(DiscoverabilityRoute.SKIP, discoverabilityRoute(false, false, true, false, fromAcl = true))
        assertEquals(DiscoverabilityRoute.SHELL, discoverabilityRoute(true, false, true, false))
        assertEquals(DiscoverabilityRoute.SYSTEM_CONFIRMATION, discoverabilityRoute(false, true, true, true))
    }
}
