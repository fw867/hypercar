package io.github.hypercar.spike

import android.media.AudioDeviceInfo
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
    @Test fun onlyOnePlusPkr110OnSdk36CanSelectTheMixer() {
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

    private fun endpoint(): ShellCallEndpoint {
        val identity = ShellCallIdentity({ 0L }, { TelecomCallSnapshot.Observed("TC@4") })
        val generation = identity.beginTracking()
        identity.trackSubscriptions(generation, setOf(1))
        identity.onPreciseCallState(generation, 1, PreciseCallRoles(0, 1, 0))
        identity.trackingReady(generation)
        return ShellCallEndpoint(identity, checkNotNull(identity.current()))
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
