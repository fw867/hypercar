package io.github.hypercar.yadea

import android.media.AudioAttributes as Attr
import android.media.AudioDeviceInfo as Device
import org.junit.Assert.*
import org.junit.Test

class M2ProHeadsetTest {
    @Test fun trackReleaseBeforeProofDispatchSkipsStaleRequestAndAllowsFreshProof() {
        val proof = HeadsetProof()
        val requests = mutableListOf<HeadsetProof.Request>()
        fun reserve(revision: Int, time: Long) = proof.sample(revision, time) { requests.add(it) }
        assertTrue(reserve(7, 0).pending)
        assertFalse(proof.admit(requests.first(), 8, 1))
        assertTrue(reserve(8, 2).pending)
        assertFalse(proof.admit(requests.first(), 8, 3))
        assertTrue(proof.admit(requests.last(), 8, 4))
        assertTrue(proof.complete(requests.last(), 8, 5, intArrayOf(1, 0)))
        assertArrayEquals(intArrayOf(1, 0), reserve(8, 6).counts)
        assertEquals(2, requests.size)
        assertTrue(reserve(9, 7).pending)
        assertFalse(proof.admit(requests.last(), 9, 7 + HeadsetProof.TIMEOUT_MS))
    }

    @Test fun corsairDoesNotReplayWhenASubmixIsMirroredOrTheProofIsStale() {
        assertFalse(HeadsetPlayback.singleOutputSufficient(strict = true, sdk = 36))
        assertFalse(HeadsetPlayback.singleOutputSufficient(strict = true, sdk = 37))
        assertTrue(HeadsetPlayback.singleOutputSufficient(strict = true, sdk = 35))
        assertTrue(HeadsetPlayback.singleOutputSufficient(strict = false, sdk = 36))
        val submix = Device.TYPE_REMOTE_SUBMIX
        assertTrue(HeadsetPlayback.allSubmix(listOf(submix)) { it })
        assertFalse(HeadsetPlayback.allSubmix(listOf(submix, Device.TYPE_BLUETOOTH_A2DP)) { it })
        assertFalse(HeadsetPlayback.allSubmix(listOf(submix, null)) { it })
        assertFalse(HeadsetPlayback.allSubmix(emptyList<Int>()) { it })
        val car = M2ProHeadset("AA:BB:CC:DD:EE:FF", corsairCurrent = { true })
        val proof = HeadsetProof()
        val requests = mutableListOf<HeadsetProof.Request>()
        fun route(revision: Int, at: Long) = car.resolve(setOf(7), null, mutableSetOf(null), mutableSetOf(),
            intArrayOf(1, 0), booleanArrayOf(false, false)) {
            proof.sample(revision, at) { requests.add(it) }
        }
        assertTrue(route(1, 0).holdMedia)
        assertFalse(proof.complete(requests.single(), 2, 1, intArrayOf(1, 0)))
        assertTrue(route(2, 2).holdMedia)
        assertTrue(proof.complete(requests.last(), 2, 3, intArrayOf(-1, 0)))
        assertNull(route(2, 4).media)
        assertTrue(route(3, 5).holdMedia)
        assertTrue(proof.complete(requests.last(), 3, 6, intArrayOf(1, 0)))
        val replay = route(3, 7)
        assertFalse(replay.holdMedia)
        assertEquals(7, replay.media)
        assertTrue(route(4, 8).holdMedia)
    }

