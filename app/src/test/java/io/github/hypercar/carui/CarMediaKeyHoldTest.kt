package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class CarMediaKeyHoldTest {
    @Test fun aReturnedTrackCannotResumeThePreviousHoldAndAReleaseStopsTheNewHold() {
        val epoch = MediaTrackEpoch()
        var track = epoch.update(listOf("original"))
        val original = track
        val hold = CarMediaKeyHold()
        val events = mutableListOf<String>()
        hold.start(0xb3, "wifi", { track == original }, { events += "old-down" }, { events += "old-up" })
        epoch.update(listOf("next"))
        track = epoch.update(listOf("original"))
        assertFalse(hold.repeat())
        assertEquals(listOf("old-down", "old-up"), events)
        val returned = track
        hold.start(0xb3, "wifi", { track == returned }, { events += "new-down" }, { events += "new-up" })
        hold.release(0xb3, "wifi")
        assertFalse(hold.repeat())
        assertEquals(listOf("old-down", "old-up", "new-down", "new-up"), events)
    }

    @Test fun aBriefCallCannotReviveTheOldScanWhenTheCallEndsBeforeTheNextTick() {
        val hold = CarMediaKeyHold()
        var callRevision = 1
        val captured = callRevision
        val events = mutableListOf<String>()
        hold.start(0xb3, "airplay", { callRevision == captured },
            { events += "down" }, { events += "up" })
        callRevision = 2
        callRevision = 3
        assertFalse(hold.repeat())
        assertFalse(hold.repeat())
        assertEquals(listOf("down", "up"), events)
    }
    @Test fun repeatAndReleaseStayWithTheirOriginalTargetAndSource() {
        val hold = CarMediaKeyHold()
        val events = mutableListOf<String>()
        var current = true
        hold.start(0xb3, "bt", { current }, { events += "down:$it" }, { events += "up" })
        hold.start(0xb3, "bt", { true }, { fail("duplicate down") }, { fail("duplicate up") })
        assertTrue(hold.repeat())
        assertEquals(listOf("down:0", "down:1"), events)
        hold.release(0xb3, "wifi")
        assertTrue(hold.active)
        current = false
        assertFalse(hold.repeat())
        assertEquals(listOf("down:0", "down:1", "up"), events)
        hold.release(0xb3, "bt")
        assertEquals(3, events.size)
    }

    @Test fun directionChangeReleasesPreviousKeyAndReconnectCanStartImmediately() {
        val hold = CarMediaKeyHold()
        val events = mutableListOf<String>()
        hold.start(0xb3, "a", { true }, { events += "forward" }, { events += "forward-up" })
        hold.start(0xb4, "a", { true }, { events += "rewind" }, { events += "rewind-up" })
        assertEquals(listOf("forward", "forward-up", "rewind"), events)
        hold.stop()
        hold.start(0xb3, "b", { true }, { events += "new" }, { events += "new-up" })
        hold.release(0xb4, "a")
        assertTrue(hold.active)
        hold.stop()
        assertEquals(listOf("forward", "forward-up", "rewind", "rewind-up", "new", "new-up"), events)
    }
}
