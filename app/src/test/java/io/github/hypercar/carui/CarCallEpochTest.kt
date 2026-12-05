package io.github.hypercar.carui

import io.github.hypercar.iap2.Iap2CallState
import org.junit.Assert.*
import org.junit.Test

class CarCallEpochTest {
    @Test fun sameNumberAfterIdleCannotReuseAnOldCallAction() {
        val epoch = CarCallEpoch(0)
        epoch.update(0)
        epoch.update(1)
        val popup = CarCallPopup("same-notification", Iap2CallState.RINGING, "10086", notificationTime = 10)
        val ticket = CarCallActionTicket(popup, epoch.current, 1000)
        epoch.update(1) // Duplicate phone-state broadcasts do not cancel a valid action.
        assertTrue(ticket.accepts(popup, epoch.current, 1100))
        epoch.update(0)
        epoch.update(1)
        assertFalse(ticket.accepts(popup, epoch.current, 1100))
    }

    @Test fun aCallBetweenRepeatTicksStillEndsTheOriginalScan() {
        val epoch = CarCallEpoch(0)
        epoch.update(0)
        val original = epoch.current
        val hold = CarMediaKeyHold()
        val events = mutableListOf<String>()
        hold.start(0xb3, "airplay", { epoch.current === original }, { events += "down" }, { events += "up" })
        epoch.update(1)
        epoch.update(0)
        assertFalse(hold.repeat())
        assertEquals(listOf("down", "up"), events)
        val next = epoch.current
        hold.start(0xb3, "airplay", { epoch.current === next }, { events += "new-down" }, { events += "new-up" })
        hold.release(0xb3, "airplay")
        assertEquals(listOf("down", "up", "new-down", "new-up"), events)
    }

    @Test fun observingAnIdlePhoneDoesNotInterruptTheFirstHold() {
        val epoch = CarCallEpoch(0)
        val initial = epoch.current
        epoch.update(0)
        assertSame(initial, epoch.current)
    }
}
