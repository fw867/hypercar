package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkedNavigationTest {
    @Test fun retainedNavigationUsesShellDensityAndNeverInheritsAnotherDisplaysDpi() {
        val retained = MapPreview.ProjectionDisplay.fromShell(2, "OK id=17 width=870 height=376 dpi=192")
        assertEquals(192, retained.dpi)
        assertNull(MapPreview.ProjectionDisplay.fromShell(3, "OK id=18").dpi)
        assertNull(MapPreview.ProjectionDisplay.fromShell(3, "OK id=-1").dpi)
        assertEquals(192, MapProvider.AMAP.projectionDensityDpi(240, 720, retained.dpi))
    }

    @Test fun sameNumericDisplayIdCannotCarryDensityAcrossRecreation() {
        val old = MapPreview.ProjectionDisplay.fromShell(1, "OK id=17 flags=0x1", createdDpi = 192)
        for (result in listOf("OK id=17", "OK id=17 dpi=0", "OK id=17 dpi=192x")) {
            val unknown = MapPreview.ProjectionDisplay.fromShell(2, result)
            assertEquals(17, unknown.id)
            assertNull(unknown.dpi)
            assertEquals(280, MapProvider.AMAP.projectionDensityDpi(240, 720, unknown.dpi))
        }
        val failed = MapPreview.ProjectionDisplay.fromShell(2, "ERR rejected id=17", createdDpi = 192)
        assertEquals(-1, failed.id)
        assertNull(failed.dpi)
        val fresh = MapPreview.ProjectionDisplay.fromShell(3, "OK id=17 flags=0x1", createdDpi = 280)
        assertEquals(old.id, fresh.id)
        assertEquals(192, old.dpi)
        assertEquals(280, fresh.dpi)
        assertEquals(280, MapProvider.AMAP.projectionDensityDpi(240, 480, fresh.dpi))
    }

    @Test fun manualDisconnectIsImmediateAndLossAllowsOneMinuteEvenForUnknownRoutes() {
        val display = MapPreview.ProjectionDisplay(3, 18)
        val disconnect = ParkedAmap(display, 5_000, manual = false)
        assertTrue(disconnect.canReclaim(65_000, manualThrough = 2))
        assertFalse(disconnect.canReclaim(65_001, manualThrough = 2))
        assertFalse(disconnect.canReclaim(5_001, manualThrough = 3))
        assertFalse(ParkedAmap(display, 5_000, true).canReclaim(5_000, manualThrough = 2))
        assertFalse(disconnect.due(64_999, display, stopped = true, sameService = true))
        assertTrue(disconnect.due(65_000, display, stopped = true, sameService = true))
        assertTrue(ParkedAmap(display, 5_000, true).due(5_000, display, true, true))
    }

    @Test fun unconfirmedRetirementBlocksReuseUntilTheNextPrepareAttempt() = runTest {
        val display = MapPreview.ProjectionDisplay(3, 18)
        val grace = ParkedAmap(display, 5_000, manual = false)
        grace.beforePrepare(65_000, 2) { error("within grace") }
        for ((pending, at) in listOf(grace to 65_001L, ParkedAmap(display, 5_000, true) to 5_001L)) {
            var attempts = 0
            val failure = runCatching { pending.beforePrepare(at, 2) { attempts++; false } }.exceptionOrNull()
            assertTrue(failure is HomeStartFailure && failure.retryable)
            pending.beforePrepare(at, 2) { attempts++; true }
            assertEquals(2, attempts)
        }
    }

    @Test fun aQueuedStopAndAnOvertakingStartShareTheFirstDisconnectTime() {
        val old = MapPreview.ProjectionDisplay(3, 18)
        old.noteDisconnect(3, 5_000)
        old.noteDisconnect(4, 63_000)
        val park = ParkedAmap(old, 65_000, false)
        assertEquals(65_000L, park.deadline)
        assertTrue(park.canReclaim(65_000, 2))
        assertFalse(park.canReclaim(65_001, 2))
        val fresh = MapPreview.ProjectionDisplay(5, 18)
        fresh.noteDisconnect(4, 5_000)
        assertEquals(130_000L, ParkedAmap(fresh, 70_000, false).deadline)
        assertFalse(park.due(70_000, fresh, true, true))
    }

    @Test fun failedStartsKeepTheOriginalTimerAndOnlyTransferTheSameDisplay() {
        val original = MapPreview.ProjectionDisplay(3, 18)
        val pending = ParkedAmap(original, 5_000, false)
        val retry = MapPreview.ProjectionDisplay(4, 18)
        assertTrue(pending.transfer(original, retry))
        assertFalse(pending.transfer(original, retry))
        assertFalse(pending.transfer(retry, MapPreview.ProjectionDisplay(5, 19)))
        assertTrue(pending.due(65_000, retry, true, true))
        assertFalse(pending.due(65_000, original, true, true))
        assertFalse(pending.canReclaim(65_001, 2))
        assertFalse(ParkedAmap(original, 0, true).transfer(original, retry))
    }

    @Test fun reconnectWinsOverLateCleanupEvenIfTheNumericIdIsReused() {
        val old = MapPreview.ProjectionDisplay(3, 18)
        val pending = ParkedAmap(old, 0, false)
        assertFalse(pending.due(60_000, old, false, true))
        assertFalse(pending.due(60_000, old, true, false))
        for (ticket in listOf(3L, 4L)) {
            assertFalse(pending.due(60_000, MapPreview.ProjectionDisplay(ticket, 18), true, true))
        }
        val phone = MapPreview.ProjectionDisplay(3, 0)
        assertFalse(ParkedAmap(phone, 0, true).due(1, phone, true, true))
    }

    private fun task(display: Int, top: String? = "UcarMapActivity", pkg: String = "com.autonavi.minimap") =
        MediaTaskWindow.Task(1, "", pkg, display, 5, false, topPackageName = pkg,
            topClassName = top?.let { "com.autonavi.map.activity.$it" })

    @Test fun onlyDedicatedUcarTasksCanBeFinishedAndPhoneTasksAreNeverTargeted() {
        val phone = task(0, "SplashActivity")
        val ucar = task(18)
        assertEquals(AmapOccupant.UCAR, amapOccupant(18, listOf(ucar, phone)))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(0, listOf(ucar, phone)))
        assertEquals(AmapOccupant.OTHER, amapOccupant(18, listOf(ucar, task(18, "SplashActivity"))))
        assertEquals(AmapOccupant.OTHER, amapOccupant(18, listOf(task(18, pkg = "other"))))
        assertFalse(amapOccupant(18, listOf(task(18, null))) == AmapOccupant.UCAR)
    }

    @Test fun emptyDisplayRequiresBothTaskAndWindowConfirmation() {
        val empty = "Display: mDisplayId=18\n  mCurrentFocus=null"
        val phone = listOf(task(0, "SplashActivity"))
        assertEquals(AmapOccupant.EMPTY, amapOccupant(18, phone, empty))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(18, null, empty))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(18, phone, empty.replace("18", "180")))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(18, phone, empty + "\nDUMP TIMEOUT"))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(18, phone, empty.replace("null", "Window{123}")))
        assertEquals(AmapOccupant.UNKNOWN, amapOccupant(18, phone, empty + "\nmFocusedApp=ActivityRecord{123}"))
        assertEquals(AmapOccupant.OTHER, amapOccupant(18, listOf(task(7)), empty))
    }

    @Test fun lateUcarTaskDuringWindowQueryPreventsEmptyDisplayRebuild() = runTest {
        val stacks = "RootTask id=1 displayId=0\n"
        val ucar = "RootTask id=7 displayId=18\n" +
            " taskId=17: com.autonavi.minimap/.SplashActivity bounds=[0,0][100,100] visible=false " +
            "topActivity=ComponentInfo{com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}"
        val calls = mutableListOf<String>()
        val occupant = inspectAmapDisplay(18, true, { true }) { command ->
            calls.add(command)
            ExecResult(0, when (calls.size) {
                1 -> stacks
                2 -> "Display: mDisplayId=18\n mCurrentFocus=null"
                else -> stacks + ucar
            }, "")
        }
        assertEquals(listOf("am stack list", "dumpsys window displays", "am stack list"), calls)
        assertEquals(AmapOccupant.STARTING, occupant)
        assertEquals(AmapRecovery.WAIT, amapRecovery(occupant, true, true, false, true))
    }

    @Test fun visibleOrStartingActivityIsNeverLaunchedAgainEvenBeforeTheFirstFrame() {
        val states = listOf(
            amapOccupant(18, listOf(task(18).copy(visible = true))),
            amapOccupant(18, listOf(task(18, "UcarSplashActivity"))),
        )
        for (state in states) {
            assertTrue(state.ucar)
            for (manual in listOf(true, false))
                assertEquals(AmapRecovery.WAIT, amapRecovery(state, manual, true, false, true))
        }
        assertEquals(AmapRecovery.KEEP, amapRecovery(AmapOccupant.UNKNOWN, true, true, false, true))
    }

    @Test fun firstFrameDuringInspectionAndTimeoutOfFinalReadNeverAuthorizeALaunch() = runTest {
        for (frame in listOf(true, false)) {
            var calls = 0
            var missing = true
            val occupant = inspectAmapDisplay(18, true, { missing }) {
                calls++
                if (calls == 3) {
                    if (frame) missing = false else delay(1_201)
                }
                ExecResult(0, if (calls == 2) "Display: mDisplayId=18\n mCurrentFocus=null"
                    else "RootTask id=1 displayId=0", "")
            }
            assertEquals(3, calls)
            assertEquals(AmapRecovery.KEEP, amapRecovery(occupant, true, true, frame, true))
        }
    }

    @Test fun timeoutOrOwnerChangeInvalidatesInspectionWithoutFollowUpCommands() = runTest {
        for (timeout in listOf(true, false)) {
            var current = true
            var calls = 0
            val result = inspectAmapDisplay(18, true, { current }) {
                calls++
                current = timeout
                ExecResult(if (timeout) -1 else 0, "RootTask id=1 displayId=0", "")
            }
            assertEquals(AmapOccupant.UNKNOWN, result)
            assertEquals(1, calls)
        }
    }

    @Test fun autoResumeKeepsLiveNavigationAndOnlyManualRetryCanReplaceConfirmedEmptyScreen() {
        for (occupant in AmapOccupant.entries) {
            assertEquals(AmapRecovery.KEEP, amapRecovery(occupant, true, false, false, true))
            assertEquals(AmapRecovery.KEEP, amapRecovery(occupant, true, true, true, true))
            assertEquals(AmapRecovery.KEEP, amapRecovery(occupant, true, true, false, false))
            assertEquals(occupant == AmapOccupant.EMPTY,
                amapRecovery(occupant, true, true, false, true) == AmapRecovery.REBUILD)
        }
        assertEquals(AmapRecovery.RESUME, amapRecovery(AmapOccupant.UCAR, true, true, false, true))
        assertEquals(AmapRecovery.RESUME, amapRecovery(AmapOccupant.EMPTY, false, true, false, true))
        assertEquals(AmapRecovery.KEEP, amapRecovery(AmapOccupant.UNKNOWN, false, true, false, true))
        assertEquals(AmapRecovery.KEEP, amapRecovery(AmapOccupant.OTHER, true, true, false, true))
    }
}
