package io.github.hypercar.bluetooth

import org.junit.Assert.*
import org.junit.Test

class LinkDialBudgetTest {
    private val car = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"

    @Test fun stopsAfterTheBudgetOfOneLink() {
        val budget = LinkDialBudget(attemptsPerLink = 3, cooldownMillis = 30_000L)
        assertFalse(budget.isOpen)
        assertTrue(budget.open(car, now = 0L))
        assertTrue(budget.isOpen)
        assertEquals(listOf(car), budget.devices())
        // 同一回合里车机蓝牙反复闪断不重新计数。
        assertFalse(budget.open(car, now = 500L))
        assertTrue(budget.consume(now = 1_000L))
        assertTrue(budget.consume(now = 2_000L))
        assertFalse(budget.consume(now = 3_000L))
        assertFalse(budget.isOpen)
        assertTrue(budget.devices().isEmpty())
    }

    @Test fun exhaustedBudgetKeepsQuietUntilTheCooldownEnds() {
        val budget = LinkDialBudget(attemptsPerLink = 2, cooldownMillis = 30_000L)
        assertTrue(budget.open(car, now = 0L))
        assertEquals(1L, budget.epoch)
        assertTrue(budget.consume(now = 1_000L))
        assertFalse(budget.consume(now = 2_000L))
        assertFalse(budget.open(car, now = 20_000L))
        assertTrue(budget.open(car, now = 32_000L))
        assertEquals(2L, budget.epoch)
    }

    @Test fun closingAfterASessionDoesNotBlockTheNextLink() {
        val budget = LinkDialBudget(attemptsPerLink = 3, cooldownMillis = 30_000L)
        assertTrue(budget.open(car, now = 0L))
        budget.close(now = 1_000L, quiet = false)
        assertFalse(budget.isOpen)
        assertTrue(budget.open(car, now = 1_500L))
        assertEquals(2L, budget.epoch)
    }

    @Test fun aSecondDeviceSharesTheOpenEpoch() {
        val budget = LinkDialBudget(attemptsPerLink = 3, cooldownMillis = 30_000L)
        assertTrue(budget.open(car, now = 0L))
        assertTrue(budget.open(other, now = 100L))
        assertEquals(listOf(car, other), budget.devices())
        assertEquals(1L, budget.epoch)
    }

    @Test fun addressCaseDoesNotOpenTheSameDeviceTwice() {
        val budget = LinkDialBudget(attemptsPerLink = 3, cooldownMillis = 30_000L)
        assertTrue(budget.open(car, now = 0L))
        assertFalse(budget.open(car.lowercase(), now = 100L))
    }

    @Test fun consumingWithoutAnOpenEpochChangesNothing() {
        val budget = LinkDialBudget(attemptsPerLink = 3, cooldownMillis = 30_000L)
        assertFalse(budget.consume(now = 0L))
        assertFalse(budget.isOpen)
    }
}
