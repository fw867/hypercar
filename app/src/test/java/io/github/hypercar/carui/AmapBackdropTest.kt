package io.github.hypercar.carui

import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.iap2.Iap2VehicleLocation
import org.junit.Assert.*
import org.junit.Test

class AmapBackdropTest {
    @Test fun lockedCardDoesNotWaitForThePreviousHomeSampleCooldown() {
        val probe = MapBackdropCadence()
        assertEquals(MapBackdropCadence.Sample.PERIODIC, probe.due(0, null))
        assertNull(probe.due(100, 1))
        assertNull(probe.due(499, 1))
        assertEquals(MapBackdropCadence.Sample.LOCKED_CARD, probe.due(500, 1))
        assertNull(probe.due(600, null)) // Fullscreen and back on the same screen cycle.
        assertNull(probe.due(700, 1))
        assertNull(probe.due(1_700, 1))
        assertEquals(MapBackdropCadence.Sample.PERIODIC, probe.due(3_500, 1))
    }

    @Test fun unlockRetiresThePendingSampleAndRelockGetsAFreshWindow() {
        val probe = MapBackdropCadence()
        probe.due(0, null)
        assertNull(probe.due(100, 1))
        assertNull(probe.due(300, null))
        assertNull(probe.due(500, null))
        assertNull(probe.due(600, 3))
        assertNull(probe.due(700, 4))
        assertNull(probe.due(1_000, 4))
        assertEquals(MapBackdropCadence.Sample.LOCKED_CARD, probe.due(1_100, 4))
    }

    @Test fun cardBlackIsDiagnosticOnlyAndPreservesNightAndMissingSamples() {
        val pixels = IntArray(AmapBackdrop.WIDTH * AmapBackdrop.HEIGHT) { 0xff000000.toInt() }
        assertEquals("unknown", AmapBackdrop.describe(null))
        assertEquals("unknown", AmapBackdrop.describe(intArrayOf(pixels.first())))
        assertEquals("black", AmapBackdrop.describe(pixels))
        assertNull(AmapBackdrop.classify(pixels))
        pixels[500] = 0xff181b20.toInt()
        assertEquals("other", AmapBackdrop.describe(pixels))
        assertEquals("flat", AmapBackdrop.describe(blank))
    }

    @Test fun diagnosticsCanSeeFlatPatchesButOnlyLandscapePhoneUcarCanRecover() {
        val plain = IntArray(128 * 72) { 0xffeeeeee.toInt() }
        assertEquals(238, AmapBackdrop.flatShade(plain))
        assertNull(AmapBackdrop.classify(plain))
        assertTrue(MapProvider.AMAP.canRepairBackdrop(true, 2662, 812))
        assertFalse(MapProvider.AMAP.canRepairBackdrop(false, 2662, 812))
        assertFalse(MapProvider.AMAP.canRepairBackdrop(true, 812, 2662))
        for (other in listOf(MapProvider.AMAP_AUTO, MapProvider.BAIDU, MapProvider.GOOGLE, MapProvider.YANDEX)) {
            assertFalse(other.canRepairBackdrop(true, 2662, 812))
        }
    }

    private val blank = IntArray(128 * 72) { i ->
        val x = i % 128
        val y = i / 128
        when {
            x in 6..15 && y in 7..18 -> 0xff309957.toInt()
            x in 5..52 && y in 6..29 -> 0xff242528.toInt()
            else -> 0xffe3e5e8.toInt()
        }
    }
    private val cue = NavigationCue("继续行驶", 3, 700L, routeGeneration = 7)
    private val output = Any()
    private val guard = AmapBackdrop()

    @Test fun incompleteOrConflictingCompositeCannotAuthorizeReattachment() {
        assertNull(AmapBackdrop.agree(null, 234))
        assertNull(AmapBackdrop.agree(234, null))
        assertNull(AmapBackdrop.agree(234, 200))
        assertEquals(234, AmapBackdrop.agree(234, 232))
    }

    @Test fun pageChangeBeforeAdmissionDoesNotSpendTheRouteRepairBudget() {
        repeat(3) { assertFalse(sample(it)) }
        assertTrue(sample(3))
        guard.skipped()
        val other = Any()
        repeat(3) { assertFalse(sample(it + 4, owner = other)) }
        assertTrue(sample(7, owner = other))
    }
    private fun sample(i: Int, distance: Long = 700L - 20 * i, owner: Any = output,
                       route: Long = 7, pixels: IntArray = blank, frame: Long = i + 1L) =
        guard.observe(i * 3000L, owner, frame, AmapProgress(route, distance), AmapBackdrop.classify(pixels))