    @Test fun corsairOnlyAdmitsTheCurrentCarAndRequiresProofOfDiversionPerLane() {
        var live = true
        val address = "AA:BB:CC:DD:EE:FF"
        val car = M2ProHeadset(address, corsairCurrent = { live })
        assertTrue(car.eligible(Device.TYPE_BLUETOOTH_A2DP, address.lowercase(), ""))
        assertFalse(car.eligible(Device.TYPE_BLUETOOTH_A2DP, "BB:CC:DD:EE:FF:00", "Lincoln"))
        assertFalse(car.eligible(Device.TYPE_BLE_HEADSET, address, "Lincoln"))
        assertFalse(car.eligible(Device.TYPE_BUILTIN_SPEAKER, address, "Lincoln"))
        assertTrue(car.canWrite(7, true, 7, Device.TYPE_BLUETOOTH_A2DP, address))
        assertFalse(car.canWrite(7, true, 7, Device.TYPE_BLUETOOTH_A2DP, "BB:CC:DD:EE:FF:00"))
        assertFalse(car.canWrite(7, true, 7, Device.TYPE_BLUETOOTH_A2DP))
        assertFalse(car.canWrite(7, true, null, null))
        for (masked in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")) {
            assertFalse(M2ProHeadset(masked, corsairCurrent = { true }).eligible(Device.TYPE_BLUETOOTH_A2DP, masked, ""))
        }
        fun resolve(count: Int, media: MutableSet<Int?> = mutableSetOf()) = car.resolve(
            setOf(7), null, media, mutableSetOf(), intArrayOf(count, 0), booleanArrayOf(media.isNotEmpty(), false)
        ) { error("No redacted player") }
        assertNull(resolve(0).media)
        val replay = resolve(1)
        assertEquals(7, replay.media)
        assertNull(replay.tts)
        val old = car.bind(replay)
        val native = resolve(1, mutableSetOf(7))
        assertTrue(native.nativeMedia)
        assertNull(car.bind(native).media)
        assertFalse(car.disconnecting(old))
        assertNull(resolve(1, mutableSetOf(null)).media)
        val redacted = car.resolve(setOf(7), null, mutableSetOf(null), mutableSetOf(),
            intArrayOf(1, 0), booleanArrayOf(false, false)) { HeadsetProof.Sample(null) }
        assertNull(redacted.media)
        assertNull(car.fallback(setOf(7, 8), 7, emptySet()))
        live = false
        assertFalse(car.canWrite(7, true, 7, Device.TYPE_BLUETOOTH_A2DP, address))
        assertFalse(car.eligible(Device.TYPE_BLUETOOTH_A2DP, address, ""))
        assertNull(resolve(1).media)
    }

    @Test fun slowProofDoesNotBlockOtherLaneOrQueueAnotherQuery() {
        val proof = HeadsetProof()
        val requests = mutableListOf<HeadsetProof.Request>()
        val first = proof.sample(1, 0) { requests.add(it) }
        assertTrue(first.pending)
        assertNull(first.counts)
        fun routes(sample: HeadsetProof.Sample) = policy.resolve(setOf(7), null,
            mutableSetOf(null), mutableSetOf(), intArrayOf(1, 0), booleanArrayOf(false, false)) { sample }
        val waiting = routes(first)
        assertTrue(waiting.holdMedia)
        assertFalse(waiting.holdTts)
        assertEquals(7, waiting.tts)
        repeat(16) { proof.sample(1, it * 10L) { requests.add(it) } }
        assertEquals(1, requests.size)
        val expired = proof.sample(1, HeadsetProof.TIMEOUT_MS) { requests.add(it) }
        assertFalse(expired.pending)
        assertNull(expired.counts)
        assertNull(routes(expired).media)
        assertEquals(7, routes(expired).tts)
        assertEquals(1, requests.size)
        assertFalse(proof.complete(requests.single(), 1, HeadsetProof.TIMEOUT_MS, intArrayOf(1, 0)))
        assertTrue(proof.sample(1, 1000) { requests.add(it) }.pending)
        assertEquals(2, requests.size)
    }

    @Test fun proofRefreshIsContinuousButCannotCrossDeviceOrPlayerChanges() {
        val proof = HeadsetProof()
        val requests = mutableListOf<HeadsetProof.Request>()
        fun poll(revision: Int, now: Long) = proof.sample(revision, now) { requests.add(it) }
        poll(1, 0)
        val counts = intArrayOf(1, -1)
        assertTrue(proof.complete(requests.single(), 1, 10, counts))
        assertSame(counts, poll(1, 10).counts)
        assertSame(counts, poll(1, 510).counts)
        assertEquals(2, requests.size)
        assertNull(poll(2, 520).counts)
        assertFalse(proof.complete(requests.last(), 2, 530, counts))
        assertTrue(poll(2, 530).pending)
        assertEquals(3, requests.size)
        assertFalse(proof.complete(requests.first(), 2, 540, counts))
        assertTrue(proof.complete(requests.last(), 2, 550, intArrayOf(-1, 1)))
        assertArrayEquals(intArrayOf(-1, 1), poll(2, 560).counts)
        proof.invalidate()
        assertNull(poll(2, 570).counts)
        proof.invalidate()
        assertFalse(proof.complete(requests.last(), 2, 580, counts))
        assertTrue(poll(2, 590).pending)
    }

