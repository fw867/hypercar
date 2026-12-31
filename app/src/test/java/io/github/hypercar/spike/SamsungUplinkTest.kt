package io.github.hypercar.spike

import android.media.AudioDeviceInfo
import io.github.hypercar.spike.SamsungUplink.Path
import io.github.hypercar.spike.TelephonyMusic.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungUplinkTest {
    @Test fun allSamsungModelsOn36And37UseMonoFirstWithStrictRouteRecovery() {
        for (sdk in listOf(36, 37)) {
            for (maker in listOf("Samsung", "samsung", "SAMSUNG")) {
                assertTrue(SamsungUplink.supported(maker, sdk))
                assertFalse(TelephonyMusic.supported(maker, "SM-S9310", sdk))
            }
            for (brand in listOf("OnePlus", "samsung-other", "samsung ", "", null))
                assertFalse(SamsungUplink.supported(brand, sdk))
        }
        for (sdk in listOf(31, 33, 34, 35, 38)) assertFalse(SamsungUplink.supported("samsung", sdk))
        assertTrue(shouldPrefillCallUplinkBeforePlay("samsung"))
        assertTrue(TelephonyMusic.supported("OnePlus", "PKR110", 36))
    }

    @Test fun stoppedTrackCannotAuthorizePcmOrMuteEvenWhenTheLastPhoneRouteIsCached() {
        for (route in Route.entries) assertEquals(Route.REJECTED, SamsungUplink.liveRoute(route, false))
        assertEquals(Route.PENDING, SamsungUplink.liveRoute(Route.PENDING, true))
        assertEquals(Route.CONFIRMED, SamsungUplink.liveRoute(Route.CONFIRMED, true))
    }

    @Test fun latePrimaryOrListCanConfirmAtTheDeadlineButNeverAuthorizesAnEmptyRoute() {
        val type = AudioDeviceInfo.TYPE_TELEPHONY
        fun poll(primary: Int?, count: Int, ms: Long): UplinkStart? {
            val route = TelephonyMusic.route(8, primary?.let { 8 }, primary, count,
                8.takeIf { count == 1 }, type.takeIf { count == 1 })
            return SamsungUplink.monoResult(route, primary, count, true, true, ms)
        }
        assertNull(poll(null, 0, 299))
        assertNull(poll(type, 0, 299))
        assertNull(poll(null, 1, 299))
        assertEquals(UplinkStart.CONFIRMED, poll(type, 1, 300))
        assertEquals(UplinkStart.EMPTY, poll(null, 0, 300))
        assertEquals(UplinkStart.EMPTY, poll(null, 0, 307))
        assertEquals(UplinkStart.STOPPED, poll(type, 0, 300))
        assertEquals(UplinkStart.STOPPED, poll(null, 1, 300))
        assertEquals(UplinkStart.STOPPED, poll(type, 2, 10))
        assertEquals(UplinkStart.STOPPED, poll(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 0, 1))
        assertFalse(confirmedCallUplink(null))
    }

    @Test fun failedInspectionPartialPrimeAndStoppedTracksAreNotRetryable() {
        assertEquals(UplinkStart.STOPPED, SamsungUplink.monoResult(Route.PENDING, null, null, true, true, 301))
        assertEquals(UplinkStart.STOPPED, SamsungUplink.monoResult(Route.PENDING, null, 0, true, false, 301))
        assertEquals(UplinkStart.STOPPED, SamsungUplink.monoResult(Route.PENDING, null, 0, false, true, 301))
        assertEquals(UplinkStart.STOPPED, SamsungUplink.monoResult(Route.REJECTED, null, 0, true, true, 301))
    }

    private fun sequence(vararg outcomes: UplinkStart): Pair<SamsungUplink.Path?, List<Path>> {
        val paths = mutableListOf<Path>()
        val selected = SamsungUplink(0).select({ true }, { true }) { path ->
            paths += path
            outcomes[paths.lastIndex]
        }
        return selected to paths
    }

    @Test fun successfulMonoStopsImmediatelyAndOnlyTwoEmptyRoutesReachStereo() {
        val empty = UplinkStart.EMPTY
        val ok = UplinkStart.CONFIRMED
        assertEquals(Path.MONO to listOf(Path.MONO), sequence(ok))
        assertEquals(Path.RETRY_MONO to listOf(Path.MONO, Path.RETRY_MONO), sequence(empty, ok))
        val stereo = listOf(Path.MONO, Path.RETRY_MONO, Path.MUSIC)
        assertEquals(Path.MUSIC to stereo, sequence(empty, empty, ok))
        val fallback = stereo + Path.FALLBACK_MONO
        assertEquals(Path.FALLBACK_MONO to fallback, sequence(empty, empty, UplinkStart.MUSIC_FAILED, ok))
        assertEquals(null to fallback, sequence(empty, empty, UplinkStart.MUSIC_FAILED, empty))
        assertEquals(null to stereo, sequence(empty, empty, UplinkStart.STOPPED))
        assertEquals(null to listOf(Path.MONO, Path.RETRY_MONO), sequence(empty, UplinkStart.STOPPED))
    }

    @Test fun recoveryIsSpentAcrossLeaseRefreshOrPostReadyFailureAndResetsForAnotherCall() {
        val attempts = CallMusicAttempts()
        fun start(key: String): Path? {
            val plan = SamsungUplink(0) { attempts.claimRecovery(key) }
            return plan.select({ true }, { attempts.candidate(key) != null }) { path ->
                if (path != Path.MONO) assertTrue(plan.beginReplacement(path, 600))
                if (path == Path.MUSIC) UplinkStart.CONFIRMED else UplinkStart.EMPTY
            }
        }
        assertEquals(Path.MUSIC, start("call1"))
        assertNull(start("call1"))
        attempts.failed("call1")
        assertNull(start("call1"))
        assertEquals(Path.MUSIC, start("call2"))
    }

    @Test fun runningOutOfTimeBeforeTheMixerDoesNotOpenAnotherMonoTrack() {
        for (time in listOf(1_150L, 1_151L, 1_500L)) {
            val plan = SamsungUplink(0)
            assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
            assertFalse(plan.beginReplacement(Path.MUSIC, time))
            assertFalse(plan.beginReplacement(Path.FALLBACK_MONO, time))
            assertTrue(plan.monoRetried)
            assertFalse(plan.needsMonoFallback)
        }
    }

    @Test fun onlyAnAttemptedMixerWithoutAnOpenedFallbackCanRequestTimeoutCompensation() {
        val plan = SamsungUplink(0)
        assertFalse(plan.needsMonoFallback)
        assertEquals(ShellCallAudio.OPEN_IDENTITY_UNCONFIRMED, plan.startupDenial)
        assertFalse(plan.beginReplacement(Path.MUSIC, 200))
        assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
        assertEquals("samsung_mono_retry_not_ready", plan.startupDenial)
        assertFalse(plan.beginReplacement(Path.RETRY_MONO, 301))
        assertTrue(plan.beginReplacement(Path.MUSIC, 1_149))
        assertFalse(plan.monoRetried)
        assertFalse(plan.beginReplacement(Path.FALLBACK_MONO, 1_500))
        assertTrue(plan.needsMonoFallback)
    }

    @Test fun eligibilityTimeoutAfterMonoAdmissionCannotTurnIntoAnUnlimitedWithdrawalRetry() {
        val plan = SamsungUplink(0)
        val timeout = ShellCallAudio.CALL_NO_LONGER_ELIGIBLE
        assertEquals(timeout, plan.endReason(timeout))
        assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
        assertTrue(plan.beginReplacement(Path.MUSIC, 600))
        assertEquals(timeout, plan.endReason(timeout))
        assertTrue(plan.beginReplacement(Path.FALLBACK_MONO, 1_149))
        assertEquals("samsung_mono_retry_ineligible", plan.endReason(timeout))
        assertEquals("samsung_mono_retry_timeout", plan.endReason("samsung_start_budget"))
        assertEquals("samsung_mono_retry_unconfirmed", plan.endReason("samsung_route_unconfirmed"))
        for (withdrawal in listOf(ShellCallAudio.CONTROLLER_REVOKED, "identity_lost_hangup"))
            assertEquals(withdrawal, plan.endReason(withdrawal))
    }

    @Test fun lateFallbackTimeoutAndRouteLossBeforeReadyDoNotRequestAnotherSameRateTrack() {
        for (expired in listOf(false, true)) {
            val plan = SamsungUplink(0)
            var now = 0L
            val opened = mutableListOf<Path>()
            val selected = plan.select({ plan.hasTime(now) }, { true }) { path ->
                if (path != Path.MONO) assertTrue(plan.beginReplacement(path, now))
                opened += path
                when (path) {
                    Path.MONO, Path.RETRY_MONO -> { now += 300; UplinkStart.EMPTY }
                    Path.MUSIC -> { now = 1_250; UplinkStart.MUSIC_FAILED }
                    Path.FALLBACK_MONO -> {
                        now = if (expired) 1_500 else 1_300
                        if (expired) UplinkStart.STOPPED else UplinkStart.CONFIRMED
                    }
                }
            }
            assertEquals(if (expired) null else Path.FALLBACK_MONO, selected)
            assertEquals(listOf(Path.MONO, Path.RETRY_MONO, Path.MUSIC, Path.FALLBACK_MONO), opened)
            assertTrue(plan.monoRetried)
            assertFalse(plan.needsMonoFallback)
            assertEquals("samsung_mono_retry_not_ready", plan.startupDenial)
            assertFalse(plan.beginReplacement(Path.FALLBACK_MONO, now))
        }
    }

    @Test fun elapsedBudgetAndWithdrawalDuringStartupCannotPublishOrRetry() {
        val plan = SamsungUplink(50)
        assertTrue(plan.hasTime(1_549))
        assertFalse(plan.hasTime(1_550))
        for (stopAt in Path.entries) {
            var now = 50L
            val seen = mutableListOf<Path>()
            assertNull(plan.select({ plan.hasTime(now) }, { true }) { path ->
                seen += path
                if (path == stopAt) {
                    now = 1_550L
                    UplinkStart.CONFIRMED
                } else if (path == Path.MUSIC) UplinkStart.MUSIC_FAILED else UplinkStart.EMPTY
            })
            assertEquals(stopAt, seen.last())
        }
        var live = true
        assertNull(plan.select({ live }, { error("stale claim") }) {
            live = false
            UplinkStart.EMPTY
        })
    }
}
