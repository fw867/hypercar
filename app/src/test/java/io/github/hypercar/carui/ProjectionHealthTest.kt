package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class ProjectionHealthTest {
    @Test fun lowRateLockedMapRequiresThreeRealBlackDrawsEvenWithCodecRepeats() {
        for (period in listOf(2_700L, 3_600L, 4_500L)) {
            val check = LockedFrameCheck()
            val page = Any()
            val confirmed = mutableListOf<Long>()
            for (now in 0L..60_000L step 900L) {
                val draw = minOf(now / period, 3L) * period
                if (check.due(now, 1, page, now / 900, draw) && check.observe(now + 900, page, true))
                    confirmed += now
            }
            assertEquals(listOf(3 * period), confirmed)
        }
    }

    @Test fun lowRateNightMapAndFrozenOutputDoNotCompleteABlackStreak() {
        val page = Any()
        val check = LockedFrameCheck()
        val night = IntArray(48 * 24) { 0xff020202.toInt() }.apply { this[77] = 0xff050505.toInt() }
        for (now in 0L..60_000L step 900L) {
            val draw = minOf(now / 3_600L, 8L)
            if (check.due(now, 1, page, now / 900, draw)) {
                val black = if (draw % 3 == 0L) LockedFrameCheck.blackPixels(night) else true
                assertFalse(check.observe(now + 900, page, black))
            }
        }
    }

    private fun LockedFrameCheck.due(now: Long, cycle: Long, target: Any, frame: Long) =
        due(now, cycle, target, frame, draw = now)

    @Test fun repeatedCodecOutputAloneCannotQualifyAStationaryMap() {
        val check = LockedFrameCheck()
        val page = Any()
        assertFalse(check.due(0, 5, page, 0, 0))
        assertTrue(check.due(500, 5, page, 10, 300))
        assertFalse(check.observe(500, page, true))
        repeat(24) {
            assertFalse(check.due(1_000L + 500 * it, 5, page, 20L + it, 300))
        }
        assertTrue(check.due(13_000, 5, page, 50, 12_900))
        assertFalse(check.observe(13_000, page, true))
        assertTrue(check.due(13_500, 5, page, 60, 13_300))
        assertFalse(check.observe(13_500, page, true))
    }

    @Test fun faintNightColorsAndDimRoadsAreNotUniformBlack() {
        val samples = IntArray(48 * 24) { 0xff020202.toInt() }
        samples[813] = 0xff060606.toInt()
        assertEquals(false, LockedFrameCheck.blackPixels(samples))
        samples.fill(0xff020405.toInt())
        assertEquals(false, LockedFrameCheck.blackPixels(samples))
        samples.fill(0xff080808.toInt())
        assertEquals(false, LockedFrameCheck.blackPixels(samples))
        samples.fill(0xff000000.toInt())
        assertEquals(true, LockedFrameCheck.blackPixels(samples))
    }

    @Test fun retiredLaunchCannotClaimAnotherWindowEvenOnReusedDisplay() {
        val gate = HomeRelaunchGate<Any>()
        val pages = CarTouchPage()
        val before = pages.snapshot()
        val first = gate.issue(108) { pages.snapshot() == before }!!
        pages.showMap(true)
        pages.showMap(false)
        assertNull(gate.claim(first.serial, 108))
        val second = gate.issue(108) { true }!!
        val replacement = gate.issue(108) { true }!!
        gate.retire(second)
        assertNull(gate.claim(second.serial, 108))
        assertNull(gate.claim(replacement.serial, 0))
        val mounted = Any()
        assertTrue(gate.publish(gate.claim(replacement.serial, 108)!!, 108, mounted) {})
        assertSame(mounted, replacement.mounted)
        assertNull(second.mounted)
        assertNull(gate.claim(replacement.serial, 108))
    }

    @Test fun cancellationAndExpiryRejectAlreadyDispatchedStarts() {
        val gate = HomeRelaunchGate<Any>()
        assertNull(gate.issue(0) { true })
        var current = true
        val first = gate.issue(117) { current }!!
        current = false
        assertNull(gate.claim(first.serial, 117))
        val second = gate.issue(117) { true }!!
        gate.retire(second)
        assertNull(gate.claim(second.serial, 117))
    }

    @Test fun thirdBlackSampleThatLosesOwnershipCannotUseTheNextPagesBudget() {
        val check = LockedFrameCheck()
        val pages = CarTouchPage()
        val lifecycle = SessionResourceLifecycle()
        var interactive = false
        fun confirm(start: Long, change: () -> Unit): Boolean {
            val page = pages.snapshot()
            val ticket = lifecycle.ticket()
            val target = Any()
            assertFalse(check.due(start, page.screenCycle, target, 0))
            for (n in 1..3) {
                val now = start + n * 500L
                assertTrue(check.due(now, page.screenCycle, target, n.toLong()))
                assertEquals(n == 3, check.observe(now, target, true))
            }
            change()
            val claimed = check.claim(start + 1_501, target) {
                !interactive && pages.snapshot() == page && lifecycle.isCurrent(ticket)
            }
            assertNull(check.claim(start + 1_502, target) { true })
            return claimed != null
        }
        assertFalse(confirm(0) { interactive = true })
        interactive = false
        assertFalse(confirm(2_000) { pages.showMap(true) })
        assertFalse(confirm(4_000) { lifecycle.retire() })
        assertTrue(confirm(6_000) {})
    }

    @Test fun previousHomeTimeoutCannotDelayReplacementOnSameDisplay() {
        val check = MissingHomeCheck()
        val first = Any()
        val next = Any()
        assertFalse(check.observe(0, 117, true, first))
        assertTrue(check.observe(1_000, 117, true, first))
        assertFalse(check.observe(1_100, 117, true, next))
        assertFalse(check.awaitingWindow(1_100))
        assertTrue(check.observe(2_100, 117, true, next))
    }

    @Test fun recoveryClaimCannotPublishAcrossUnlockPageSwitchOrReplacement() {
        val gate = HomeRelaunchGate<Any>()
        val pages = CarTouchPage()
        fun claim(): HomeRelaunchGate.Request<Any> {
            val before = pages.snapshot()
            val issued = gate.issue(117) { pages.snapshot() == before }!!
            return gate.claim(issued.serial, 117)!!
        }
        fun reject(request: HomeRelaunchGate.Request<Any>, id: Int = 117) {
            assertFalse(gate.publish(request, id, Any()) { error("retired window published") })
            assertNull(request.mounted)
        }
        val locked = claim()
        pages.advanceScreenCycle()
        reject(locked)
        val card = claim()
        pages.showMap(true)
        pages.showMap(false)
        reject(card)
        val retired = claim()
        gate.retire(retired)
        reject(retired)
        val old = claim()
        val newest = claim()
        reject(old)
        reject(newest, 0)
        gate.retire(old)
        val window = Any()
        assertTrue(gate.publish(newest, 117, window) { assertSame(window, it) })
        assertFalse(gate.publish(newest, 117, Any()) { error("duplicate") })
        assertSame(window, newest.mounted)
    }

    @Test fun nativeDayNightMapsKeepTheirOwnColorsWithoutChangingOtherMaps() {
        for (night in listOf(null, false, true)) {
            assertFalse(MapProvider.AMAP.needsNightShade(night))
            assertFalse(MapProvider.AMAP_AUTO.needsNightShade(night))
            assertFalse(MapProvider.BAIDU.needsNightShade(night))
            assertEquals(night == true, MapProvider.GOOGLE.needsNightShade(night))
            assertEquals(night == true, MapProvider.YANDEX.needsNightShade(night))
        }
    }

    @Test fun stationaryNightMapEvenWithOneColoredRoadIsNotBlack() {
        val pixels = IntArray(48 * 24) { 0xff040404.toInt() }
        assertEquals(true, LockedFrameCheck.blackPixels(pixels))
        pixels[48] = 0xff000036.toInt()
        val check = LockedFrameCheck()
        val card = Any()
        repeat(100) {
            val now = it * 500L
            if (check.due(now, 1, card, it.toLong())) {
                val black = LockedFrameCheck.blackPixels(pixels)
                assertEquals(false, black)
                assertFalse(check.observe(now, card, black))
            }
        }
        assertEquals(false, LockedFrameCheck.blackPixels(IntArray(48) { 0xff101010.toInt() }))
        assertNull(LockedFrameCheck.blackPixels(IntArray(48)))
        assertNull(LockedFrameCheck.blackPixels(intArrayOf()))
    }

    @Test fun freshFramesRequiredAndUnknownReadBreaksStreak() {
        val check = LockedFrameCheck()
        val page = Any()
        assertFalse(check.due(0, 1, page, 10))
        assertFalse(check.due(300, 1, page, 11))
        assertTrue(check.due(500, 1, page, 11))
        assertFalse(check.observe(500, page, true))
        assertFalse(check.due(1_000, 1, page, 11))
        assertTrue(check.due(1_500, 1, page, 12))
        assertFalse(check.observe(1_500, page, null))
        assertFalse(check.due(2_000, 1, page, 13))
        for (i in 0..2) {
            val now = 6_500L + 500 * i
            assertTrue(check.due(now, 1, page, 14L + i))
            assertEquals(i == 2, check.observe(now, page, true))
        }
    }

    @Test fun lateResultsCannotCrossPageLockOrEncoderChanges() {
        val check = LockedFrameCheck()
        val card = Any()
        val fullscreen = Any()
        assertFalse(check.due(0, 1, card, 0))
        assertTrue(check.due(500, 1, card, 1))
        assertFalse(check.observe(500, card, true))
        assertTrue(check.due(1_000, 1, card, 2))
        assertFalse(check.observe(1_000, card, true))
        assertFalse(check.due(1_500, 1, fullscreen, 0))
        assertFalse(check.observe(1_500, card, true))
        assertTrue(check.due(2_000, 1, fullscreen, 1))
        assertFalse(check.observe(2_000, fullscreen, true))
        check.resetEvidence()
        assertFalse(check.observe(2_500, fullscreen, true))
        assertFalse(check.due(2_500, 2, fullscreen, 2))
        assertTrue(check.due(3_000, 2, fullscreen, 3))
        assertFalse(check.observe(3_000, fullscreen, true))
    }

    @Test fun repeatedBlackHasCooldownAndBoundedBudgetUntilNextLock() {
        val check = LockedFrameCheck()
        val repairs = mutableListOf<Long>()
        var page = Any()
        for (i in 0..120) {
            val now = i * 500L
            if (i == 50) page = Any()
            if (check.due(now, if (i < 100) 1 else 2, page, i.toLong()) &&
                check.observe(now, page, true) && check.claim(now, page) { true } != null) repairs.add(now)
        }
        assertEquals(3, repairs.size)
        assertEquals(1_500L, repairs.first())
        assertTrue(repairs[1] - repairs.first() >= 8_000)
        assertEquals(51_500L, repairs.last())
    }

    @Test fun isolatedBlackSamplesAcrossAStallDoNotAccumulate() {
        val check = LockedFrameCheck()
        val page = Any()
        assertFalse(check.due(0, 1, page, 0))
        listOf(500L, 1_000L, 12_000L, 12_500L).forEachIndexed { index, now ->
            assertTrue(check.due(now, 1, page, index + 1L))
            assertFalse(check.observe(now, page, true))
        }
        assertTrue(check.due(13_000, 1, page, 5))
        assertTrue(check.observe(13_000, page, true))
    }

    @Test fun stalledLaunchCannotBlockTheNormalFrameWatchdog() {
        val home = MissingHomeCheck()
        val watchdog = CarUiFrameWatchdog()
        assertFalse(watchdog.observe(0, true, 1, 1))
        assertFalse(watchdog.observe(500, true, 2, 2))
        assertFalse(home.observe(500, 108, true))
        assertTrue(home.observe(1_500, 108, true))
        assertTrue(home.awaitingWindow(1_501))
        assertFalse(home.awaitingWindow(4_500))
        assertTrue(watchdog.observe(8_500, true, 2, 2))
        assertFalse(home.awaitingWindow(8_500))
    }

    @Test fun homeRelaunchWaitsForNaturalRecreationAndNeverTargetsPhysicalScreen() {
        val check = MissingHomeCheck()
        for (id in listOf(-1, 0)) {
            assertFalse(check.observe(0, id, true))
            assertFalse(check.observe(5_000, id, true))
        }
        assertFalse(check.observe(6_000, 108, true))
        assertFalse(check.observe(6_999, 108, true))
        assertFalse(check.observe(7_000, 108, false))
        assertFalse(check.observe(8_000, 108, true))
        assertFalse(check.observe(9_000, 116, true))
        assertTrue(check.observe(10_000, 116, true))
        assertFalse(check.observe(10_100, 116, false))
        assertFalse(check.observe(10_200, 116, true))
        assertFalse(check.observe(11_500, 116, true))
        assertTrue(check.observe(20_000, 116, true))
        assertFalse(check.observe(40_000, 116, true))
    }
}