    @Test fun speechVerificationNeverBlocksMediaOrOverridesAKnownPhysicalOutput() {
        val pending = HeadsetProof.Sample(null, 200)
        val waiting = policy.resolve(setOf(7), null, mutableSetOf(), mutableSetOf(null),
            intArrayOf(0, 1), booleanArrayOf(false, false)) { pending }
        assertEquals(7, waiting.media)
        assertFalse(waiting.holdMedia)
        assertTrue(waiting.holdTts)
        val physical = policy.resolve(setOf(7), null, mutableSetOf(7), mutableSetOf(null),
            intArrayOf(1, 1), booleanArrayOf(true, true)) { error("No query needed") }
        assertNull(physical.media)
        assertTrue(physical.nativeMedia)
        assertNull(physical.tts)
    }

    private val policy = M2ProHeadset("AA:BB:CC:DD:EE:FF")

    @Test fun redactedPlaybackNeedsCompleteSubmixProofForTheSameLane() {
        val mediaOnly = intArrayOf(2, -1)
        assertTrue(HeadsetPlayback.confirmed(mediaOnly, false, 2))
        assertFalse(HeadsetPlayback.confirmed(mediaOnly, true, 2))
        assertFalse(HeadsetPlayback.confirmed(mediaOnly, false, 1))
        assertFalse(HeadsetPlayback.confirmed(null, false, 1))
        assertFalse(HeadsetPlayback.confirmed(intArrayOf(), true, 1))
        assertFalse(HeadsetPlayback.confirmed(intArrayOf(0, 1), false, 0))
        assertTrue(HeadsetPlayback.confirmed(intArrayOf(-1, 1), true, 1))
    }

    @Test fun onlyBluetoothHeadsetsOtherThanTheReceiverAreEligible() {
        for (type in listOf(Device.TYPE_BLUETOOTH_A2DP, Device.TYPE_BLE_HEADSET, Device.TYPE_HEARING_AID)) {
            assertTrue(policy.eligible(type, "11:22:33:44:55:66", "Helmet"))
            assertFalse(policy.eligible(type, "aa:bb:cc:dd:ee:ff", "Helmet"))
            assertFalse(policy.eligible(type, "", "M2PRO-56BA"))
        }
        for (type in listOf(Device.TYPE_BUILTIN_SPEAKER, Device.TYPE_BLUETOOTH_SCO, Device.TYPE_USB_DEVICE)) {
            assertFalse(policy.eligible(type, "", "Headphones"))
        }
    }

    @Test fun preferNativePerLaneAndNeverGuessBetweenHeadsets() {
        val headset = setOf(7)
        assertNull(policy.fallback(emptySet(), null, emptySet()))
        assertNull(policy.fallback(headset, 7, setOf(7)))
        assertEquals(7, policy.fallback(headset, null, setOf(19)))
        assertEquals(7, policy.fallback(headset, 7, emptySet()))
        assertNull(policy.fallback(setOf(7,8), null, emptySet()))
        assertEquals(8, policy.fallback(setOf(7,8), 8, emptySet()))
        assertNull(policy.fallback(setOf(7,8), 8, setOf(7)))
        assertFalse(policy.canWrite(7, false, 7, Device.TYPE_BLUETOOTH_A2DP))
        assertFalse(policy.canWrite(7, true, null, null))
        assertFalse(policy.canWrite(7, true, 2, Device.TYPE_BLUETOOTH_A2DP))
        assertFalse(policy.canWrite(7, true, 7, Device.TYPE_BUILTIN_SPEAKER))
        assertFalse(policy.canWrite(7, true, 7, Device.TYPE_BUILTIN_EARPIECE))
        assertTrue(policy.canWrite(7, true, 7, Device.TYPE_BLUETOOTH_A2DP))
    }

