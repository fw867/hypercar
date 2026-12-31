package io.github.hypercar.spike

import android.media.AudioDeviceInfo
import io.github.hypercar.spike.SamsungUplink.Path
import io.github.hypercar.spike.TelephonyMusic.Route
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelephonyMusicTest {
    @Test fun onlyOnePlusPkr110OnSdk36StartsWithTheMixer() {
        assertTrue(TelephonyMusic.supported("OnePlus", "PKR110", 36))
        assertTrue(TelephonyMusic.supported("ONEPLUS", "PKR110", 36))
        for (sdk in listOf(31, 35, 37)) assertFalse(TelephonyMusic.supported("OnePlus", "PKR110", sdk))
        for (brand in listOf("OPPO", "realme", "Samsung", "", null))
            assertFalse(TelephonyMusic.supported(brand, "PKR110", 36))
        for (model in listOf("PKR110A", "PKR110 ", "pkr110", "", null))
            assertFalse(TelephonyMusic.supported("OnePlus", model, 36))
        assertTrue(shouldPrefillCallUplinkBeforePlay("Samsung"))
        assertFalse(shouldPrefillCallUplinkBeforePlay("OnePlus"))
    }

    @Test fun musicNeedsOneActualTelephonyOutputAndAgreementOnItsId() {
        val phone = AudioDeviceInfo.TYPE_TELEPHONY
        val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        assertEquals(Route.REJECTED, TelephonyMusic.route(null, null, 7))
        assertEquals(Route.CONFIRMED, TelephonyMusic.route(7, 7, phone, 1, 7, phone))
        assertEquals(Route.PENDING, TelephonyMusic.route(7, null, null, 0, null, null))
        assertEquals(Route.PENDING, TelephonyMusic.route(7, 7, phone, 0, null, null))
        assertEquals(Route.PENDING, TelephonyMusic.route(7, null, null, 1, 7, phone))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 7, phone, 2, null, null))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 7, phone, 1, 8, phone))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 8, phone, 1, 7, phone))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 7, speaker, 1, 7, phone))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 7, phone, 1, 7, AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(Route.REJECTED, TelephonyMusic.route(7, 7, phone, 1, null, null))
    }

    @Test fun primeFollowsTheAppliedThresholdNotTheFullHardwareBuffer() {
        assertEquals(960, TelephonyMusic.primeFrames(240, 9_600))
        assertEquals(480, TelephonyMusic.primeFrames(480, 480))
        assertEquals(2_880, TelephonyMusic.primeFrames(2_880, 9_600))
        for ((threshold, capacity) in listOf(0 to 1, 1 to 0, 961 to 960, 2_881 to 9_600, 9_600 to 9_600))
            assertTrue(runCatching { TelephonyMusic.primeFrames(threshold, capacity) }.isFailure)
    }

    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2) { i ->
        (samples[i / 2] shr ((i % 2) * 8)).toByte()
    }

    private fun CallMusicPcm.chunk(input: ByteArray, muted: Boolean = false): ByteArray {
        val output = ByteArray(capacity(input.size))
        return output.copyOf(convert(input, input.size, output, muted))
    }

    @Test fun streamingPreservesPhaseStereoAndDurationAcrossPartialReads() {
        for (rate in listOf(16_000, 24_000, 44_100, 48_000)) {
            val input = ByteArray(rate * 2) { (it * 59).toByte() }
            fun collect(block: Int): ByteArray {
                val converter = CallMusicPcm(rate)
                val result = ByteArrayOutputStream()
                for (i in input.indices step block) {
                    result.write(converter.chunk(input.copyOfRange(i, minOf(i + block, input.size))))
                }
                return result.toByteArray()
            }
            val output = collect(0x7ffe)
            assertEquals(48_000 * 4, output.size)
            assertArrayEquals(output, collect(514))
            for (i in output.indices step 4) {
                assertEquals(output[i], output[i + 2])
                assertEquals(output[i + 1], output[i + 3])
            }
        }
        assertArrayEquals(pcm(-32768, -32768, 32767, 32767, 123, 123),
            CallMusicPcm(48_000).chunk(pcm(-32768, 32767, 123)))
        assertArrayEquals(pcm(-300, -300, -300, -300, -300, -300, -300, -300, -100, -100, 100, 100),
            CallMusicPcm(16_000).chunk(pcm(-300, 300)))
    }

    @Test fun microphoneMuteDropsMutedSamplesAndResetsInterpolationEvenDuringPartialWrites() {
        for (rate in listOf(16_000, 24_000, 44_100, 48_000)) {
            val converter = CallMusicPcm(rate)
            val resumed = pcm(-50, 30, 90)
            val fresh = CallMusicPcm(rate).chunk(resumed)
            converter.chunk(pcm(32767))
            assertEquals(0, converter.chunk(pcm(12345), muted = true).size)
            assertArrayEquals(fresh, converter.chunk(resumed))
            converter.reset()
            assertArrayEquals(fresh, converter.chunk(resumed))
        }
    }

    private fun endpoint(clock: () -> Long = { 0L }): ShellCallEndpoint {
        val identity = ShellCallIdentity(clock, { TelecomCallSnapshot.Observed("TC@4") })
        val generation = identity.beginTracking()
        identity.trackSubscriptions(generation, setOf(1))
        identity.onPreciseCallState(generation, 1, PreciseCallRoles(0, 1, 0))
        identity.trackingReady(generation)
        return ShellCallEndpoint(identity, checkNotNull(identity.current()))
    }

    @Test fun expiredLeaseDuringReplacementWinsOverMonoAndMusicFailureBeforeWatchdogRetires() {
        for (path in listOf(Path.RETRY_MONO, Path.MUSIC)) {
            var now = 0L
            val endpoint = endpoint { now }
            val plan = SamsungUplink(0)
            if (path == Path.MUSIC) assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
            val slot = AtomicReference<String?>(null)
            val released = mutableListOf<String>()
            now = 499L
            val fallback = if (path == Path.MUSIC) "samsung_fallback_timeout" else "samsung_route_unconfirmed"
            assertEquals(fallback, endpoint.denialReason(fallback))
            assertFalse(plan.openReplacement(path, endpoint, slot, { now }, { released += it }) {
                now = 500L
                "late-track"
            })
            assertTrue(endpoint.isLive())
            assertNull(slot.get())
            assertEquals(listOf("late-track"), released)
            val reason = plan.endReason(checkNotNull(endpoint.denialReason(fallback)))
            assertEquals("identity_lost_telecom_identity_expired", reason)
            assertEquals(CallAudioOfferEnd.WITHDRAWN, CallAudioOfferEnd.fromStatus("identity=expired endpoint=$reason"))
        }
    }

    @Test fun expiryBeforeOpenPreservesTheSameCallRetryButAnActualOpenSpendsIt() {
        var now = 0L
        val attempts = CallMusicAttempts()
        val slot = AtomicReference<String?>()
        val old = endpoint { now }
        fun plan() = SamsungUplink(0) { attempts.claimRecovery("same-call") }
        val expired = plan()
        now = 499
        assertNull(expired.select({ true }, { attempts.candidate("same-call") != null }) { path ->
            if (path == Path.MONO) return@select UplinkStart.EMPTY
            now = 500 // releaseTrack/getDevices consumed the last millisecond.
            assertFalse(expired.openReplacement(path, old, slot, { now }, {}) { error("expired open") })
            UplinkStart.STOPPED
        })
        assertFalse(expired.monoRetried)
        assertEquals("same-call", attempts.candidate("same-call"))
        val replacement = endpoint { now }
        val fresh = plan()
        var opens = 0
        assertFalse(fresh.openReplacement(Path.RETRY_MONO, replacement, slot, { now }, {}) { opens++; null })
        assertTrue(fresh.monoRetried)
        assertNull(attempts.candidate("same-call"))
        assertFalse(plan().openReplacement(Path.RETRY_MONO, replacement, slot, { now }, {}) { opens++; "duplicate" })
        assertEquals(1, opens)
    }

    @Test fun routeReadThatExpiresWithTheLeaseCannotAuthorizeAReceiptOrSpendARetry() {
        var now = 0L
        val live = endpoint { now }
        assertTrue(live.writeFirstFrame(200) { true })
        assertTrue(live.acknowledgeStart())
        now = 499
        assertNull(live.withTrack(AtomicReference<String?>("mono")) {
            now = 500
            TelephonyMusic.Route.CONFIRMED
        })
        assertTrue(live.isLive()) // Watchdog has not retired the endpoint yet.
        assertFalse(live.receiveReceipt(requireStart = true) { error("expired receipt") })
        val reason = live.denialReason(null)
        assertEquals(CallAudioOfferEnd.WITHDRAWN, CallAudioOfferEnd.fromStatus("identity=expired endpoint=$reason"))
    }

    @Test fun trackAdmissionSkipsTheReplacementGapAndRetiredOffer() {
        val endpoint = endpoint()
        val slot = AtomicReference<String?>("stereo")
        assertEquals("stereo", endpoint.withTrack(slot) { it })
        slot.set(null)
        assertNull(endpoint.withTrack(slot) { error("missing track was read") })
        slot.set("mono")
        assertEquals("mono", endpoint.withTrack(slot) { it })
        endpoint.retire()
        assertNull(endpoint.withTrack(slot) { error("late route read after hangup") })
    }

    @Test fun lateRouteResultDuringHangupCannotTriggerFallbackOnTheNextCall() {
        val old = endpoint()
        val oldSlot = AtomicReference<String?>("old")
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val transportClosed = CountDownLatch(1)
        val route = FutureTask<String?> {
            old.withTrack(oldSlot) {
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                "route_failed"
            }
        }
        val hangup = FutureTask<Boolean> { old.retire { transportClosed.countDown() } }
        Thread(route).apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread(hangup).apply { isDaemon = true; start() }
            assertTrue(transportClosed.await(5, TimeUnit.SECONDS))
            assertFalse(hangup.isDone)
            val next = endpoint()
            val nextSlot = AtomicReference<String?>("new")
            finish.countDown()
            assertNull(route.get(5, TimeUnit.SECONDS))
            assertTrue(hangup.get(5, TimeUnit.SECONDS))
            assertNull(old.withTrack(oldSlot) { error("late write") })
            assertEquals("new", next.withTrack(nextSlot) { it })
        } finally {
            finish.countDown()
        }
    }

    @Test fun startupFailureClosesStereoBeforeOpeningMonoOnlyOnceForThisCall() {
        val events = mutableListOf<String>()
        val attempts = CallMusicAttempts()
        val slot = AtomicReference<String?>("music")
        val endpoint = endpoint()
        fun replace() = attempts.replaceBeforeReady("call1", endpoint, slot, { events += "release $it" }, { true }) {
            assertNull(slot.get())
            events += "open"
            "mono"
        }
        assertTrue(replace())
        assertFalse(replace())
        assertEquals(listOf("release music", "open"), events)
        assertEquals("mono", slot.get())
        assertNull(attempts.candidate("call1"))
        assertNull(attempts.candidate(null))
        assertEquals("call2", attempts.candidate("call2"))
    }

    @Test fun hfpTakeoverOrRetirementDuringMonoCreationCannotInstallALateTrack() {
        for (reason in listOf("hfpBefore", "hfpDuring", "hangup", "unavailable")) {
            val released = mutableListOf<String>()
            val slot = AtomicReference<String?>("music")
            val endpoint = endpoint()
            var allowed = reason != "hfpBefore"
            val installed = CallMusicAttempts().replaceBeforeReady("call", endpoint, slot, { released += it }, { allowed }) {
                check(reason != "hfpBefore")
                if (reason == "hangup") endpoint.retire()
                if (reason == "hfpDuring") allowed = false
                if (reason == "unavailable") null else "mono"
            }
            assertFalse(installed)
            assertNull(slot.get())
            assertEquals(if (reason == "hfpBefore" || reason == "unavailable") listOf("music") else listOf("music", "mono"), released)
        }
    }

    @Test fun lateReplacementCannotOverwriteTheNextOffersMonoTrack() {
        for (cause in listOf("hfp", "retired", "occupied")) {
            val attempts = CallMusicAttempts()
            val endpoint = endpoint()
            val slot = AtomicReference<String?>(null)
            val released = mutableListOf<String>()
            var permitted = true
            assertTrue(attempts.claimRecovery("first"))
            val installed = attempts.installBeforeReady(endpoint, slot, { released += it }, { permitted }) {
                when (cause) {
                    "hfp" -> permitted = false
                    "retired" -> endpoint.retire()
                    "occupied" -> slot.set("replacement")
                }
                "late-music"
            }
            assertFalse(installed)
            assertEquals(listOf("late-music"), released)
            assertEquals(if (cause == "occupied") "replacement" else null, slot.get())
            assertFalse(attempts.claimRecovery("first"))
            assertTrue(attempts.claimRecovery("next"))
        }
    }

    @Test fun samsungMusicCreationFailureLeavesAnEmptySlotForAuthorizedMonoOnly() {
        val plan = SamsungUplink(0)
        val endpoint = endpoint()
        val slot = AtomicReference<String?>(null)
        assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
        assertFalse(plan.openReplacement(Path.MUSIC, endpoint, slot, { 600L }, { error("nothing installed") }) { null })
        assertNull(slot.get())
        assertTrue(plan.openReplacement(Path.FALLBACK_MONO, endpoint, slot, { 900L }, { error("unexpected release") }) { "mono" })
        assertEquals("mono", slot.get())
        slot.set(null)
        assertFalse(plan.openReplacement(Path.FALLBACK_MONO, endpoint, slot, { 901L }, {}) { error("duplicate mono") })
    }

    @Test fun samsungFallbackCompletingExactlyAtDeadlineIsReleasedWithoutCompensation() {
        val plan = SamsungUplink(0)
        assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
        assertTrue(plan.beginReplacement(Path.MUSIC, 600))
        val slot = AtomicReference<String?>(null)
        val released = mutableListOf<String>()
        var now = 1_499L
        assertFalse(plan.openReplacement(Path.FALLBACK_MONO, endpoint(), slot, { now }, { released += it }) {
            now = plan.deadline
            "late-fallback"
        })
        assertNull(slot.get())
        assertEquals(listOf("late-fallback"), released)
        assertFalse(plan.needsMonoFallback)
        assertEquals("samsung_mono_retry_timeout", plan.endReason("samsung_start_budget"))
    }

    @Test fun samsungRetirementWaitsForAnInFlightFallbackAndReleasesItBeforeRedial() {
        val plan = SamsungUplink(0)
        assertTrue(plan.beginReplacement(Path.RETRY_MONO, 300))
        assertTrue(plan.beginReplacement(Path.MUSIC, 600))
        val old = endpoint()
        val slot = AtomicReference<String?>(null)
        val building = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val released = mutableListOf<String>()
        val build = FutureTask<Boolean> {
            plan.openReplacement(Path.FALLBACK_MONO, old, slot, { 1_499L }, { released += it }) {
                building.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                "old-fallback"
            }
        }
        val retire = FutureTask<Boolean> { old.retire { revoked.countDown() } }
        Thread(build).apply { isDaemon = true; start() }
        try {
            assertTrue(building.await(5, TimeUnit.SECONDS))
            Thread(retire).apply { isDaemon = true; start() }
            assertTrue(revoked.await(5, TimeUnit.SECONDS))
            assertFalse(retire.isDone)
            resume.countDown()
            assertTrue(retire.get(5, TimeUnit.SECONDS))
            assertFalse(build.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("old-fallback"), released)
            assertNull(slot.get())
            assertFalse(plan.needsMonoFallback)
            val next = endpoint()
            slot.set("new-call")
            assertNull(old.withTrack(slot) { error("old callback saw the new track") })
            assertEquals("new-call", next.withTrack(slot) { it })
        } finally { resume.countDown() }
    }

    @Test fun samsungReceiptRequiresAnAcknowledgementOnItsOwnLiveEndpoint() {
        val old = endpoint()
        val next = endpoint()
        val receipts = mutableListOf<String>()
        assertTrue(old.writeFirstFrame(100) { true })
        assertTrue(old.acknowledgeStart())
        assertTrue(old.receiveReceipt(true) { receipts += "old" })
        old.retire()
        assertTrue(next.writeFirstFrame(100) { true })
        assertFalse(next.receiveReceipt(true) { error("not started") })
        assertTrue(next.acknowledgeStart())
        assertFalse(old.receiveReceipt(true) { error("late receipt") })
        assertTrue(next.receiveReceipt(true) { receipts += "next" })
        assertEquals(listOf("old", "next"), receipts)
    }

    @Test fun hangupDuringReplacementAdmissionNeverOpensAnotherTrack() {
        val old = endpoint()
        val next = endpoint()
        val slot = AtomicReference<String?>(null)
        val attempts = CallMusicAttempts()
        assertFalse(attempts.installBeforeReady(old, slot, {}, {
            old.retire()
            true // a late positive Telecom response
        }) { error("stale open") })
        assertTrue(attempts.installBeforeReady(next, slot, {}, { true }) { "next-call" })
        assertEquals("next-call", slot.get())
    }

    @Test fun slowOrRetiredEligibilityChecksCannotRenewThemselvesOrAnotherCall() {
        var now = 0L
        val first = CallEligibility({ now }, { true })
        assertTrue(first.poll { true })
        assertFalse(first.poll { now += CallEligibility.TIMEOUT_MS; true })
        assertFalse(first.current())
        assertFalse(first.verify())
        val second = CallEligibility({ now }, { true })
        assertFalse(second.poll { second.stop(); true })
        assertFalse(second.current())
        val third = CallEligibility({ now }, { true })
        assertTrue(third.poll { true })
        assertFalse(third.poll { false })
        assertFalse(third.current())
    }

    @Test fun aCompletedSafetyReadDoesNotAuthorizeLaterPcmAndRetirementWakesWaiters() {
        for (retire in listOf(false, true)) {
            val waiting = CountDownLatch(1)
            val check = CallEligibility({ 0L }) {
                if (Thread.currentThread().name == "pcm-writer") waiting.countDown()
                true
            }
            assertTrue(check.poll { true })
            val result = FutureTask<Boolean> { check.verify() }
            Thread(result, "pcm-writer").apply { isDaemon = true; start() }
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                // verify holds the monitor until it has submitted its request.
                if (retire) check.stop() else assertTrue(check.poll { true })
                assertEquals(!retire, result.get(5, TimeUnit.SECONDS))
            } finally {
                check.stop()
            }
        }
    }
}
