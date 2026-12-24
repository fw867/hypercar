package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2DialTrackerTest {
    private var now = 100L
    private val tracker = Iap2DialTracker({ now }, { now + 100_000L })
    private val logs = mutableListOf<String>()
    private val timers = mutableListOf<() -> Unit>()
    private val placed = mutableListOf<String>()
    private var live = true
    private var unchanged = true
    private val number = "+15550100012"
    private fun parse(raw: String) = Iap2CallCommand.parse(0x415a, Iap2Csm.u8(0, 0) + Iap2Csm.param(1, raw.encodeToByteArray() + byteArrayOf(0)))
    private fun submit(
        received: Long = now, permissions: Pair<Boolean, Boolean> = true to true, busy: Boolean = false,
        emergency: (String) -> Boolean? = { false }, place: (String) -> Unit = { placed.add(it) },
        number: String = this.number,
    ) = tracker.submit(number, received, { live }, { unchanged }, { permissions }, { busy }, emergency,
        place, { delay, task -> assertEquals(5000L, delay); timers.add(task) }, logs::add)

    @Test fun onlyVisualFormattingIsRemoved() {
        for (raw in listOf("+1 (555) 010-0012", "+1\u00a0555\u2011010 0012", "+1\uFF08555\uFF090100012")) {
            assertEquals(Iap2CallCommand.Dial(number), parse(raw))
        }
        for (raw in listOf("555;12", "*21#", "555,12", "555 ext 12", "tel:555", "55+5", "++55",
            "(123", "12()3", "12)3", " - ", "+", "0".repeat(33), "55\u00005")) assertNull(parse(raw))
        assertFalse(parse(number).toString().contains(number))
    }

    @Test fun freshDialAfterConfirmedHangupDoesNotWaitForTheOldTimer() {
        submit()
        now += 100
        tracker.callAdded("a", now + 100_000)
        tracker.observe(listOf(Iap2CallReport(Iap2CallState.CONNECTING, id = "a", number = number, direction = 2)))
        tracker.observe(null) // service rebind is not a hangup
        val other = "5558888"
        submit(number = other)
        assertEquals(listOf(number), placed)
        tracker.observe(emptyList())
        val ended = now
        now += 20
        submit(received = ended, number = other)
        submit(number = other)
        timers.first()()
        submit(number = other)
        assertEquals(listOf(number, other), placed)
    }

    @Test fun ambiguousOrUnrelatedCallsCannotUnlockAnotherDial() {
        submit()
        now += 100
        tracker.callAdded("incoming", now + 100_000)
        tracker.observe(listOf(Iap2CallReport(Iap2CallState.ACTIVE, id = "incoming", number = number, direction = 1)))
        tracker.observe(emptyList())
        now += 100
        submit(number = "5558888")
        assertEquals(listOf(number), placed)
    }

    @Test fun duplicateAndTimeoutNeverRedialOrConfirmUnrelatedCalls() {
        submit()
        now += 4999
        submit()
        tracker.callAdded("new", now + 100_000L)
        val report = Iap2CallReport(Iap2CallState.ACTIVE, id = "new", number = number, direction = 2)
        tracker.observe(listOf(report.copy(direction = 1)))
        tracker.observe(listOf(report.copy(number = "555")))
        tracker.observe(listOf(report.copy(number = null)))
        assertEquals(listOf(number), placed)
        assertTrue(logs.last().contains("duplicate"))
        now++
        timers.single()()
        assertTrue(logs.last().contains("unconfirmed"))
        assertEquals(1, placed.size)
    }

    @Test fun oldTimerCannotClearNewAttemptAndOnlyOutgoingMatches() {
        submit()
        live = false
        tracker.observe(listOf(Iap2CallReport(Iap2CallState.ACTIVE, number = number, direction = 2)))
        assertFalse(logs.any { "outgoing_observed" in it })
        now += 5000
        live = true
        submit()
        timers.first()()
        now++
        tracker.callAdded("new", now + 100_000L)
        tracker.observe(listOf(Iap2CallReport(Iap2CallState.CONNECTING, id = "new", number = "+1 (555) 010-0012", direction = 2)))
        timers.last()()
        assertEquals(1, logs.count { "outgoing_observed" in it })
        assertFalse(logs.any { "unconfirmed" in it || "555" in it })
    }

    @Test fun sameNumberOldAndReboundCallCannotConfirmNewDial() {
        val report = Iap2CallReport(Iap2CallState.ACTIVE, id = "old", number = number, direction = 2)
        submit()
        now++
        val oldCreation = now + 100_000L
        tracker.callAdded("old", oldCreation)
        now += 5000
        submit()
        val secondStart = now + 100_000L
        now++
        tracker.callAdded("rebound", oldCreation)
        tracker.callAdded("unknown", 0L)
        tracker.callAdded("ambiguous", secondStart)
        tracker.callAdded("future", secondStart + 100L)
        for (id in listOf("old", "rebound", "unknown", "ambiguous", "future")) {
            tracker.observe(listOf(report.copy(id = id)))
        }
        assertFalse(logs.any { "outgoing_observed" in it })
        tracker.callAdded("fresh", secondStart + 1)
        tracker.observe(listOf(report.copy(id = "fresh")))
        assertTrue(logs.last().contains("outgoing_observed"))
    }

    @Test fun busyOrDisconnectedDuringLastCheckCannotPlaceCall() {
        for (incoming in listOf(true, false)) {
            var queries = 0
            tracker.submit(number, now, { live }, { true }, { true to true }, {
                if (++queries == 2 && !incoming) live = false
                incoming && queries == 2
            }, { false }, { placed.add(it) }, { _, _ -> fail() }, logs::add)
            assertEquals(2, queries)
        }
        assertTrue(placed.isEmpty())
        assertEquals(listOf("result=busy_before_submit", "result=stale_session"), logs)
    }

    @Test fun rapidClicksAndRetiredQueueCleanupCannotDuplicateOrBlockNewSession() {
        val queue = Iap2DialQueue()
        val tasks = ArrayDeque<Runnable>()
        var oldLive = true
        fun click(current: () -> Boolean) = queue.enqueue(current, tasks::add, logs::add) { submit() }
        repeat(5) { click { oldLive } }
        assertEquals(1, tasks.size)
        oldLive = false
        click { true }
        tasks.removeFirst().run()
        click { true }
        assertEquals(1, tasks.size)
        assertTrue(placed.isEmpty())
        tasks.removeFirst().run()
        click { true }
        tasks.removeFirst().run()
        assertEquals(listOf(number), placed)
    }

    @Test fun rejectedQueueAndExpiredLinkDoNotLeaveTheQueueLocked() {
        val queue = Iap2DialQueue()
        queue.enqueue({ true }, { false }, logs::add) { fail() }
        queue.enqueue({ false }, { fail(); false }, logs::add) { fail() }
        queue.enqueue({ true }, { it.run(); true }, logs::add) { submit() }
        assertEquals(listOf(number), placed)
    }

    @Test fun permissionEmergencyAndBusyChecksFailClosed() {
        submit(permissions = false to true)
        submit(permissions = true to false)
        submit(busy = true)
        submit(emergency = { null })
        submit(emergency = { true })
        assertTrue(placed.isEmpty())
        assertEquals(5, logs.size)
        assertEquals(Iap2CallCommand.Dial("112"), parse("1-1 2"))
    }

    @Test fun recheckAfterTelecomQueriesDropsChangedSessionCallAndExpiredCommands() {
        submit(emergency = { live = false; false })
        live = true
        submit(emergency = { unchanged = false; false })
        unchanged = true
        submit(emergency = { now += 1000; false })
        assertTrue(placed.isEmpty())
        assertEquals(listOf("result=stale_session", "result=call_changed", "result=expired"), logs)
    }

    @Test fun ambiguousSubmissionErrorSuppressesRetryAndRedactsMessage() {
        submit(place = { throw SecurityException(it) })
        submit()
        assertTrue(placed.isEmpty())
        assertTrue(logs.first().contains("SecurityException"))
        assertFalse(logs.any { number in it })
        assertTrue(logs.last().contains("duplicate"))
    }
}