    @Test fun nativePlaybackDoesNotIncludeKeeperReplayOrCalls() {
        assertEquals(false, HeadsetPlayback.nativeLane(Attr.USAGE_MEDIA, Attr.CONTENT_TYPE_MUSIC, Attr.ALLOW_CAPTURE_BY_ALL))
        assertEquals(true, HeadsetPlayback.nativeLane(Attr.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, Attr.CONTENT_TYPE_SPEECH, Attr.ALLOW_CAPTURE_BY_ALL))
        assertNull(HeadsetPlayback.nativeLane(Attr.USAGE_MEDIA, Attr.CONTENT_TYPE_UNKNOWN, Attr.ALLOW_CAPTURE_BY_NONE))
        assertNull(HeadsetPlayback.nativeLane(Attr.USAGE_VOICE_COMMUNICATION, Attr.CONTENT_TYPE_SPEECH, Attr.ALLOW_CAPTURE_BY_ALL))
        assertEquals(false, HeadsetPlayback.nativeLane(Attr.USAGE_MEDIA, Attr.CONTENT_TYPE_MUSIC, Attr.ALLOW_CAPTURE_BY_NONE))
        assertEquals(false, HeadsetPlayback.nativeLane(Attr.USAGE_MEDIA, Attr.CONTENT_TYPE_UNKNOWN, Attr.ALLOW_CAPTURE_BY_ALL))
    }

    @Test fun unknownActiveOutputIsNotEvidenceThatCarWithDivertedPlayback() {
        val mediaUnknown = policy.select(setOf(7), null, setOf(null), emptySet())
        assertNull(mediaUnknown.media)
        assertEquals(7, mediaUnknown.tts)
        val nativeTts = policy.select(setOf(7), null, setOf(19), setOf(7))
        assertEquals(7, nativeTts.media)
        assertNull(nativeTts.tts)
        assertTrue(nativeTts.nativeTts)
        assertEquals(M2ProHeadset.Routes(), policy.select(setOf(7), null, setOf(null), setOf(null)))
    }

    @Test fun noisyBroadcastBlocksBothLanesEvenWhenAndroidStillListsTheOldOutput() {
        fun snapshot(vararg ids: Int) = policy.select(ids.toSet(), null, emptySet(), emptySet())
        assertEquals(M2ProHeadset.Routes(7, 7), snapshot(7))
        policy.disconnecting()
        assertEquals(M2ProHeadset.Routes(), snapshot(7))
        assertEquals(M2ProHeadset.Routes(), snapshot(7))
        assertEquals(M2ProHeadset.Routes(), snapshot())
        assertEquals(M2ProHeadset.Routes(7, 7), snapshot(7))
    }

    @Test fun onlySilentPrimingCanWaitForTheRoute() {
        assertTrue(policy.awaitingRoute(true, null, false, 10))
        assertFalse(policy.awaitingRoute(true, null, false, 150))
        assertFalse(policy.awaitingRoute(false, null, false, 10))
        assertFalse(policy.awaitingRoute(true, 2, false, 10))
        assertFalse(policy.awaitingRoute(true, null, true, 0))
    }

    @Test fun sameIdCanReconnectWithoutAnEmptyDeviceSnapshot() {
        fun snapshot() = policy.select(setOf(7), null, emptySet(), emptySet())
        val first = policy.bind(snapshot())
        assertTrue(policy.disconnecting(first))
        assertNull(policy.bind(snapshot()).media)
        policy.removed(7)
        assertNull(policy.bind(snapshot()).media)
        policy.added(7)
        val second = policy.bind(snapshot())
        assertEquals(7, second.media?.id)
        assertNotSame(first.media, second.media)
        assertFalse(policy.disconnecting(first))
        policy.removed(7) // late removal, Android still reports the active output
        assertSame(second, policy.bind(snapshot()))
        assertTrue(policy.disconnecting(second))
    }

    @Test fun replacementWithoutNoisyRetiresTheOldTrackEvenIfDeviceIdWasReused() {
        fun snapshot() = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        val first = snapshot()
        policy.added(7, initial = true)
        assertSame(first, snapshot())
        policy.removed(7)
        policy.added(7)
        val second = snapshot()
        assertNotSame(first.media, second.media)
        assertNotSame(first.tts, second.tts)
        assertFalse(policy.disconnecting(first))
        assertSame(second, snapshot())
    }

    @Test fun explicitReadditionAfterNoisyWorksWhenTheRemovalWasCoalesced() {
        fun snapshot() = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        val first = snapshot()
        assertTrue(policy.disconnecting(first))
        assertNull(snapshot().media)
        policy.added(8)
        assertNull(snapshot().media)
        policy.added(7)
        val resumed = snapshot()
        assertEquals(7, resumed.media?.id)
        assertFalse(policy.disconnecting(first))
        assertFalse(policy.canWrite(7, true, 2, Device.TYPE_BUILTIN_SPEAKER))
        assertTrue(policy.canWrite(7, true, 7, Device.TYPE_BLE_HEADSET))
    }

