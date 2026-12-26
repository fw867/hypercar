package io.github.hypercar.session

import io.github.hypercar.session.SessionNetworkTrace.Event
import org.junit.Assert.*
import org.junit.Test

class SessionNetworkTraceTest {
    @Test fun resumedLoggingSkipsPreviousTimersAndInFlightEvents() {
        val trace = SessionNetworkTrace(7, 127)
        trace.record(7, 127, Event.APP_BACKGROUND, 100, 4, epoch = 1)
        trace.record(7, 127, Event.ACCESS_BLOCKED, 110, 4, epoch = 1)
        val now = checkNotNull(trace.record(7, 127, Event.ATTACHED, 200, 4, epoch = 3))
        assertNull(now.sinceBackgroundMs)
        assertNull(now.blocked)
        assertNull(trace.record(7, 127, Event.ACCESS_BLOCKED, 250, 4, epoch = 1))
        assertNull(trace.record(7, 127, Event.TRANSPORT_END, 300, 4, epoch = 3)?.sinceBlockedMs)
    }

    @Test fun backgroundAndNetworkRestrictionAreIndependentOfScreenAndLoss() {
        val trace = SessionNetworkTrace(2, 127)
        fun record(event: Event, at: Long) = trace.record(2, 127, event, at, 5)
        assertNull(record(Event.ATTACHED, 100)?.blocked)
        assertEquals(false, record(Event.ACCESS_ALLOWED, 105)?.blocked)
        assertNull(record(Event.ACCESS_ALLOWED, 106))
        record(Event.APP_BACKGROUND, 200)
        assertNull(record(Event.APP_BACKGROUND, 300))
        assertEquals(true, record(Event.ACCESS_BLOCKED, 600)?.blocked)
        assertNull(record(Event.ACCESS_BLOCKED, 800))
        val end = checkNotNull(record(Event.TRANSPORT_END, 2_850))
        assertEquals(2650L, end.sinceBackgroundMs)
        assertEquals(2250L, end.sinceBlockedMs)
        assertTrue(end.blocked == true)
        assertNull(end.sinceOffMs)
        assertNull(end.sinceLossMs)
        val resume = checkNotNull(record(Event.APP_FOREGROUND, 3_000))
        assertEquals(2800L, resume.sinceBackgroundMs)
        assertEquals(150L, resume.sinceEndMs)
        val allowed = checkNotNull(record(Event.ACCESS_ALLOWED, 3_100))
        assertNull(allowed.sinceBackgroundMs)
        assertEquals(2500L, allowed.sinceBlockedMs)
        assertEquals(false, allowed.blocked)
        assertNull(record(Event.MONITOR_LOST, 3_200)?.sinceBlockedMs)
    }

    @Test fun earlyRestrictionIsTrackedButLateEventsCannotAffectReconnectedEngine() {
        val trace = SessionNetworkTrace(7, 127)
        trace.record(7, 127, Event.ACCESS_BLOCKED, 100)
        trace.record(7, 127, Event.APP_BACKGROUND, 150, 2)
        assertEquals(200L, trace.record(7, 127, Event.TRANSPORT_END, 300, 2)?.sinceBlockedMs)
        trace.record(7, 127, Event.ATTACHED, 400, 3)
        assertNull(trace.record(7, 127, Event.ACCESS_BLOCKED, 402, 2))
        assertNull(trace.record(6, 127, Event.APP_BACKGROUND, 403, 3))
        assertNull(trace.record(7, 128, Event.ACCESS_BLOCKED, 404, 3))
        val end = checkNotNull(trace.record(7, 127, Event.TRANSPORT_END, 500, 3))
        assertNull(end.blocked)
        assertNull(end.sinceBlockedMs)
        assertNull(end.sinceBackgroundMs)
        assertNull(end.sinceEndMs)
    }

