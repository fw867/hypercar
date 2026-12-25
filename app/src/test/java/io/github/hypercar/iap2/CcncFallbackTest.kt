package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class CcncFallbackTest {
    @Test fun inboundAndMissingServiceWinAtDeadlineAndOnlyOneDialCanStart() {
        val budget = CcncFallback()
        val round = CcncFallback.Round(1, RfcommCarSelection(1, "car"), 2, 0, 0)
        assertEquals(8000L, budget.remaining(round, 100))
        assertFalse(budget.claim(round, 8099, true) { true })
        assertFalse(budget.claim(round, 8100, true) { false })
        assertFalse(budget.claim(round, 8100, false) { true })
        assertTrue(budget.claim(round, 8100, true) { true })
        assertFalse(budget.claim(round, 18100, true) { true })
        val next = round.copy(linkRevision = 1)
        assertEquals(8000L, budget.remaining(next, 18100))
        assertFalse(budget.claim(round, 26100, true) { true })
        assertTrue(budget.claim(next, 26100, true) { true })
    }
}