    @Test fun changingTheHeadsetWhileNativeMediaPlaysKeepsItOutOfTheFallback() {
        val first = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        policy.removed(7)
        val next = policy.bind(policy.select(setOf(8), null, setOf(8), emptySet()))
        assertNull(next.media)
        assertEquals(8, next.tts?.id)
        assertFalse(policy.disconnecting(first))
        policy.removed(7)
        val resumed = policy.bind(policy.select(setOf(8), null, emptySet(), emptySet()))
        assertEquals(8, resumed.media?.id)
        assertSame(next.tts, resumed.tts)
    }

    @Test fun nativeMediaHandoffFencesOldAudioAndNoisyCallbacksButKeepsSpeech() {
        fun native(active: Boolean) = policy.bind(policy.select(setOf(7), null,
            if (active) setOf(7) else emptySet(), emptySet()))
        val first = native(false)
        val phone = native(true)
        assertNull(phone.media)
        assertSame(first.tts, phone.tts)
        val resumed = native(false)
        assertSame(first.tts, resumed.tts)
        assertNotSame(first.media, resumed.media)
        assertFalse(policy.disconnecting(first))
        assertFalse(policy.disconnecting(phone))
        assertSame(resumed, native(false))
    }

    @Test fun retiringHeadsetStillPlayingMustNotCauseReplayOnAnotherOutput() {
        policy.select(setOf(7), null, emptySet(), emptySet())
        policy.disconnecting()
        val next = policy.select(setOf(7, 8), 8, setOf(7), emptySet())
        assertNull(next.media)
        assertEquals(8, next.tts)
    }

    @Test fun noisyQueuedBehindReadditionCannotRetireTheNewPortBeforeTheNextPump() {
        fun snapshot() = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        val first = snapshot()
        policy.removed(7)
        policy.added(7)
        assertFalse(policy.disconnecting(first))
        val resumed = snapshot()
        assertEquals(7, resumed.media?.id)
        assertNotSame(first.media, resumed.media)
        assertTrue(policy.disconnecting(resumed))
        assertNull(snapshot().media)
    }

    @Test fun oldDeviceCallbacksCannotSeedAnotherReconnectOrReleaseANoisyBlock() {
        fun snapshot() = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        val first = snapshot()
        assertTrue(policy.removed(7, first.watch))
        policy.added(7, first.watch)
        val resumed = snapshot()
        assertNotSame(first.watch, resumed.watch)
        assertFalse(policy.removed(7, first.watch))
        policy.added(7, resumed.watch, initial = true)
        assertSame(resumed, snapshot())
        assertTrue(policy.disconnecting(resumed))
        assertNull(snapshot().media)
        policy.added(7, first.watch)
        assertNull(snapshot().media)
        policy.added(7, resumed.watch)
        assertEquals(7, snapshot().media?.id)
    }

    @Test fun nativeTakeoverWhileReconnectingDoesNotResurrectTheRetiredFallback() {
        fun snapshot(native: Boolean) = policy.bind(policy.select(setOf(7), null,
            if (native) setOf(7) else emptySet(), emptySet()))
        val first = snapshot(false)
        policy.removed(7)
        policy.added(7)
        val native = snapshot(true)
        assertFalse(policy.disconnecting(first))
        policy.removed(7, first.watch)
        policy.added(7, first.watch)
        assertSame(native, snapshot(true))
        assertNull(native.media)
        val fallback = snapshot(false)
        assertSame(native.tts, fallback.tts)
        assertNotSame(first.media, fallback.media)
        assertNull(snapshot(true).media)
    }

    @Test fun explicitAdditionCanPrecedeBothOldRemovalAndNoisy() {
        fun snapshot() = policy.bind(policy.select(setOf(7), null, emptySet(), emptySet()))
        val first = snapshot()
        policy.added(7, first.watch, initial = true)
        assertSame(first, snapshot())
        policy.added(7, first.watch)
        assertFalse(policy.removed(7, first.watch))
        assertFalse(policy.disconnecting(first))
        val resumed = snapshot()
        assertNotSame(first.media, resumed.media)
        policy.removed(7, first.watch)
        policy.added(7, first.watch)
        assertFalse(policy.disconnecting(first))
        assertSame(resumed, snapshot())
        assertTrue(policy.disconnecting(resumed))
        assertNull(snapshot().media)
    }
}
