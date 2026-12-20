package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkedNavigationTest {
    @Test fun delayedCleanupLosesOwnershipOnReattachRecreationOrAnotherDisconnect() {
        val old = MapPreview.ProjectionDisplay(3, 17, 192)
        val parked = old.parkedNavigation(old.idleAtDisconnect(3) { false })!!
        assertTrue(parked.isCurrent(old, stopped = true, retired = true))
        // A notification read can finish after an intervening reconnect.
        parked.observe(false)
        assertTrue(parked.canRelease(false))
        assertFalse(parked.isCurrent(old, stopped = false, retired = true))
        assertFalse(parked.isCurrent(old, stopped = true, retired = false))
        val retained = MapPreview.ProjectionDisplay.fromShell(4, "OK id=17 dpi=192")
        val rebuilt = MapPreview.ProjectionDisplay.fromShell(3, "OK id=17", createdDpi = 280)
        assertFalse(parked.isCurrent(retained, stopped = true, retired = true))
        assertFalse(parked.isCurrent(rebuilt, stopped = true, retired = true))
    }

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
        assertNull(fresh.parkedNavigation(old))
    }

    @Test fun idleEvidenceOnlyAppliesToTheExactRetiringDisplay() {
        val retiring = MapPreview.ProjectionDisplay(ticket = 4, id = 17)
        val evidence = retiring.idleAtDisconnect(4) { false }
        assertNotNull(retiring.parkedNavigation(evidence))
        assertNull(MapPreview.ProjectionDisplay(4, 17).parkedNavigation(evidence))
        assertNull(MapPreview.ProjectionDisplay(5, 17).parkedNavigation(evidence))
        assertNull(retiring.idleAtDisconnect(5) { false })
        assertNull(MapPreview.ProjectionDisplay(4, -1).idleAtDisconnect(4) { false })
    }

    @Test fun anUnobservedOrActiveRouteRemainsProtected() {
        for (route in listOf(null, true)) {
            val display = MapPreview.ProjectionDisplay(ticket = 1, id = 13)
            assertNull(display.parkedNavigation(display.idleAtDisconnect(1) { route }))
        }
    }

    @Test fun anObservedIdleMapCanBeReleased() {
        val display = MapPreview.ProjectionDisplay(ticket = 1, id = 13)
        val navigation = display.parkedNavigation(display.idleAtDisconnect(1) { false })!!
        assertFalse(navigation.canRelease(null))
        assertFalse(navigation.canRelease(true))
        assertTrue(navigation.canRelease(false))
        navigation.observe(true)
        assertFalse(navigation.canRelease(false))
    }
}
