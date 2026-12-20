package io.github.hypercar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapLockRecoveryTest {
    private val map = MapLockRecovery.Window.MAP
    private val keyguard = MapLockRecovery.Window.KEYGUARD

    @Test fun delayedPowerRecoveryNeedsFreshWindowAndFrameAfterTheLastOff() {
        val recovery = MapLockRecovery()
        assertTrue(recovery.observe(360, true, false, 350, null, checkFrameStall = false))
        assertTrue(recovery.observe(600, true, false, 550, MapLockRecovery.Sample(500, map)))
        assertTrue(recovery.observe(700, true, true, 650, MapLockRecovery.Sample(500, map)))
        assertTrue(recovery.observe(800, true, true, 550, MapLockRecovery.Sample(750, map)))
        assertTrue(recovery.observe(850, true, true, 820, MapLockRecovery.Sample(750, MapLockRecovery.Window.OTHER)))
        assertFalse(recovery.observe(900, true, true, 880, MapLockRecovery.Sample(840, map)))
        assertTrue(recovery.observe(4_000, true, true, 3_900, MapLockRecovery.Sample(840, map)))
        assertFalse(recovery.observe(4_100, true, true, 4_050, MapLockRecovery.Sample(4_000, map)))
        recovery.restored()
        assertFalse(recovery.waitingForPower)
    }

    @Test fun powerRecoverySurvivesCardReattachmentButCannotReuseItsPreviousEvidence() {
        val recovery = MapLockRecovery()
        assertTrue(recovery.observe(360, true, false, 350, null))
        recovery.invalidateEvidence(sameDisplayAndCycle = true)
        assertTrue(recovery.observe(900, true, true, 880, MapLockRecovery.Sample(840, map)))
        assertFalse(recovery.observe(1_300, true, true, 1_250, MapLockRecovery.Sample(1_100, map)))
        recovery.invalidateEvidence()
        assertTrue(recovery.observe(1_500, true, true, 1_490, null))
        assertTrue(recovery.observe(1_800, true, true, 1_750, MapLockRecovery.Sample(1_600, map)))
    }

    @Test fun keyguardDuringOutageCannotBeClearedByPowerOrNewFrames() {
        val recovery = MapLockRecovery()
        assertTrue(recovery.observe(360, true, false, null, null))
        assertTrue(recovery.observe(900, true, false, null, MapLockRecovery.Sample(800, keyguard)))
        assertFalse(recovery.waitingForPower)
        assertTrue(recovery.observe(1_500, true, true, 1_400, MapLockRecovery.Sample(1_300, map)))
    }

    @Test fun keyguardBlocksEvenWhileTheSurfaceContinuesToProduceFrames() {
        val recovery = MapLockRecovery()
        assertFalse(recovery.observe(1_000, locked = true, displayOn = true, frameAt = 990, null))
        assertTrue(recovery.observe(1_500, true, true, 1_499, MapLockRecovery.Sample(1_250, keyguard)))
        assertTrue(recovery.observe(2_000, true, true, 1_999, MapLockRecovery.Sample(1_900, map)))
    }

    @Test fun unlockRequiresTheCurrentMapWindowAndAFrameAfterUnlock() {
        val recovery = MapLockRecovery()
        assertTrue(recovery.observe(1_000, true, false, 990, null))
        assertTrue(recovery.observe(2_000, false, true, 1_999, MapLockRecovery.Sample(1_990, map)))
        assertTrue(recovery.observe(2_400, false, true, 2_399, MapLockRecovery.Sample(1_990, map)))
        assertTrue(recovery.observe(2_700, false, true, 2_399, MapLockRecovery.Sample(2_500, keyguard)))
        assertTrue(recovery.observe(2_800, false, true, 1_999, MapLockRecovery.Sample(2_500, map)))
        assertTrue(recovery.observe(2_900, false, false, 2_885, MapLockRecovery.Sample(2_500, map)))
        assertFalse(recovery.observe(3_000, false, true, 2_985, MapLockRecovery.Sample(2_500, map)))
    }

    @Test fun screenOffWithoutKeyguardAndAWorkingLockedDisplayDoNotDegrade() {
        val recovery = MapLockRecovery()
        assertFalse(recovery.observe(1_000, false, false, null, null))
        assertFalse(recovery.observe(2_000, true, true, 1_995, MapLockRecovery.Sample(1_990, keyguard)))
        assertFalse(recovery.observe(5_000, true, true, 4_995, MapLockRecovery.Sample(3_000, map)))
    }

    @Test fun onlyAFreshStreamThatStallsWhileLockedTriggersTheStallFallback() {
        val recovery = MapLockRecovery()
        assertFalse(recovery.observe(4_000, true, true, 3_900, null))
        assertFalse(recovery.observe(5_500, true, true, 3_900, null))
        assertTrue(recovery.observe(6_100, true, true, 3_900, null))
        val idle = MapLockRecovery()
        assertFalse(idle.observe(4_000, true, true, 100, null))
        assertFalse(idle.observe(6_100, true, true, 100, null))
    }

    @Test fun visibleStationaryMapSurvivesProbeIntervalsButStillHonorsKeyguardAndOff() {
        val recovery = MapLockRecovery()
        val visible = MapLockRecovery.Sample(1_100, map)
        assertFalse(recovery.observe(1_000, true, true, 990, null))
        assertFalse(recovery.observe(3_500, true, true, 990, visible))
        assertFalse(recovery.observe(7_000, true, true, 990, visible))
        assertFalse(recovery.observe(10_000, true, true, 990, MapLockRecovery.Sample(7_100, map)))
        assertTrue(recovery.observe(10_200, true, true, 990, MapLockRecovery.Sample(10_100, keyguard)))
        val off = MapLockRecovery()
        assertFalse(off.observe(1_000, true, true, 990, null))
        assertTrue(off.observe(3_500, true, false, 990, visible))
        val stale = MapLockRecovery()
        assertFalse(stale.observe(1_000, true, true, 990, null))
        assertTrue(stale.observe(8_000, true, true, 990, visible))
    }

    @Test fun theReplacementMapDisplayCannotReuseEvidenceFromTheOldDisplay() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        assertTrue(recovery.observe(1_000, false, true, 990, MapLockRecovery.Sample(990, map)))
        assertTrue(recovery.observe(1_500, false, true, 1_490, null))
        assertFalse(recovery.observe(2_000, false, true, 1_995, MapLockRecovery.Sample(1_600, map)))
    }

    @Test fun relockingInvalidatesThePreviousUnlockEvidence() {
        val recovery = MapLockRecovery()
        assertTrue(recovery.observe(1_000, true, false, 900, null))
        assertTrue(recovery.observe(2_000, false, true, 1_999, null))
        assertTrue(recovery.observe(2_500, true, true, 2_400, null))
        assertTrue(recovery.observe(3_000, false, true, 2_999, MapLockRecovery.Sample(2_800, map)))
        assertFalse(recovery.observe(3_500, false, true, 3_400, MapLockRecovery.Sample(3_200, map)))
    }

    @Test fun readinessCanExpireUntilTheTransitionActuallyCommits() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        assertTrue(recovery.observe(1_000, false, true, null, null))
        val sample = MapLockRecovery.Sample(1_200, map)
        assertFalse(recovery.observe(1_500, false, true, 1_490, sample))
        assertTrue(recovery.observe(4_600, false, true, 4_590, sample))
        assertFalse(recovery.observe(4_700, false, true, 4_690, MapLockRecovery.Sample(4_650, map)))
        recovery.restored()
        assertFalse(recovery.observe(4_750, false, true, null, null))
    }

    @Test fun cardToFullscreenOrANewScreenEventInvalidatesEarlierEvidence() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        assertTrue(recovery.observe(1_000, false, true, null, null))
        val oldOutput = MapLockRecovery.Sample(1_200, map)
        assertFalse(recovery.observe(1_500, false, true, 1_490, oldOutput))
        recovery.invalidateEvidence()
        assertTrue(recovery.observe(1_700, false, true, 1_690, oldOutput))
        assertTrue(recovery.observe(1_950, false, true, 1_690, MapLockRecovery.Sample(1_800, map)))
        assertFalse(recovery.observe(2_000, false, true, 1_990, MapLockRecovery.Sample(1_800, map)))
    }

    @Test fun anAlwaysUnlockedDisplayDoesNotDegradeOnFrameAgeAlone() {
        val recovery = MapLockRecovery()
        assertFalse(recovery.observe(1_000, true, true, 990, null, checkFrameStall = false))
        assertFalse(recovery.observe(3_500, true, true, 990, null, checkFrameStall = false))
        assertTrue(recovery.observe(3_600, true, true, 990, MapLockRecovery.Sample(3_550, keyguard), checkFrameStall = false))
    }
}
