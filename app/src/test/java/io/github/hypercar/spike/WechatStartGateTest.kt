package io.github.hypercar.spike

import org.junit.Test
import org.junit.Assert.*
import io.github.hypercar.spike.WechatStartGate.Action.*

class WechatStartGateTest {
    @Test fun ringIsNotConversation() {
        val gate = WechatStartGate()
        assertEquals(WAIT, gate.check(0, null, true))
        assertEquals(WAIT, gate.check(7000, 12, true))
        assertEquals(WAIT, gate.check(7649, 12, true))
        assertEquals(OPEN, gate.check(7650, 12, true))
    }
    @Test fun requireStablePlayback() {
        val gate = WechatStartGate()
        gate.check(0, 7, true)
        assertEquals(WAIT, gate.check(700, 7, false))
        assertEquals(WAIT, gate.check(900, 7, true))
        assertEquals(OPEN, gate.check(1100, 7, true))
    }
    @Test fun lostOrChangedRecorderStopsStartup() {
        for (other in listOf(null, 13)) {
            val gate = WechatStartGate()
            gate.check(0, 12, true)
            assertEquals(STOP, gate.check(900, other, true))
        }
    }

    @Test fun invalidOrStalledVoiceDoesNotTriggerAConnection() {
        val gate = WechatStartGate()
        assertEquals(WAIT, gate.check(0, 0, true))
        assertEquals(WAIT, gate.check(5, 21, false))
        assertEquals(STOP, gate.check(30006, 21, true))
    }

    @Test fun onlyTheLatestRecordingCanFollowAWorkerDuringRetryOrTransfer() {
        val recordings = WechatRecordingGate()
        val first = recordings.observe(1)!!
        assertNull(recordings.observe(1))
        assertNull(recordings.observe(2))
        assertFalse(recordings.owns(first))
        assertNull(recordings.observe(3))
        val next = recordings.released(first)!!
        assertEquals(3, next.session)
        assertNull(recordings.released(first))
        assertTrue(recordings.owns(next))
        assertNull(recordings.released(next))
        assertNull(recordings.observe(3)) // no new offer for a repeated callback
    }

    @Test fun recycledSessionWithAnotherPortRetiresThePreviousRecorderEvenWithoutAStop() {
        val recordings = WechatRecordingGate()
        val old = recordings.observe(42, 8)!!
        assertFalse(recordings.matches(old, 42, 9))
        recordings.observe(42, 9)
        assertFalse(recordings.owns(old))
        val next = recordings.released(old)!!
        recordings.observe(42, 9, stopped = true) // stale callback, same live port
        assertTrue(recordings.matches(next, 42, 9))
        recordings.observe(43, 10)
        recordings.close()
        assertNull(recordings.released(next))
        assertNull(recordings.observe(44, 11))
    }

    @Test fun stopFollowedByReusedSessionWithoutPortStillChangesLifetime() {
        val recordings = WechatRecordingGate()
        val old = recordings.observe(42)!!
        assertNull(recordings.observe(42, stopped = true))
        assertFalse(recordings.owns(old))
        val next = recordings.released(old)!!
        assertTrue(recordings.matches(next, 42, null))
    }

    @Test fun recycledSessionIdAndRetiredPendingRecorderCannotResumeOldWork() {
        val recordings = WechatRecordingGate()
        val before = recordings.observe(42)!!
        recordings.observe(null)
        recordings.observe(42)
        val after = recordings.released(before)!!
        assertNotSame(before, after)
        assertFalse(recordings.owns(before))
        recordings.observe(43)
        recordings.observe(null)
        assertNull(recordings.released(after))
        assertFalse(recordings.owns(after))
    }
}