    @Test fun controlEndAndLateLossReportElapsedTimeFromTheSameScreenOff() {
        val trace = SessionNetworkTrace(7, 163)
        trace.radio(100, -58, 5180)
        trace.record(7, 163, Event.SCREEN_OFF, 200)
        trace.radio(27_000, -71, 5180)
        val end = checkNotNull(trace.record(7, 163, Event.TRANSPORT_END, 27_558))
        assertEquals(27_358L, end.sinceOffMs)
        assertEquals(558L, end.radioAgeMs)
        assertEquals(-71, end.rssi)
        assertEquals(5180, end.frequency)
        assertNull(trace.record(7, 163, Event.TRANSPORT_END, 27_600))
        val loss = checkNotNull(trace.record(7, 163, Event.SPECIFIER_LOST, 27_987))
        assertEquals(429L, loss.sinceEndMs)
        assertEquals(27_787L, loss.sinceOffMs)
    }

    @Test fun repeatedScreenOffDoesNotRestartClockAndUnlockClearsIt() {
        val trace = SessionNetworkTrace(1, 9)
        trace.record(1, 9, Event.SCREEN_OFF, 1_000)
        trace.record(1, 9, Event.SCREEN_OFF, 1_100)
        assertEquals(200L, trace.record(1, 9, Event.SCREEN_ON, 1_200)?.sinceOffMs)
        assertNull(trace.record(1, 9, Event.MONITOR_LOST, 1_300)?.sinceOffMs)
        assertEquals(40L, trace.record(1, 9, Event.TRANSPORT_END, 1_340)?.sinceLossMs)
    }

    @Test fun staleAttemptWrongNetworkAndPreviousMonitorCannotSeedNextRound() {
        val old = SessionNetworkTrace(1, 9)
        val trace = SessionNetworkTrace(2, 9)
        old.radio(200, -40, 5805)
        assertNull(trace.record(1, 9, Event.SCREEN_OFF, 201))
        assertNull(trace.record(2, 7, Event.MONITOR_LOST, 202))
        val end = checkNotNull(trace.record(2, 9, Event.TRANSPORT_END, 203))
        assertNull(end.sinceOffMs)
        assertNull(end.sinceLossMs)
        assertNull(end.radioAgeMs)
        assertNull(end.frequency)
    }

    @Test fun unknownWifiFieldsAndLateSamplesDoNotInventASignalOrNegativeAge() {
        val trace = SessionNetworkTrace(1, 9)
        trace.radio(20, -127, -1)
        trace.radio(10, -32, 2462)
        val invalid = checkNotNull(trace.record(1, 9, Event.SCREEN_OFF, 25))
        assertNull(invalid.rssi)
        assertNull(invalid.frequency)
        trace.radio(32, -41, 2462)
        val before = checkNotNull(trace.record(1, 9, Event.MONITOR_LOST, 30))
        assertNull(before.radioAgeMs)
        assertNull(before.rssi)
    }

    @Test fun redactedCapabilitiesKeepLastGoodReadingWithItsRealAge() {
        val trace = SessionNetworkTrace(1, 9)
        trace.radio(2_000, -59, 5340)
        trace.radio(3_000, Int.MIN_VALUE, -1)
        val end = checkNotNull(trace.record(1, 9, Event.TRANSPORT_END, 4_000))
        assertEquals(-59, end.rssi)
        assertEquals(5340, end.frequency)
        assertEquals(2_000L, end.radioAgeMs)
    }

    @Test fun nextEngineReusesScreenStateButNotTerminalOrLossOfPreviousEngine() {
        val trace = SessionNetworkTrace(5, 8)
        trace.record(5, 8, Event.SCREEN_OFF, 100, 2)
        trace.record(5, 8, Event.TRANSPORT_END, 200, 2)
        trace.record(5, 8, Event.MONITOR_LOST, 250, 2)
        val end = checkNotNull(trace.record(5, 8, Event.TRANSPORT_END, 300, 3))
        assertEquals(200L, end.sinceOffMs)
        assertNull(end.sinceEndMs)
        assertNull(end.sinceLossMs)
        assertNull(trace.record(5, 8, Event.MONITOR_LOST, 310, 2))
        val loss = checkNotNull(trace.record(5, 8, Event.SPECIFIER_LOST, 340, 0))
        assertEquals(40L, loss.sinceEndMs)
        assertNull(loss.sinceLossMs)
    }
}
