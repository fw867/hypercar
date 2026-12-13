package io.github.hypercar.carui

import android.view.Display
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionPowerRecoveryTest {
    @Test fun ignoresPhysicalMissingAwakeAndStaleDisplays() = runTest {
        val power = ProjectionPowerRecovery()
        for (id in listOf(-1, 0)) {
            assertNull(power.restoreIfOff(id, 1, { Display.STATE_OFF }, { true }) { error("invalid target") })
        }
        for (state in listOf(null, Display.STATE_ON, Display.STATE_DOZE, Display.STATE_UNKNOWN)) {
            assertNull(power.restoreIfOff(47, 1, { state }, { true }) { error("not OFF") })
        }
        assertNull(power.restoreIfOff(47, 1, { Display.STATE_OFF }, { false }) { error("retired") })
    }

    @Test fun checksActualPowerBeforeLockFallbackAndStillHonoursKeyguard() = runTest {
        val power = ProjectionPowerRecovery()
        var state = Display.STATE_OFF
        val result = power.restoreIfOff(45, 1, { state }, { true }) {
            assertEquals(45, it)
            state = Display.STATE_ON
            "accepted=false"
        }
        assertTrue(result!!.contains("restored=true"))
        val lock = MapLockRecovery()
        assertFalse(lock.observe(100, true, state == Display.STATE_ON, 98, null))
        assertTrue(lock.observe(200, true, true, 190, MapLockRecovery.Sample(150, MapLockRecovery.Window.KEYGUARD)))
    }

    @Test fun persistentOffHasBoundedAttemptsPerCycleAndDisplayEvenIfAccepted() = runTest {
        val power = ProjectionPowerRecovery()
        val requested = mutableListOf<Int>()
        suspend fun attempt(id: Int, cycle: Long) = power.restoreIfOff(id, cycle, { Display.STATE_OFF }, { true }) {
            requested += it
            "accepted=true"
        }
        assertTrue(attempt(47, 1)!!.contains("restored=false"))
        repeat(10) { assertNull(attempt(47, 1)) }
        assertEquals(listOf(47, 47, 47), requested)
        attempt(47, 2)
        attempt(51, 2)
        assertEquals(9, requested.size)
        assertEquals(51, requested.last())
    }

    @Test fun replacementDuringRequestStopsRetriesAndDiscardsTheResult() = runTest {
        var current = true
        var calls = 0
        val result = ProjectionPowerRecovery().restoreIfOff(45, 1, { Display.STATE_OFF }, { current }) {
            calls++
            current = false
            "accepted=true"
        }
        assertNull(result)
        assertEquals(1, calls)
    }
}
