package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2DtmfPlayerTest {
    @Test fun oldOrIncompleteFramesCannotMoveToTheReplacementCall() {
        val oldCall = Iap2DtmfCallScope(changedAtMillis = 100)
        val replacement = Iap2DtmfCallScope(changedAtMillis = 300)
        assertTrue(oldCall.accepts(startedAtMillis = 200, nowMillis = 250))
        assertFalse(replacement.accepts(startedAtMillis = 200, nowMillis = 350))
        assertFalse(replacement.accepts(startedAtMillis = 300, nowMillis = 350))
        assertTrue(replacement.accepts(startedAtMillis = 301, nowMillis = 350))
    }

    @Test fun ingressDeadlineCoversBothWorkerAndPlaybackQueueDelay() {
        val call = Iap2DtmfCallScope(changedAtMillis = 100)
        assertTrue(call.accepts(startedAtMillis = 200, nowMillis = 1_199))
        assertFalse(call.accepts(startedAtMillis = 200, nowMillis = 1_200))
        assertFalse(call.accepts(startedAtMillis = 200, nowMillis = 199))
    }

    @Test fun rapidDigitsEachPlayForABoundedPulseWithAGap() {
        val fixture = Fixture()
        fixture.player.submit("call", '1') { true }
        fixture.player.submit("call", '#') { true }
        assertEquals(listOf("play call 1"), fixture.events)

        fixture.advance(149)
        assertEquals(listOf("play call 1"), fixture.events)
        fixture.advance(1)
        assertEquals(listOf("play call 1", "stop call"), fixture.events)
        fixture.advance(69)
        assertEquals(2, fixture.events.size)
        fixture.advance(1)
        fixture.advance(150)
        assertEquals(listOf("play call 1", "stop call", "play call #", "stop call"), fixture.events)
    }

    @Test fun revokingTheSourceDropsWaitingDigitsAndStopsTheCurrentTone() {
        val fixture = Fixture()
        var valid = true
        fixture.player.submit("old", '1') { valid }
        fixture.player.submit("old", '2') { valid }
        valid = false
        fixture.player.discardInvalid()
        fixture.player.submit("new", '3') { true }
        fixture.advance(500)
        assertEquals(listOf("play old 1", "stop old", "play new 3", "stop new"), fixture.events)
    }

    @Test fun delayedPlaybackRevalidatesPendingDigitsAndClearsTheBoundCall() {
        val fixture = Fixture()
        var valid = true
        fixture.player.submit("old", '1') { true }
        fixture.player.submit("old", '2') { valid }
        valid = false
        fixture.player.submit("new", '3') { true }
        fixture.advance(220)
        fixture.player.submit("new", '4') { true }
        fixture.player.clear()
        fixture.advance(500)
        assertEquals(listOf("play old 1", "stop old", "play new 3", "stop new"), fixture.events)
    }

    @Test fun schedulingFailureCannotLeaveTheToneRunning() {
        val fixture = Fixture()
        fixture.canSchedule = false
        fixture.player.submit("call", '*') { true }
        assertEquals(listOf("play call *", "stop call"), fixture.events)
    }

    @Test fun backlogIsBounded() {
        val fixture = Fixture()
        repeat(5) { assertTrue(fixture.player.submit("call", '1') { true }) }
        assertFalse(fixture.player.submit("call", '2') { true })
        fixture.advance(1_100)
        assertEquals(5, fixture.events.count { it == "play call 1" })
        assertEquals(5, fixture.events.count { it == "stop call" })
    }

    private class Fixture {
        val events = mutableListOf<String>()
        var canSchedule = true
        private var now = 0L
        private val pending = linkedMapOf<Runnable, Long>()
        val player = Iap2DtmfPlayer<String>(
            schedule = { task, delay -> canSchedule.also { if (it) pending[task] = now + delay } },
            cancel = { pending.remove(it) },
            play = { call, digit -> events.add("play $call $digit") },
            stop = { call -> events.add("stop $call") },
        )

        fun advance(duration: Long) {
            val end = now + duration
            while (true) {
                val task = pending.entries.minByOrNull { it.value }?.takeIf { it.value <= end } ?: break
                now = task.value
                pending.remove(task.key)
                task.key.run()
            }
            now = end
        }
    }
}
