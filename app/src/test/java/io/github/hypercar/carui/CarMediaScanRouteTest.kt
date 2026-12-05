package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class CarMediaScanRouteTest {
    @Test fun acceptedSessionKeepsRepeatsAndSingleReleaseOnTheSelectedPlayer() {
        val events = mutableListOf<String>()
        val route = CarMediaScanRoute({ events += "down:$it"; true }, { events += "up" },
            { fail("system fallback must not duplicate an accepted key") }, { fail("wrong release") })
        val hold = CarMediaKeyHold()
        hold.start(0xb3, "airplay", { true }, route::down, route::up)
        repeat(2) { assertTrue(hold.repeat()) }
        hold.stop(); hold.stop()
        assertEquals(listOf("down:0", "down:1", "down:2", "up"), events)
    }

    @Test fun missingOrRejectingSessionFallsBackForTheWholeGesture() {
        for (throws in listOf(false, true)) {
            val events = mutableListOf<String>()
            val route = CarMediaScanRoute({
                events += "session-down:$it"
                if (throws) error("disconnected") else false
            }, { events += "session-up" }, { events += "system-down:$it" }, { events += "system-up" })
            val hold = CarMediaKeyHold()
            hold.start(0xb3, "airplay", { true }, route::down, route::up)
            assertTrue(hold.active)
            assertTrue(hold.repeat())
            hold.release(0xb3, "airplay")
            hold.stop()
            assertEquals(listOf("session-down:0", "session-up", "system-down:0", "system-down:1", "system-up"), events)
        }
    }

    @Test fun selectedSessionFailureDuringRepeatReleasesItWithoutRetargeting() {
        val events = mutableListOf<String>()
        val route = CarMediaScanRoute({ events += "down:$it"; it == 0 }, { events += "up" },
            { fail("must not move an already accepted gesture to another player") }, { fail("wrong release") })
        val hold = CarMediaKeyHold()
        hold.start(0xb4, "airplay", { true }, route::down, route::up)
        assertFalse(hold.repeat())
        assertEquals(listOf("down:0", "down:1", "up"), events)
    }

    @Test fun callTrackOrConnectionChangeStopsSystemScanAndNewGestureStartsImmediately() {
        val events = mutableListOf<String>()
        var generation = 1
        fun start(hold: CarMediaKeyHold) {
            val expected = generation
            val route = CarMediaScanRoute({ false }, {}, { events += "down:$it" }, { events += "up" })
            hold.start(0xb3, "wifi", { expected == generation }, route::down, route::up)
        }
        val hold = CarMediaKeyHold()
        start(hold)
        generation++
        assertFalse(hold.repeat())
        start(hold)
        hold.release(0xb3, "wifi")
        assertEquals(listOf("down:0", "up", "down:0", "up"), events)
    }
}
