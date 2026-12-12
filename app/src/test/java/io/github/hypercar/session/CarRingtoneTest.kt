package io.github.hypercar.session

import android.telephony.TelephonyManager.*
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarRingtoneTest {
    private val gate = CarRingtone()
    private val call = Iap2CallReport(Iap2CallState.RINGING, "a")

    @Test fun reconnectKeepsOnlyTheSilencedCallQuiet() {
        assertEquals(0L, gate.update(CALL_STATE_RINGING, listOf(call), setOf("a")))
        assertTrue(gate.update(CALL_STATE_RINGING, listOf(call.copy(id = "b")), setOf("a")) > 0)
    }

    @Test fun aggregateAndDetailedEventsRingOnlyOnceAndSilenceSticks() {
        val first = gate.update(CALL_STATE_RINGING, null, emptySet())
        assertTrue(first > 0)
        assertEquals(first, gate.update(CALL_STATE_RINGING, listOf(call), emptySet()))
        assertEquals(0L, gate.update(CALL_STATE_RINGING, listOf(call), setOf("a")))
        assertEquals(0L, gate.update(CALL_STATE_RINGING, listOf(call), setOf("a")))
        assertEquals(0L, gate.update(CALL_STATE_IDLE, null, setOf("a")))
        assertTrue(gate.update(CALL_STATE_RINGING, null, setOf("a")) > first)
    }

    @Test fun waitForTelecomThenAnswerOrRemoveStopsEvenBeforeBroadcast() {
        assertEquals(0L, gate.update(CALL_STATE_RINGING, emptyList(), emptySet()))
        assertTrue(gate.update(CALL_STATE_RINGING, listOf(call), emptySet()) > 0)
        assertEquals(-1L, gate.update(CALL_STATE_RINGING, listOf(call.copy(state = Iap2CallState.ACTIVE)), emptySet()))
        assertEquals(0L, gate.update(CALL_STATE_RINGING, null, emptySet()))
        gate.update(CALL_STATE_IDLE, null, emptySet())
        assertTrue(gate.update(CALL_STATE_RINGING, listOf(call), emptySet()) > 0)
        assertEquals(0L, gate.update(CALL_STATE_RINGING, emptyList(), emptySet()))
        assertEquals(0L, gate.update(CALL_STATE_RINGING, null, emptySet()))
    }

    @Test fun callWaitingNeverPreemptsAnActiveCall() {
        assertEquals(-1L, gate.update(CALL_STATE_OFFHOOK, null, emptySet()))
        assertEquals(0L, gate.update(CALL_STATE_RINGING, null, emptySet()))
        assertEquals(-1L, gate.update(CALL_STATE_RINGING, listOf(call, call.copy(id = "b", state = Iap2CallState.ACTIVE)), emptySet()))
    }
}
