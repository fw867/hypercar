package io.github.hypercar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapLockRecoveryTest {
    private val map = MapLockRecovery.Window.MAP
    private val keyguard = MapLockRecovery.Window.KEYGUARD

    private fun rebuiltCard(baidu: Boolean = true) = MapLockRecovery(initiallyBlocked = true).apply {
        assertTrue(observe(1_000, false, true, null, null))
        invalidateEvidence(sameDisplayAndCycle = true, cardAttachedAt = 1_600, baiduCard = baidu)
        assertTrue(observe(1_800, false, true, 1_700, null))
    }

    @Test fun oneBaiduFrameUsesTheWindowReplyTimeEvenWhenThePollRanFirst() {
        for (age in listOf(1_999L, 2_000L, 2_001L)) {
            val recovery = rebuiltCard()
            assertTrue(recovery.observe(3_700, false, true, 1_700, null))
            val reply = MapLockRecovery.Sample(2_000, map, 1_700 + age)
            assertTrue(recovery.unlockedReady(4_200, true, 1_700, reply) == (age <= 2_000))
            assertTrue(recovery.observe(4_200, false, true, 1_700, reply) == (age > 2_000))
        }
    }

    @Test fun anOnTimeWindowProofCanExpireOrBeRevokedBeforeTheBaiduCardIsRestored() {
        val recovery = rebuiltCard()
        val sample = MapLockRecovery.Sample(2_000, map, 3_700)
        assertFalse(recovery.unlockedReady(3_699, true, 1_700, sample))
        assertTrue(recovery.unlockedReady(3_700, true, 1_700, sample))
        assertFalse(recovery.unlockedReady(3_800, true, 1_700, null))
        assertFalse(recovery.unlockedReady(3_800, false, 1_700, sample))
        assertFalse(recovery.unlockedReady(3_800, true, 1_700, MapLockRecovery.Sample(3_800, keyguard)))
        assertFalse(recovery.unlockedReady(3_800, true, 1_700, MapLockRecovery.Sample(1_500, map, 3_700)))
        assertFalse(recovery.unlockedReady(3_800, true, 1_600, sample))
        assertFalse(recovery.unlockedReady(5_001, true, 1_700, sample))
        assertFalse(rebuiltCard(baidu = false).unlockedReady(3_700, true, 1_700, sample))
        recovery.invalidateEvidence(sameDisplayAndCycle = false, cardAttachedAt = 3_800, baiduCard = true)
        assertFalse(recovery.unlockedReady(3_900, true, 1_700, sample))
        assertTrue(recovery.observe(4_000, false, true, 3_950, MapLockRecovery.Sample(3_980, map)))
        assertTrue(recovery.observe(4_100, true, true, 4_050, MapLockRecovery.Sample(4_100, map)))
        assertFalse(recovery.unlockedReady(4_200, true, 4_050, MapLockRecovery.Sample(4_100, map)))
    }

    @Test fun theNextMapProbeKeepsAnOnTimeReplyButAnInterveningWindowCancelsIt() {
        val recovery = rebuiltCard()
        val onTime = MapLockRecovery.Sample(2_400, map, 3_700)
        val next = MapLockRecovery.Sample(3_701, map, 3_720)
        assertTrue(recovery.unlockedReady(4_200, true, 1_700, next.following(onTime)))
        assertFalse(recovery.unlockedReady(4_701, true, 1_700, next.following(onTime)))
        for (other in listOf(keyguard, MapLockRecovery.Window.OTHER)) {
            val interrupted = MapLockRecovery.Sample(3_701, other).following(onTime)
            assertFalse(recovery.unlockedReady(4_200, true, 1_700, next.following(interrupted)))
        }
        assertFalse(recovery.unlockedReady(4_200, true, 1_700, next))
    }

    @Test fun deferredBaiduCardStillRequiresAFreshFrameAndWindowAfterUnlock() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        recovery.invalidateEvidence(cardAttachedAt = 900, baiduCard = true)
        assertTrue(recovery.observe(1_000, false, true, 950, null))
        assertTrue(recovery.observe(3_200, false, true, 950, MapLockRecovery.Sample(1_500, map, 2_950)))
        assertTrue(recovery.observe(3_200, false, true, 1_100, MapLockRecovery.Sample(950, map, 3_100)))
        assertFalse(recovery.observe(3_200, false, true, 1_100, MapLockRecovery.Sample(1_500, map, 3_100)))
    }

    @Test fun staticCardCanDrawOnceBetweenLayoutRestoreAndTheNextPoll() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        assertTrue(recovery.observe(1_000, false, true, null, null))
        assertFalse(recovery.observe(1_500, false, true, 1_400, MapLockRecovery.Sample(1_300, map)))
        recovery.invalidateEvidence(sameDisplayAndCycle = true, cardAttachedAt = 1_600)
        assertTrue(recovery.observe(1_800, false, true, 1_700, null))
        assertTrue(recovery.observe(1_850, false, true, 1_700, MapLockRecovery.Sample(1_500, map)))
        val fresh = MapLockRecovery.Sample(1_900, map)
        assertTrue(recovery.observe(1_900, false, true, 1_500, fresh))
        assertTrue(recovery.observe(1_900, false, false, 1_700, fresh))
        assertFalse(recovery.observe(1_900, false, true, 1_700, fresh))
        assertTrue(recovery.observe(3_700, false, true, 1_700, fresh))
    }

    @Test fun unlockDuringAttachmentNeverAdmitsAPreUnlockOrPreviousCycleFrame() {
        val recovery = MapLockRecovery(initiallyBlocked = true)
        recovery.invalidateEvidence(waitingForCardSince = 1_000)
        recovery.invalidateEvidence(sameDisplayAndCycle = true, cardAttachedAt = 900)
        val window = MapLockRecovery.Sample(1_100, map)
        assertTrue(recovery.observe(1_200, false, true, 990, window))
        assertFalse(recovery.observe(1_200, false, true, 1_050, window))
        recovery.invalidateEvidence(sameDisplayAndCycle = false, cardAttachedAt = 1_300)
        assertTrue(recovery.observe(1_500, false, true, 1_400, MapLockRecovery.Sample(1_450, map)))
        assertTrue(recovery.observe(1_600, false, true, 1_400, MapLockRecovery.Sample(1_600, map)))
        assertFalse(recovery.observe(1_700, false, true, 1_650, MapLockRecovery.Sample(1_600, map)))
    }

    @Test fun onlySuccessfulDeferredCardLayoutOnTheSameDisplaySkipsRetryDelay() {
        val display = MapPreview.ProjectionDisplay(1, 8)
        fun output(at: Long, deferred: Boolean = false, mode: MapPresentation = MapPresentation.CARD,
                   owner: MapPreview.ProjectionDisplay = display) =
            MapPreview.ProjectionOutput(owner, mode, at, alwaysUnlocked = false, deferredCardLayout = deferred)
        val pending = output(100, deferred = true)
        assertTrue(pending.completedDeferredLayout(output(200)))
        assertFalse(pending.completedDeferredLayout(null))
        assertFalse(pending.completedDeferredLayout(output(200, deferred = true)))
        assertFalse(pending.completedDeferredLayout(output(200, mode = MapPresentation.FULLSCREEN)))
        assertFalse(pending.completedDeferredLayout(output(200, owner = MapPreview.ProjectionDisplay(2, 8))))
        assertFalse(pending.completedDeferredLayout(output(99)))
        assertFalse(output(100).completedDeferredLayout(output(200)))
    }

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
