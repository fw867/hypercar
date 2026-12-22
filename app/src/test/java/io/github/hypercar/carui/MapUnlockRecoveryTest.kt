package io.github.hypercar.carui

import io.github.hypercar.carui.MapUnlockRecovery.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapUnlockRecoveryTest {
    @Test fun aReplacementCardOrPageRequestStartsItsOwnRecovery() {
        val recovery = MapUnlockRecovery()
        val old = MapRecoveryTarget(Any(), Any())
        val newCard = old.copy(card = Any())
        val newRequest = newCard.copy(pageRequest = Any())
        recovery.next(1_000, true, true, true, false, target = old)
        assertEquals(Action.REATTACH, recovery.next(4_000, true, true, true, false, target = old))
        recovery.finished(Action.REATTACH, 4_100)
        assertNull(recovery.next(8_000, true, true, true, false, target = newCard))
        assertEquals(Action.REATTACH, recovery.next(11_000, true, true, true, false, target = newCard))
        recovery.finished(Action.REATTACH, 11_100)
        assertNull(recovery.next(15_000, true, true, true, false, target = newRequest))
        assertEquals(Action.REATTACH, recovery.next(18_000, true, true, true, false, target = newRequest))
    }

    @Test fun delayedPowerAndFrameAtTheDeadlineBothDeferDetach() {
        val recovery = MapUnlockRecovery()
        recovery.observePower(0, off = true, on = false)
        recovery.next(0, true, true, true, false)
        recovery.observePower(3_000, off = false, on = true)
        assertNull(recovery.next(3_000, true, true, true, false))
        recovery.observePower(4_500, off = false, on = true)
        assertNull(recovery.next(6_000, true, true, true, false, frameAt = 6_000))
        assertNull(recovery.next(8_999, true, true, true, false, frameAt = 6_000))
        assertEquals(Action.REATTACH, recovery.next(9_000, true, true, true, false, frameAt = 6_000))
    }

    @Test fun ongoingFramesWithoutWindowProofNeverDetachOrStartTheTaskAgain() {
        val recovery = MapUnlockRecovery()
        recovery.next(0, true, true, true, false)
        assertNull(recovery.next(3_000, true, true, true, false, frameAt = 3_001))
        assertNull(recovery.next(5_999, true, true, true, false, frameAt = 5_999))
        assertEquals(Action.OFFER_RETRY, recovery.next(6_000, true, true, true, false, frameAt = 6_000))
        recovery.finished(Action.OFFER_RETRY, 6_000)
        assertNull(recovery.next(12_000, true, true, true, false, frameAt = 12_000))
    }

    @Test fun missingFramesTriggerOneSurfaceReattachAndOneTaskResume() {
        val recovery = MapUnlockRecovery()
        assertNull(recovery.next(1_000, unlocked = true, paused = true, visible = true, ready = false))
        assertNull(recovery.next(3_999, true, true, true, false))
        assertEquals(Action.REATTACH, recovery.next(4_000, true, true, true, false))
        recovery.finished(Action.REATTACH, 4_100)
        assertEquals(Action.RESUME_TASK, recovery.next(7_100, true, true, true, false))
        recovery.finished(Action.RESUME_TASK, 7_500)
        assertEquals(Action.OFFER_RETRY, recovery.next(10_500, true, true, true, false))
        recovery.finished(Action.OFFER_RETRY, 10_500)
        assertNull(recovery.next(30_000, true, true, true, false))
    }

    @Test fun aHealthySourceAndHiddenCardDoNotLaunchRecovery() {
        val recovery = MapUnlockRecovery()
        recovery.next(1_000, true, true, true, false)
        assertNull(recovery.next(4_000, true, true, true, true))
        assertNull(recovery.next(8_000, true, true, false, false))
        assertNull(recovery.next(9_000, true, false, true, false))
    }

    @Test fun relockAndExplicitRetryDoNotInheritAnExhaustedBudget() {
        val recovery = MapUnlockRecovery()
        recovery.next(1_000, true, true, true, false)
        recovery.finished(Action.REATTACH, 4_000)
        assertNull(recovery.next(7_000, false, true, true, false))
        assertNull(recovery.next(8_000, true, true, true, false))
        assertEquals(Action.REATTACH, recovery.next(11_000, true, true, true, false))
        recovery.finished(Action.REATTACH, 11_000)
        recovery.retryNow(11_100)
        assertEquals(Action.REATTACH, recovery.next(11_100, true, true, true, false))
    }

    @Test fun aCompleteScreenCycleBetweenSamplesRestartsTheGracePeriod() {
        val recovery = MapUnlockRecovery()
        recovery.next(1_000, true, true, true, false, screenCycle = 1)
        assertEquals(Action.REATTACH, recovery.next(4_000, true, true, true, false, screenCycle = 1))
        recovery.finished(Action.REATTACH, 4_100)

        assertNull(recovery.next(9_000, true, true, true, false, screenCycle = 4))
        assertEquals(Action.REATTACH, recovery.next(12_000, true, true, true, false, screenCycle = 4))
    }
}
