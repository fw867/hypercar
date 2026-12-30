package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class LinkBindingStateTest {
    @Test fun guidanceNeverReplacesAnInFlightOrRegisteredBinding() {
        val state = LinkBindingState()
        state.invalidate(state.begin()!!)
        assertFalse(state.offerGuidance { error("first failure is too early") })
        assertNull(state.beginForGuidance())
        val pending = requireNotNull(state.begin())
        assertFalse(state.offerGuidance { error("successful registration cancels the turn") })
        assertNull(state.beginForGuidance())
        assertTrue(state.accepts(pending))
        state.registered(pending)
        state.invalidate(pending)
        repeat(2) { state.invalidate(state.begin()!!) }
        assertNull(state.beginForGuidance())
    }

    @Test fun turnDuringLastBindGetsOneAttemptOnFailureAndOnlyChecksTheLatestRoute() {
        val state = LinkBindingState()
        repeat(7) { state.invalidate(state.begin()!!) }
        val last = state.begin()!!
        assertFalse(state.offerGuidance { error("superseded route") })
        var claims = 0
        assertFalse(state.offerGuidance { claims++; true })
        assertNull(state.beginForGuidance())
        assertEquals(0, claims)
        state.invalidate(last)
        val extra = requireNotNull(state.beginForGuidance())
        assertEquals(1, claims)
        state.invalidate(extra)
        assertFalse(state.offerGuidance { error("already spent") })
        assertNull(state.beginForGuidance())
        assertNull(state.begin())
    }

    @Test fun realGuidanceHasOneExtraBindWithoutRefillingOrRevivingAnOldReader() {
        val state = LinkBindingState()
        assertNull(state.beginForGuidance())
        repeat(8) { state.invalidate(state.begin()!!) }
        assertTrue(state.offerGuidance { true })
        val extra = requireNotNull(state.beginForGuidance())
        assertTrue(state.accepts(extra))
        state.invalidate(extra)
        state.registered(extra)
        assertNull(state.beginForGuidance())
        assertNull(state.begin())
        state.close()
        assertNull(state.beginForGuidance())
    }

    @Test fun guidanceDuringBackoffKeepsTheRemainingStartupBudget() {
        val state = LinkBindingState()
        repeat(6) { state.invalidate(state.begin()!!) }
        assertTrue(state.offerGuidance { true })
        val extra = requireNotNull(state.beginForGuidance())
        state.invalidate(extra)
        repeat(2) { state.invalidate(state.begin()!!) }
        assertNull(state.begin())
        assertNull(state.beginForGuidance())
    }

    @Test fun failedStartupCanRetryButCannotLoopForever() {
        val state = LinkBindingState()
        repeat(8) { index ->
            val token = state.begin()!!
            assertEquals((2000L * (index + 1)).coerceAtMost(15_000), state.retryDelayMillis)
            state.invalidate(token)
            assertFalse(state.accepts(token))
        }
        assertNull(state.begin())
    }
    @Test fun oldServiceCannotRegisterOrPublishIntoTheNewConnection() {
        val state = LinkBindingState()
        val old = state.begin()!!
        state.invalidate(old)
        val current = state.begin()!!
        state.registered(old)
        assertEquals(2, state.attempts)
        assertFalse(state.accepts(old))
        assertTrue(state.accepts(current))
        state.registered(current)
        assertEquals(0, state.attempts)
    }
    @Test fun mapProcessRestartHasAFreshBudgetAndStopRejectsLateCallbacks() {
        val state = LinkBindingState()
        val token = state.begin()!!
        state.registered(token)
        state.invalidate(token)
        val reconnect = state.begin()!!
        assertEquals(1, state.attempts)
        state.close()
        assertFalse(state.accepts(token))
        assertFalse(state.accepts(reconnect))
        state.registered(reconnect)
        assertEquals(1, state.attempts)
        assertNull(state.begin())
    }
    @Test fun mapOpenedAfterStartupRetriesExpireCanStillBind() {
        val state = LinkBindingState()
        repeat(8) { state.invalidate(state.begin()!!) }
        assertNull(state.begin())
        state.mapStarted()
        assertNotNull(state.begin())
        state.close()
        state.mapStarted()
        assertNull(state.begin())
    }
}