    @Test fun grayMapWithLiveControlsNeedsFourIndependentMovingSamples() {
        assertFalse(LockedFrameCheck.blackPixels(blank)!!)
        repeat(3) { assertFalse(sample(it)) }
        assertTrue(sample(3))
        repeat(19) { assertFalse(sample(it + 4)) }
    }

    @Test fun uniformBackgroundAloneAndNightOrColoredMapsAreNotEvidence() {
        assertNull(AmapBackdrop.classify(null))
        assertNull(AmapBackdrop.classify(IntArray(6)))
        assertNull(AmapBackdrop.classify(IntArray(128 * 72) { 0xffeeeeee.toInt() }))
        for (color in listOf(0xff181b20, 0xff9fdbfe, 0xffd9f1cd)) {
            val map = blank.map { if (it == blank.last()) color.toInt() else it }.toIntArray()
            assertNull(AmapBackdrop.classify(map))
        }
    }

    @Test fun evenSparseRoadsOrASingleVisibleCarMarkerVetoRecovery() {
        val road = blank.clone()
        for (y in 0..71) road[y * 128 + 94] = 0xfff8f8f8.toInt()
        assertNull(AmapBackdrop.classify(road))
        val marker = blank.clone()
        marker[48 * 128 + 92] = 0xff286aff.toInt()
        assertNull(AmapBackdrop.classify(marker))
    }

    @Test fun nightTunnelStaleUpdatesAndRouteEndAreExcluded() {
        assertEquals(AmapProgress(7, 700), amapProgress(cue, 7, 1000, 1200, false))
        assertNull(amapProgress(cue, 7, 1000, 1200, true))
        assertNull(amapProgress(cue.copy(currentRoad = "测试隧道"), 7, 1000, 1200, false))
        assertNull(amapProgress(cue.copy(instruction = "Exit the Tunnel"), 7, 1000, 1200, false))
        assertNull(amapProgress(cue.copy(state = 0), 7, 1000, 1200, false))
        assertNull(amapProgress(cue, 7, 1000, 13000, false))
        assertNull(amapProgress(cue, 7, null, 1200, false))
        assertNull(amapProgress(cue, 7, 1201, 1200, false))
    }

    @Test fun stationaryRouteFrozenTextureAndDistanceJitterAreNotFailures() {
        repeat(8) { assertFalse(sample(it, 700)) }
        repeat(8) { assertFalse(sample(it + 8, frame = 9)) }
        repeat(8) { assertFalse(sample(it + 16, 500L - it)) }
    }

    @Test fun retirementReplanAndGoodPixelsBreakTheStreak() {
        repeat(3) { assertFalse(sample(it)) }
        assertFalse(sample(3, owner = Any()))
        repeat(3) { assertFalse(sample(it + 4)) }
        assertFalse(sample(7, route = 8))
        repeat(3) { assertFalse(sample(it + 8)) }
        assertFalse(sample(11, pixels = IntArray(128 * 72)))
        repeat(3) { assertFalse(sample(it + 12)) }
        assertFalse(sample(20))
    }

    @Test fun sameRouteDoesNotLoopOnPersistentFlatPixelsOrARecreatedSurface() {
        repeat(3) { assertFalse(sample(it)) }
        assertTrue(sample(3))
        val next = Any()
        for (i in 4..35) assertFalse(sample(i, 660L - i * 10, next))
        for (i in 36..38) assertFalse(sample(i, 1200L - i * 10, next, 8))
        assertTrue(sample(39, 810, next, 8))
    }

    @Test fun compactLayoutMarkerAndSparseRouteBelowTheTurnPanelAreProtected() {
        val map = blank.clone()
        map[54 * 128 + 64] = 0xff3b89ff.toInt()
        assertNull(AmapBackdrop.classify(map))
    }

    @Test fun absentVehicleGpsIsOptionalButLosingAFixOrStoppingSuspendsRepair() {
        val motion = AmapVehicleMotion()
        val fix = Iap2VehicleLocation(0.0, 0.0, 20, speedMetersPerSecond = 12.0)
        assertTrue(motion.permits(null, 10))
        assertTrue(motion.permits(fix, 100))
        assertFalse(motion.permits(fix.copy(speedMetersPerSecond = 0.0), 110))
        assertFalse(motion.permits(fix.copy(fixQuality = 0), 120))
        assertFalse(motion.permits(null, 130))
        assertFalse(motion.permits(fix, 9_000))
        assertTrue(motion.permits(fix.copy(receivedAtMillis = 9_010), 9_100))
    }
}
