package io.github.hypercar.carui

import android.app.ApplicationExitInfo
import io.github.hypercar.carui.HomeRenderGuard.Mode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HomeRenderGuardTest {
    private var record: String? = null
    private val now = 100_000L
    private var wall = now
    private var writes = 0
    private var exit: HomeRenderGuard.Exit? = null
    private var queries = 0
    private fun guard(build: String = "735-android15", pid: Int = 101) = HomeRenderGuard(
        build, pid, { wall }, { record }, { writes++; record = it }, { queries++; exit }, {},
    )

    @Test fun onlyModernCarPlayStartsDirectAndExternalReceiversKeepTheirOwnPath() {
        for (api in 31..34) assertEquals(Mode.DISPLAY, guard().select(api, false, false))
        for (api in 35..37) assertEquals(Mode.DIRECT, guard().select(api, false, false))
        for (api in listOf(31, 33, 34, 37)) {
            assertEquals(Mode.EXTERNAL, guard().select(api, true, false))
            assertEquals(Mode.DISPLAY, guard().select(api, false, true))
        }
        assertEquals(0, queries)
        assertNull(record)
    }

    private suspend fun interrupted() {
        assertTrue(guard().startDirect(0L) { assertNotNull(record); true })
        // The first encoded home frame may still be blank while the map is starting.
        assertNotNull(record)
    }

    @Test fun crashDuringMapStartupSurvivesClockCorrectionAndLateCrashReporting() = runTest {
        for (delta in listOf(-5_000L, -1L, 250L, 15_000L)) {
            interrupted()
            exit = HomeRenderGuard.Exit(101, now + delta, ApplicationExitInfo.REASON_CRASH_NATIVE, 0)
            assertEquals(Mode.DISPLAY, guard(pid = 102).select(35, false, false))
        }
    }

    @Test fun singleStaticFrameMustBelongToTheCurrentMapAndRemainAttachedForFiveSeconds() = runTest {
        val startup = guard()
        val card = Any()
        val full = Any()
        assertTrue(startup.startDirect(100L) { true })
        assertFalse(startup.observeMap(200, card, 90, 99)) // previous projection
        assertFalse(startup.observeMap(5_300, card, 300, 299)) // before the new attachment
        assertFalse(startup.observeMap(5_400, card, 300, 350))
        assertFalse(startup.observeMap(6_000, full, 5_900, 5_950))
        assertFalse(startup.observeMap(10_999, full, 5_900, 5_950))
        assertNotNull(record)
        assertTrue(startup.observeMap(11_000, full, 5_900, 5_950))
        assertNull(record)
    }

    @Test fun disconnectAndLateObservationsCannotDisarmAnotherAttemptEvenWithTheSamePidAndClock() = runTest {
        val previous = guard()
        assertTrue(previous.startDirect(0L) { true })
        assertFalse(previous.observeMap(100, Any(), 50, 80))
        previous.finish()
        assertNull(record)
        val current = guard()
        assertTrue(current.startDirect(1_000L) { true })
        previous.observeMap(20_000, null, null, null)
        previous.finish()
        assertNotNull(record)
        assertFalse(current.observeMap(16_000, null, null, null))
        assertFalse(current.observeMap(16_001, null, null, null))
        assertNotNull(record)
        current.finish()
        assertNull(record)
    }

    @Test fun lateStaticMapGetsFiveFullSecondsAndDoesNotWriteEveryFrame() = runTest {
        for (first in listOf(14_999L, 15_001L, 34_500L)) {
            val startup = guard()
            val output = Any()
            wall = now
            writes = 0
            assertTrue(startup.startDirect(0) { true })
            assertFalse(startup.observeMap(first - 1, output, 500, null))
            wall = now + first
            assertFalse(startup.observeMap(first, output, 500, first))
            for (ms in 100L..4_900L step 100L) {
                wall = now + first + ms
                assertFalse(startup.observeMap(first + ms, output, 500, first))
            }
            assertNotNull(record)
            assertEquals(2, writes)
            assertTrue(startup.observeMap(first + 5_000, output, 500, first))
            assertNull(record)
        }
    }

    @Test fun lateFrameCrashIsCoveredButWaitingAndLaterUnrelatedExitsAreNot() = runTest {
        for (delay in listOf(0L, 4_999L, 5_001L)) {
            wall = now
            val startup = guard()
            assertTrue(startup.startDirect(0) { true })
            wall += 22_000
            assertFalse(startup.observeMap(22_000, Any(), 1_000, 21_999))
            exit = HomeRenderGuard.Exit(101, wall + delay, ApplicationExitInfo.REASON_CRASH_NATIVE, 0)
            assertEquals(if (delay <= 5_000) Mode.DISPLAY else Mode.DIRECT, guard(pid = 102).select(35, false, false))
        }
        wall = now
        val waiting = guard()
        assertTrue(waiting.startDirect(0) { true })
        wall += 20_000
        assertFalse(waiting.observeMap(20_000, Any(), 1_000, null))
        exit = HomeRenderGuard.Exit(101, wall, ApplicationExitInfo.REASON_CRASH_NATIVE, 0)
        assertEquals(Mode.DIRECT, guard(pid = 102).select(35, false, false))
    }

    @Test fun reconnectInLiveProcessCannotMatchAnOldExitWithTheSamePid() = runTest {
        interrupted()
        exit = HomeRenderGuard.Exit(101, now - 100, ApplicationExitInfo.REASON_CRASH_NATIVE, 0)
        assertEquals(Mode.DIRECT, guard().select(35, false, false))
        assertEquals(0, queries)
        assertNull(record)
    }

    @Test fun lateObserverFromRetiredMountCannotRefreshOrClearTheNewMarker() = runTest {
        val old = guard()
        val oldCard = Any()
        assertTrue(old.startDirect(0) { true })
        wall = now + 18_000
        assertFalse(old.observeMap(18_000, oldCard, 1_000, 18_000))
        old.finish()
        val next = guard()
        assertTrue(next.startDirect(18_000) { true })
        val saved = record
        val before = writes
        wall += 6_000
        old.observeMap(24_000, oldCard, 1_000, 18_000)
        old.observeMap(24_001, Any(), 24_000, 24_001)
        old.finish()
        assertEquals(saved, record)
        assertEquals(before, writes)
        next.finish()
        assertNull(record)
    }

    @Test fun replacingAnUnstableCardRequiresFreshEvidenceAndRestartsStabilityOnlyOnRealFrames() = runTest {
        val startup = guard()
        val card = Any()
        val replacement = Any()
        assertTrue(startup.startDirect(0) { true })
        wall += 12_000
        assertFalse(startup.observeMap(12_000, card, 100, 12_000))
        wall += 4_999
        assertFalse(startup.observeMap(16_999, null, null, null))
        assertFalse(startup.observeMap(17_000, replacement, 17_000, 12_000))
        assertEquals(2, writes)
        wall += 1_001
        assertFalse(startup.observeMap(18_000, replacement, 17_000, 18_000))
        assertFalse(startup.observeMap(22_999, replacement, 17_000, 22_998))
        assertEquals(3, writes)
        assertTrue(startup.observeMap(23_000, replacement, 17_000, 22_998))
        assertNull(record)
    }

    @Test fun framesFromAnOldMountAndFutureTimestampsCannotStartTheStableWindow() = runTest {
        val startup = guard()
        val old = Any()
        assertTrue(startup.startDirect(1_000) { true })
        assertFalse(startup.observeMap(1_001, old, 900, 1_001))
        assertFalse(startup.observeMap(6_001, old, 900, 1_001))
        val fresh = Any()
        assertFalse(startup.observeMap(6_002, fresh, 6_000, 6_003))
        assertFalse(startup.observeMap(11_002, fresh, 6_000, 6_003))
        assertNotNull(record)
    }

    @Test fun confirmedCrashSurvivesReconnectButNotAnAppOrSystemUpgrade() = runTest {
        for (reason in listOf(ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_CRASH)) {
            interrupted()
            exit = HomeRenderGuard.Exit(101, now + 260, reason, 0)
            assertEquals(Mode.EXTERNAL, guard(pid = 102).select(35, true, false))
            assertEquals(Mode.DISPLAY, guard(pid = 102).select(35, false, false))
            exit = null
            assertEquals(Mode.DISPLAY, guard(pid = 103).select(35, false, false))
            val blocked = record
            assertEquals(Mode.DIRECT, guard("736-android15").select(35, false, false))
            record = blocked
            assertEquals(Mode.DIRECT, guard("735-android16").select(35, false, false))
        }
        assertEquals(2, queries)
    }

    @Test fun ordinaryKillsMissingHistoryWrongProcessAndUnrelatedCrashesDoNotDisableDirect() = runTest {
        val crash = HomeRenderGuard.Exit(101, now + 200, ApplicationExitInfo.REASON_CRASH_NATIVE, 0)
        for (event in listOf(null, crash.copy(pid = 202), crash.copy(at = now - 5_001),
            crash.copy(at = now + 15_001), crash.copy(reason = ApplicationExitInfo.REASON_LOW_MEMORY),
            crash.copy(reason = ApplicationExitInfo.REASON_USER_REQUESTED),
            crash.copy(reason = ApplicationExitInfo.REASON_SIGNALED, status = 9))) {
            interrupted()
            exit = event
            assertEquals(event.toString(), Mode.DIRECT, guard(pid = 102).select(35, false, false))
        }
        record = "invalid"
        assertEquals(Mode.DIRECT, guard().select(35, false, false))
    }

    @Test fun timeoutAndCancellationDisarmBeforeLaterCrash() = runTest {
        for (result in listOf(false, null)) {
            try {
                assertEquals(result, guard().startDirect(0L) { result ?: throw CancellationException() })
            } catch (_: CancellationException) {
                assertNull(result)
            }
            assertNull(record)
            exit = HomeRenderGuard.Exit(101, now + 500, ApplicationExitInfo.REASON_CRASH, 0)
            assertEquals(Mode.DIRECT, guard(pid = 102).select(35, false, false))
        }
        assertEquals(0, queries)
    }

    @Test fun windowPermissionDenialSurvivesDelayedRelayoutButOrdinaryMountFailureDoesNot() = runTest {
        assertFalse(guard().startDirect(0L) { throw SecurityException("unrelated") })
        assertEquals(Mode.DIRECT, guard().select(35, false, false))
        assertFalse(guard().startDirect(0L) { throw SecurityException("Requires INTERNAL_SYSTEM_WINDOW permission") })
        assertEquals(Mode.DISPLAY, guard(pid = 102).select(35, false, false))
    }

    @Test fun abortWithinTheWindowTriggersFallbackEvenWhenReportedAsASignal() = runTest {
        interrupted()
        exit = HomeRenderGuard.Exit(101, now + 300, ApplicationExitInfo.REASON_SIGNALED, 6)
        assertEquals(Mode.DISPLAY, guard(pid = 102).select(35, false, false))
    }

    @Test fun aStorageOrExitLookupFailureDoesNotTakeDownAnOtherwiseUsableDesktop() = runTest {
        interrupted()
        val unavailable = HomeRenderGuard("735-android15", 102, { now }, { record },
            { throw IllegalStateException("write unavailable") }, { throw SecurityException("denied") }, {})
        assertEquals(Mode.DIRECT, unavailable.select(35, false, false))
        assertTrue(unavailable.startDirect(0L) { true })
    }
}
