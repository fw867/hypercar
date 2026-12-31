package io.github.hypercar.iap2

import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.MediaPlaybackPositionAnchor
import io.github.hypercar.core.HudGuidanceStatus
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.navigation.AmapLinkNavigationState
import io.github.hypercar.navigation.CarWithNavigationState
import io.github.hypercar.navigation.HudSourceWrites
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WifiIap2ProtocolTest {
    @Test fun bmwTrackDiagnosticsRequireTheActualSharedMguProfile() {
        fun snapshot(protocol: String, profile: String, enabled: Boolean = true) =
            WifiIap2Protocol("test", {}, profileId = protocol, deviceUuidProfileId = profile, bmwTracks = enabled).trackKeys
        assertEquals(Iap2TrackKeys(), snapshot("bmw_id85", "bmw_id85"))
        assertNull(snapshot("bmw_id85", "bmw_id85", enabled = false))
        assertNull(snapshot("bmw_id85", "motorcycle"))
        assertNull(snapshot("bmw_id85", ""))
        assertNull(snapshot("bmw_id9", "bmw_id9"))
        assertNull(snapshot("bmw_id6", "bmw_id6"))
    }

    @Test fun wifiSeekCannotReturnWithTheOriginalSongOrAfterReconnection() {
        val epoch = io.github.hypercar.carui.MediaTrackEpoch()
        val car = Car()
        fun select(title: String) {
            car.nowPlaying = Iap2NowPlaying(title = title, canSeek = true,
                details = io.github.hypercar.carui.MediaPlaybackDetails(trackRevision = epoch.update(listOf(title))))
        }
        select("original")
        car.ready()
        car.message(0x5000)
        car.message(0x5003, Iap2Csm.u32(0, 1000))
        val old = car.seekCommands.single().third
        assertTrue(old())
        select("next")
        assertFalse(old())
        select("original")
        assertFalse(old())
        car.message(0x5003, Iap2Csm.u32(0, 2000))
        val beforeReconnect = car.seekCommands.last().third
        assertTrue(beforeReconnect())
        car.ready()
        car.message(0x5000)
        assertFalse(old())
        assertFalse(beforeReconnect())
        car.message(0x5003, Iap2Csm.u32(0, 3000))
        assertTrue(car.seekCommands.last().third())
    }

    @Test fun wifiSeekTargetsCurrentTrackAndIsRevokedByStopAndReauthentication() {
        val car = Car()
        car.nowPlaying = Iap2NowPlaying(title = "seekable", status = 2, durationMs = 60000, canSeek = true)
        car.ready()
        car.message(0x5000, Iap2Csm.group(1, Iap2Csm.param(13, byteArrayOf())))
        car.message(0x5003, Iap2Csm.u32(0, 25000))
        val first = car.seekCommands.single()
        assertEquals(25000L, first.first)
        assertTrue(first.third())
        car.message(0x5002)
        assertFalse(first.third())
        car.message(0x5003, Iap2Csm.u32(0, 30000))
        assertEquals(1, car.seekCommands.size)
        car.message(0x5000)
        car.message(0x5003, Iap2Csm.u32(0, 30000))
        val second = car.seekCommands.last()
        assertTrue(second.third())
        car.ready()
        assertFalse(second.third())
    }
    @Test fun formattedDialIsSessionScopedAndLogsNoDestination() {
        val car = Car(profileId = "bmw_id85")
        car.ready()
        fun dial(number: String) = car.message(0x415a, Iap2Csm.u8(0, 0) + Iap2Csm.string(1, number))
        dial("+1 (555) 010-0012")
        dial("555;010")
        val command = car.callCommands.single()
        assertEquals(Iap2CallCommand.Dial("+15550100012"), command.command)
        assertTrue(command.current())
        assertTrue(car.logs.any { "CALL-DIAL" in it && "result=parsed" in it })
        assertTrue(car.logs.any { "invalid_fields_or_destination" in it })
        assertFalse(car.logs.any { "555" in it && "CALL-DIAL" in it })
        car.protocol.end()
        assertFalse(command.current())
    }

    @Test fun dtmfPreservesFirstIngressAcrossRawLinkAndControlMessageFragments() {
        for (splitControlMessage in listOf(false, true)) {
            val car = Car(profileId = "bmw_id85")
            car.ready()
            val body = Iap2Csm.encode(0x4161, Iap2Csm.u8(0, 11))
            fun controlLinkPacket(payload: ByteArray) = packet(0x40, ++car.sequence, car.ack, car.controlSession, payload)
            val (first, remaining) = if (splitControlMessage) {
                controlLinkPacket(body.copyOfRange(0, 6)) to controlLinkPacket(body.copyOfRange(6, body.size))
            } else {
                val wire = controlLinkPacket(body)
                wire.copyOfRange(0, 10) to wire.copyOfRange(10, wire.size)
            }

            car.time = 100
            car.feed(first, eventChannel = true)
            assertTrue(car.callCommands.isEmpty())
            car.time = 300
            car.feed(remaining, eventChannel = true)

            val command = car.callCommands.single()
            assertEquals(Iap2CallCommand.Dtmf(null, '#'), command.command)
            assertEquals(100L, command.firstIngressAtMillis)
            assertFalse(Iap2DtmfCallScope(changedAtMillis = 200).accepts(command.firstIngressAtMillis, car.time))
            assertTrue(command.current())
            car.protocol.end()
            assertFalse(command.current())
        }
    }

    @Test fun fragmentedEmptyHudStopDropsBothComponentsUntilAnExplicitRestart() {
        val car = Car(profileId = "bmw_id85")
        car.ready(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
        car.navigationAllowed = true
        car.message(0x5200, Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43))
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val stop = Iap2Csm.encode(0x5203)
        fun fragment(bytes: ByteArray) = messages(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, bytes)))
        assertTrue(fragment(stop.dropLast(1).toByteArray()).none { it.messageId in 0x5201..0x5204 })
        assertTrue(fragment(stop.takeLast(1).toByteArray()).none { it.messageId in 0x5201..0x5204 })
        val resumed = car.message(0x5200, Iap2Csm.u16(0, 43)).filter { it.messageId in 0x5201..0x5204 }
        assertEquals(listOf(0x5202, 0x5201), resumed.map { it.messageId })
        assertTrue(resumed.all { Iap2Csm.parseParams(it.body).first().asU16List().single() == 43 })
    }

    @Test fun partialHudStopHoldsNewRoutePacketsUntilTheComponentIsKnown() {
        val car = Car(profileId = "bmw_id85")
        car.ready(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
        car.navigationAllowed = true
        car.message(0x5200, Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43))
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val stop = Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42))
        fun fragment(bytes: ByteArray) = messages(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, bytes)))
        assertTrue(fragment(stop.copyOf(6)).none { it.messageId in 0x5201..0x5204 })
        val remaining = fragment(stop.copyOfRange(6, stop.size)).filter { it.messageId in 0x5201..0x5204 }
        assertEquals(listOf(0x5202, 0x5201), remaining.map { it.messageId })
        assertTrue(remaining.all { Iap2Csm.parseParams(it.body).first().asU16List().single() == 43 })
    }

    @Test fun incompleteHudStopDoesNotHoldRoutePacketsIndefinitely() {
        val car = Car(profileId = "bmw_id85")
        car.ready(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
        car.navigationAllowed = true
        car.message(0x5200, Iap2Csm.u16(0, 42))
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val stop = Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42))
        assertTrue(messages(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, stop.copyOf(6))))
            .none { it.messageId in 0x5201..0x5204 })
        val resumed = messages(split(car.protocol.advance(car.time + 1_000)))
        assertEquals(listOf(0x5202, 0x5201), resumed.map { it.messageId })
    }

    @Test fun freshControlLanePrefixHoldsHudAfterOlderEventPrefixExpires() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x5200, Iap2Csm.u16(0, 42))
        val stop = packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42)))
        val later = packet(0x40, car.sequence + 1, car.ack, car.controlSession,
            Iap2Csm.encode(0x1234, ByteArray(50)))
        car.time = 100
        assertTrue(car.feed(later.copyOf(10), eventChannel = true).isEmpty())
        car.time = 1_099
        assertTrue(car.feed(stop.copyOf(10), eventChannel = false).isEmpty())
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        assertTrue(messages(split(car.protocol.advance(1_101))).none { it.messageId in 0x5201..0x5204 })
        car.time = 1_102
        assertTrue(messages(car.feed(stop.copyOfRange(10, stop.size), eventChannel = false))
            .none { it.messageId in 0x5201..0x5204 })
        assertFalse(car.protocol.failed)
    }

    @Test fun wifiReauthenticationAndSameIdentityReinviteUseCurrentPositionAndResumeCadence() {
        for (reuseProtocol in listOf(false,true)) {
            val old = Car(); old.ready()
            old.nowPlaying = Iap2NowPlaying(status=2,elapsedMs=90000)
            old.message(0x5000,initialMediaRequest())
            val current = if (reuseProtocol) old else Car()
            current.nowPlaying = Iap2NowPlaying(status=2,elapsedMs=1000)
            current.ready() // Actual DETECT/SYN/auth, or a fresh instance with the same identity.
            if (!reuseProtocol) old.message(0x5002)
            fun at(now: Long): List<Iap2Csm.Frame> {
                current.time = now
                return messages(current.feed(packet(0x40,current.sequence,current.ack)))
            }
            assertTrue(at(current.time+100).none { it.messageId==0x5001 })
            val initial = mediaFields(current.message(0x5000,initialMediaRequest()))
            assertArrayEquals(byteArrayOf(0,0,3,0xe8.toByte()),initial.getValue(1 to 1).value)
            assertTrue(initial.containsKey(1 to 5))
            current.nowPlaying = current.nowPlaying.copy(elapsedMs=2000)
            val seek = mediaFields(at(current.time+100))
            assertArrayEquals(byteArrayOf(0,0,7,0xd0.toByte()),seek.getValue(1 to 1).value)
            assertFalse(seek.containsKey(1 to 5))
            current.nowPlaying = current.nowPlaying.copy(status=1)
            val resumedAt = current.time+100
            assertEquals(1,mediaFields(at(resumedAt)).getValue(1 to 0).value.single().toInt())
            current.nowPlaying = current.nowPlaying.copy(elapsedMs=3000)
            assertTrue(at(resumedAt+100).none { it.messageId==0x5001 })
            assertTrue(at(resumedAt+900).none { it.messageId==0x5001 })
            val progress = mediaFields(at(resumedAt+1000))
            assertEquals(setOf(1 to 1), progress.keys)
            assertArrayEquals(Iap2Csm.u32Bytes(3000), progress.getValue(1 to 1).value)
            assertFalse(current.protocol.failed)
        }
    }

    @Test fun wifiPlayingProgressSendsOnceASecondWithoutReferencingOrResendingTheCover() {
        val car = Car()
        car.nowPlaying = Iap2NowPlaying(title = "track", status = 1, artwork = byteArrayOf(1))
        car.ready()
        car.message(0x5000)
        fun file(id: Int, command: Int) =
            car.feed(packet(0x40, ++car.sequence, car.ack, 2, byteArrayOf(id.toByte(), command.toByte())))
        file(128, 1) // Complete the initial empty-cover exchange.
        car.time += 150
        val realCoverAt = car.time
        car.nowPlaying = car.nowPlaying.copy(positionAnchor = MediaPlaybackPositionAnchor(0, realCoverAt, 1.5f))
        val realCover = file(128, 5)
        assertEquals(129, mediaFields(messages(realCover)).getValue(0 to 26).value.single().toInt() and 255)
        assertTrue(file(129, 1).any { it.session == 2 })
        file(129, 5)

        fun at(offset: Long): List<Wire> {
            car.time = realCoverAt + offset
            return car.feed(packet(0x40, car.sequence, car.ack))
        }
        assertTrue(messages(at(900)).none { it.messageId == 0x5001 })
        var progress = at(1000)
        assertTrue(progress.none { it.session == 2 })
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u32(1, 1_500)), messages(progress).single().body)
        car.nowPlaying = car.nowPlaying.copy(positionAnchor = MediaPlaybackPositionAnchor(7_000, realCoverAt + 1_200, -.5f))
        progress = at(2000)
        assertTrue(progress.none { it.session == 2 })
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u32(1, 6_600)), messages(progress).single().body)

        car.nowPlaying = car.nowPlaying.copy(status = 2, elapsedMs = 6_500)
        val pause = mediaFields(messages(at(2100)))
        assertEquals(2, pause.getValue(1 to 0).value.single().toInt())
        assertArrayEquals(Iap2Csm.u32Bytes(6_500), pause.getValue(1 to 1).value)
        car.nowPlaying = car.nowPlaying.copy(elapsedMs = 20_000)
        val seek = at(2200)
        assertTrue(seek.none { it.session == 2 })
        assertArrayEquals(Iap2Csm.u32Bytes(20_000), mediaFields(messages(seek)).getValue(1 to 1).value)

        car.nowPlaying = Iap2NowPlaying(title = "next", status = 1, artwork = byteArrayOf(2),
            positionAnchor = MediaPlaybackPositionAnchor(1_200, realCoverAt + 2_200, .5f))
        val next = mediaFields(messages(at(2300)))
        assertEquals("next", next.getValue(0 to 1).asStringOrNull())
        assertArrayEquals(Iap2Csm.u32Bytes(1_250), next.getValue(1 to 1).value)
    }

    @Test fun wifiRefreshesAnExpiredProgressTickAfterQueueBackpressure() {
        val car = Car()
        car.ready()
        val start = car.time
        car.nowPlaying = Iap2NowPlaying(title = "track", status = 1,
            positionAnchor = MediaPlaybackPositionAnchor(0, start, 1f))
        car.message(0x5000, initialMediaRequest())
        fun updatesAt(offset: Long): List<Iap2Csm.Frame> {
            car.time = start + offset
            return messages(car.feed(packet(0x40, car.sequence, car.ack)))
        }

        car.nativeCapacity = 0
        assertTrue(updatesAt(1_000).isEmpty())
        car.nativeCapacity = 64
        val recovered = (updatesAt(2_500) + updatesAt(2_600)).single()
        val fields = mediaFields(listOf(recovered))
        assertEquals(setOf(1 to 1), fields.keys)
        assertTrue(fields.getValue(1 to 1).value.contentEquals(Iap2Csm.u32Bytes(2_500)) ||
            fields.getValue(1 to 1).value.contentEquals(Iap2Csm.u32Bytes(2_600)))
        assertTrue(updatesAt(3_400).isEmpty())
    }

    @Test fun wifiMeasuresProgressCadenceFromSocketCompletionAndRevokesPendingTicksOnPause() {
        val car = Car(managedWrites = true)
        car.ready()
        val start = car.time
        car.nowPlaying = Iap2NowPlaying(title = "track", status = 1,
            positionAnchor = MediaPlaybackPositionAnchor(0, start, 1f))
        car.message(0x5000, initialMediaRequest())
        car.protocol.socketWriteFinished(car.protocol.takeSocketWrites().single().ticket, start)
        fun updatesAt(offset: Long): List<Iap2Csm.Frame> {
            car.time = start + offset
            return messages(car.feed(packet(0x40, car.sequence, car.ack)))
        }

        assertEquals(0x5001, updatesAt(1_000).single().messageId)
        val first = car.protocol.takeSocketWrites().single()
        assertTrue(first.firstWriteDeadline in (start + 1_001)..(start + 1_499))
        car.protocol.socketWriteFinished(first.ticket, start + 1_120)
        assertTrue(updatesAt(2_000).isEmpty())

        assertEquals(0x5001, updatesAt(2_120).single().messageId)
        val next = car.protocol.takeSocketWrites().single()
        car.nowPlaying = car.nowPlaying.copy(status = 2, elapsedMs = 2_140)
        assertFalse(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, next.ticket))
        car.protocol.socketWriteFinished(next.ticket, null, sourceRevoked = true)
        val paused = mediaFields(updatesAt(2_220))
        assertEquals(2, paused.getValue(1 to 0).value.single().toInt())
        assertArrayEquals(Iap2Csm.u32Bytes(2_140), paused.getValue(1 to 1).value)
    }

    private fun initialMediaRequest() = Iap2Csm.group(0,
        *intArrayOf(0,1,7,23).map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray()) +
        Iap2Csm.group(1, *intArrayOf(0,1,2,5).map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())

    private fun mediaFields(messages: List<Iap2Csm.Frame>) =
        Iap2Csm.parseParams(messages.single { it.messageId == 0x5001 }.body).flatMap { group ->
            Iap2Csm.parseParams(group.value).map { (group.id to it.id) to it }
        }.toMap()

    @Test fun firstMediaDefaultsFollowRealWifiReauthenticationNotRepeatedAuthOrSubscription() {
        val car = Car(window=5)
        repeat(3) { round ->
            car.ready() // Includes DETECT/SYN and authentication, not just session.reset().
            car.time += 100
            assertTrue(messages(split(car.protocol.advance(car.time))).none { it.messageId == 0x5001 })
            val first = mediaFields(car.message(0x5000, initialMediaRequest()))
            assertEquals(Iap2Csm.Param(5,byteArrayOf(0)), first[1 to 5])
            repeat(2) {
                assertTrue(car.message(0xaa03,Iap2Csm.param(0,ByteArray(64))).isEmpty())
                assertEquals(listOf(0x1d02),car.message(0x1d01).map { it.messageId })
                assertFalse(mediaFields(car.message(0x5000,initialMediaRequest())).containsKey(1 to 5))
            }
            car.message(0x5002)
            car.nowPlaying = Iap2NowPlaying(title="stopped-update-$round",status=1)
            car.time += 100
            assertTrue(messages(split(car.protocol.advance(car.time))).none { it.messageId == 0x5001 })
            val resumed = mediaFields(car.message(0x5000,initialMediaRequest()))
            assertFalse(resumed.containsKey(1 to 5))
            assertEquals(car.nowPlaying.title,resumed.getValue(0 to 1).asStringOrNull())
            assertFalse(car.protocol.failed)
        }
    }

    @Test fun sameIdentityNewWifiProtocolInitializesIndependentlyOfOldProtocolCleanup() {
        val old = Car(); old.ready()
        assertTrue(mediaFields(old.message(0x5000,initialMediaRequest())).containsKey(1 to 5))
        val current = Car(); current.ready()
        current.nowPlaying = Iap2NowPlaying(title="current",status=1)
        val first = mediaFields(current.message(0x5000,initialMediaRequest()))
        assertTrue(first.containsKey(1 to 5))
        assertEquals("current",first.getValue(0 to 1).asStringOrNull())
        old.message(0x5002); old.ready(); old.message(0x5000,initialMediaRequest())
        current.nowPlaying = current.nowPlaying.copy(title="new song")
        current.time += 100
        val update = mediaFields(messages(current.feed(packet(0x40,current.sequence,current.ack))))
        assertEquals("new song",update.getValue(0 to 1).asStringOrNull())
        assertFalse(update.containsKey(1 to 5))
        assertFalse(current.protocol.failed)
    }

    @Test fun lateConfigurationDoesNotRestartAuthenticationOrRequestHotspotCredentials() {
        val car = Car(window = 5)
        car.ready(receivesWifiConfigurationRequest)
        val credentials = Iap2Csm.string(0, "DIRECT-BMW old") + Iap2Csm.string(1, "old-password")
        assertEquals(listOf(0x1d00), car.start().map { it.messageId })
        assertTrue(car.message(0x5703, credentials).isEmpty())
        assertEquals("IDENTIFICATION", car.protocol.diagnosticPhase)
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01, receivesWifiConfigurationRequest).map { it.messageId })
        assertTrue(car.message(0x5703, credentials).isEmpty())
        assertEquals("CERTIFICATE", car.protocol.diagnosticPhase)
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        assertTrue(car.message(0x5703, credentials).isEmpty())
        assertEquals("CHALLENGE", car.protocol.diagnosticPhase)
        val greetings = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        assertEquals(listOf(0xaa05, 0x4e0c, 0x4e0a, 0x4e09, 0x4e0b), greetings.map { it.messageId })
        repeat(2) {
            assertTrue(car.message(0x5703, credentials).isEmpty())
            assertTrue(car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
            assertEquals(listOf(0x1d02), car.message(0x1d01).map { it.messageId })
        }
        assertTrue(car.protocol.ready)
        assertTrue(car.message(0x5000).any { it.messageId == 0x5001 })
        assertFalse(car.logs.any { it.startsWith("QUEUED phase=READY id=0x5702 ") })
        assertFalse(car.protocol.failed)
    }

    @Test fun lateConfigurationOnAnotherLinkDoesNotAffectTheCurrentLink() {
        val old = Car()
        old.ready(receivesWifiConfigurationRequest)
        val current = Car() // Same device ID and name, distinct protocol instance.
        current.ready()
        old.message(0x5703, Iap2Csm.string(0, "DIRECT-BMW old"))
        assertTrue(current.protocol.ready)
        assertTrue(current.message(0x5000).any { it.messageId == 0x5001 })
        assertFalse(old.authenticationOutput.any { it.messageId == 0x5702 })
        assertFalse(current.authenticationOutput.any { it.messageId == 0x5702 })
        assertFalse(old.protocol.failed)
        assertFalse(current.protocol.failed)
    }

    @Test fun wifiSubscriptionsWorkWithoutRequestingHotspotCredentials() {
        val car = Car(window = 5)
        val receiveWithCallState = Iap2Csm.u16(6, 0xa101) +
            Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0xa1.toByte(), 0, 0x57, 0x02, 0x41, 0x55))
        car.ready(receiveWithCallState + vehicleComponent(3))
        assertFalse(car.authenticationOutput.any { it.messageId == 0x5702 })
        assertTrue(car.protocol.ready)
        assertTrue(car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
        // No 5703 yet: subscriptions must already be usable.
        assertTrue(car.message(0x5000).any { it.messageId == 0x5001 })
        val credentials = Iap2Csm.string(0, "DIRECT-BMW test") + Iap2Csm.string(1, "fixture-password")
        repeat(2) {
            assertTrue(car.message(0x5703, credentials).isEmpty())
            assertTrue(car.protocol.ready)
        }
        assertEquals(listOf(0x4155), car.message(0x4154).map { it.messageId })
        car.message(0x5002)
        car.time += 60_000
        assertTrue(car.protocol.advance(car.time).isEmpty())
        assertFalse(car.protocol.failed)
        car.ready(receivesWifiConfigurationRequest)
        assertFalse(car.authenticationOutput.any { it.messageId == 0x5702 })
    }

    @Test fun wifiCallStateReplyFollows0x1d01ReceiveDeclaration() {
        val car = Car(window = 5)
        car.ready(vehicleMessagesWithWifiRequest + vehicleComponent(3))
        assertTrue(car.message(0x4154).isEmpty())
        val withCall = Iap2Csm.u16(6, 0xa101) +
            Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0xa1.toByte(), 0, 0x41, 0x55))
        assertEquals(listOf(0x1d02), car.message(0x1d01, withCall + vehicleComponent(3)).map { it.messageId })
        assertEquals(listOf(0x4155), car.message(0x4154).map { it.messageId })
        car.ready()
        assertEquals(listOf(0x4155), car.message(0x4154).map { it.messageId })
    }

    private val oobDeclaration = Iap2Csm.param(6, byteArrayOf(0, 0xb1.toByte(), 0, 0xb3.toByte())) +
        Iap2Csm.param(7, byteArrayOf(0, 0xb0.toByte(), 0, 0xb2.toByte(), 0, 0xb4.toByte(), 0x50, 1))
    private val oobAccessory = Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1)

    @Test fun wifiOobRemainsPassiveAcrossAuthenticationAndNeverLogsBodies() {
        val marker = "OOB-TEST-PRIVATE".encodeToByteArray()
        val hex = marker.joinToString("") { "%02x".format(it) }
        for (profile in listOf("bmw_id85", "bmw_id9", "audi_mib3", "")) {
            val car = Car(profileId = profile)
            // ready() checks the exact identification, challenge and greeting replies.
            car.ready(oobDeclaration, beforeChallenge = {
                repeat(16) { assertTrue(car.message(0x00b1, marker).isEmpty()) }
                // Even a completion indication is not an MFi response.
                assertTrue(car.message(0x00b3, Iap2Csm.u8(0, 0)).isEmpty())
                assertEquals("CHALLENGE", car.protocol.diagnosticPhase)
                assertFalse(car.protocol.ready)
            })
            for (id in 0x00b0..0x00b4) assertTrue(car.message(id, marker).isEmpty())
            val events = car.logs.filter { it.startsWith("iap2 OOB transport=wifi") }
            assertTrue(events.any { "capability=full" in it })
            assertEquals(1, events.count { "rx=0x00b1" in it && "phase=CHALLENGE" in it })
            assertTrue(events.any { "rx=0x00b2" in it && "phase=READY" in it && "action=observe-only" in it })
            assertFalse(car.logs.any { "OOB-TEST" in it || hex in it.lowercase().replace(" ", "") })
            assertTrue(car.protocol.ready)
            assertTrue(car.message(0x5000).any { it.messageId == 0x5001 })
            assertTrue("tx_ack=${car.sequence and 255}" in car.protocol.diagnosticSummary)
        }
    }

    @Test fun wifiOobCapabilitiesFollowAcceptedIdentificationAndResetWithTheLink() {
        val car = Car()
        val partial = Iap2Csm.u16(6, 0x00b1) + Iap2Csm.u16(7, 0x00b0)
        car.ready(oobDeclaration)
        assertEquals(listOf(0x1d02), car.message(0x1d01, partial).map { it.messageId })
        assertTrue(car.logs.any { "iap2 OOB transport=wifi" in it && "capability=partial" in it })
        assertTrue(car.message(0x1d01, oobDeclaration + Iap2Csm.u16(7, 0x00b0)).isEmpty())
        assertTrue(car.logs.any { "iap2 OOB transport=wifi" in it && "capability=invalid" in it })
        assertTrue(car.message(0x00b1, oobAccessory).isEmpty())
        assertTrue(car.logs.any { "rx=0x00b1" in it && "capability=unknown" in it && "declaredTx=unknown" in it })
        val previous = car.protocol.outputGeneration
        car.logs.clear()
        car.ready(oobDeclaration)
        assertNotEquals(previous, car.protocol.outputGeneration)
        val old = packet(0x40, car.sequence + 1, car.ack, 1, Iap2Csm.encode(0x00b3, Iap2Csm.u8(0, 0)))
        car.protocol.ingest(old, car.time++, replyGeneration = previous)
        assertFalse(car.logs.any { "rx=0x00b3" in it })
        assertTrue(car.message(0x00b3, Iap2Csm.u8(0, 0)).isEmpty())
        assertTrue(car.logs.any { "iap2 OOB transport=wifi" in it && "capability=full" in it })
        assertTrue(car.logs.any { "iap2 OOB transport=wifi" in it && "rx=0x00b3" in it })
    }

    @Test fun wifiOobUsesWireOrderDuringMfiWithoutReplayingDeferredCapabilities() {
        val car = Car(profileId = "bmw_id85")
        val partial = Iap2Csm.u16(6, 0x00b1) + Iap2Csm.u16(7, 0x00b0)
        fun update(body: ByteArray) = Iap2Csm.encode(0x1d01, body) + Iap2Csm.encode(0x00b1, oobAccessory)
        fun deliver(bytes: ByteArray) = messages(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, bytes)))
        car.start()
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01, oobDeclaration).map { it.messageId })
        assertTrue(deliver(update(partial)).isEmpty())
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        val split = update(oobDeclaration)
        assertTrue(deliver(split.copyOf(8)).isEmpty())
        assertTrue(deliver(split.copyOfRange(8, split.size) + update(partial + Iap2Csm.u16(7, 0x00b2))).isEmpty())
        assertFalse(car.protocol.ready)
        val output = deliver(Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64))) + update(partial))
        assertEquals(listOf(0xaa05, 0x1d02, 0x1d02, 0x1d02, 0x4e0c, 0x4e0a, 0x4e09, 0x4e0b), output.map { it.messageId })
        assertTrue(car.protocol.ready)
        val events = car.logs.filter { "iap2 OOB transport=wifi" in it && "rx=0x00b1" in it }
        assertEquals(listOf("partial", "full", "unknown", "partial"),
            events.map { it.substringAfter("capability=").substringBefore(' ') })
        assertEquals(2, car.logs.count { "iap2 OOB transport=wifi capability=full" in it })
        assertEquals(2, car.logs.count { "iap2 OOB transport=wifi capability=partial" in it })
    }

    @Test fun wifiOobRestartRetiresSplitLinkAndCsmPayloadsBeforeTheNextIdentification() {
        val marker = "OOB-PRIVATE-FRAGMENT".encodeToByteArray()
        val frame = Iap2Csm.encode(0x00b2, Iap2Csm.param(0, marker))
        for (splitLink in listOf(true, false)) {
            val car = Car(profileId = "bmw_id85")
            car.ready(oobDeclaration)
            val previous = car.protocol.outputGeneration
            val prefix = if (splitLink) packet(0x40, ++car.sequence, car.ack, 1, frame).copyOf(22)
                else packet(0x40, ++car.sequence, car.ack, 1, frame.copyOf(13))
            assertTrue(messages(car.feed(prefix, eventChannel = false)).isEmpty())
            car.logs.clear()
            car.ready(Iap2Csm.u16(6, 0x00b1), beforeIdentification = {
                assertNotEquals(previous, car.protocol.outputGeneration)
                if (splitLink) {
                    val tail = packet(0x40, car.sequence, car.ack, 1, frame).drop(22).toByteArray()
                    assertTrue(messages(car.feed(tail, eventChannel = false)).isEmpty())
                } else {
                    val old = packet(0x40, car.sequence + 1, car.ack, 1, frame.copyOfRange(13, frame.size))
                    car.protocol.ingest(old, car.time++, replyGeneration = previous)
                }
                assertTrue(car.message(0x00b1, oobAccessory).isEmpty())
            })
            assertTrue(car.logs.any { "rx=0x00b1" in it && "capability=unknown" in it })
            assertFalse(car.logs.any { "capability=full" in it || "rx=0x00b2" in it })
            for (chunk in listOf(frame.copyOf(13), frame.copyOfRange(13, frame.size))) {
                assertTrue(messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, chunk))).isEmpty())
            }
            assertEquals(1, car.logs.count { "rx=0x00b2" in it && "capability=partial" in it && "body=redacted" in it })
            assertFalse(car.logs.any { "PRIVATE" in it || "50524956415445" in it || "FRAGMENT" in it })
            assertTrue(car.protocol.ready)
        }
    }

    @Test fun controlV1DoesNotAttributeUnsolicitedOobCapabilitiesToTheRequestedIdentification() {
        val car = Car()
        car.start { it.copy(sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        assertTrue(car.message(0x1d01, oobDeclaration).isEmpty())
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        // The tail acknowledges 1D00, but the first fragment arrived with the challenge reply.
        val delayed = Iap2Csm.encode(0x1d01, oobDeclaration)
        fun deliver(bytes: ByteArray) = messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, bytes))).map { it.messageId }
        val auth = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        assertEquals(listOf(0xaa05, 0x1d02, 0x1d00), deliver(auth + delayed.copyOf(8)))
        assertEquals(listOf(0x1d02), deliver(delayed.copyOfRange(8, delayed.size) + Iap2Csm.encode(0x00b1, oobAccessory)))
        assertFalse(car.protocol.ready)
        assertFalse(car.logs.any { "capability=full" in it })
        assertTrue(car.logs.any { "rx=0x00b1" in it && "capability=unknown" in it })
        car.message(0x1d01, Iap2Csm.u16(6, 0x00b1) + Iap2Csm.u16(7, 0x00b0))
        assertTrue(car.protocol.ready)
        assertTrue(car.logs.any { "iap2 OOB transport=wifi" in it && "capability=partial" in it })
    }

    @Test fun wifiOobCannotAdoptAPreRequestLinkFragmentAfterTheOtherReaderAdvancesTheAck() {
        val car = Car()
        car.start { it.copy(retransmissionTimeoutMillis = 1000, acknowledgementTimeoutMillis = 20,
            maxRetransmissions = 3, maxAcknowledgements = 2, sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        val old = packet(0x40, car.sequence + 2, car.ack, 1, Iap2Csm.encode(0x1d01, oobDeclaration))
        assertTrue(car.feed(old.copyOf(10), eventChannel = false).isEmpty())
        assertEquals(listOf(0xaa05, 0x1d00), car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).map { it.messageId })
        car.feed(packet(0x40, car.sequence, car.ack), eventChannel = true)
        car.sequence++
        val output = messages(car.feed(old.copyOfRange(10, old.size), eventChannel = false))
        assertEquals(1, output.count { it.messageId == 0x1d02 })
        assertFalse(car.logs.any { "capability=full" in it })
        assertTrue(car.message(0x00b1, oobAccessory).isEmpty())
        assertTrue(car.logs.any { "rx=0x00b1" in it && "capability=unknown" in it })
        assertEquals(0x1d02, car.message(0x1d01, Iap2Csm.u16(6, 0x00b1)).first().messageId)
        assertTrue(car.protocol.ready)
        assertTrue(car.logs.any { "iap2 OOB transport=wifi capability=partial" in it })
    }

    @Test fun wifiOobReidentificationRetiresOlderLinkPrefixesAndBufferedFramesEvenWithinOneMillisecond() {
        for (split in listOf(false, true)) {
            val car = Car()
            car.ready()
            car.logs.clear()
            val old = packet(0x40, car.sequence + 2, car.ack, 1,
                Iap2Csm.encode(0x1d01, oobDeclaration) + Iap2Csm.encode(0x00b1, oobAccessory))
            val current = packet(0x40, car.sequence + 1, car.ack, 1, Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0x00b1)))
            val now = car.time
            fun feed(bytes: ByteArray, event: Boolean): List<Int> {
                car.time = now
                return messages(car.feed(bytes, eventChannel = event)).map { it.messageId }
            }
            assertTrue(feed(if (split) old.copyOf(7) else old, false).isEmpty())
            val replies = feed(current, true) + if (split) feed(old.copyOfRange(7, old.size), false) else emptyList()
            assertEquals(listOf(0x1d02, 0x1d02), replies)
            car.sequence += 2
            assertFalse(car.logs.any { "capability=full" in it })
            assertTrue(car.message(0x00b1, oobAccessory).isEmpty())
            val received = car.logs.filter { "rx=0x00b1" in it }
            assertEquals(listOf("unknown", "partial"), received.map { it.substringAfter("capability=").substringBefore(' ') })
            assertTrue(car.protocol.ready)
        }
    }

    @Test fun wifiOobLateResultIsUnverifiedAndCannotSuppressADifferentResultAfterReidentification() {
        val car = Car()
        car.ready(oobDeclaration)
        val old = packet(0x40, car.sequence + 2, car.ack, 1, Iap2Csm.encode(0x00b3, Iap2Csm.u8(0, 0)))
        assertTrue(car.feed(old.copyOf(9), eventChannel = false).isEmpty())
        assertEquals(listOf(0x1d02), car.message(0x1d01, oobDeclaration).map { it.messageId })
        car.sequence++
        assertTrue(messages(car.feed(old.copyOfRange(9, old.size), eventChannel = false)).isEmpty())
        repeat(4) { assertTrue(car.message(0x00b3, Iap2Csm.u8(0, 1)).isEmpty()) }
        val results = car.logs.filter { "rx=0x00b3" in it }
        assertEquals(listOf("0", "1"), results.map { it.substringAfter("peerResult=").substringBefore(' ') })
        assertTrue(results.all { "association=unverified" in it && "capability=" !in it && "declaredTx=" !in it })
        assertTrue(car.protocol.ready)
    }

    @Test fun wifiNeverRequestsHotspotCredentialsRegardlessOfTheDeclaration() {
        val car = Car()
        val declarations = listOf(
            receivesWifiConfigurationRequest,
            byteArrayOf(),
            Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf()),
            Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001),
            Iap2Csm.u16(Iap2Messages.IDENT_SEND_IDS, 0x5702),
        )
        for (identification in declarations) {
            car.ready(identification)
            assertFalse(car.authenticationOutput.any { it.messageId == 0x5702 })
            assertTrue(car.protocol.ready)
            assertEquals(listOf(0x1d02), car.message(0x1d01, receivesWifiConfigurationRequest).map { it.messageId })
        }
        assertFalse(car.logs.any { it.startsWith("QUEUED phase=READY id=0x5702 ") })
    }

    @Test fun wifiGreetingsUseTheLatestValidDeclarationAndLeaveVehicleSubscriptionInOrder() {
        val car = Car()
        car.start()
        val initial = Iap2Csm.u16(6, 0x4301) + Iap2Csm.param(7, byteArrayOf(0x43, 0, 0x4e, 10, 0x4e, 11))
        car.message(0x1d01, initial)
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val update = Iap2Csm.param(6, byteArrayOf(0x43, 1, 0xa1.toByte(), 1)) +
            Iap2Csm.param(7, byteArrayOf(0x43, 0, 0x4e, 12, 0xa1.toByte(), 0, 0x4e, 9, 0x4e, 13, 0x4e, 14)) +
            vehicleComponent(3)
        assertTrue(car.message(0x1d01, update).isEmpty())
        assertTrue(car.message(0x1d01, initial + Iap2Csm.u16(7, 0x4300)).isEmpty())
        val frames = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        assertEquals(listOf(0xaa05, 0x1d02, 0x4e0c, 0xa100, 0x4e09), frames.map { it.messageId })
        assertTrue(car.protocol.ready)
        car.ready(Iap2Csm.u16(7, 0x4e09)) // A new link with no evidence of the credential dialect.
    }

    @Test fun wifiCanBecomeReadyWithNoAdvertisedGreetingsWhileDedicatedBmwLinksKeepTheirUuid() {
        val noGreetings = Iap2Csm.u16(6, 0x4301) + Iap2Csm.u16(7, 0x4300)
        val car = Car()
        car.start()
        car.message(0x1d01, noGreetings)
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        assertEquals(listOf(0xaa05), car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).map { it.messageId })
        assertTrue(car.protocol.ready)
        for (profile in listOf("bmw_id85", "bmw_id9")) Car(profileId = profile).ready(noGreetings)
    }

    @Test fun id85WifiGreetingsOmitTheBluetoothHotspotRequestOnEachAuthentication() {
        val bmw = Car(profileId = "bmw_id85")
        repeat(2) {
            bmw.ready(vehicleMessagesWithWifiRequest + vehicleComponent(3))
            assertEquals(listOf(0xaa05, 0x4e0c, 0xa100, 0x4e0a, 0x4e09, 0x4e0b),
                bmw.authenticationOutput.map { it.messageId })
            assertTrue(bmw.protocol.ready)
            assertTrue(bmw.message(0x5703, Iap2Csm.string(1, "DIRECT-BMW fixture")).isEmpty())
            assertTrue(bmw.message(0x5000).any { it.messageId == 0x5001 })
        }
    }

    @Test fun wifiCommunicationsStopRevokesAnUnwrittenReply() {
        val car = Car(managedWrites = true)
        car.ready()
        assertEquals(0x4158, car.message(0x4157, Iap2Csm.param(17, byteArrayOf())).single().messageId)
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x4159).isEmpty())
        assertEquals(listOf(car.protocol.outputGeneration to first.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(first.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun bmwWifiCommunicationsRetiresAnUnwrittenReplyAndKeepsTheNewLinksImmediateReply() {
        val car = Car(managedWrites = true, profileId = "bmw_id85")
        val identity = Iap2Csm.string(1, "MGU-55-BMW") + Iap2Csm.string(2, "BMW Group")
        val selectors = byteArrayOf(0, 4, 0, 0, 0, 4, 0, 9, 0, 4, 0, 17)
        car.ready(identity)
        car.communications = Iap2Communications(signal = 3, microphoneMuted = false)
        val generation = car.protocol.outputGeneration
        val oldReply = car.message(0x4157, selectors).single()
        assertEquals(0x4158, oldReply.messageId)
        assertArrayEquals(Iap2Csm.u8(0, 3) + Iap2Csm.u8(9, 0) + Iap2Csm.u8(17, 0), oldReply.body)
        val old = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.protocol.canStartLiveWrite(generation, old.ticket))

        car.protocol.transportRejected(car.time++, tunnelReplaced = true)
        assertFalse(car.protocol.canStartLiveWrite(generation, old.ticket))
        car.ready(identity)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        car.communications = Iap2Communications(signal = 1, microphoneMuted = true)
        val freshReply = car.message(0x4157, selectors).single()
        assertEquals(0x4158, freshReply.messageId)
        assertArrayEquals(Iap2Csm.u8(0, 1) + Iap2Csm.u8(9, 1) + Iap2Csm.u8(17, 0), freshReply.body)
        val fresh = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(old.ticket, car.time)
        assertTrue(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, fresh.ticket))
        assertTrue(car.message(0x4159).isEmpty())
        assertFalse(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, fresh.ticket))
        car.protocol.socketWriteFinished(fresh.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun bmwWifiCommunicationsResubscribeKeepsOnlyTheNewReplyOnTheSameLink() {
        for (oldWasWritten in listOf(false, true)) {
            val car = Car(managedWrites = true, profileId = "bmw_id85")
            car.ready(Iap2Csm.string(1, "MGU-55-BMW") + Iap2Csm.string(2, "BMW Group"))
            val generation = car.protocol.outputGeneration
            val originalAck = car.ack
            car.communications = Iap2Communications(signal = 3)
            val oldReply = car.message(0x4157, Iap2Csm.param(0, byteArrayOf())).single()
            assertArrayEquals(Iap2Csm.u8(0, 3), oldReply.body)
            val oldSequence = car.ack
            val old = car.protocol.takeSocketWrites().single { it.cancellable }

            car.communications = Iap2Communications(microphoneMuted = true)
            val restart = Iap2Csm.encode(0x4159) + Iap2Csm.encode(0x4157, Iap2Csm.param(9, byteArrayOf()))
            val ack = if (oldWasWritten) oldSequence else originalAck
            assertTrue(messages(car.feed(packet(0x40, ++car.sequence, ack, car.controlSession, restart))).isEmpty())
            assertEquals(listOf(generation to old.ticket), car.cancelledWrites)
            assertFalse(car.protocol.canStartLiveWrite(generation, old.ticket))

            car.protocol.socketWriteFinished(old.ticket, car.time.takeIf { oldWasWritten })
            val output = car.feed(packet(0x40, car.sequence, ack))
            val freshReply = messages(output).single()
            assertEquals(0x4158, freshReply.messageId)
            assertArrayEquals(Iap2Csm.u8(9, 1), freshReply.body)
            assertEquals(if (oldWasWritten) (oldSequence + 1) and 255 else oldSequence, output.last().seq)
            val fresh = car.protocol.takeSocketWrites().single { it.cancellable }
            car.protocol.socketWriteFinished(old.ticket, null)
            assertTrue(car.protocol.canStartLiveWrite(generation, fresh.ticket))
            car.protocol.socketWriteFinished(fresh.ticket, car.time)
            assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
            assertEquals(generation, car.protocol.outputGeneration)
        }
    }

    @Test fun wifiArtworkSetUpCannotOutrunTheMetadataFirstWrite() {
        val car = Car(managedWrites = true)
        car.ready()
        val request = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()), Iap2Csm.param(26, byteArrayOf()))
        car.nowPlaying = Iap2NowPlaying(title = "first", artwork = byteArrayOf(1))
        val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x5000, request)))
        assertTrue(first.none { it.session == 2 })
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        car.nowPlaying = Iap2NowPlaying(title = "next", artwork = byteArrayOf(2))
        car.time += 100
        assertTrue(car.feed(packet(0x40, car.sequence, car.ack)).none { it.session == 2 })
        assertEquals(listOf(car.protocol.outputGeneration to write.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(write.ticket, null)
        val latest = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertEquals("next", mediaFields(listOf(latest)).getValue(0 to 1).asStringOrNull())
    }

    @Test fun wifiArtworkStartDeadlineUsesNativeArrivalTime() {
        for (elapsed in listOf(4_999L, 5_000L)) {
            val car = Car()
            car.ready()
            val setupWritten = car.time
            assertEquals(0x5001, car.message(0x5000).single().messageId)
            val arrived = setupWritten + elapsed
            val start = packet(0x40, ++car.sequence, car.ack, 2, byteArrayOf(0x80.toByte(), 1))
            car.protocol.ingest(start, arrived + 2, receivedAtMillis = arrived)
            val output = split(car.protocol.advance(arrived + 2)).filter { it.session == 2 }
            val expected = if (elapsed == 4_999L) 0xc0 else 2
            assertArrayEquals(byteArrayOf(0x80.toByte(), expected.toByte()), output.single().body)
        }
    }

    @Test fun registeredArtworkIngressDefersExpiryUntilTheWorkerReadsIt() {
        val car = Car()
        car.ready()
        val setupWritten = car.time
        car.message(0x5000)
        val timeout = setupWritten + 5_000
        assertTrue(car.protocol.artworkResponseDeadlineReached(timeout))
        val beforeIngress = car.protocol.advance(timeout, allowArtworkResponseExpiry = false)
        assertTrue(split(beforeIngress).none { it.session == 2 })
        val start = packet(0x40, ++car.sequence, car.ack, 2, byteArrayOf(0x80.toByte(), 1))
        car.protocol.ingest(start, timeout + 1, receivedAtMillis = timeout - 1)
        val output = split(car.protocol.advance(timeout + 1)).single { it.session == 2 }
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xc0.toByte()), output.body)
    }

    @Test fun nowPlayingTracksTheLastExplicitReceiveDeclaration() {
        val car = Car()
        val supported = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001)
        val withdrawn = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf())
        val title = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
        car.ready(supported)
        car.nowPlaying = Iap2NowPlaying(title = "first")
        assertEquals("first", mediaFields(car.message(0x5000, title)).getValue(0 to 1).asStringOrNull())
        assertEquals(listOf(0x1d02), car.message(0x1d01, withdrawn).map { it.messageId })
        car.nowPlaying = Iap2NowPlaying(title = "second")
        car.time += 5_100
        assertTrue(messages(split(car.protocol.advance(car.time))).none { it.messageId == 0x5001 })
        assertEquals(listOf(0x1d02), car.message(0x1d01).map { it.messageId })
        assertTrue(car.message(0x5000, title).isEmpty())
        assertEquals("second", mediaFields(car.message(0x1d01, supported)).getValue(0 to 1).asStringOrNull())
        car.message(0x1d01, withdrawn)
        car.message(0x5002)
        assertEquals(listOf(0x1d02), car.message(0x1d01, supported).map { it.messageId })
    }

    @Test fun nowPlayingWithdrawalRevokesQueuedMetadataBeforeFirstWrite() {
        val car = Car(managedWrites = true)
        car.ready(Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001))
        val title = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
        car.nowPlaying = Iap2NowPlaying(title = "pending")
        assertEquals(0x5001, car.message(0x5000, title).single().messageId)
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        car.message(0x1d01, Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e09))
        assertEquals(listOf(car.protocol.outputGeneration to write.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(write.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).none { it.messageId == 0x5001 })
    }

    @Test fun initialIncompleteDeclarationAllowsOnlyTheFirstRequestedMediaSnapshot() {
        val car = Car()
        car.ready(Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e09))
        car.nowPlaying = Iap2NowPlaying(title = "first")
        val title = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
        assertEquals("first", mediaFields(car.message(0x5000, title)).getValue(0 to 1).asStringOrNull())
        car.nowPlaying = Iap2NowPlaying(title = "second")
        car.time += 5_100
        assertTrue(messages(split(car.protocol.advance(car.time))).none { it.messageId == 0x5001 })
    }

    @Test fun wifiNowPlayingStopWithdrawsUnwrittenTextOnTheActualLink() {
        val car = Car(managedWrites = true)
        car.ready()
        car.nowPlaying = Iap2NowPlaying(title = "pending")
        val request = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
        assertEquals(0x5001, car.message(0x5000, request).single().messageId)
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x5002).isEmpty())
        assertEquals(listOf(car.protocol.outputGeneration to write.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(write.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun wifiNowPlayingOmitsArtworkUntilSetupHasQueueCapacity() {
        val car = Car()
        car.ready()
        car.allowBulkStart = false
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val hudComponents = (1..12).fold(byteArrayOf()) { body, component -> body + Iap2Csm.u16(0, component) }
        assertTrue(car.message(0x5200, hudComponents).isEmpty())
        car.nowPlaying = Iap2NowPlaying(title = "track", artwork = byteArrayOf(1))
        val request = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()), Iap2Csm.param(26, byteArrayOf()))
        val first = car.message(0x5000, request).single()
        assertEquals(0x5001, first.messageId)
        assertNull(mediaFields(listOf(first))[0 to 26])
        car.allowBulkStart = true
        val output = car.feed(packet(0x40, car.sequence, car.ack))
        car.time += 100
        val later = car.feed(packet(0x40, car.sequence, car.ack))
        val following = output + later
        val metadata = messages(following).single { it.messageId == 0x5001 }
        val id = mediaFields(listOf(metadata)).getValue(0 to 26).value.single()
        val fileIndex = following.indexOfFirst { it.session == 2 && it.body.take(2) == listOf(id, 4.toByte()) }
        assertTrue(fileIndex > following.indexOfFirst { messages(listOf(it)).any { frame -> frame.messageId == 0x5001 } })
    }

    @Test fun explicitNowPlayingSubscriptionIsHonoredThroughWifiLink() {
        val car=Car();car.nowPlaying=Iap2NowPlaying(title="track",artwork=byteArrayOf(1));car.ready()
        val output=car.feed(packet(0x40,++car.sequence,car.ack,car.controlSession,
            Iap2Csm.encode(0x5000,byteArrayOf(0,8,0,1,0,4,0,0))))
        assertTrue(output.none { it.session==2 })
        val update=messages(output).single { it.messageId==0x5001 }
        assertArrayEquals(byteArrayOf(0,9,0,1,0,5,0,0,0),update.body)
        assertTrue(car.protocol.diagnosticSummary.contains("rx_5000=1 queued_5001=1"))
    }

    @Test fun linkDiagnosticsRetainLatestFrameAfterTraceBudgetIsExhausted() {
        val car=Car();car.ready()
        repeat(140) { car.message(0x1234) }
        // Unknown messages can be silent on zero-ACK Wi-Fi. A later business reply carries the watermark.
        car.message(0x5000)
        val summary=car.protocol.diagnosticSummary
        assertTrue(summary.contains("rx_seq=${car.sequence and 255}"))
        assertTrue(summary.contains("tx_ack=${car.sequence and 255}"))
        assertTrue(summary.contains("pending=0"))
        assertTrue(car.logs.any { it.startsWith("LINK trace limit") })
    }
    @Test fun noPeerBytesStayPassiveAndDoNotFailMediaSession() {
        val logs = mutableListOf<String>()
        val p = WifiIap2Protocol("test-device", { logs += it })
        assertTrue(p.advance(1).isEmpty())
        assertEquals("WAIT_PEER", p.diagnosticPhase)
        assertTrue(p.advance(15_001).isEmpty())
        assertEquals("WAIT_PEER_LONG", p.diagnosticPhase)
        assertTrue(p.diagnosticSummary.contains("rx_5000=0 queued_5001=0"))
        assertTrue(p.advance(60_001).isEmpty())
        assertFalse(p.failed)
        assertArrayEquals(Iap2LinkEngine.MARKER, p.feed(Iap2LinkEngine.MARKER,60_002))
        assertEquals("LINK", p.diagnosticPhase)
        assertTrue(logs.any { it.startsWith("WAIT_PEER") })
    }
    @Test fun existingBluetoothStartStillInitiatesSyn() {
        val engine = Iap2LinkEngine()
        engine.start(1)
        val output = engine.takeOutput()
        assertArrayEquals(Iap2LinkEngine.MARKER, output.copyOfRange(0, 6))
        assertEquals(0x80, split(output.copyOfRange(6, output.size)).single().control)
    }
    private data class Wire(val control: Int, val seq: Int, val ack: Int, val session: Int, val body: ByteArray)
    private data class ReceivedCallCommand(val command: Iap2CallCommand, val firstIngressAtMillis: Long,
        val current: () -> Boolean)

    private fun packet(control: Int, seq: Int, ack: Int, session: Int = 0, body: ByteArray = byteArrayOf()): ByteArray {
        val len = 9 + if (body.isEmpty()) 0 else body.size + 1
        val header = byteArrayOf(0xff.toByte(), 0x5a, (len shr 8).toByte(), len.toByte(), control.toByte(), seq.toByte(), ack.toByte(), session.toByte(), 0)
        header[8] = (-header.sumOf { it.toInt() and 255 }).toByte()
        return if (body.isEmpty()) header else header + body + (-body.sumOf { it.toInt() and 255 }).toByte()
    }
    private fun split(bytes: ByteArray): List<Wire> {
        val frames = mutableListOf<Wire>()
        var offset = 0
        while (offset + 9 <= bytes.size) {
            val n = ((bytes[offset + 2].toInt() and 255) shl 8) or (bytes[offset + 3].toInt() and 255)
            require(n >= 9 && offset + n <= bytes.size)
            frames += Wire(bytes[offset + 4].toInt() and 255, bytes[offset + 5].toInt() and 255,
                bytes[offset + 6].toInt() and 255,
                bytes[offset + 7].toInt() and 255, if (n == 9) byteArrayOf() else bytes.copyOfRange(offset + 9, offset + n - 1))
            offset += n
        }
        return frames
    }
    private fun messages(frames: List<Wire>): List<Iap2Csm.Frame> {
        val parsers=mutableMapOf<Int,Iap2Csm.Parser>()
        return frames.filter { it.session != 0 }.flatMap { parsers.getOrPut(it.session){Iap2Csm.Parser()}.offer(it.body) }
    }

    private inner class Car(val window: Int = 32, val controlSession: Int = 1, val deviceName: String = "HyperCar",
        val packetLength: Int = 65535, profileId: String = "", val managedWrites: Boolean = false,
        confirmedToyotaRoute: Boolean = false, deviceUuidProfileId: String = "", bluetoothReceiver: String? = null,
        deviceId: String = "test-device", navigationGrant: ((Long, Long) -> Long?)? = null,
        trackCurrent: (Long) -> Boolean = { true },
        bmwTracks: Boolean = false,
        verifyAccessory: (ByteArray) -> MfiAccessoryProof = ::fixtureProof) {
        val logs = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        val mediaKeyAuthorizations = mutableListOf<() -> Boolean>()
        val callCommands = mutableListOf<ReceivedCallCommand>()
        val seekCommands = mutableListOf<Triple<Long, Iap2NowPlayingTrack, () -> Boolean>>()
        var authenticationOutput = emptyList<Iap2Csm.Frame>()
        var nowPlaying = Iap2NowPlaying()
        var fileSession = Iap2LinkEngine.SessionDescriptor(2, 1, 2)
        var callSample: Iap2CallSample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED)
        var communications = Iap2Communications()
        var bluetoothProfiles: Iap2BluetoothProfiles? = null
        var bluetoothSample: Iap2BluetoothProfileSample? = null
        val vehicleUpdates = mutableListOf<Iap2VehicleStatus>()
        val locationUpdates = mutableListOf<Iap2VehicleLocation?>()
        val wheelSpeedUpdates = mutableListOf<Iap2WheelSpeed?>()
        val transportReadiness = mutableListOf<Boolean>()
        var acceptReadiness = true
        var nativeReadyGeneration: Long? = null
        var autoRegisterReady = true
        var nativeCapacity = 64
        var allowBulkStart = true
        val cancelledWrites = mutableListOf<Pair<Long, Long>>()
        var navigationAllowed = false
        var navigationCue: io.github.hypercar.navigation.NavigationCue? = null
        private val managedBmw = managedWrites && profileId == "bmw_id85" &&
            deviceUuidProfileId.ifEmpty { profileId } == "bmw_id85"
        val protocol = WifiIap2Protocol(deviceId, { logs += it }, { size -> ByteArray(size) { 7 } },
            verifyAccessory = verifyAccessory, navigationEnabled = { navigationAllowed }, navigationCue = { navigationCue }, deviceName = deviceName,
            navigationGrant = navigationGrant,
            onMediaKey = { usage, _, current -> mediaKeys += usage; mediaKeyAuthorizations += current },
            trackTransportCurrent = trackCurrent,
            bmwTracks = bmwTracks,
            onSeek = { position, track, current -> seekCommands += Triple(position, track, current) },
            nowPlayingProvider = { nowPlaying }, onVehicleStatus = vehicleUpdates::add, profileId = profileId,
            onVehicleLocation = { locationUpdates.add(it) }, onWheelSpeed = { wheelSpeedUpdates.add(it) },
            callSample = {
                (callSample as? Iap2CallSample.Known)?.let {
                    if (it.startedAt == null) it.copy(startedAt = time) else it
                } ?: callSample
            }, callClock = { time }, onCallCommand = { command, firstIngressAtMillis, current ->
                callCommands += ReceivedCallCommand(command, firstIngressAtMillis, current)
            },
            onTransportReady = { ready, _ ->
                transportReadiness.add(ready)
                !ready || acceptReadiness
            }, transportCapacity = { nativeCapacity }, allowBulkStart = { allowBulkStart },
            cancelPendingWrite = { generation, ticket -> cancelledWrites += generation to ticket },
            socketWriteFeedback = managedWrites, confirmedToyotaRoute = confirmedToyotaRoute, deviceUuidProfileId = deviceUuidProfileId,
            bluetoothReceiver = bluetoothReceiver, bluetoothProfiles = { generation ->
                val sample = bluetoothSample
                if (sample == null) bluetoothProfiles else sample.forGeneration(generation, time * 1_000_000)
            },
            communicationsSampler = Iap2CommunicationsSampler(read = { communications },
                submit = Runnable::run, clock = { time }, simRevision = { 0L }),
            transportBarrierReached = { nativeReadyGeneration == it })
        var sequence = 86
        var ack = 0
        var time = 1L
        private var writtenSynAck = 0L
        val commandSizes = mutableListOf<List<Int>>()
        fun feed(bytes: ByteArray, eventChannel: Boolean? = null): List<Wire> {
            val commands = WifiIap2Framing.split(protocol.feed(bytes, time++, writtenSynAck, eventChannel))
            commandSizes += commands.map { it.size }
            if (autoRegisterReady) protocol.outputEnqueued()
            return commands.flatMap { split(it) }.also { out -> out.lastOrNull()?.let { ack=it.seq } }
        }
        fun start(configure: (Iap2LinkEngine.SynchronizationPayload) -> Iap2LinkEngine.SynchronizationPayload = { it }): List<Iap2Csm.Frame> {
            val echo = protocol.feed(Iap2LinkEngine.MARKER, time++)
            assertArrayEquals(if (audi) byteArrayOf() else Iap2LinkEngine.MARKER, echo)
            val sync = Iap2LinkEngine.SynchronizationPayload(window, packetLength, 0, 0, 0, 0,
                listOf(Iap2LinkEngine.SessionDescriptor(controlSession, 0, 2), fileSession))
            val syn = packet(0x80, sequence, 0, body = configure(sync).encode())
            assertTrue(feed(syn.copyOfRange(0, 6)).isEmpty())
            val answer = feed(syn.copyOfRange(6, syn.size)).single()
            assertEquals(0xc0, answer.control)
            assertEquals(32, answer.body[1].toInt())
            if (managedWrites) writtenSynAck = protocol.takeSocketWrites().single().ticket
            return messages(feed(packet(0x40, sequence, ack)))
        }
        private val audi = profileId == "audi_mib3"
        fun message(id: Int, body: ByteArray = byteArrayOf()): List<Iap2Csm.Frame> =
            messages(feed(packet(0x40, ++sequence, ack, controlSession, Iap2Csm.encode(id, body))))
        fun ready(identificationBody: ByteArray = byteArrayOf(), beforeChallenge: () -> Unit = {},
            expectTransportIdentifier: Boolean = false,
            beforeIdentification: () -> Unit = {}) {
            assertEquals(listOf(0x1d00), start().map { it.messageId })
            beforeIdentification()
            val identification = message(0x1d01, identificationBody)
            assertEquals(listOf(0x1d02, 0xaa00), identification.map { it.messageId })
            assertTrue(identification.last().body.isEmpty()) // CatPlay default: request certificate, not serial.
            assertEquals(listOf(0xaa00), message(0xaa06).map { it.messageId })
            val challenge = message(0xaa01, Iap2Csm.param(0, byteArrayOf(1, 2, 3))).single()
            assertEquals(0xaa02, challenge.messageId)
            assertEquals(32, Iap2Csm.parseParams(challenge.body).single().value.size)
            if (managedBmw) protocol.socketWriteFinished(protocol.takeSocketWrites().single().ticket, time)
            beforeChallenge()
            val greetings = message(0xaa03, Iap2Csm.param(0, ByteArray(64) { 9 })).toMutableList()
            if (managedWrites && greetings.any { it.messageId == 0xa100 }) {
                val start = protocol.takeSocketWrites().single { it.cancellable }
                protocol.socketWriteFinished(start.ticket, time)
                greetings += messages(feed(packet(0x40, sequence, ack)))
            }
            authenticationOutput = greetings
            val transportIds = if (expectTransportIdentifier) listOf(0x4e0e) else emptyList()
            assertEquals(listOf(0xaa05, 0x4e0c, 0x4e0a) + transportIds + listOf(0x4e09, 0x4e0b),
                greetings.filterNot { it.messageId in listOf(0x5201, 0xa100, 0xfffa) }.map { it.messageId })
            val name = Iap2Csm.parseParams(greetings.single { it.messageId == 0x4e09 }.body).single()
            assertEquals(deviceName, name.asStringOrNull())
            assertFalse(protocol.failed)
        }
    }

    @Test fun wildlanderPausesOnlyLibraryUpdatesAfterThisLinksIdentification() {
        val identity = Iap2Csm.string(Iap2Messages.IDENT_NAME, "TOYOTA") +
            Iap2Csm.string(Iap2Messages.IDENT_MODEL, "CAR MULTIMEDIA") +
            Iap2Csm.string(Iap2Messages.IDENT_MANUFACTURER, "Shenzhen Hangsheng Electronics Co., Ltd")
        val request = Iap2Csm.string(0, Iap2MediaLibrary.identifier) + Iap2Csm.param(5, byteArrayOf())
        for (profile in listOf("toyota_wildlander", "generic")) {
            val car = Car(profileId = profile, confirmedToyotaRoute = true)
            car.ready(identity)
            assertTrue(car.protocol.ready)
            assertEquals(listOf(0x4c01), car.message(0x4c00).map { it.messageId })
            val expected = if (profile == "toyota_wildlander") emptyList() else listOf(0x4c04)
            assertEquals(expected, car.message(0x4c03, request).map { it.messageId })
            assertTrue(car.protocol.ready)
        }
    }

    @Test fun wildlanderConfirmationStopsAnUnwrittenLibraryReplyAndLetsAStartedReplyFinish() {
        for (wroteFirstFragment in listOf(false, true)) {
            val car = Car(profileId = "toyota_wildlander", packetLength = 58, managedWrites = true)
            car.ready()
            val identity = Iap2Csm.string(0, "WILDLANDER") + Iap2Csm.string(1, "CAR MULTIMEDIA") +
                Iap2Csm.string(2, "Shenzhen Hangsheng Electronics Co., Ltd")
            val request = Iap2Csm.string(0, Iap2MediaLibrary.identifier) + Iap2Csm.param(4, byteArrayOf())
            val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x4c03, request)))
            val ticket = car.protocol.takeSocketWrites().single { it.cancellable }.ticket
            val generation = car.protocol.outputGeneration
            assertTrue(car.protocol.canStartLiveWrite(generation, ticket))
            if (wroteFirstFragment) car.protocol.socketWriteFinished(ticket, car.time)
            val update = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x1d01, identity)))
            assertFalse(car.protocol.canStartLiveWrite(generation, ticket))
            if (!wroteFirstFragment) {
                assertTrue(generation to ticket in car.cancelledWrites)
                car.protocol.socketWriteFinished(ticket, null, sourceRevoked = true)
            }
            val tail = car.feed(packet(0x40, car.sequence, car.ack))
            val sent = messages((if (wroteFirstFragment) first else emptyList()) + update + tail)
            assertEquals(if (wroteFirstFragment) 1 else 0, sent.count { it.messageId == 0x4c04 })
            assertTrue(sent.any { it.messageId == 0x1d02 })
            assertTrue(car.message(0x4c03, request).isEmpty())
        }
    }

    @Test fun controlV1AuthenticatesBeforeIdentificationAndThenHonorsEarlySubscriptions() {
        val car = Car()
        val request = car.start { it.copy(sessions = it.sessions.map { session ->
            if (session.kind == 0) session.copy(version = 1) else session
        }) }.single()
        assertEquals(0xaa00, request.messageId)
        assertTrue(request.body.isEmpty())
        assertTrue(car.message(0x1d01).isEmpty())
        assertTrue(car.message(0x4154).isEmpty())

        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        assertEquals(listOf(0xaa05, 0x1d00), car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).map { it.messageId })
        assertFalse(car.protocol.ready)
        assertEquals("IDENTIFICATION", car.protocol.diagnosticPhase)

        val vehicleAndCallMessages = Iap2Csm.u16(6, 0xa101) +
            Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0xa1.toByte(), 0, 0x41, 0x55))
        val identified = car.message(0x1d01, vehicleAndCallMessages + vehicleComponent(3)).map { it.messageId }
        assertEquals(listOf(0x1d02, 0x4e0c, 0xa100, 0x4e0a, 0x4e09, 0x4e0b, 0x4155), identified)
        assertTrue(car.protocol.ready)
        assertEquals(listOf(0x1d02), car.message(0x1d01, vehicleAndCallMessages + vehicleComponent(3)).map { it.messageId })
        assertTrue(car.protocol.ready)

        assertEquals(listOf(0x1d00), car.start().map { it.messageId })
        assertFalse(car.protocol.ready)
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })
    }

    @Test fun controlV1RemembersAnExplicitMediaWithdrawalThroughAnOmittedFinalList() {
        val car = Car()
        car.start { it.copy(sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        car.message(0x1d01, Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001))
        car.message(0x5000)
        car.message(0x1d01, Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf()))
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        val identified = car.message(0x1d01)
        assertTrue(car.protocol.ready)
        assertTrue(identified.none { it.messageId == 0x5001 })
        assertTrue(car.message(0x5000).isEmpty())
        assertTrue(car.message(0x1d01, Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001)).any { it.messageId == 0x5001 })
    }

    @Test fun controlV1RejectsMalformedIdentificationAfterAuthentication() {
        val car = Car()
        car.start { it.copy(sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))

        val truncated = Iap2Csm.string(0, "Accessory").dropLast(1).toByteArray()
        assertTrue(car.message(0x1d01, truncated).isEmpty())
        assertTrue(car.protocol.failed)
        assertFalse(car.protocol.ready)
    }

    @Test fun authenticationAcknowledgesValidUpdatesBeforeApplyingTheLatestSubscriptions() {
        val car = Car(profileId = "bmw_id85")
        car.start()
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01, vehicleMessages).map { it.messageId })
        assertTrue(car.message(0x1d01, vehicleMessages + vehicleComponent(3)).isEmpty())
        val conflicting = vehicleMessages + Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x10db)
        assertTrue(car.message(0x1d01, conflicting).isEmpty())
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        val response = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64))) +
            Iap2Csm.encode(0x1d01, vehicleMessages + vehicleComponent(4))

        val output = messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, response)))

        assertEquals(listOf(0xaa05, 0x1d02, 0x1d02, 0x4e0c, 0xa100, 0x4e0a, 0x4e09, 0x4e0b),
            output.map { it.messageId })
        assertEquals(listOf(4), Iap2Csm.parseParams(output.single { it.messageId == 0xa100 }.body).map { it.id })
    }

    @Test fun controlV1DoesNotUseAPreRequestIdentificationWhoseLastFragmentAcknowledgesTheRequest() {
        val car = Car(profileId = "bmw_id85")
        car.start { it.copy(sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        assertTrue(car.message(0x1d01, vehicleMessages + vehicleComponent(3)).isEmpty())
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val delayed = Iap2Csm.encode(0x1d01, vehicleMessages + vehicleComponent(3))
        val authAndFirstFragment = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64))) + delayed.copyOfRange(0, 8)
        assertEquals(listOf(0xaa05, 0x1d02, 0x1d00),
            messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, authAndFirstFragment))).map { it.messageId })

        val oldReply = messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, delayed.copyOfRange(8, delayed.size))))
        assertEquals(listOf(0x1d02), oldReply.map { it.messageId })
        assertFalse(car.protocol.ready)

        val currentReply = car.message(0x1d01, vehicleMessages + vehicleComponent(4))
        assertEquals(listOf(4), Iap2Csm.parseParams(currentReply.single { it.messageId == 0xa100 }.body).map { it.id })
        assertTrue(car.protocol.ready)
    }

    @Test fun controlV1UsesCurrentAckAfterDiscardingAnInvalidCsmPrefix() {
        val car = Car(profileId = "bmw_id85")
        car.start { it.copy(sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 1))) }
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val authAndInvalidPrefix = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64))) +
            byteArrayOf(0x40, 0x40, 0, 0)
        assertEquals(listOf(0xaa05, 0x1d00),
            messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, authAndInvalidPrefix))).map { it.messageId })

        val reply = car.message(0x1d01, vehicleMessages + vehicleComponent(4))

        assertTrue(car.protocol.ready)
        assertEquals(listOf(4), Iap2Csm.parseParams(reply.single { it.messageId == 0xa100 }.body).map { it.id })
    }

    @Test fun nonControlVersionOneDoesNotChangeIdentificationOrder() {
        for (controlVersion in listOf(0, 2, 3)) {
            val car = Car(controlSession = 10)
            val initial = car.start { sync ->
                sync.copy(sessions = listOf(
                    Iap2LinkEngine.SessionDescriptor(10, 0, controlVersion),
                    Iap2LinkEngine.SessionDescriptor(2, 1, 1),
                ))
            }
            assertEquals(listOf(0x1d00), initial.map { it.messageId })
        }
    }

    @Test fun audiMib3TracksAckAndResponseSeparatelyForItsSelectedChallenge() {
        val car = Car(profileId = "audi_mib3")
        car.start()
        car.message(0x1d01)
        val previousAck = car.ack
        val challenge = car.message(0xaa01, Iap2Csm.param(0, ByteArray(908) { 1 })).single()
        assertEquals(0xaa02, challenge.messageId)
        assertArrayEquals(ByteArray(20) { 7 }, Iap2Csm.parseParams(challenge.body).single().value)
        val challengeSequence = car.ack
        car.feed(packet(0x40, car.sequence, previousAck))
        car.feed(packet(0x40, car.sequence, (challengeSequence + 1) and 255))
        assertTrue(car.protocol.diagnosticSummary.contains("aa02_ack=false aa03_rx=false"))
        repeat(2) { car.feed(packet(0x40, car.sequence, challengeSequence)) }
        assertTrue(car.protocol.diagnosticSummary.contains("aa02_ack=true aa03_rx=false"))
        assertEquals(1, car.logs.count { "AUTH AA02 cumulative ACK" in it })
        val output = car.message(0xaa03, Iap2Csm.param(0, ByteArray(128)))
        assertEquals(0xaa05, output.first().messageId)
        assertTrue(car.protocol.diagnosticSummary.contains("aa02_ack=true aa03_rx=true"))
    }

    @Test fun legacyRsaAccessoryUsesTwentyByteWifiChallengeAndStillMustProvePossession() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi2-leaf.der")!!.use { it.readBytes() }
        val car = Car(profileId = "bmw_id85", managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
        car.start()
        car.message(0x1d01)
        val request = car.message(0xaa01, Iap2Csm.param(0, leaf)).single()
        assertEquals(0xaa02, request.messageId)
        assertEquals(20, Iap2Csm.parseParams(request.body).single().value.size)
        car.protocol.takeSocketWrites().forEach { car.protocol.socketWriteFinished(it.ticket, car.time) }
        assertEquals(listOf(0xaa04), car.message(0xaa03, Iap2Csm.param(0, ByteArray(128))).map { it.messageId })
        assertTrue(car.logs.any { "algorithm=RSA-PKCS1-SHA1" in it && "certificateFp=" in it })
        assertTrue(car.logs.any { "signatureBytes=128 expectedSignatureBytes=128" in it })
        assertTrue(car.logs.any { it.startsWith("AUTH AA03 stage=challenge_signature") && "result=rejected" in it })
        assertFalse(car.protocol.ready)
        assertFalse(car.transportReadiness.contains(true))
    }

    @Test fun legacyEcLeafStillRequiresTheCurrentWifiChallenge() {
        val car = Car(profileId = "generic", managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
        car.start()
        car.message(0x1d01)
        val request = car.message(0xaa01, Iap2Csm.param(0, mfi3SignedDataFixture(legacy = true))).single()
        assertEquals(0xaa02, request.messageId)
        assertEquals(32, Iap2Csm.parseParams(request.body).single().value.size)
        car.protocol.takeSocketWrites().forEach { car.protocol.socketWriteFinished(it.ticket, car.time) }
        val reply = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64) { 1 }))
        assertEquals(listOf(0xaa04), reply.map { it.messageId })
        assertFalse(car.protocol.ready)
        assertFalse(car.transportReadiness.contains(true))
    }

    @Test fun wifiRejectsTrailingDataEvenWhenThePkcs7LeafIsReadable() {
        val car = Car(profileId = "bmw_id85", managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
        car.start()
        car.message(0x1d01)
        val messages = car.message(0xaa01, Iap2Csm.param(0, mfi3SignedDataFixture() + ByteArray(4)))
        assertEquals(listOf(0xaa04), messages.map { it.messageId })
        assertTrue(car.logs.any { "AUTH AA01 stage=certificate_parse" in it && "innerX509=parsed" in it &&
            "derTailBytes=4" in it && "derTail=zero" in it })
        assertFalse(car.protocol.ready)
    }

    @Test fun untrustedCertificateOrWrongSignatureSendsAa04BeforeClosingWifi() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        for (profile in listOf("bmw_id85", "generic")) {
            for (certificate in listOf(ByteArray(leaf.size), leaf)) {
                val car = Car(profileId = profile, managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
                car.start()
                car.message(0x1d01)
                val request = car.message(0xaa01, Iap2Csm.param(0, certificate))
                val replies = if (request.any { it.messageId == 0xaa02 }) {
                    car.protocol.takeSocketWrites().forEach { car.protocol.socketWriteFinished(it.ticket, car.time) }
                    car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
                } else request
                assertEquals(listOf(0xaa04), replies.map { it.messageId })
                assertTrue(replies.single().body.isEmpty())
                assertFalse(car.protocol.failed)
                assertFalse(car.protocol.ready)
                val failure = car.protocol.takeSocketWrites().single()
                assertTrue(car.message(0xaa01, Iap2Csm.param(0, leaf)).isEmpty())
                assertTrue(car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
                assertFalse(car.protocol.failed)
                car.protocol.socketWriteFinished(failure.ticket, car.time)
                assertTrue(car.protocol.advance(car.time).isEmpty())
                assertTrue(car.protocol.failed)
                assertFalse(car.protocol.ready)
                assertFalse(car.transportReadiness.contains(true))
            }
        }
    }

    @Test fun wifiAuthenticationFailureClosesWhenAa04WriteNeverCompletes() {
        val car = Car(managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
        car.start()
        car.message(0x1d01)
        val failureTime = car.time
        assertEquals(listOf(0xaa04), car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).map { it.messageId })
        assertTrue(car.protocol.advance(failureTime + 749).isEmpty())
        assertFalse(car.protocol.failed)
        assertTrue(car.protocol.advance(failureTime + 750).isEmpty())
        assertTrue(car.protocol.failed)
        assertFalse(car.protocol.ready)
    }

    @Test fun wifiAuthenticationFailureUsesTheLinkWindowAndRetiresWithItsGeneration() {
        val car = Car(window = 1, managedWrites = true, verifyAccessory = Mfi3AccessoryVerifier::proof)
        car.start { it.copy(acknowledgementTimeoutMillis = 73) }
        assertEquals(listOf(0x1d02), car.message(0x1d01).map { it.messageId })
        val identificationAck = car.ack
        assertEquals(listOf(0xaa00), messages(car.feed(packet(0x40, car.sequence, identificationAck))).map { it.messageId })
        val certificateRequestAck = car.ack
        val untrustedCertificate = Iap2Csm.encode(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        assertTrue(messages(car.feed(packet(0x40, ++car.sequence, identificationAck, car.controlSession,
            untrustedCertificate))).isEmpty())
        assertTrue(car.protocol.takeSocketWrites().isEmpty())

        val reply = car.feed(packet(0x40, car.sequence, certificateRequestAck))
        assertEquals(listOf(0xaa04), messages(reply).map { it.messageId })
        val oldFailure = car.protocol.takeSocketWrites().single()
        val oldGeneration = car.protocol.outputGeneration
        assertEquals(listOf(0x1d00), car.start().map { it.messageId })
        assertEquals(oldGeneration + 1, car.protocol.outputGeneration)
        car.protocol.socketWriteFinished(oldFailure.ticket, car.time)
        car.protocol.advance(car.time + 750)
        assertFalse(car.protocol.failed)
        assertFalse(car.protocol.ready)
    }

    @Test fun bmwMgu103CertificateSelects20BytesAndWaitsForAa03BeforeAa05() {
        val car = Car(profileId = "bmw_id85")
        assertEquals(listOf(0x1d00), car.start().map { it.messageId })
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })

        val challenge = car.message(0xaa01, Iap2Csm.param(0, ByteArray(908) { 1 })).single()
        assertEquals(0xaa02, challenge.messageId)
        assertArrayEquals(ByteArray(20) { 7 }, Iap2Csm.parseParams(challenge.body).single().value)
        assertTrue(car.logs.any { "certificateParamBytes=912 challengeBytes=20" in it })
        assertTrue(car.feed(packet(0x40, car.sequence, car.ack)).isEmpty())
        assertEquals("CHALLENGE", car.protocol.diagnosticPhase)

        val output = car.message(0xaa03, Iap2Csm.param(0, ByteArray(128) { 9 }))
        assertEquals(listOf(0xaa05), output.filter { it.messageId == 0xaa05 }.map { it.messageId })
        assertEquals(0xaa05, output.first().messageId)
        assertTrue(car.protocol.ready)
    }

    @Test fun bmwChallengeResponseCannotUseAnAckFromLaterInTheIngressBatch() {
        val car = Car(profileId = "bmw_id85")
        car.start()
        car.message(0x1d01)
        val previousAck = car.ack
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val challengeAck = car.ack
        val signed = Iap2Csm.param(0, ByteArray(64))
        val staleResponse = packet(0x40, ++car.sequence, previousAck, car.controlSession, Iap2Csm.encode(0xaa03, signed))
        val laterAck = packet(0x40, car.sequence, challengeAck)

        assertTrue(messages(car.feed(staleResponse + laterAck)).none { it.messageId == 0xaa05 })
        assertFalse(car.protocol.ready)
        assertEquals(0xaa05, car.message(0xaa03, signed).first().messageId)
    }

    @Test fun bmwChallengeResponseWaitsForTheFinalChallengeSocketWrite() {
        val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", managedWrites = true)
        car.start()
        car.message(0x1d01)
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val writes = car.protocol.takeSocketWrites()
        val signed = Iap2Csm.param(0, ByteArray(64))

        assertTrue(car.message(0xaa03, signed).none { it.messageId == 0xaa05 })
        assertFalse(car.protocol.ready)
        assertTrue(car.logs.any { it.startsWith("AUTH AA03 deferred reason=await_aa02_write") })
        assertFalse(car.logs.any { it.startsWith("AUTH AA03 signature=verified") })
        car.protocol.socketWriteFinished(writes.single().ticket, car.time)
        assertEquals(0xaa05, messages(split(car.protocol.advance(car.time))).first().messageId)
        assertTrue(car.logs.any { it.startsWith("AUTH AA02 write confirmed") })
        assertTrue(car.logs.any { it.startsWith("AUTH AA03 signature=verified") })
    }

    @Test fun motorcycleUsingBmwProtocolRetainsItsChallengeResponseCompatibility() {
        val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "motorcycle_generic", managedWrites = true)
        car.start()
        car.message(0x1d01)
        val previousAck = car.ack
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val signed = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64)))

        assertEquals(0xaa05, messages(car.feed(packet(0x40, ++car.sequence, previousAck, car.controlSession, signed)))
            .first().messageId)
    }

    @Test fun wifiChallengeUsesTheSameCertificateBoundaryAcrossProfiles() {
        for (profile in listOf("", "generic", "bmw_id85", "bmw_id6", "bmw_id9", "audi_mib3",
            "mercedes_mbux", "volkswagen_mib", "winplay")) {
            for ((certificateBytes, challengeBytes) in listOf(640 to 32, 641 to 20)) {
                val car = Car(profileId = profile)
                car.start()
                car.message(0x1d01)
                val body = Iap2Csm.param(0, ByteArray(certificateBytes) { 1 })
                val challenge = car.message(0xaa01, body).single()
                assertEquals(0xaa02, challenge.messageId)
                assertEquals("$profile certificate=$certificateBytes", challengeBytes,
                    Iap2Csm.parseParams(challenge.body).single().value.size)
            }
        }
    }

    @Test fun wifiChallengeCountsOnlyTheCertificateParameter() {
        val car = Car(profileId = "bmw_id85")
        car.start()
        car.message(0x1d01)
        val body = Iap2Csm.param(1, ByteArray(400) { 1 }) + Iap2Csm.param(0, ByteArray(608) { 1 })
        val challenge = car.message(0xaa01, body).single()
        assertEquals(0xaa02, challenge.messageId)
        assertArrayEquals(ByteArray(32) { 7 }, Iap2Csm.parseParams(challenge.body).single().value)
        assertTrue(car.logs.any { "certificateParamBytes=612 challengeBytes=32" in it })
    }

    @Test fun audiMib3DetectWaitsForFirstScreenSetupAndDoesNotRepeatOnRebuild() {
        val car = Car(profileId = "audi_mib3")
        assertTrue(car.protocol.feed(Iap2LinkEngine.MARKER, car.time++).isEmpty())
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        car.protocol.screenSetupAccepted()
        var attempts = 0
        assertFalse(car.protocol.tryQueueStartupDetect { attempts++; false })
        assertEquals(1, attempts)
        assertTrue(car.protocol.tryQueueStartupDetect { true })
        assertArrayEquals(Iap2LinkEngine.MARKER, car.protocol.feed(Iap2LinkEngine.MARKER, car.time++))
        car.protocol.screenSetupAccepted()
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        val reinvited = Car(profileId = "audi_mib3")
        assertFalse(reinvited.protocol.tryQueueStartupDetect { true })
        reinvited.protocol.screenSetupAccepted()
        assertTrue(reinvited.protocol.tryQueueStartupDetect { true })
    }

    @Test fun audiDetectSplitAcrossSetupReplacesTheStartupProbeAndDoesNotRestartSyn() {
        val car = Car(profileId = "audi_mib3")
        val marker = Iap2LinkEngine.MARKER
        assertTrue(car.protocol.feed(marker.copyOf(3), car.time++).isEmpty())
        car.protocol.screenSetupAccepted()
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        assertArrayEquals(marker, car.protocol.feed(marker.copyOfRange(3, marker.size), car.time++))
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        val sync = Iap2LinkEngine.SynchronizationPayload(5, 2048, 3000, 30, 700, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        val response = car.feed(packet(0x80, car.sequence, 0, body = sync.encode())).single()
        assertTrue(car.protocol.feed(marker, car.time++).isEmpty())
        assertEquals(listOf(0x1d00), messages(car.feed(packet(0x40, car.sequence, response.seq))).map { it.messageId })
    }

    @Test fun audiMib3KeepsAnEarlySynSplitAcrossScreenSetupWithoutSendingDetect() {
        val car = Car(profileId = "audi_mib3")
        val sync = Iap2LinkEngine.SynchronizationPayload(5, 2048, 3000, 30, 700, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        val syn = packet(0x80, car.sequence, 0, body = sync.encode())
        assertTrue(car.feed(syn.copyOfRange(0, 6)).isEmpty())
        car.protocol.screenSetupAccepted()
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        val response = car.feed(syn.copyOfRange(6, syn.size)).single()
        assertEquals(0xc0, response.control)
        assertFalse(car.protocol.tryQueueStartupDetect { true })
        assertEquals(listOf(0x1d00), messages(car.feed(packet(0x40, car.sequence, response.seq))).map { it.messageId })
        car.protocol.screenSetupAccepted()
        assertFalse(car.protocol.tryQueueStartupDetect { true })
    }

    @Test fun audiMib3ProcessesDetectAndSynFromTheSameReadBeforeScreenSetup() {
        val car = Car(profileId = "audi_mib3")
        val sync = Iap2LinkEngine.SynchronizationPayload(5, 2048, 3000, 30, 700, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        val syn = packet(0x80, car.sequence, 0, body = sync.encode())
        val response = car.feed(Iap2LinkEngine.MARKER + syn).single()
        assertEquals(0xc0, response.control)
        car.protocol.screenSetupAccepted()
        assertFalse(car.protocol.tryQueueStartupDetect { true })
    }

    @Test fun audiMib3RecordsResponseEvenWhenItDoesNotCoverChallengeSequence() {
        val car = Car(profileId = "audi_mib3")
        car.start()
        car.message(0x1d01)
        val previousAck = car.ack
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        val signed = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(128)))
        val response = car.feed(packet(0x40, ++car.sequence, previousAck, car.controlSession, signed))
        assertEquals(0xaa05, messages(response).first().messageId)
        assertTrue(car.protocol.diagnosticSummary.contains("aa02_ack=false aa03_rx=true"))
    }

    private val vehicleMessages = Iap2Csm.u16(6, 0xa101) + Iap2Csm.u16(7, 0xa100)
    private val receivesWifiConfigurationRequest = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5702)
    private val vehicleMessagesWithWifiRequest = Iap2Csm.u16(6, 0xa101) +
        Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0xa1.toByte(), 0, 0x57, 0x02))

    private val locationMessages = Iap2Csm.u16(6, 0xfffb) +
        Iap2Csm.param(7, byteArrayOf(0xff.toByte(), 0xfa.toByte(), 0xff.toByte(), 0xfc.toByte()))

    private fun locationComponent(vararg flags: Int) = Iap2Csm.group(22,
        Iap2Csm.u16(0, 3), Iap2Csm.string(1, "CinemoGPSComponent"),
        *flags.map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())

    @Test fun locationRequestsOnlyDeclaredNmeaAfterAuthenticationAndStopsOnWithdrawal() {
        val car = Car()
        val declaration = locationMessages + locationComponent(17, 18, 20)
        car.ready(declaration)
        val start = car.authenticationOutput.single { it.messageId == 0xfffa }
        assertArrayEquals(byteArrayOf(0, 4, 0, 1, 0, 4, 0, 2, 0, 4, 0, 4), start.body)
        assertTrue(car.authenticationOutput.indexOf(start) > car.authenticationOutput.indexOfFirst { it.messageId == 0xaa05 })
        assertEquals(listOf(0x1d02), car.message(0x1d01, declaration).map { it.messageId })
        val stop = car.message(0x1d01, locationMessages).single { it.messageId == 0xfffc }
        assertTrue(stop.body.isEmpty())
        assertEquals(listOf(0x1d02), car.message(0x1d01, locationMessages).map { it.messageId })
    }

    @Test fun locationWaitsForTheCurrentStartToBeWrittenAndAcknowledged() {
        val car = Car(managedWrites = true)
        car.ready()
        val declaration = Iap2Csm.encode(0x1d01, locationMessages + locationComponent(17))
        val start = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, declaration)).last()
        assertEquals(0xfffa, messages(listOf(start)).single().messageId)
        val fix = Iap2Csm.string(0, "\$GPGGA,225833.00,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,*6F")
        fun update(ack: Int) = car.feed(packet(0x40, ++car.sequence, ack, car.controlSession, Iap2Csm.encode(0xfffb, fix)))
        update((start.seq - 1) and 255)
        assertTrue(car.locationUpdates.isEmpty())
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(write.ticket, car.time)
        update((start.seq - 1) and 255)
        assertTrue(car.locationUpdates.isEmpty())
        update(start.seq)
        assertNotNull(car.locationUpdates.single())
    }

    @Test fun lateFirstLocationAfterCumulativeAckSurvivesSequenceWrap() {
        val car = Car()
        val declaration = locationMessages + locationComponent(17)
        car.ready(declaration)
        val start = car.ack
        repeat(192) {
            assertEquals(listOf(0x1d02), car.message(0x1d01, declaration).map { it.messageId })
        }
        assertEquals(192, (car.ack - start) and 255)
        val fix = Iap2Csm.string(0, "\$GPGGA,225833.00,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,*6F")
        car.message(0xfffb, fix)
        assertNotNull(car.locationUpdates.singleOrNull())
    }

    @Test fun locationIgnoresSamplesThatExpiredInIngress() {
        val car = Car()
        car.ready(locationMessages + locationComponent(17, 20))
        val fix = Iap2Csm.string(0, "\$GPGGA,225833.00,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,*6F")
        val speed = Iap2Csm.string(0, "\$PASCD,1.000,C,R,0,2,0.00,1.500,0.25,1.250*50\r\n")
        val arrived = car.time
        val queued = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0xfffb, fix + speed))
        car.protocol.ingest(queued, arrived + 10_000, receivedAtMillis = arrived)
        assertTrue(car.locationUpdates.isEmpty())
        assertTrue(car.wheelSpeedUpdates.isEmpty())
        car.time = arrived + 10_001
        car.message(0xfffb, fix + speed)
        assertEquals(car.time - 1, car.locationUpdates.single()?.receivedAtMillis)
        assertEquals(car.time - 1, car.wheelSpeedUpdates.single()?.receivedAtMillis)
    }

    @Test fun locationNeedsCompleteDeclarationsInBothDirections() {
        val component = locationComponent(17, 18)
        val incomplete = listOf(locationMessages, component, Iap2Csm.u16(6, 0xfffb) + component,
            Iap2Csm.u16(7, 0xfffa) + Iap2Csm.u16(6, 0xfffb) + component,
            locationMessages + locationComponent(19), locationMessages + component + component)
        for (identity in incomplete) {
            val car = Car()
            car.ready(identity)
            assertTrue(car.authenticationOutput.none { it.messageId == 0xfffa })
        }
    }

    @Test fun declaredWheelSpeedWorksWithoutGnssAndClearsOnExpiryOrWithdrawal() {
        val car = Car()
        val speed = Iap2Csm.string(0, "\$PASCD,1.000,C,R,0,2,0.00,1.500,0.25,1.250*50\r\n")
        val declaration = locationMessages + locationComponent(20)
        car.ready(declaration) { car.message(0xfffb, speed) }
        assertTrue(car.wheelSpeedUpdates.isEmpty())
        assertArrayEquals(Iap2Csm.param(4, byteArrayOf()), car.authenticationOutput.single { it.messageId == 0xfffa }.body)

        for (sentence in listOf("\$PASCD,1.000,C,R,0,2,0.00,1.500,0.25,1.250*00",
            "\$PASCD,1.000,C,R,0,3,0.00,1.500,0.25,1.250*51", "\$PASCD,1.000,C,R,0,2,0.25,1.500,0.00,1.250*50",
            "\$PASCD,1.000,C,R,0,1,0.00,-1.250*4D", "\$PASCD,1.000,C,R,0,99,0.00,1.250*51")) {
            car.message(0xfffb, Iap2Csm.string(0, sentence))
        }
        assertTrue(car.wheelSpeedUpdates.isEmpty())
        car.message(0xfffb, speed)
        val latest = checkNotNull(car.wheelSpeedUpdates.single())
        assertEquals(1.250, latest.metersPerSecond, 0.0)
        assertEquals('R', latest.gear)
        assertEquals(1_250L, latest.sampleTimeMillis)
        assertTrue(car.locationUpdates.isEmpty())
        assertTrue(car.logs.any { "fixValid=false wheelSpeedValid=true wheelSpeedMps=1.25" in it })
        assertFalse(car.logs.any { "PASCD," in it })
        car.time += 5_001
        car.protocol.advance(car.time)
        assertNull(car.wheelSpeedUpdates.last())

        car.message(0xfffb, speed)
        car.message(0x1d01, locationMessages + locationComponent(17))
        assertNull(car.wheelSpeedUpdates.last())
        val count = car.wheelSpeedUpdates.size
        car.message(0xfffb, speed)
        assertEquals(count, car.wheelSpeedUpdates.size)
    }

    @Test fun gnssInvalidationAndWheelSpeedExpiryAreIndependent() {
        val car = Car()
        val speed = Iap2Csm.string(0, "\$PASCD,17877.092,C,P,0,2,0.00,0.000,0.16,0.000*54\r\n")
        val fix = Iap2Csm.string(0, "\$GPGGA,225833.00,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,*6F")
        car.ready(locationMessages + locationComponent(17, 18, 20))
        car.message(0xfffb, fix + speed)
        assertNotNull(car.locationUpdates.last())
        val parked = checkNotNull(car.wheelSpeedUpdates.last())
        assertEquals(0.0, parked.metersPerSecond, 0.0)
        assertEquals('P', parked.gear)
        assertEquals(17_877_252L, parked.sampleTimeMillis)
        assertNotNull(parked.subscription)
        assertSame(parked.subscription, car.locationUpdates.last()?.subscription)
        car.message(0xfffb, Iap2Csm.string(0, "\$GPRMC,225834.00,V,,,,,,,060813,,,N*7B"))
        assertNull(car.locationUpdates.last())
        assertNotNull(car.wheelSpeedUpdates.last())
        car.message(0xfffb, fix)
        assertSame(parked.subscription, car.locationUpdates.last()?.subscription)
        car.time += 5_001
        car.protocol.advance(car.time)
        assertNull(car.wheelSpeedUpdates.last())
        assertNotNull(car.locationUpdates.last())

        car.message(0xfffb, speed)
        car.ready(locationMessages + locationComponent(17))
        assertNull(car.wheelSpeedUpdates.last())
        assertNull(car.locationUpdates.last())
        car.message(0xfffb, fix)
        assertNotSame(parked.subscription, checkNotNull(car.locationUpdates.last()).subscription)
    }

    private fun sentence(payload: String): ByteArray {
        val checksum = payload.fold(0) { sum, char -> sum xor char.code }
        return Iap2Csm.string(0, "\$$payload*" + checksum.toString(16).padStart(2, '0'))
    }

    @Test fun lateReverseCannotReplaceAPendingStopBeforeCollection() {
        val car = Car()
        car.ready(locationMessages + locationComponent(20))
        val reverse = sentence("PASCD,1.000,C,R,0,1,0.10,1.250")
        val stop = sentence("PASCD,1.000,C,P,0,1,0.26,0.000")
        car.message(0xfffb, reverse + stop + reverse)
        val parked = checkNotNull(car.wheelSpeedUpdates.last())
        assertEquals('P', parked.gear)
        assertEquals(1260L, parked.sampleTimeMillis)
        car.message(0xfffb, reverse)
        assertSame(parked, car.wheelSpeedUpdates.last())
    }

    @Test fun locationMergesEquivalentUtcPrecisionInEitherOrder() {
        for (ggaFirst in listOf(true, false)) {
            val car = Car()
            car.ready(locationMessages + locationComponent(17, 18))
            val gga = sentence("GPGGA,225830.1200,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,")
            fun rmc(time: String) = sentence("GPRMC,$time,A,3719.951324,N,12201.808796,W,12.0,26.1,060813,0.0,E,A")
            val same = rmc("225830.12")
            car.message(0xfffb, if (ggaFirst) gga + same else same + gga)
            val fix = checkNotNull(car.locationUpdates.last())
            assertEquals(69.8, checkNotNull(fix.altitudeMeters), 0.001)
            assertEquals(26.1, checkNotNull(fix.bearingDegrees), 0.001)
            assertNotNull(fix.utc)
            car.message(0xfffb, rmc("225830.1201"))
            assertNull(car.locationUpdates.last()?.altitudeMeters)
        }
    }

    @Test fun locationUpdatesUseRepeatedNmeaFieldsAndExpireOnInvalidFixOrRestart() {
        val car = Car()
        val gga = "\$GPGGA,225833.00,3719.951324,N,12201.808796,W,1,09,0.6,69.8,M,-27.0,M,,*6F"
        val rmc = "\$GPRMC,225833.00,A,3719.951324,N,12201.808796,W,0.0,26.1,060813,0.0,E,A*1F"
        val validFix = Iap2Csm.string(0, "$gga\r\n") + Iap2Csm.string(0, "$rmc\r\n")
        val declaration = locationMessages + locationComponent(17, 18)
        car.ready(declaration) { car.message(0xfffb, validFix) }
        assertTrue(car.locationUpdates.isEmpty())
        car.message(0xfffb, Iap2Csm.string(1, gga) + Iap2Csm.string(0, gga.dropLast(2) + "00"))
        car.message(0xfffb, validFix + byteArrayOf(0))
        car.message(0xfffb, Iap2Csm.param(0, gga.encodeToByteArray()))
        car.message(0xfffb, Iap2Csm.string(0, "\$GNGGA,225833.00,3719.951324,N,12261.808796,W,1,09,0.6,69.8,M,-27.0,M,,*77"))
        car.message(0xfffb, Iap2Csm.string(0, gga.repeat(64)))
        assertTrue(car.locationUpdates.isEmpty())
        car.message(0xfffb, validFix)
        val fix = checkNotNull(car.locationUpdates.last())
        assertEquals(37.332522, fix.latitudeDegrees, 0.0000001)
        assertEquals(-122.0301466, fix.longitudeDegrees, 0.0000001)
        assertEquals(69.8, checkNotNull(fix.altitudeMeters), 0.001)
        assertEquals(26.1, checkNotNull(fix.bearingDegrees), 0.001)
        car.message(0xfffb, Iap2Csm.string(0, "\$GPRMC,225834.00,V,,,,,,,060813,,,N*7B"))
        assertNull(car.locationUpdates.last())
        car.message(0xfffb, validFix)
        car.time += 10_001
        car.protocol.advance(car.time)
        assertNull(car.locationUpdates.last())
        car.message(0xfffb, validFix)
        car.ready()
        assertNull(car.locationUpdates.last())
        val updates = car.locationUpdates.size
        car.message(0xfffb, validFix)
        assertEquals(updates, car.locationUpdates.size)
        assertFalse(car.logs.any { "3719.951324" in it || "37.332522" in it })
    }

    @Test fun hudDiagnosticsMatchOutputAndOnlyLogNewCumulativeCoverage() {
        val car = Car()
        car.ready()
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val previousAck = car.ack
        assertEquals(listOf(0x5202, 0x5201), car.message(0x5200, Iap2Csm.u16(0, 1)).map { it.messageId })
        val frames = car.protocol.takeHudOutput()
        assertEquals(listOf(0x5202, 0x5201), frames.map { it.messageId })
        assertEquals(0, frames[0].offset)
        assertTrue(frames[1].offset > 0)
        assertTrue(frames[0].serial < frames[1].serial)
        assertTrue(car.protocol.takeHudOutput().isEmpty())

        car.feed(packet(0x40, car.sequence, previousAck))
        assertFalse(car.logs.any { "covered=true" in it })
        val cumulativeAck = frames.last().sequence
        repeat(2) { car.feed(packet(0x40, car.sequence, cumulativeAck)) }
        assertEquals(frames.map { "HUD LINK ${it.label} peer_ack=$cumulativeAck covered=true" },
            car.logs.filter { "covered=true" in it })
    }
    private fun vehicleComponent(vararg flags: Int) = Iap2Csm.group(21,
        Iap2Csm.u16(0, 1), Iap2Csm.string(1, "VehicleStatus"),
        *flags.map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())

    @Test fun vehicleSubscriptionFollowsUuidAndRequestsDeclaredBoxFieldsOnce() {
        val car = Car()
        car.ready(vehicleMessages + vehicleComponent(15, 18, 6, 4, 9, 3))
        val frames = car.authenticationOutput
        assertEquals(listOf(0xaa05, 0x4e0c, 0xa100, 0x4e0a, 0x4e09, 0x4e0b), frames.map { it.messageId })
        assertArrayEquals(byteArrayOf(0,4,0,3, 0,4,0,4, 0,4,0,6, 0,4,0,9, 0,4,0,15), frames.single { it.messageId == 0xa100 }.body)
        assertEquals(listOf(0x1d02), car.message(0x1d01, vehicleMessages + vehicleComponent(3,4,6,9,15)).map { it.messageId })
    }

    @Test fun queuedVehicleStartIsRevokedAndItsFieldsStayInactiveUntilWritten() {
        val car = Car(managedWrites = true)
        car.ready()
        val fields = vehicleMessages + vehicleComponent(3)
        assertEquals(listOf(0x1d02, 0xa100), car.message(0x1d01, fields).map { it.messageId })
        val old = car.protocol.takeSocketWrites().single { it.cancellable }
        car.message(0xa101, Iap2Csm.u16(3, 100))
        assertTrue(car.vehicleUpdates.isEmpty())
        assertTrue(car.message(0x1d01, Iap2Csm.param(7, byteArrayOf())).none { it.messageId == 0xa100 })
        assertEquals(listOf(car.protocol.outputGeneration to old.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(old.ticket, null)
        assertEquals(listOf(0x1d02), messages(car.feed(packet(0x40, car.sequence, car.ack))).map { it.messageId })
        assertEquals(listOf(0x1d02, 0xa100), car.message(0x1d01, fields).map { it.messageId })
        val active = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(active.ticket, car.time)
        car.feed(packet(0x40, ++car.sequence, (car.ack - 1) and 255, car.controlSession,
            Iap2Csm.encode(0xa101, Iap2Csm.u16(3, 150))))
        assertTrue(car.vehicleUpdates.isEmpty())
        car.message(0xa101, Iap2Csm.u16(3, 200))
        assertEquals(200, car.vehicleUpdates.single().rangeKm)
    }

    @Test fun vehicleStartWithBytesOnTheWireFinishesItsFragmentsAfterWithdrawal() {
        val car = Car(packetLength = 32, managedWrites = true)
        car.ready()
        val selectors = VEHICLE_STATUS_SELECTORS.sorted()
        val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x1d01, vehicleMessages + vehicleComponent(*selectors.toIntArray()))))
        val start = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(start.ticket, car.time)
        val rest = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x1d01, Iap2Csm.param(7, byteArrayOf()))))
        val output = messages(first + rest)
        assertEquals(listOf(0x1d02, 0xa100, 0x1d02), output.map { it.messageId })
        assertEquals(selectors, Iap2Csm.parseParams(output[1].body).map { it.id })
        assertTrue(car.cancelledWrites.isEmpty())
        car.message(0xa101, Iap2Csm.u16(3, 100))
        assertTrue(car.vehicleUpdates.isEmpty())
    }

    @Test fun repeatedPowerStartAndSourceValuesOnlyReportFreshRequestedFields() {
        val car = Car()
        car.ready()
        val request = Iap2Csm.param(0, byteArrayOf()) + Iap2Csm.param(1, byteArrayOf())
        val source = Iap2Csm.u16(0, 1800) + Iap2Csm.u8(1, 1)
        assertTrue(car.message(0xae03, source).isEmpty())
        val replies = car.message(0xae00, request)
        assertEquals(listOf(0xae01, 0xae01), replies.map { it.messageId })
        assertArrayEquals(Iap2Csm.u16(0, 1500), replies[0].body)
        assertArrayEquals(Iap2Csm.u8(1, 1), replies[1].body)
        assertTrue(car.message(0xae00, request).isEmpty())
        assertTrue(car.message(0xae03, source).isEmpty())
        assertTrue(car.message(0xae03, Iap2Csm.u8(1, 2)).isEmpty())
        assertArrayEquals(Iap2Csm.u8(1, 0), car.message(0xae03, Iap2Csm.u8(1, 0)).single().body)
        car.message(0xae02)
        assertTrue(car.message(0xae03, Iap2Csm.u8(1, 1)).isEmpty())
    }

    @Test fun powerStopRevokesAnUnwrittenWifiReply() {
        val car = Car(managedWrites = true)
        car.ready()
        assertEquals(0xae01, car.message(0xae00).single().messageId)
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, first.ticket))
        assertTrue(car.message(0xae02).isEmpty())
        assertFalse(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, first.ticket))
        assertEquals(listOf(car.protocol.outputGeneration to first.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(first.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun bmwPowerStopDropsTheRestOfASplitReplyAfterTheFirstWrite() {
        val car = Car(managedWrites = true, profileId = "bmw_id85")
        car.ready(Iap2Csm.string(1, "MGU-55-BMW") + Iap2Csm.string(2, "BMW Group"))
        val request = Iap2Csm.param(0, byteArrayOf()) + Iap2Csm.param(1, byteArrayOf())
        assertTrue(car.message(0xae00, request).isEmpty())
        val first = car.message(0xae03, Iap2Csm.u16(0, 300) + Iap2Csm.u8(1, 1)).single()
        assertArrayEquals(Iap2Csm.u16(0, 300), first.body)
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(write.ticket, car.time)
        assertTrue(car.message(0xae02).isEmpty())
        assertTrue(car.protocol.takeSocketWrites().none { it.cancellable })
        assertTrue(car.cancelledWrites.isEmpty())
    }

    @Test fun vehicleWithdrawalSendsOneStopOnTheLiveLink() {
        val car = Car()
        val capabilities = Iap2Csm.u16(6, 0xa101) + Iap2Csm.param(7, byteArrayOf(0xa1.toByte(), 0, 0xa1.toByte(), 2))
        car.ready(capabilities + vehicleComponent(3))
        car.message(0xa101, Iap2Csm.u16(3, 520))
        assertEquals(520, car.vehicleUpdates.last().rangeKm)

        val replacement = car.message(0x1d01, capabilities + vehicleComponent(4))
        assertEquals(listOf(0x1d02, 0xa100), replacement.map { it.messageId })
        assertArrayEquals(Iap2Csm.param(4, byteArrayOf()), replacement.last().body)
        car.message(0xa101, Iap2Csm.u16(4, 19))
        val withdrawal = car.message(0x1d01, capabilities)
        assertEquals(listOf(0x1d02, 0xa102), withdrawal.map { it.messageId })
        assertTrue(withdrawal.last().body.isEmpty())
        assertEquals(Iap2VehicleStatus(), car.vehicleUpdates.last())
        assertEquals(listOf(0x1d02), car.message(0x1d01, capabilities).map { it.messageId })
        car.message(0xa101, Iap2Csm.u16(4, 20))
        assertEquals(Iap2VehicleStatus(), car.vehicleUpdates.last())
        car.ready(capabilities + vehicleComponent(3))
        assertTrue(car.authenticationOutput.none { it.messageId == 0xa102 })
    }

    @Test fun malformedVehicleIdentificationCannotStartOrReplaceASubscription() {
        val car = Car()
        val capabilities = Iap2Csm.u16(6, 0xa101) + Iap2Csm.param(7, byteArrayOf(0xa1.toByte(), 0, 0xa1.toByte(), 2))
        val truncated = capabilities + vehicleComponent(4) + byteArrayOf(0)
        car.ready(capabilities, beforeIdentification = {
            assertTrue(car.message(0x1d01, truncated).isEmpty())
        })
        assertTrue(car.authenticationOutput.none { it.messageId == 0xa100 })

        assertEquals(listOf(0x1d02, 0xa100), car.message(0x1d01, capabilities + vehicleComponent(3)).map { it.messageId })
        car.message(0xa101, Iap2Csm.u16(3, 520))
        assertTrue(car.message(0x1d01, truncated).isEmpty())
        val malformed = listOf(
            capabilities + Iap2Csm.u16(7, 0xa100) + vehicleComponent(4),
            Iap2Csm.u16(6, 0xa101) + Iap2Csm.param(7, byteArrayOf(0xa1.toByte(), 0, 1)) + vehicleComponent(4),
            capabilities + vehicleComponent(4) + vehicleComponent(3),
            capabilities + Iap2Csm.param(21, Iap2Csm.param(4, byteArrayOf()) + byteArrayOf(0)),
            capabilities + Iap2Csm.group(21, Iap2Csm.u8(4, 1)),
        )
        for ((index, body) in malformed.withIndex()) {
            val expected = if (index < 2) emptyList() else listOf(0x1d02)
            assertEquals(expected, car.message(0x1d01, body).map { it.messageId })
            assertFalse(car.protocol.failed)
            assertEquals(Iap2VehicleStatus(rangeKm = 520), car.vehicleUpdates.last())
        }
        car.message(0xa101, Iap2Csm.u16(3, 521) + Iap2Csm.u16(4, 19))
        assertEquals(Iap2VehicleStatus(rangeKm = 521), car.vehicleUpdates.last())
    }

    @Test fun vehicleStopUsesTheLastKnownSupportOnThisLink() {
        val canStop = Iap2Csm.u16(6, 0xa101) + Iap2Csm.param(7, byteArrayOf(0xa1.toByte(), 0, 0xa1.toByte(), 2))
        val car = Car()
        car.ready(canStop + vehicleComponent(3))
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01).map { it.messageId })
        car.message(0x1d01, canStop + vehicleComponent(3))
        assertEquals(listOf(0x1d02), car.message(0x1d01, Iap2Csm.param(7, byteArrayOf())).map { it.messageId })
        car.message(0x1d01, vehicleMessages + vehicleComponent(3))
        assertEquals(listOf(0x1d02), car.message(0x1d01).map { it.messageId })
    }

    @Test fun vehicleStopWaitsForSupportAndIsSentOnlyOnce() {
        val car = Car()
        val withdrawn = Iap2Csm.param(7, byteArrayOf())
        val canStop = Iap2Csm.u16(7, 0xa102)
        car.ready(vehicleMessages + vehicleComponent(3))
        car.message(0xa101, Iap2Csm.u16(3, 520))

        assertEquals(listOf(0x1d02), car.message(0x1d01, withdrawn).map { it.messageId })
        assertEquals(Iap2VehicleStatus(), car.vehicleUpdates.last())
        car.message(0xa101, Iap2Csm.u16(3, 521))
        assertEquals(Iap2VehicleStatus(), car.vehicleUpdates.last())
        assertTrue(car.message(0x1d01, canStop + withdrawn).isEmpty())
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
        assertEquals(listOf(0x1d02), car.message(0x1d01, canStop).map { it.messageId })
    }

    @Test fun pendingVehicleStopDoesNotSurviveANewSubscriptionOrLink() {
        val car = Car()
        val identity = vehicleMessages + vehicleComponent(3)
        val withdrawn = Iap2Csm.param(7, byteArrayOf())
        val canStop = Iap2Csm.u16(7, 0xa102)
        car.ready(identity)
        car.message(0x1d01, withdrawn)
        assertEquals(listOf(0x1d02, 0xa100), car.message(0x1d01, identity).map { it.messageId })
        assertEquals(listOf(0x1d02), car.message(0x1d01, Iap2Csm.u16(6, 0xa101) +
            Iap2Csm.param(7, byteArrayOf(0xa1.toByte(), 0, 0xa1.toByte(), 2)) +
            vehicleComponent(3)).map { it.messageId })
        car.message(0x1d01, withdrawn)
        car.ready(canStop)
        assertTrue(car.authenticationOutput.none { it.messageId == 0xa102 })
    }

    @Test fun vehicleStopUsesTheLastDeclarationInAnIngressBatch() {
        val car = Car()
        val withdrawn = Iap2Csm.param(7, byteArrayOf())
        val canStop = Iap2Csm.u16(7, 0xa102)
        car.ready(vehicleMessages + vehicleComponent(3))
        car.message(0x1d01, withdrawn)
        val output = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x1d01, canStop) + Iap2Csm.encode(0x1d01, withdrawn)))
        assertEquals(listOf(0x1d02, 0x1d02), messages(output).map { it.messageId })
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
    }

    @Test fun aMalformedVehicleComponentCannotMaskAValidStopCapabilityWithdrawal() {
        val car = Car()
        val withdrawn = Iap2Csm.param(7, byteArrayOf())
        val canStop = Iap2Csm.u16(7, 0xa102)
        val invalidComponent = Iap2Csm.group(21, Iap2Csm.u8(3, 1))
        car.ready(vehicleMessages + vehicleComponent(3))
        car.message(0xa101, Iap2Csm.u16(3, 520))
        assertEquals(listOf(0x1d02), car.message(0x1d01, withdrawn + invalidComponent).map { it.messageId })
        assertEquals(520, car.vehicleUpdates.last().rangeKm)
        car.message(0x1d01, withdrawn)
        val output = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x1d01, canStop) + Iap2Csm.encode(0x1d01, withdrawn + invalidComponent)))
        assertEquals(listOf(0x1d02, 0x1d02), messages(output).map { it.messageId })
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
        assertEquals(listOf(0x1d02), car.message(0x1d01, canStop).map { it.messageId })
    }

    @Test fun vehicleStopWaitsForTheRevokedWriteBeforeOfferingAgain() {
        for (wroteBeforeRevocation in listOf(false, true)) {
            val car = Car(managedWrites = true)
            val withdrawn = Iap2Csm.param(7, byteArrayOf())
            val canStop = Iap2Csm.u16(7, 0xa102)
            car.ready(vehicleMessages + vehicleComponent(3))
            car.message(0x1d01, withdrawn)
            assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
            val first = car.protocol.takeSocketWrites().single { it.cancellable }
            assertTrue(car.message(0x1d01, withdrawn).none { it.messageId == 0xa102 })
            assertEquals(listOf(car.protocol.outputGeneration to first.ticket), car.cancelledWrites)
            assertTrue(car.message(0x1d01, canStop).none { it.messageId == 0xa102 })

            car.protocol.socketWriteFinished(first.ticket, car.time.takeIf { wroteBeforeRevocation })
            val output = messages(car.feed(packet(0x40, car.sequence, car.ack)))
            assertEquals(if (wroteBeforeRevocation) 0 else 1, output.count { it.messageId == 0xa102 })
            if (!wroteBeforeRevocation) {
                val retry = car.protocol.takeSocketWrites().single { it.cancellable }
                assertTrue(retry.ticket > first.ticket)
                car.protocol.socketWriteFinished(retry.ticket, car.time)
            }
            assertTrue(car.message(0x1d01, canStop).none { it.messageId == 0xa102 })
        }
    }

    @Test fun aRetiredVehicleStopCannotWriteOrCompleteOnTheNewLink() {
        val car = Car(managedWrites = true)
        val canStop = Iap2Csm.u16(7, 0xa102)
        val withdrawn = Iap2Csm.param(7, byteArrayOf())
        val identity = vehicleMessages + vehicleComponent(3)
        car.ready(identity)
        car.message(0x1d01, withdrawn)
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
        val old = car.protocol.takeSocketWrites().single { it.cancellable }

        car.ready(identity)
        assertTrue(car.authenticationOutput.none { it.messageId == 0xa102 })
        car.message(0x1d01, withdrawn)
        car.protocol.socketWriteFinished(old.ticket, car.time)
        assertEquals(listOf(0x1d02, 0xa102), car.message(0x1d01, canStop).map { it.messageId })
        val current = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(current.ticket > old.ticket)
    }

    @Test fun vehicleSubscriptionNeedsBothMessageDirectionsAndSupportedComponentFlags() {
        for (identity in listOf(byteArrayOf(), vehicleMessages, vehicleComponent(3),
            Iap2Csm.u16(6, 0xa101) + vehicleComponent(3), Iap2Csm.u16(7, 0xa100) + vehicleComponent(3),
            vehicleMessages + vehicleComponent(5, 21), vehicleMessages + Iap2Csm.group(21, Iap2Csm.u8(3, 1)))) {
            val car = Car()
            car.ready(identity)
            assertTrue(car.authenticationOutput.none { it.messageId == 0xa100 })
        }
    }

    @Test fun vehicleUpdatesMergeValidSubscribedValuesAndResetOnLinkRestart() {
        val car = Car()
        val identity = vehicleMessages + vehicleComponent(3, 4, 6, 11, 15)
        car.ready(identity) { car.message(0xa101, Iap2Csm.u16(3, 123)) }
        assertTrue(car.vehicleUpdates.isEmpty())
        car.message(0xa101) // First A101 of the BMW capture is empty.
        car.message(0xa101, byteArrayOf(0,5,0,6,0))
        car.message(0xa101, byteArrayOf(0,6,0,4,0xff.toByte(),0xf9.toByte()))
        car.message(0xa101, byteArrayOf(0,6,0,3,2,0x49))
        car.message(0xa101, byteArrayOf(0,6,0,11,0,42, 0,5,0,15,1))
        assertEquals(Iap2VehicleStatus(585, -7, false, mapOf(VehicleFuel.ELECTRIC to 42),
            mapOf(VehicleFuel.ELECTRIC to true)), car.vehicleUpdates.last())
        car.message(0xa101, byteArrayOf(0,5,0,6,2, 0,5,0,4,22, 0,6,0,9,0,64))
        car.message(0xa101, byteArrayOf(0,6,0,3,0,1, 0,6,0))
        assertEquals(4, car.vehicleUpdates.size)
        car.message(0x1d01, identity)
        assertEquals(4, car.vehicleUpdates.size)
        car.ready()
        assertEquals(Iap2VehicleStatus(), car.vehicleUpdates.last())
        car.message(0xa101, Iap2Csm.u16(3, 0))
        assertEquals(5, car.vehicleUpdates.size)
    }

    @Test fun everyWifiCsmUsesNegotiatedFragmentSizeIncludingGreetingsAndStatus() {
        val car=Car(packetLength=32)
        car.ready()
        assertEquals(listOf(0x4158),car.message(0x4157).map{it.messageId})
        assertTrue(car.commandSizes.flatten().all{it<=32})
        assertFalse(car.protocol.failed)
    }
    @Test fun cancellingEarlyCallListAndDiscoveryRequestsLeavesNoStaleReply() {
        val car=Car();car.start();car.message(0x1d01)
        for((start,stop) in listOf(0x4154 to 0x4156,0x4157 to 0x4159,0x4170 to 0x4172,0xad00 to 0xad02)) {
            assertTrue(car.message(start).isEmpty());assertTrue(car.message(stop).isEmpty())
        }
        car.message(0xaa01,Iap2Csm.param(0,byteArrayOf(1)))
        val result=car.message(0xaa03,Iap2Csm.param(0,byteArrayOf(1)))
        assertTrue(result.none{it.messageId in listOf(0x4155,0x4158,0x4171,0xad01)})
        assertTrue(car.protocol.ready)
    }
    @Test fun malformedAuthTlvIsRejectedEvenWhenItContainsAValidPrefix() {
        val car=Car();car.start();car.message(0x1d01)
        assertTrue(car.message(0xaa01,Iap2Csm.param(0,byteArrayOf(1))+byteArrayOf(0)).isEmpty())
        assertTrue(car.protocol.failed)
    }

    @Test fun wifiUsesVersionOneForBothEmptyAndRealArtworkOnTheNegotiatedSession() {
        val car = Car().apply {
            fileSession = Iap2LinkEngine.SessionDescriptor(191, 1, 1)
            nowPlaying = Iap2NowPlaying(title = "cover", artwork = byteArrayOf(9, 8, 7))
            ready()
        }
        fun fileReply(id: Byte, command: Byte) =
            car.feed(packet(0x40, ++car.sequence, car.ack, 191, byteArrayOf(id, command)))
        fun checkSetup(output: List<Wire>, size: Byte): Byte {
            assertEquals(listOf(car.controlSession, 191), output.map { it.session })
            val update = messages(output.take(1)).single { it.messageId == 0x5001 }
            val item = Iap2Csm.parseParams(update.body).single { it.id == 0 }
            val id = Iap2Csm.parseParams(item.value).single { it.id == 26 }.value.single()
            assertArrayEquals(byteArrayOf(id, 4, 0, 0, 0, 0, 0, 0, 0, size), output.last().body)
            return id
        }
        val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x5000)))
        val emptyId = checkSetup(first, 0)
        assertArrayEquals(byteArrayOf(emptyId, 0xc0.toByte()), fileReply(emptyId, 1).single { it.session == 191 }.body)
        car.time += 100
        val realId = checkSetup(fileReply(emptyId, 5), 3)
        assertNotEquals(emptyId, realId)
        assertArrayEquals(byteArrayOf(realId, 0xc0.toByte(), 9, 8, 7), fileReply(realId, 1).single { it.session == 191 }.body)
    }

    @Test fun wifiResyncChangesFileVersionAndRejectsThePreviousArtworkStart() {
        val car = Car()
        fun subscribe() = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x5000)))
        fun start(id: Byte) = car.feed(packet(0x40, ++car.sequence, car.ack, 2, byteArrayOf(id, 1)))
        car.ready()
        val oldSetup = subscribe().single { it.session == 2 }.body
        assertEquals(12, oldSetup.size)
        car.fileSession = car.fileSession.copy(version = 1)
        car.ready()
        val next = subscribe()
        assertEquals(listOf(car.controlSession, 2), next.map { it.session })
        val newSetup = next.last().body
        assertEquals(10, newSetup.size)
        assertNotEquals(oldSetup[0], newSetup[0])
        assertTrue(start(oldSetup[0]).none { it.session == 2 })
        assertArrayEquals(byteArrayOf(newSetup[0], 0xc0.toByte()), start(newSetup[0]).single { it.session == 2 }.body)

        car.fileSession = car.fileSession.copy(version = 3)
        car.ready()
        val metadata = subscribe()
        assertEquals(listOf(car.controlSession), metadata.map { it.session })
        val item = Iap2Csm.parseParams(messages(metadata).single { it.messageId == 0x5001 }.body).single { it.id == 0 }
        assertTrue(Iap2Csm.parseParams(item.value).none { it.id == 26 })
    }

    @Test fun wifiNowPlayingUsesRealMetadataAndNegotiatedFileTransferSession() {
        val car=Car()
        car.nowPlaying=Iap2NowPlaying(title="fixture-title",album="fixture-album",status=1,artwork=byteArrayOf(9,8,7))
        car.ready()
        val output=car.feed(packet(0x40,++car.sequence,car.ack,car.controlSession,Iap2Csm.encode(0x5000)))
        val update=messages(output.filter { it.session==car.controlSession }).single { it.messageId==0x5001 }
        val item=Iap2Csm.parseParams(Iap2Csm.parseParams(update.body).first { it.id==0 }.value)
        assertEquals("fixture-title",item.first { it.id==1 }.asStringOrNull())
        assertEquals("fixture-album",item.first { it.id==6 }.asStringOrNull())
        val id=item.first { it.id==26 }.value.single()
        assertEquals(0x80, id.toInt() and 255)
        assertEquals(listOf(car.controlSession,2),output.map { it.session }) // No standalone ACK.
        val setup=output.single { it.session==2 }.body
        assertEquals(id, setup[0])
        assertArrayEquals(byteArrayOf(id,4,0,0,0,0,0,0,0,0,0,2),setup)
        car.time += 100
        assertTrue(car.protocol.advance(car.time).isEmpty()) // Real JPEG must not overtake initialization.
        val data=car.feed(packet(0x40,++car.sequence,car.ack,2,byteArrayOf(id,1)))
            .single { it.session==2 }.body
        assertArrayEquals(byteArrayOf(id,0xc0.toByte()),data)
        assertTrue(car.feed(packet(0x40,++car.sequence,car.ack,2,byteArrayOf(id,1))).isEmpty())
        car.time += 100
        val realSetup=car.feed(packet(0x40,++car.sequence,car.ack,2,byteArrayOf(id,5)))
        val realId=realSetup.single { it.session==2 }.body[0]
        assertEquals(0x81, realId.toInt() and 255)
        assertEquals(listOf(car.controlSession,2),realSetup.map { it.session })
        assertArrayEquals(byteArrayOf(realId,4,0,0,0,0,0,0,0,3,0,2),realSetup.single { it.session==2 }.body)
        assertArrayEquals(byteArrayOf(realId,0xc0.toByte(),9,8,7),
            car.feed(packet(0x40,++car.sequence,car.ack,2,byteArrayOf(realId,1))).single { it.session==2 }.body)
        car.feed(packet(0x40,++car.sequence,car.ack,2,byteArrayOf(realId,5)))
        car.message(0x5002)
        car.nowPlaying=car.nowPlaying.copy(title="new-title")
        car.time+=6000
        assertTrue(messages(split(car.protocol.advance(car.time))).none { it.messageId==0x5001 })
        assertFalse(car.protocol.failed)
    }

    @Test fun wifiLinkRestartDropsMediaSubscriptionUntilCarSubscribesAgain() {
        val car=Car();car.ready();car.message(0x5000)
        car.feed(Iap2LinkEngine.MARKER)
        assertFalse(car.protocol.ready)
        assertTrue(car.protocol.advance(car.time++).isEmpty())
        assertFalse(car.protocol.failed)
    }

    @Test fun recoveryProofIsBoundToTheAuthenticatedWifiLink() {
        val key = java.security.KeyPairGenerator.getInstance("EC").generateKeyPair().public
        val car = Car(verifyAccessory = {
            val fixture = fixtureProof(it)
            MfiAccessoryProof(fixture.challengeSize, publicKey = key, verify = fixture.verify)
        })
        assertEquals(null, car.protocol.verifiedMfiKey)
        car.ready()
        assertEquals(key, car.protocol.verifiedMfiKey)
        car.ready(beforeIdentification = { assertEquals(null, car.protocol.verifiedMfiKey) })
        assertEquals(key, car.protocol.verifiedMfiKey)
    }

    @Test fun detectRevokesTransportReadinessUntilNewAuthenticationOutputIsEnqueued() {
        val car = Car().apply { autoRegisterReady = false }
        car.ready()
        assertTrue(car.transportReadiness.isEmpty())
        car.protocol.outputEnqueued()
        assertEquals(listOf(true), car.transportReadiness)

        car.ready(beforeIdentification = {
            assertFalse(car.protocol.ready)
            assertEquals(listOf(true, false), car.transportReadiness)
            car.protocol.outputEnqueued()
            assertEquals(listOf(true, false), car.transportReadiness)
        })
        assertEquals(listOf(true, false), car.transportReadiness)
        car.protocol.outputEnqueued()
        car.protocol.outputEnqueued()
        assertEquals(listOf(true, false, true), car.transportReadiness)
    }

    @Test fun transportReadinessRetriesAfterQueueFullButNeverBeforeNewAuthentication() {
        val car = Car().apply { autoRegisterReady = false }
        car.ready()
        car.acceptReadiness = false
        car.protocol.outputEnqueued()
        car.protocol.outputEnqueued()
        assertEquals(listOf(true, true), car.transportReadiness)

        car.ready(beforeIdentification = {
            car.acceptReadiness = true
            car.protocol.outputEnqueued()
            assertEquals(listOf(true, true, false), car.transportReadiness)
        })
        car.protocol.outputEnqueued()
        car.protocol.outputEnqueued()
        assertEquals(listOf(true, true, false, true), car.transportReadiness)
    }

    @Test fun diagnosticPhaseSeparatesQueuedBarrierFromNativeCompletionInTheSameGeneration() {
        val car = Car().apply { autoRegisterReady = false }
        car.ready()
        assertEquals("READY_PENDING", car.protocol.diagnosticPhase)
        car.protocol.outputEnqueued()
        assertEquals("READY_BARRIER_QUEUED", car.protocol.diagnosticPhase)

        car.nativeReadyGeneration = car.protocol.outputGeneration
        car.protocol.outputEnqueued()
        assertEquals("READY_TRANSPORT", car.protocol.diagnosticPhase)

        car.nativeReadyGeneration = null
        car.protocol.end()
        assertTrue(car.protocol.diagnosticSummary.startsWith("phase=READY_TRANSPORT "))
    }

    @Test fun aPriorGenerationBarrierCannotMakeReauthenticationAppearReady() {
        val car = Car()
        car.ready()
        car.nativeReadyGeneration = car.protocol.outputGeneration
        car.protocol.outputEnqueued()
        assertEquals("READY_TRANSPORT", car.protocol.diagnosticPhase)

        car.ready()
        assertEquals("READY_BARRIER_QUEUED", car.protocol.diagnosticPhase)
    }

    @Test fun detectionRestartReauthenticatesOnSameAirplayTransportAndDropsOldHudSubscription() {
        val car = Car()
        car.ready()
        car.message(0x5200, Iap2Csm.u16(0, 77))
        // A partial old CSM must not swallow the new identification response.
        val partial = Iap2Csm.encode(0x5000, ByteArray(100)).copyOfRange(0, 8)
        car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, partial))
        car.ready() // Same WifiIap2Protocol, DETECT/SYN and complete auth again.
        car.feed(packet(0x40, car.sequence, car.ack)) // ACK last greetings.
        assertTrue(car.protocol.ready)
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        assertEquals(listOf(0x4155), car.message(0x4154).map { it.messageId })
        assertTrue(car.logs.any { it.contains("DETECT restart") })
    }

    @Test fun authenticatedIap2MediaIsSeparateFromAirplayHidAndStopsOnResync() {
        val car=Car()
        val identity=Iap2Csm.group(0x12,Iap2Csm.u16(0,1),Iap2Csm.u8(2,1))
        val descriptor=byteArrayOf(5,12,9,1,0xa1.toByte(),1,0x15,0,0x25,2,9,0,9,0xb5.toByte(),9,0xb6.toByte(),0x75,8,0x95.toByte(),1,0x81.toByte(),0,0xc0.toByte())
        car.ready(identity)
        assertTrue(car.message(0x6800,Iap2Csm.u16(0,1)+Iap2Csm.param(4,descriptor)).isEmpty())
        fun press(value:Int) { car.message(0x6802,Iap2Csm.u16(0,1)+Iap2Csm.param(1,byteArrayOf(value.toByte()))) }
        press(1);press(1);press(0);press(2)
        assertTrue(car.protocol.diagnosticSummary.contains("rx_6800=1 rx_6802=4"))
        assertEquals(listOf(0xb5,0xb6),car.mediaKeys)
        car.message(0x6803,Iap2Csm.u16(0,1));press(1);assertEquals(2,car.mediaKeys.size)
        car.ready(identity);press(1);assertEquals(2,car.mediaKeys.size)
        assertTrue(car.logs.any { it.contains("IAP2-MEDIA: StartHID component=1") })
    }

    @Test fun bmwTransportResetRequiresFreshTrackRegistrationAndFreshPress() {
        var pendingReset = false
        val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", bmwTracks = true,
            trackCurrent = { !pendingReset })
        val component = Iap2Csm.u16(0, 1)
        val identity = Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1))
        val descriptor = intArrayOf(5, 12, 9, 0xb5, 0x75, 1, 0x95, 1, 0x81, 2).map(Int::toByte).toByteArray()
        car.ready(identity)
        car.message(0x6800, component + Iap2Csm.param(4, descriptor))
        car.message(0x6802, component + Iap2Csm.u8(1, 1))
        val first = requireNotNull(car.protocol.trackKeys)
        assertEquals("next", first.observedSince(Long.MIN_VALUE))
        val old = car.mediaKeyAuthorizations.single()
        assertTrue(old())
        pendingReset = true
        assertFalse(old())
        assertEquals(first.generation, car.protocol.outputGeneration)
        car.ready(identity)
        pendingReset = false
        assertFalse(old())
        val generation = car.protocol.outputGeneration
        assertTrue(generation > first.generation)
        car.message(0x6802, component + Iap2Csm.u8(1, 1))
        assertEquals(Iap2TrackKeys(declared = 1, generation = generation), car.protocol.trackKeys)
        car.message(0x6800, component + Iap2Csm.param(4, descriptor))
        assertEquals(Iap2TrackKeys(1, 1, "next", generation = generation), car.protocol.trackKeys)
        car.message(0x6802, component + Iap2Csm.u8(1, 1))
        assertEquals(listOf(0xb5, 0xb5), car.mediaKeys)
        assertFalse(old())
        assertTrue(car.mediaKeyAuthorizations.last()())
        pendingReset = true
        assertFalse(car.mediaKeyAuthorizations.last()())
    }

    @Test fun bmwRegistrationRetiredDuringTheNativeCheckCannotAuthorizeAnOldQueuedKey() {
        var retire: (() -> Unit)? = null
        val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", bmwTracks = true,
            trackCurrent = { retire?.invoke(); true })
        val component = Iap2Csm.u16(0, 1)
        val descriptor = intArrayOf(5, 12, 9, 0xb5, 0x75, 1, 0x95, 1, 0x81, 2).map(Int::toByte).toByteArray()
        val start = component + Iap2Csm.param(4, descriptor)
        val press = component + Iap2Csm.u8(1, 1)
        car.ready(Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1)))
        car.message(0x6800, start)
        car.message(0x6802, press)
        val old = car.mediaKeyAuthorizations.single()
        val generation = car.protocol.outputGeneration
        retire = {
            retire = null
            car.message(0x6803, component)
            car.message(0x6800, start)
        }
        assertFalse(old())
        assertEquals(generation, car.protocol.outputGeneration)
        assertNull(requireNotNull(car.protocol.trackKeys).nextAt)
        car.message(0x6802, press)
        assertFalse(old())
        assertTrue(car.mediaKeyAuthorizations.last()())
    }

    @Test fun bmwWithoutHandoffReportingStillChecksQueuedKeysAgainstPendingReset() {
        var pendingReset = false
        val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", bmwTracks = false,
            trackCurrent = { !pendingReset })
        val component = Iap2Csm.u16(0, 1)
        car.ready(Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1)))
        val descriptor = intArrayOf(5, 12, 9, 0xb6, 0x75, 1, 0x95, 1, 0x81, 2).map(Int::toByte).toByteArray()
        car.message(0x6800, component + Iap2Csm.param(4, descriptor))
        car.message(0x6802, component + Iap2Csm.u8(1, 1))
        assertNull(car.protocol.trackKeys)
        assertEquals(listOf(0xb6), car.mediaKeys)
        val current = car.mediaKeyAuthorizations.single()
        assertTrue(current())
        pendingReset = true
        assertFalse(current())
    }

    @Test fun bmwFailureAndEndWithdrawTheSnapshotBeforeNativeWriterCleanup() {
        val component = Iap2Csm.u16(0, 1)
        val identity = Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1))
        val descriptor = intArrayOf(5, 12, 9, 0xb5, 0x75, 1, 0x95, 1, 0x81, 2).map(Int::toByte).toByteArray()
        for (fail in listOf(false, true)) {
            val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", bmwTracks = true)
            car.ready(identity)
            car.message(0x6800, component + Iap2Csm.param(4, descriptor))
            car.message(0x6802, component + Iap2Csm.u8(1, 1))
            val generation = requireNotNull(car.protocol.trackKeys).generation
            val current = car.mediaKeyAuthorizations.single()
            assertTrue(current())
            if (fail) {
                car.message(0x1d03)
                assertTrue(car.protocol.failed)
            } else car.protocol.end()
            assertEquals(generation, car.protocol.outputGeneration)
            assertNull(car.protocol.trackKeys)
            assertFalse(current())
            car.protocol.end()
            assertNull(car.protocol.trackKeys)
        }
    }

    @Test fun endingWifiIap2ReleasesItsHeldVoiceKey() {
        val car = Car()
        val component = Iap2Csm.u16(0, 1)
        val identity = Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1))
        val voice = intArrayOf(5,12,9,1,0xa1,1,0x15,0,0x25,1,0x75,1,0x95,1,9,0xcf,0x81,2,0xc0)
            .map(Int::toByte).toByteArray()
        car.ready(identity)
        car.message(0x6800, component + Iap2Csm.param(4, voice))
        car.message(0x6802, component + Iap2Csm.u8(1, 1))
        assertEquals(listOf(0xcf), car.mediaKeys)
        car.protocol.end()
        car.protocol.end()
        assertEquals(listOf(0xcf, 0x100cf), car.mediaKeys)
    }

    @Test fun queuedMediaKeysLoseAuthorityWhenTheirRegistrationOrLinkEnds() {
        val car = Car(trackCurrent = { error("Generic media keys must not consult the BMW handoff") })
        val component = Iap2Csm.u16(0, 1)
        val identity = Iap2Csm.group(0x12, component, Iap2Csm.u8(2, 1))
        val next = intArrayOf(5,12,9,1,0xa1,1,0x15,0,0x25,1,0x75,1,0x95,1,9,0xb5,0x81,2,0xc0)
            .map(Int::toByte).toByteArray()
        val start = component + Iap2Csm.param(4, next)
        val press = component + Iap2Csm.u8(1, 1)
        car.ready(identity)
        car.message(0x6800, start)
        car.message(0x6802, press)
        val first = car.mediaKeyAuthorizations.single()
        assertTrue(first())
        car.message(0x6800, start)
        assertTrue(first())
        car.message(0x6803, component)
        assertFalse(first())
        car.message(0x6800, start)
        car.message(0x6802, press)
        val second = car.mediaKeyAuthorizations.last()
        assertTrue(second())
        assertFalse(first())
        car.ready(identity)
        assertFalse(second())
        car.message(0x6800, start)
        car.message(0x6802, press)
        assertTrue(car.mediaKeyAuthorizations.last()())
        assertEquals(listOf(0xb5, 0xb5, 0xb5), car.mediaKeys)
    }

    @Test fun deviceNameUsesSessionSnapshotAndSupportsUnicode() {
        Car(deviceName = "我的手机 \"BMW\"").ready()
        Car(deviceName = "重命名后的手机").ready()
    }

    @Test fun partialHudReceiveDeclarationDoesNotSendUnsupportedReferences() {
        val car = Car(profileId = "bmw_id85")
        car.ready(Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5204))
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
            lanes = listOf(io.github.hypercar.navigation.NavigationLane(1, true, 1)))
        assertTrue(car.message(0x5200, Iap2Csm.u16(0, 42)).isEmpty())
    }

    @Test fun earlyHudWaitsForTheNativeReadyBarrier() {
        val car = Car(profileId = "bmw_id85").apply { autoRegisterReady = false }
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        car.ready { assertTrue(car.message(0x5200, Iap2Csm.u16(0, 42)).isEmpty()) }
        assertTrue(car.authenticationOutput.none { it.messageId in 0x5201..0x5204 })
        car.protocol.outputEnqueued()
        assertEquals(listOf(0x5202, 0x5201), car.message(0x1234).map { it.messageId })
    }

    @Test fun diPlayWifiHudFollowsItsOwnComponentSubscriptionOnEachSelectedProfile() {
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2))
        for (profile in listOf("bmw_id85", "bmw_id9", "winplay")) {
            val car = Car(profileId = profile)
            car.navigationAllowed = true
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
                sourceName = "CarWith", usesMatchedTrip = true)
            car.ready(Iap2Csm.string(Iap2Messages.IDENT_MODEL, "DiPlay") +
                Iap2Csm.string(Iap2Messages.IDENT_MANUFACTURER, "DiPlay") + receive)
            assertTrue(profile, car.authenticationOutput.none { it.messageId in 0x5201..0x5204 })
            val component = Iap2Csm.u16(0, 42)
            val hud = car.message(0x5200, component)
            assertEquals(profile, listOf(0x5202, 0x5201), hud.map { it.messageId })
            assertTrue(profile, hud.all { Iap2Csm.parseParams(it.body).first().asU16List() == listOf(42) })
            car.message(0x5203, component)
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 50, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
            car.time += 2_000
            assertTrue(profile, car.message(0x1234).none { it.messageId in 0x5201..0x5204 })
        }
    }

    @Test fun nbtWifiSubscriptionRestoresBothRightLanesAfterBluetoothEndsAndCarPlusLinkRebinds() {
        checkWifiLinkLanes(carPlus = true)
    }

    @Test fun xiaomiLinkOnlyHudCanAuthorizeTheWifiLaneTableAfterRebind() {
        checkWifiLinkLanes(carPlus = false)
    }

    private fun checkWifiLinkLanes(carPlus: Boolean) {
        val source = CarWithNavigationState().apply {
            reset(begin())
            observeMap(MapProvider.AMAP.packageName, 2, 1)
        }
        val amap = AmapLinkNavigationState { 2_000_000L }
        // Captured Link maneuver, distances and lane arrays. Road name and duration are synthetic.
        fun bind(now: Long): Long {
            val binding = amap.begin()
            val turn = JSONObject("""{"curManeuverID":3,"segmentRemainDist":284,"routeRemainDist":16142,
                "routeRemainTime":1200,"nextRouteName":"测试路"}""")
            val lanes = JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[3,3],"optimalLane":[255,255]}""")
            assertTrue(amap.accept(binding, 4, turn, now, carPlus = carPlus, xiaomiHud = !carPlus))
            assertTrue(amap.accept(binding, 14, lanes, now + 1, carPlus = carPlus, xiaomiHud = !carPlus))
            return binding
        }
        fun sample(now: Long) = if (carPlus) amap.carPlusTrip(now, forHud = true) else amap.systemHudTrip(now)
        fun hud(now: Long) = source.projectedHudSnapshot(now, sample(now),
            window = 1, continuity = true, carPlus = carPlus)
        val component = Iap2Csm.u16(0, 2)
        val previousBinding = bind(1000)
        val previous = hud(1100)!!
        val bluetooth = RouteGuidanceSession {}.apply {
            declareReceiveSupport(true, laneGuidanceSupported = true)
            handle(Iap2Csm.Frame(0x5200, component))
        }
        assertEquals(0x5204, bluetooth.updates(1100, true, previous).first().messageId)
        // RFCOMM ended without a Stop. Wi-Fi authenticates and subscribes independently.
        amap.clear(previousBinding)
        var owner: Long? = null
        val wifi = Car(profileId = "bmw_id9", controlSession = 10,
            navigationGrant = { _, route -> 1L.takeIf { route == owner } })
        wifi.time = 2000
        wifi.navigationAllowed = true
        wifi.navigationCue = hud(wifi.time)
        assertNull(wifi.navigationCue)
        wifi.ready(Iap2Csm.string(Iap2Messages.IDENT_MODEL, "NBT") +
            Iap2Csm.string(Iap2Messages.IDENT_MANUFACTURER, "BMW") +
            Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2, 0x52, 4)))
        assertTrue(wifi.authenticationOutput.none { it.messageId in 0x5201..0x5204 })
        val idle = wifi.message(0x5200, component).single()
        assertEquals(0x5201, idle.messageId)
        assertEquals(0, Iap2Csm.parseParams(idle.body).single { it.id == 1 }.asU8())

        bind(5000)
        wifi.time = 5100
        owner = source.projectedHudOwner(wifi.time, sample(wifi.time), 1, carPlus)
        assertNotNull(owner)
        assertNotEquals(previous.routeGeneration, owner)
        wifi.navigationCue = hud(wifi.time)
        assertEquals(owner, wifi.navigationCue?.routeGeneration)
        // A granted lane table must be written before the turn and status reference it.
        val table = wifi.message(0x1234).single()
        assertEquals(0x5204, table.messageId)
        val lanes = Iap2Csm.parseParams(table.body).filter { it.id == 2 }
        assertEquals(2, lanes.size)
        lanes.forEachIndexed { index, lane ->
            val fields = Iap2Csm.parseParams(lane.value).associateBy { it.id }
            assertEquals(listOf(index), fields.getValue(0).asU16List())
            assertEquals(1, fields.getValue(1).asU8())
            assertEquals(listOf(90), fields.getValue(2).asU16List())
            assertEquals(listOf(90), fields.getValue(3).asU16List())
        }
        val active = wifi.message(0x1234)
        assertEquals(listOf(0x5202, 0x5201), active.map { it.messageId })
        assertEquals(2, Iap2Csm.parseParams(active.first().body).single { it.id == 3 }.asU8())
        val status = Iap2Csm.parseParams(active.last().body).associateBy { it.id }
        assertEquals(listOf(2), status.getValue(0).asU16List())
        assertEquals(1, status.getValue(1).asU8())
        assertEquals(16142, status.getValue(0x07).asU32())
        assertEquals(284, status.getValue(0x0a).asU32())
        assertEquals(1, status.getValue(0x12).asU8())
    }

    @Test fun wifiHudUpdatesOnlyStatusForDistanceAfterSendingTheDescription() {
        val car = Car()
        car.ready()
        car.navigationAllowed = true
        val cue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100,
            remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        car.navigationCue = cue
        val component = Iap2Csm.u16(0, 42)
        fun hud(messages: List<Iap2Csm.Frame>) = messages.map { it.messageId }.filter { it in 0x5201..0x5204 }
        assertEquals(listOf(0x5202, 0x5201), hud(car.message(0x5200, component)))
        car.time += 1_100
        car.navigationCue = cue.copy(distanceMeters = 80)
        assertEquals(listOf(0x5201), hud(car.message(0x1234)))
        car.message(0x5203, component)
        assertEquals(listOf(0x5202, 0x5201), hud(car.message(0x5200, component)))
    }

    @Test fun largeHudBatchObservesCapacityAndOnlyFinishesTheStartedCsmAfterStop() {
        val car = Car(packetLength = 32, profileId = "bmw_id85")
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2, 0x52, 4, 0x41, 0x55))
        car.ready(receive)
        car.nativeCapacity = 5
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
            lanes = List(16) { io.github.hypercar.navigation.NavigationLane(7, true, 1) })
        val parser = Iap2Csm.Parser()
        val fromCar = mutableListOf<Iap2Csm.Frame>()
        fun consume(wire: List<Wire>) {
            assertTrue(wire.size <= car.nativeCapacity)
            fromCar += wire.filter { it.session == car.controlSession }.flatMap { parser.offer(it.body) }
        }
        fun command(id: Int, body: ByteArray) =
            car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(id, body)))
        consume(command(0x5200, Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43)))
        assertTrue(fromCar.isEmpty()) // Large 0x5204 for component 42 has started but is incomplete.
        consume(command(0x5203, Iap2Csm.u16(0, 42)))
        repeat(50) { consume(car.feed(packet(0x40, car.sequence, car.ack))) }
        assertEquals(listOf(0x5204, 0x5204, 0x5202, 0x5201), fromCar.map { it.messageId })
        assertEquals(listOf(42, 43, 43, 43), fromCar.map { Iap2Csm.parseParams(it.body).first().asU16List().single() })
        assertTrue(car.protocol.ready)
        assertFalse(car.protocol.failed)
    }

    @Test fun stoppingBeforeTheFirstSocketWriteReusesItsSequenceForTheNextResponse() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val lastWritten = car.ack
        val staged = car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
            Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42)))).single()
        val ticket = car.protocol.takeSocketWrites().single()
        assertTrue(ticket.cancellable)
        assertTrue(car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
            Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42)))).isEmpty())
        assertEquals(listOf(0L to ticket.ticket), car.cancelledWrites)
        assertTrue(car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession, Iap2Csm.encode(0x4154))).isEmpty())
        car.protocol.socketWriteFinished(ticket.ticket, null)
        val response = car.feed(packet(0x40, car.sequence, lastWritten)).single()
        assertEquals(staged.seq, response.seq)
        assertEquals(0x4155, messages(listOf(response)).single().messageId)
    }

    @Test fun emptyStopAndImmediateRestartInvalidateTheAdmittedHudTicketEvenForTheSameCue() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val ack = car.ack
        val start = Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42))
        val staged = car.feed(packet(0x40, ++car.sequence, ack, car.controlSession, start)).single()
        val old = car.protocol.takeSocketWrites().single().ticket
        val generation = car.protocol.outputGeneration
        assertTrue(car.protocol.canStartHudWrite(generation, old))
        car.feed(packet(0x40, ++car.sequence, ack, car.controlSession, Iap2Csm.encode(0x5203) + start))
        assertEquals(listOf(generation to old), car.cancelledWrites)
        assertFalse(car.protocol.canStartHudWrite(generation, old))
        car.protocol.socketWriteFinished(old, null)
        val resumed = car.feed(packet(0x40, car.sequence, ack)).single()
        assertEquals(staged.seq, resumed.seq)
        assertEquals(0x5202, messages(listOf(resumed)).single().messageId)
        val fresh = car.protocol.takeSocketWrites().single { it.cancellable }.ticket
        assertNotEquals(old, fresh)
        assertTrue(car.protocol.canStartHudWrite(generation, fresh))
    }

    @Test fun localRouteStopBlocksPendingHudBeforeTheWorkerObservesIt() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val lastWritten = car.ack
        val staged = car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
            Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42)))).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        assertTrue(car.protocol.canStartHudWrite(0, ticket))
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null, state = 0)
        assertFalse(car.protocol.canStartHudWrite(0, ticket))
        car.protocol.socketWriteFinished(ticket, null)
        val clearing = car.feed(packet(0x40, car.sequence, lastWritten)).single()
        assertEquals(staged.seq, clearing.seq)
        val update = messages(listOf(clearing)).single()
        assertEquals(0x5201, update.messageId)
        assertArrayEquals(byteArrayOf(0), Iap2Csm.parseParams(update.body).single { it.id == 1 }.value)
    }

    @Test fun localRouteStopFinishesTheStartedHudMessageWithoutAnOldArrowReference() {
        val car = Car(packetLength = 32, profileId = "bmw_id85", managedWrites = true)
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2, 0x52, 4, 0x41, 0x55))
        car.ready(receive)
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
            lanes = List(16) { io.github.hypercar.navigation.NavigationLane(7, true, 1) })
        val started = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42)))).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        assertTrue(car.protocol.canStartHudWrite(0, ticket))
        car.protocol.socketWriteFinished(ticket, car.time)
        car.navigationAllowed = false
        val output = mutableListOf(started)
        var idleStatusStarted = false
        repeat(45) {
            output += car.feed(packet(0x40, car.sequence, car.ack))
            for (write in car.protocol.takeSocketWrites()) {
                // Started 0x5204 continuations are never cancellable; the only cancellable
                // write in this window is the fresh-subscription idle 0x5201 start.
                if (write.cancellable) idleStatusStarted = true
                car.protocol.socketWriteFinished(write.ticket, car.time)
            }
        }
        assertTrue(idleStatusStarted)
        val emitted = messages(output)
        assertEquals(listOf(0x5204, 0x5201), emitted.map { it.messageId })
        assertArrayEquals(byteArrayOf(0), Iap2Csm.parseParams(emitted.last().body).single { it.id == 1 }.value)
        assertTrue(car.cancelledWrites.isEmpty())
    }

    @Test fun hudRetransmissionKeepsItsSequenceWithoutRequiringAFirstFragmentPermit() {
        val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        openHudTestLink(engine, managed = true)
        val diagnostics = mutableListOf<String>()
        engine.onLinkDiagnostic = { diagnostics += it }
        var sourceActive = true
        assertTrue(engine.queueBulkControl(byteArrayOf(1, 2, 3), true, 0x5201, { sourceActive }))
        engine.flushBulkControl(4, 8)
        val first = split(engine.takeOutput()).single()
        val firstWrite = engine.takeSocketWrites().single()
        assertTrue(firstWrite.hudFirst)
        engine.socketWriteFinished(firstWrite.ticket, 4)
        // The guarded first write is now in the ACK window. A late cancellation
        // for that same ticket must not disarm the existing retransmit timer.
        engine.socketWriteFinished(firstWrite.ticket, null)
        assertEquals(4_004L, engine.nextRetryDeadlineMillis())
        sourceActive = false
        engine.advanceTime(4_003)
        assertTrue(diagnostics.isEmpty())
        engine.advanceTime(4_004)
        assertEquals(listOf("hud_ack_timeout count=1 id=0x5201 seq=${first.seq} hud_serial=1 " +
            "peer_ack=${(first.seq - 1) and 255} outstanding=1"), diagnostics)
        val retransmitted = split(engine.takeOutput()).single()
        val retryWrite = engine.takeSocketWrites().single()
        assertTrue(retryWrite.cancellable)
        assertFalse(retryWrite.hudFirst)
        assertEquals(first.seq, retransmitted.seq)
        assertArrayEquals(first.body, retransmitted.body)
    }

    @Test fun nativeSourceRejectionDiscardsItsCsmEvenIfTheSourceHasAlreadyReturned() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.navigationAllowed = true
        val cue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        car.navigationCue = cue
        val lastWritten = car.ack
        val staged = car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
            Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42)))).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        car.navigationCue = null
        assertFalse(car.protocol.canStartHudWrite(0, ticket))
        car.navigationCue = cue.copy(instruction = "新指引")
        car.protocol.socketWriteFinished(ticket, null, sourceRevoked = true)
        val next = car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession, Iap2Csm.encode(0x4154)))
        assertEquals(staged.seq, next.first().seq)
        assertEquals(0x4155, messages(next).single().messageId)
        val callReply = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(callReply.ticket, car.time)
        val fresh = messages(car.feed(packet(0x40, car.sequence, car.ack))).single { it.messageId == 0x5202 }
        assertEquals("新指引", Iap2Csm.parseParams(fresh.body).single { it.id == 2 }.asStringOrNull())
    }

    @Test fun rfcommRechecksTheHudStartAfterEarlierSocketBytesHaveBeenWritten() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val transport = RfcommTransport(java.io.Closeable {})
        var sourceActive = true
        var discarded = false
        val earlier = byteArrayOf(1, 2, 3)
        assertTrue(engine.sendControl(earlier, 4, awaitAck = false))
        assertTrue(engine.queueBulkControl(byteArrayOf(4, 5, 6), false, 0x5201, { sourceActive },
            onDiscarded = { discarded = true }))
        engine.flushBulkControl(4, 8)

        val writes = mutableListOf<Wire>()
        transport.writeOutput(engine) { bytes ->
            writes += split(bytes)
            HudSourceWrites.publish { sourceActive = false }
        }
        assertArrayEquals(earlier, writes.single().body)
        assertTrue(discarded)
        assertTrue(engine.sendControl(byteArrayOf(7), 5, awaitAck = false))
        val next = split(engine.takeOutput()).single { it.session != 0 }
        assertEquals((writes.single().seq + 1) and 0xff, next.seq)
    }

    @Test fun rfcommFinishesAStartedHudMessageAfterTheSourceStops() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false, maxLength = 32)
        val transport = RfcommTransport(java.io.Closeable {})
        val cue = ByteArray(44) { it.toByte() }
        var sourceActive = true
        var discarded = false
        var completed = false
        assertTrue(engine.queueBulkControl(cue, false, 0x5202, { sourceActive },
            onDiscarded = { discarded = true }, onWritten = { completed = true }))

        val output = ByteArrayOutputStream()
        engine.flushBulkControl(4, 8)
        transport.writeOutput(engine, output::write)
        assertEquals(1, split(output.toByteArray()).size)
        assertFalse(completed)
        HudSourceWrites.publish { sourceActive = false }
        engine.discardUnstartedBulkControl()
        engine.flushBulkControl(5, 8)
        assertFalse(completed)
        transport.writeOutput(engine, output::write)
        assertTrue(completed)

        val writes = split(output.toByteArray())
        assertEquals(2, writes.size)
        assertArrayEquals(cue, writes[0].body + writes[1].body)
        assertEquals((writes[0].seq + 1) and 0xff, writes[1].seq)
        assertFalse(discarded)
    }

    @Test fun rfcommRejectsHudWhenLocalStopWinsDuringSourceValidation() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val transport = RfcommTransport(Closeable { fail("stop aborted an unadmitted write") })
        var checkingTheFirstWrite = false
        var discarded = false
        assertTrue(engine.queueBulkControl(byteArrayOf(4, 5, 6), false, 0x5201, canStart = {
            if (checkingTheFirstWrite) transport.noteLocalStop()
            true
        }, onDiscarded = { discarded = true }))
        engine.flushBulkControl(4, 8)
        checkingTheFirstWrite = true

        assertEquals(0, transport.writeOutput(engine) { fail("HUD reached a stopped RFCOMM socket") })
        assertTrue(transport.localStopRequested)
        assertTrue(discarded)
    }

    @Test fun rfcommDefersFirstHudByteWhenACompletedReadIsWaitingForTheChannelLock() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val transport = RfcommTransport(Closeable { fail("a pending read should not close RFCOMM") })
        val required = byteArrayOf(1, 2, 3)
        val hud = byteArrayOf(4, 5, 6)
        var discarded = false
        assertTrue(engine.sendControl(required, 4, awaitAck = false))
        assertTrue(engine.queueBulkControl(hud, false, 0x5201, { true }, onDiscarded = { discarded = true }))
        engine.flushBulkControl(4, 8)

        val output = ByteArrayOutputStream()
        transport.writeOutput(engine) { bytes ->
            output.write(bytes)
            transport.setSocketReadPending(true)
        }
        val earlier = split(output.toByteArray())
        assertEquals(listOf(required.toList()), earlier.map { it.body.toList() })
        assertTrue(engine.hasBulkControl)
        assertFalse(discarded)

        transport.setSocketReadPending(false)
        output.reset()
        engine.flushBulkControl(5, 8)
        transport.writeOutput(engine, output::write)
        val resumed = split(output.toByteArray()).single()
        assertArrayEquals(hud, resumed.body)
        assertEquals((earlier.single().seq + 1) and 0xff, resumed.seq)
    }

    @Test fun rfcommDefersAnUnsentCallReportUntilThePendingStopCanBeHandled() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true, rfcommWriteFeedback = true)
        openHudTestLink(engine, managed = true)
        val transport = RfcommTransport(Closeable { fail("a pending read should not close RFCOMM") })
        val calls = Iap2StatusSubscriptions()
        calls.authenticated()
        assertTrue(calls.handle(Iap2Csm.Frame(0x4154, byteArrayOf())))
        val report = Iap2Csm.encode(0x4155, Iap2Csm.u8(2, 0))
        val preceding = Iap2Csm.encode(0x4c01, byteArrayOf())
        assertTrue(engine.sendControl(preceding, 4, awaitAck = false))
        assertTrue(engine.queueBulkControl(report, false, 0, calls.rfcommCallWriteGuard(), ordered = true))
        engine.flushBulkControl(4, 8)

        val output = ByteArrayOutputStream()
        transport.writeOutput(engine) { bytes ->
            output.write(bytes)
            transport.setSocketReadPending(true)
        }
        val sentBeforeStop = split(output.toByteArray()).single()
        assertArrayEquals(preceding, sentBeforeStop.body)
        assertTrue(engine.hasBulkControl)

        assertTrue(calls.handle(Iap2Csm.Frame(0x4156, byteArrayOf())))
        transport.setSocketReadPending(false)
        engine.discardUnstartedBulkControl()
        assertFalse(engine.hasBulkControl)
        output.reset()
        assertTrue(engine.sendControl(preceding, 5, awaitAck = false))
        transport.writeOutput(engine, output::write)
        val afterStop = split(output.toByteArray()).single()
        assertArrayEquals(preceding, afterStop.body)
        assertEquals((sentBeforeStop.seq + 1) and 0xff, afterStop.seq)
    }

    @Test fun rfcommLocalStopImmediatelyAbortsAnAdmittedFirstHudByte() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val firstWrite = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val workers = Executors.newSingleThreadExecutor()
        val connections = RfcommConnections<Closeable>()
        val original = connections.register(Closeable { socketClosed.countDown() })
        connections.admit(original)
        val stop = connections.captureClose()
        val replacement = connections.register(Closeable { fail("replacement socket was closed") })
        connections.admit(replacement)
        assertTrue(engine.queueBulkControl(byteArrayOf(4, 5, 6), false, 0x5201, { true }))
        engine.flushBulkControl(4, 8)

        try {
            val writer = workers.submit<IOException> {
                assertThrows(IOException::class.java) {
                    original.writeOutput(engine) { bytes ->
                        assertEquals(1, bytes.size)
                        firstWrite.countDown()
                        assertTrue(finishWrite.await(3, TimeUnit.SECONDS))
                        throw IOException("socket closed")
                    }
                }
            }
            assertTrue(firstWrite.await(2, TimeUnit.SECONDS))
            stop.noteLocalStop()
            assertEquals("local stop must close the admitted socket before returning", 0L, socketClosed.count)
            assertTrue(original.isCancelled)
            assertSame(replacement, connections.session.get())
            assertFalse(replacement.localStopRequested)
            finishWrite.countDown()
            assertEquals("socket closed", writer.get(2, TimeUnit.SECONDS).message)
        } finally {
            finishWrite.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun rfcommSourcePublicationWaitsForTheFirstByteAndCanCompleteDuringTheRemainder() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val socketClosed = CountDownLatch(1)
        val transport = RfcommTransport(Closeable { socketClosed.countDown() })
        val cue = byteArrayOf(4, 5, 6)
        var sourceActive = true
        assertTrue(engine.queueBulkControl(cue, false, 0x5201, { sourceActive }))
        engine.flushBulkControl(4, 8)

        val firstWrite = CountDownLatch(1)
        val releaseFirstByte = CountDownLatch(1)
        val publicationStarted = CountDownLatch(1)
        val publicationFinished = CountDownLatch(1)
        val output = ByteArrayOutputStream()
        val workers = Executors.newFixedThreadPool(2)
        try {
            val writer = workers.submit<Int> {
                transport.writeOutput(engine) { bytes ->
                    if (output.size() == 0) {
                        assertEquals(1, bytes.size)
                        firstWrite.countDown()
                        assertTrue(releaseFirstByte.await(2, TimeUnit.SECONDS))
                    } else {
                        assertTrue(publicationFinished.await(2, TimeUnit.SECONDS))
                        assertFalse(socketClosed.await(1_250, TimeUnit.MILLISECONDS))
                    }
                    output.write(bytes)
                }
            }
            assertTrue(firstWrite.await(2, TimeUnit.SECONDS))
            val stop = workers.submit {
                publicationStarted.countDown()
                HudSourceWrites.publish { sourceActive = false }
                publicationFinished.countDown()
            }
            assertTrue(publicationStarted.await(2, TimeUnit.SECONDS))
            assertFalse(publicationFinished.await(100, TimeUnit.MILLISECONDS))
            releaseFirstByte.countDown()
            stop.get(2, TimeUnit.SECONDS)
            assertEquals(13, writer.get(3, TimeUnit.SECONDS))
            assertArrayEquals(cue, split(output.toByteArray()).single().body)
        } finally {
            releaseFirstByte.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun rfcommClosesAStalledFirstHudByteAndUnblocksSourcePublication() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val socketClosed = CountDownLatch(1)
        val transport = RfcommTransport(Closeable { socketClosed.countDown() })
        var sourceActive = true
        assertTrue(engine.queueBulkControl(byteArrayOf(4, 5, 6), false, 0x5201, { sourceActive }))
        engine.flushBulkControl(4, 8)

        val firstWrite = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val writer = workers.submit<IOException> {
                try {
                    transport.writeOutput(engine) {
                        firstWrite.countDown()
                        assertTrue(socketClosed.await(3, TimeUnit.SECONDS))
                        throw IOException("socket closed")
                    }
                    throw AssertionError("stalled write returned")
                } catch (error: IOException) {
                    error
                }
            }
            assertTrue(firstWrite.await(2, TimeUnit.SECONDS))
            val stop = workers.submit { HudSourceWrites.publish { sourceActive = false } }
            assertEquals("socket closed", writer.get(4, TimeUnit.SECONDS).cause?.message)
            stop.get(2, TimeUnit.SECONDS)
            assertFalse(sourceActive)
            assertFalse(transport.localStopRequested)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun rfcommDiscardedHudStartDoesNotPostponeKeepalive() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val transport = RfcommTransport(Closeable {})
        val trace = mutableListOf<Int>()
        engine.onFrameSent = { _, _, _, session, _ -> trace += session }
        val deadline = engine.nextDeadlineMillis()!!
        var sourceActive = true
        assertTrue(engine.queueBulkControl(byteArrayOf(4, 5, 6), false, 0x5201, { sourceActive }))
        engine.flushBulkControl(deadline - 1, 8)

        HudSourceWrites.publish { sourceActive = false }
        assertEquals(0, transport.writeOutput(engine) { fail("revoked HUD reached RFCOMM") })
        assertTrue(trace.isEmpty())
        engine.advanceTime(deadline)
        val keepalive = split(engine.takeOutput()).single()
        assertEquals(0x40, keepalive.control)
        assertEquals(0, keepalive.session)
        assertEquals(listOf(0), trace)
        assertTrue(keepalive.body.isEmpty())
    }

    @Test fun rfcommPartialInboundControlOnlyDefersNewHudAndKeepsLinkOutputMoving() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false, maxLength = 32)
        val transport = RfcommTransport(Closeable {})
        val output = ByteArrayOutputStream()
        val route = ByteArray(44) { it.toByte() }
        assertTrue(engine.queueBulkControl(route, false, 0x5202, { true }))
        engine.flushBulkControl(4, 8)
        transport.writeOutput(engine, output::write)
        val first = split(output.toByteArray()).single()
        output.reset()

        val stop = packet(0x40, 87, first.seq, 1, Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42)))
        engine.feed(stop.copyOf(11), 5)
        assertTrue(engine.queueBulkControl(byteArrayOf(99), false, 0x5202, { true }))
        val required = byteArrayOf(11, 22, 33)
        assertTrue(engine.sendControl(required, 5, awaitAck = false))
        engine.flushBulkControl(5, 8)
        transport.writeOutput(engine, output::write)
        assertEquals(listOf(route.copyOfRange(22, 44).toList(), required.toList()),
            split(output.toByteArray()).map { it.body.toList() })
        assertTrue(engine.hasBulkControl)
        output.reset()

        val keepaliveDeadline = engine.nextDeadlineMillis()!!
        engine.advanceTime(keepaliveDeadline)
        transport.writeOutput(engine, output::write)
        assertEquals(0, split(output.toByteArray()).single().session)

        // Unknown stream prefix stops deferring optional work after its fixed grace period.
        output.reset()
        engine.flushBulkControl(6_000, 8)
        transport.writeOutput(engine, output::write)
        assertArrayEquals(byteArrayOf(99), split(output.toByteArray()).single().body)
    }

    @Test fun rfcommRetransmitsAnUnacknowledgedHudFrameAfterTheSourceStops() {
        val engine = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        openHudTestLink(engine, managed = false)
        val transport = RfcommTransport(Closeable {})
        val cue = byteArrayOf(4, 5, 6)
        var sourceActive = true
        assertTrue(engine.queueBulkControl(cue, true, 0x5201, { sourceActive }))
        engine.flushBulkControl(4, 8)
        val output = ByteArrayOutputStream()
        transport.writeOutput(engine, output::write)
        val first = split(output.toByteArray()).single()

        HudSourceWrites.publish { sourceActive = false }
        engine.discardUnstartedBulkControl()
        engine.advanceTime(System.nanoTime() / 1_000_000 + 5_000)
        output.reset()
        transport.writeOutput(engine, output::write)
        val retry = split(output.toByteArray()).single { it.session != 0 }
        assertEquals(first.seq, retry.seq)
        assertArrayEquals(cue, retry.body)
    }

    private fun openHudTestLink(engine: Iap2LinkEngine, managed: Boolean, maxLength: Int = 65535) {
        engine.start(0, passive = true)
        engine.feed(Iap2LinkEngine.MARKER, 1)
        engine.takeOutput()
        val sync = Iap2LinkEngine.SynchronizationPayload(32, maxLength, 4000, 1000, 4, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2)))
        engine.feed(packet(0x80, 86, 0, body = sync.encode()), 2)
        val answer = split(engine.takeOutput()).single()
        val ticket = if (managed) engine.takeSocketWrites().single().ticket else 0L
        engine.feed(packet(0x40, 86, answer.seq), 3, writtenSynAck = ticket)
        engine.takeOutput()
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
    }

    @Test fun aStartedCsmAndControlResponseDrainWhileNewBulkStartsArePaused() {
        val car = Car(packetLength = 32, profileId = "bmw_id85", managedWrites = true)
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2, 0x52, 4, 0x41, 0x55))
        car.ready(receive)
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
            lanes = List(16) { io.github.hypercar.navigation.NavigationLane(7, true, 1) })
        fun incoming(id: Int, body: ByteArray = byteArrayOf()) =
            packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(id, body))
        val staged = car.feed(incoming(0x5200, Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43))).single()
        val write = car.protocol.takeSocketWrites().single()
        car.protocol.socketWriteFinished(write.ticket, car.time)
        car.allowBulkStart = false
        car.nativeCapacity = 2
        val output = mutableListOf(staged)
        output += car.feed(incoming(0x5203, Iap2Csm.u16(0, 42)) + incoming(0x4154))
        repeat(45) { output += car.feed(packet(0x40, car.sequence, car.ack)) }
        val frames = messages(output)
        assertEquals(listOf(0x5204, 0x4155), frames.map { it.messageId })
        assertEquals(42, Iap2Csm.parseParams(frames.first().body).first().asU16List().single())
        assertTrue(car.cancelledWrites.isEmpty())
        val callReply = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(callReply.ticket, car.time)
        car.nativeCapacity = 64
        car.allowBulkStart = true
        car.feed(packet(0x40, car.sequence, car.ack))
        assertTrue(car.protocol.takeSocketWrites().single().cancellable)
    }

    @Test fun wifiSynAckRequiresLinkAcknowledgementOrFirstControlPacket() {
        val car = Car(profileId = "bmw_id9")
        val peer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2),
                Iap2LinkEngine.SessionDescriptor(2, 1, 2)))
        val echo = car.feed(packet(0x80, car.sequence, 0, body = peer.encode())).single()
        assertTrue(car.feed(packet(0x40, car.sequence + 1, echo.seq, 2, byteArrayOf(1))).isEmpty())
        assertTrue(car.feed(packet(0x40, car.sequence + 1, echo.seq)).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        assertEquals(0x1d00, messages(car.feed(packet(0x40, car.sequence, echo.seq))).single().messageId)
    }

    @Test fun wifiFirstEaFrameAcknowledgesOnlyAnActuallyAdvertisedCompatibilitySession() {
        val cases = listOf(
            Triple(Iap2LinkEngine.SessionDescriptor(3, 2, 1), 65535, true),
            Triple(Iap2LinkEngine.SessionDescriptor(3, 2, 1), 26, false),
            Triple(Iap2LinkEngine.SessionDescriptor(3, 2, 2), 65535, false),
            Triple(Iap2LinkEngine.SessionDescriptor(4, 2, 1), 65535, false),
        )
        for ((ea, limit, accepted) in cases) {
            val car = Car(profileId = "bmw_id85")
            val peer = Iap2LinkEngine.SynchronizationPayload(5, limit, 0, 0, 0, 0,
                listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2),
                    Iap2LinkEngine.SessionDescriptor(2, 1, 2), ea))
            val echo = car.feed(packet(0x80, car.sequence, 0, body = peer.encode())).single()
            val first = packet(0x40, car.sequence + 1, echo.seq, ea.id, byteArrayOf(1))
            if (accepted) {
                val afterEa = car.feed(first)
                assertEquals(0x1d00, messages(afterEa).single().messageId)
                assertEquals(++car.sequence, afterEa.last().ack)
                assertTrue(messages(car.feed(first)).isEmpty())
                assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })
                assertFalse(car.protocol.ready)
            } else {
                assertTrue(car.feed(first).isEmpty())
                assertEquals("LINK", car.protocol.diagnosticPhase)
                assertEquals(0x1d00, messages(car.feed(packet(0x40, car.sequence, echo.seq))).single().messageId)
            }
        }
    }

    @Test fun lateIdentificationCertificateAndProofCannotAdvanceTheirHandshakePhase() {
        val identification = Car(profileId = "bmw_id9")
        identification.start()
        identification.time += 15_001
        assertTrue(identification.message(0x1d01).isEmpty())
        assertTrue(identification.protocol.failed)

        val certificate = Car(profileId = "bmw_id9")
        certificate.start()
        certificate.message(0x1d01)
        certificate.time += 10_001
        assertTrue(certificate.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).isEmpty())
        assertTrue(certificate.protocol.failed)

        val proof = Car(profileId = "bmw_id9")
        proof.start()
        proof.message(0x1d01)
        proof.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
        proof.time += 10_001
        assertTrue(proof.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
        assertTrue(proof.protocol.failed)
    }

    @Test fun extensionProbeDuringId9AuthenticationDoesNotRestartMfiOrReplaceTheControlSession() {
        val car = Car(profileId = "bmw_id9")
        val proposal = byteArrayOf(2, 32, 4, 0, 0, 0, 0, 0, 0, 0, 1, 98, 1, 42, -128, 2)
        car.ready(beforeChallenge = {
            val syn = packet(0x80, 71, 0, body = proposal)
            assertTrue(car.feed(syn.copyOf(13), eventChannel = true).isEmpty())
            assertTrue(car.feed(syn.copyOfRange(13, syn.size), eventChannel = true).isEmpty())
        })
        assertTrue(car.protocol.ready)
        assertTrue(car.logs.any { "transport=wifi syn_reject" in it && "linkVersion=2" in it && "unrel=1" in it })
        val readiness = car.transportReadiness.toList()
        assertTrue(car.feed(packet(0x80, 72, 0, body = proposal.copyOf(2))).isEmpty())
        assertTrue(car.logs.any { "reason=short_header" in it })
        assertEquals(readiness, car.transportReadiness)
        assertTrue(car.protocol.ready)
    }

    @Test fun wifiHandshakeUsesIngressTimeAndTheFinalFragmentOfTheResponse() {
        val car = Car(profileId = "bmw_id9")
        car.start()
        val timely = car.time
        val delayedWorker = timely + 15_001
        val identification = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x1d01))
        car.protocol.advance(delayedWorker, allowHandshakeExpiry = false)
        car.protocol.ingest(identification, delayedWorker, receivedAtMillis = timely)
        assertEquals(listOf(0x1d02, 0xaa00),
            messages(split(car.protocol.advance(delayedWorker))).map { it.messageId })

        val fragmented = Car(profileId = "bmw_id9")
        fragmented.start()
        val body = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "test"))
        fragmented.feed(packet(0x40, ++fragmented.sequence, fragmented.ack, fragmented.controlSession, body.copyOfRange(0, 7)))
        fragmented.time += 15_001
        val reply = fragmented.feed(packet(0x40, ++fragmented.sequence, fragmented.ack, fragmented.controlSession,
            body.copyOfRange(7, body.size)))
        assertTrue(messages(reply).isEmpty())
        assertTrue(fragmented.protocol.failed)
    }

    @Test fun wifiDoesNotAcceptTruncatedOrMalformedInitialIdentification() {
        val car = Car(profileId = "bmw_id9")
        assertEquals(0x1d00, car.start().single().messageId)
        assertTrue(car.message(0x1d01, byteArrayOf(0)).isEmpty())
        assertTrue(car.message(0x1d01, Iap2Csm.param(7, byteArrayOf(0x52))).isEmpty())
        assertEquals("IDENTIFICATION", car.protocol.diagnosticPhase)
        assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })
    }

    @Test fun wifiProfilesEchoTheEaCompatibilityDescriptorOnlyWhenOffered() {
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        val fileTransfer = Iap2LinkEngine.SessionDescriptor(2, 1, 2)
        val ea = Iap2LinkEngine.SessionDescriptor(3, 2, 1)
        val otherEa = Iap2LinkEngine.SessionDescriptor(4, 2, 1)
        val controlAndFile = listOf(control, fileTransfer)
        val cases = listOf(
            Triple(controlAndFile + ea, controlAndFile + ea, 19),
            Triple(controlAndFile, controlAndFile, 16),
            Triple(controlAndFile + otherEa, controlAndFile, 16),
            Triple(listOf(control, ea), listOf(control, ea), 16),
        )
        val profiles = HeadUnitProfiles.builtin.map { it.id } + listOf("", "remote_profile")
        for (profile in profiles) {
            for ((offered, expected, bodySize) in cases) {
                val car = Car(window = 5, profileId = profile)
                car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
                val syn = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0, offered)
                val reply = car.feed(packet(0x80, car.sequence, 0, body = syn.encode())).single()
                assertEquals(0xc0, reply.control)
                assertEquals(car.sequence, reply.ack)
                val id9Offer = profile == "bmw_id9" && otherEa in offered
                assertEquals(profile, if (id9Offer) offered else expected, Iap2LinkEngine.SynchronizationPayload.decode(reply.body)?.sessions)
                assertEquals(profile, if (id9Offer) 19 else bodySize, reply.body.size)
                val afterAck = car.feed(packet(0x40, car.sequence, reply.seq))
                assertEquals(0x1d00, messages(afterAck).single().messageId)
            }
        }
    }

    @Test fun wifiAcceptsNewSynAndRecoversAfterLinkResetOnTheSameAirPlayTransport() {
        val car = Car()
        car.ready()
        val generation = car.protocol.outputGeneration
        val sync = Iap2LinkEngine.SynchronizationPayload(car.window, car.packetLength, 0, 0, 0, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2), Iap2LinkEngine.SessionDescriptor(2, 1, 2)))
        assertTrue(car.feed(packet(0x80, 86, 0, body = sync.encode())).isEmpty())
        assertEquals(generation, car.protocol.outputGeneration)
        val newSequence = (car.sequence + 20) and 255
        val echo = car.feed(packet(0x80, newSequence, 0, body = sync.encode())).single()
        assertEquals(0xc0, echo.control)
        assertEquals(generation + 1, car.protocol.outputGeneration)
        assertEquals(0x1d00, messages(car.feed(packet(0x40, newSequence, echo.seq))).single().messageId)
        car.feed(packet(0x10, newSequence, echo.seq))
        assertFalse(car.protocol.failed)
        assertEquals(generation + 2, car.protocol.outputGeneration)
        car.time += 16_000
        assertEquals(0x1d00, car.start().single().messageId)
    }

    @Test fun rtspRejectionRevokesReadyAndWaitsForNewWifiIap2Handshake() {
        val car = Car()
        car.ready()
        val generation = car.protocol.outputGeneration
        assertTrue(car.protocol.ready)
        val partialPacket = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2LinkEngine.MARKER)
        assertTrue(car.feed(partialPacket.copyOfRange(0, Iap2LinkEngine.HEADER_BYTES)).isEmpty())
        car.protocol.transportRejected(car.time++)
        assertEquals(generation + 1, car.protocol.outputGeneration)
        assertFalse(car.protocol.ready)
        assertEquals(false, car.transportReadiness.last())
        car.time += 20_000
        assertTrue(car.protocol.advance(car.time++).isEmpty())
        assertFalse(car.protocol.failed)
        assertTrue(car.feed(partialPacket.copyOfRange(Iap2LinkEngine.HEADER_BYTES, partialPacket.size)).isEmpty())
        car.ready()
        assertTrue(car.protocol.ready)
    }

    @Test fun queuedRtspReplyCannotResetTheNextGenerationAfterRejectionOrPeerRestart() {
        for (rejected in listOf(true, false)) {
            val car = Car()
            car.ready()
            val old = car.protocol.outputGeneration
            val reset = packet(0x10, car.sequence, car.ack)
            if (rejected) car.protocol.transportRejected(car.time++)
            else car.protocol.ingest(reset, car.time++, eventChannel = true)
            car.ready()
            val current = car.protocol.outputGeneration
            assertEquals(old + 1, current)
            car.protocol.ingest(reset, car.time++, eventChannel = false, standalone = true, replyGeneration = old)
            assertEquals(current, car.protocol.outputGeneration)
            assertTrue(car.protocol.ready)
            // A matching response and an unsolicited type 130 record are both still valid.
            car.protocol.ingest(reset, car.time++, eventChannel = false, standalone = true,
                replyGeneration = if (rejected) current else -1L)
            assertEquals(current + 1, car.protocol.outputGeneration)
            assertFalse(car.protocol.ready)
        }
    }

    @Test fun replacingType130DiscardsPartialBytesBeforeTheNewDetectAndSyn() {
        val car = Car()
        car.ready()
        val generation = car.protocol.outputGeneration
        val old = packet(0x40, ++car.sequence, car.ack, car.controlSession, ByteArray(512))
        assertTrue(car.feed(old.copyOf(Iap2LinkEngine.HEADER_BYTES)).isEmpty())

        car.protocol.transportRejected(car.time++, tunnelReplaced = true)

        assertEquals(generation + 1, car.protocol.outputGeneration)
        assertFalse(car.protocol.ready)
        car.ready()
        assertTrue(car.protocol.ready)
    }

    @Test fun restartOnlyAcceptsTheAckForTheCurrentSynAck() {
        val car = Car(window = 5, profileId = "bmw_id85")
        car.ready()
        val previousAck = car.ack
        car.feed(Iap2LinkEngine.MARKER)
        val peer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 37, 73, 1, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        val synAck = car.feed(packet(0x80, car.sequence, 0, body = peer.encode())).single()
        assertNotEquals(previousAck, synAck.seq)
        assertNotEquals(100, synAck.seq) // The previous handshake's SYN|ACK.
        assertTrue(car.feed(packet(0x40, car.sequence, previousAck)).isEmpty())
        assertTrue(car.feed(packet(0x40, car.sequence, (synAck.seq + 70) and 255)).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        val stale = Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42))
        assertTrue(car.feed(packet(0x40, car.sequence + 1, (synAck.seq + 70) and 255, car.controlSession, stale)).isEmpty())
        assertEquals(listOf(0x1d00), messages(car.feed(packet(0x40, car.sequence, synAck.seq))).map { it.messageId })
    }

    @Test fun hft1LinkAckWithoutProofExplainsHudFailureAndLateProofCannotResumeTheLink() {
        val car = Car(profileId = "generic", deviceUuidProfileId = "honda_hft1", controlSession = 7)
        car.navigationAllowed = true
        car.start()
        car.message(0x1d01, Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
        val started = car.time
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        car.feed(packet(0x40, car.sequence, car.ack), eventChannel = true)
        car.protocol.advance(started + 10_000)
        assertFalse(car.protocol.failed)
        assertTrue(car.protocol.advance(started + 10_001).isEmpty())
        assertTrue(car.protocol.failed)
        assertEquals(HudGuidanceStatus.AUTH_TIMEOUT, car.protocol.hudStatus)
        assertTrue(car.logs.any { "HFT1" in it && "event=1" in it && "aa02_ack=true" in it })
        car.protocol.end()
        val proof = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64) { 9 }))
        val late = packet(0x40, car.sequence + 1, car.ack, 7, proof)
        fun observe(bytes: ByteArray, generation: Long = -1) =
            car.protocol.observeClosedIngress(bytes, started + 10_100, false, generation)
        observe(late, car.protocol.outputGeneration + 1)
        observe(packet(0x40, car.sequence + 1, car.ack, 2, proof))
        observe(late.copyOf(12))
        assertFalse(car.logs.any { "aa03_header=true" in it })
        repeat(10) { observe(late) }
        assertEquals(1, car.logs.count { "aa03_header=true" in it && "control" in it && "late_ms=100" in it })
        assertFalse(car.protocol.ready)
        assertTrue(car.protocol.advance(started + 10_200).isEmpty())
    }

    @Test fun hft1ProofDeadlineUsesIngressTimeEvenWhenWorkerIsDelayed() {
        for (late in listOf(0L, 1L)) {
            val car = Car(profileId = "generic", deviceUuidProfileId = "honda_hft1")
            car.navigationAllowed = true
            car.start()
            car.message(0x1d01, Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
            val deadline = car.time + 10_000
            car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1, 2, 3)))
            val proof = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, ByteArray(64) { 9 }))
            car.protocol.ingest(packet(0x40, ++car.sequence, car.ack, car.controlSession, proof),
                deadline + 50, receivedAtMillis = deadline + late, eventChannel = true)
            val output = messages(split(car.protocol.advance(deadline + 50)))
            assertEquals(if (late == 0L) 1 else 0, output.count { it.messageId == 0xaa05 })
            assertEquals(late != 0L, car.protocol.failed)
            if (late == 0L) {
                assertTrue(car.logs.any { "result=verified" in it && "max_queue_ms=50" in it })
            } else {
                assertEquals(HudGuidanceStatus.AUTH_TIMEOUT, car.protocol.hudStatus)
                assertTrue(car.logs.any { "AA03 late_ms=1" in it })
            }
        }
    }

    @Test fun hft1HudDistinguishesMissingSubscriptionSourceAndTripAndResetsOnRestart() {
        val car = Car(profileId = "generic", deviceUuidProfileId = "honda_hft1")
        car.navigationAllowed = true
        car.ready(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)))
        car.feed(packet(0x40, car.sequence, car.ack))
        assertEquals(HudGuidanceStatus.WAIT_SUBSCRIPTION, car.protocol.hudStatus)
        car.message(0x5200, Iap2Csm.u16(0, 42))
        assertEquals(HudGuidanceStatus.WAIT_SOURCE, car.protocol.hudStatus)
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, null)
        car.feed(packet(0x40, car.sequence, car.ack))
        assertEquals(HudGuidanceStatus.WAIT_TRIP, car.protocol.hudStatus)
        car.navigationCue = car.navigationCue!!.copy(distanceMeters = 33)
        car.feed(packet(0x40, car.sequence, car.ack))
        assertEquals(HudGuidanceStatus.READY, car.protocol.hudStatus)
        assertTrue(car.logs.any { "hft1_turn_without_full_trip" in it })
        car.navigationCue = car.navigationCue!!.copy(remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        car.feed(packet(0x40, car.sequence, car.ack))
        assertEquals(HudGuidanceStatus.READY, car.protocol.hudStatus)
        car.protocol.transportRejected(car.time++)
        assertNull(car.protocol.hudStatus)
    }

    @Test fun hft1HudDoesNotTreatOtherGenericReceiversOrUndeclaredSupportAsAuthTimeout() {
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x50, 1))
        for (id in listOf("generic", "honda_hft1")) {
            val car = Car(profileId = "generic", deviceUuidProfileId = id)
            car.navigationAllowed = true
            car.ready(receive)
            car.feed(packet(0x40, car.sequence, car.ack))
            assertEquals(if (id == "generic") null else HudGuidanceStatus.NOT_DECLARED, car.protocol.hudStatus)
        }
    }

    @Test fun hondaHft1ConfirmsOnlyTheCurrentWrittenWifiEchoWithAStandaloneAck() {
        val car = Car(profileId = "generic", deviceUuidProfileId = "honda_hft1", managedWrites = true)
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        val offer = Iap2LinkEngine.SynchronizationPayload(64, 8192, 10000, 500, 30, 20,
            listOf(control, Iap2LinkEngine.SessionDescriptor(2, 1, 1)))
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        assertTrue(car.feed(packet(0xc0, 0, 99, body = offer.encode())).isEmpty())
        val syn = packet(0x80, 255, 0, body = offer.encode())
        val old = car.feed(syn).single()
        val oldWrite = car.protocol.takeSocketWrites().single().ticket
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val echo = car.feed(syn).single()
        assertEquals(offer.sessions, Iap2LinkEngine.SynchronizationPayload.decode(echo.body)?.sessions)
        val written = car.protocol.takeSocketWrites().single().ticket
        val reply = packet(0xc0, 0, echo.seq, body = echo.body)
        fun ingest(bytes: ByteArray, ticket: Long) = split(car.protocol.feed(bytes, car.time++, ticket, eventChannel = true))
        assertTrue(ingest(packet(0xc0, 0, old.seq, body = old.body), oldWrite).isEmpty())
        assertTrue(ingest(packet(0xc0, 0, old.seq, body = old.body), written).isEmpty())
        assertTrue(ingest(reply, oldWrite).isEmpty())
        assertTrue(ingest(reply.copyOf(Iap2LinkEngine.HEADER_BYTES), oldWrite).isEmpty())
        assertTrue(ingest(reply.copyOfRange(Iap2LinkEngine.HEADER_BYTES, reply.size), written).isEmpty())
        assertTrue(ingest(packet(0xc0, 255, echo.seq, body = echo.body), written).isEmpty())
        val missingFile = offer.copy(sessions = listOf(control)).encode()
        assertTrue(ingest(packet(0xc0, 0, echo.seq, body = missingFile), written).isEmpty())
        val mismatchedVersion = offer.copy(sessions = listOf(control.copy(version = 1), offer.sessions.last())).encode()
        assertTrue(ingest(packet(0xc0, 0, echo.seq, body = mismatchedVersion), written).isEmpty())
        val reservedAlias = offer.copy(sessions = offer.sessions + Iap2LinkEngine.SessionDescriptor(0, 1, 1)).encode()
        assertTrue(ingest(packet(0xc0, 0, echo.seq, body = reservedAlias), written).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)

        val out = ingest(reply, written)
        assertEquals(listOf(0x40, 0x40), out.map { it.control })
        assertEquals(listOf(0, 1), out.map { it.session })
        assertEquals(listOf(0, 0), out.map { it.ack })
        assertEquals(echo.seq, out.first().seq)
        assertEquals(listOf(0x1d00), messages(out).map { it.messageId })
        assertTrue(ingest(reply, written).isEmpty())
    }

    @Test fun hondaHft1RequiresSocketWriteConfirmationForTheExtraSynAck() {
        val car = Car(profileId = "generic", deviceUuidProfileId = "honda_hft1")
        val offer = Iap2LinkEngine.SynchronizationPayload(64, 8192, 10000, 500, 30, 20,
            listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2), Iap2LinkEngine.SessionDescriptor(2, 1, 1)))
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val echo = car.feed(packet(0x80, 23, 0, body = offer.encode())).single()
        assertTrue(car.feed(packet(0xc0, 24, echo.seq, body = echo.body)).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        assertEquals(listOf(0x1d00), messages(car.feed(packet(0x40, 23, echo.seq))).map { it.messageId })
    }

    @Test fun id9Issue319KeepsThreeSessionsAndAcceptsTheAccessoryPlainAck() {
        val sessions = listOf(Iap2LinkEngine.SessionDescriptor(175, 0, 2),
            Iap2LinkEngine.SessionDescriptor(191, 1, 2), Iap2LinkEngine.SessionDescriptor(234, 2, 1))
        val offer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0, sessions)
        val car = Car(profileId = "bmw_id9", controlSession = 175, managedWrites = true)
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val echo = car.feed(packet(0x80, 156, 0, body = offer.encode())).single()
        assertEquals(offer.copy(maxOutgoing = 32), Iap2LinkEngine.SynchronizationPayload.decode(echo.body))
        val ticket = car.protocol.takeSocketWrites().single().ticket
        fun receive(seq: Int, session: Int = 0, body: ByteArray = byteArrayOf(), written: Long = ticket) =
            split(car.protocol.feed(packet(0x40, seq, echo.seq, session, body), car.time++, written, eventChannel = true))
        assertTrue(receive(156, written = 0).isEmpty())
        assertTrue(receive(157, 3, byteArrayOf(1)).isEmpty())
        val first = receive(156)
        assertEquals(listOf(0x1d00), messages(first).map { it.messageId })
        assertEquals(175, first.last().session)
        assertEquals(156, first.last().ack)
        assertTrue(messages(receive(156)).isEmpty())
    }

    @Test fun id9ReplacesUnconfirmedSynAndOnlyIdentifiesOnTheCurrentWrittenEcho() {
        val car = Car(profileId = "bmw_id9", controlSession = 175, managedWrites = true)
        val protocol = car.protocol
        val sessions = listOf(Iap2LinkEngine.SessionDescriptor(175, 0, 2),
            Iap2LinkEngine.SessionDescriptor(191, 1, 2), Iap2LinkEngine.SessionDescriptor(234, 2, 1))
        val offer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0, sessions)
        fun syn(seq: Int) = packet(0x80, seq, 0, body = offer.encode())
        protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val old = car.feed(syn(156)).single()
        val oldTicket = protocol.takeSocketWrites().single().ticket
        val generation = protocol.outputGeneration
        val oldAck = packet(0x40, 156, old.seq)
        protocol.ingest(oldAck.copyOf(5), car.time++, oldTicket, eventChannel = false)
        protocol.ingest(syn(156), car.time++, eventChannel = true)
        protocol.ingest(syn(157), car.time++, eventChannel = true)
        protocol.ingest(syn(157), car.time++, eventChannel = true)
        val echo = split(protocol.advance(car.time++)).single()
        val ticket = protocol.takeSocketWrites().single().ticket
        assertEquals(157, echo.ack)
        assertEquals(generation + 1, protocol.outputGeneration)
        assertNotEquals(oldTicket, ticket)
        fun receive(bytes: ByteArray, write: Long, event: Boolean = true) =
            split(protocol.feed(bytes, car.time++, write, eventChannel = event))
        assertTrue(receive(oldAck.copyOfRange(5, oldAck.size), ticket, false).isEmpty())
        assertTrue(receive(oldAck, ticket).isEmpty())
        assertTrue(receive(packet(0xc0, 157, old.seq, body = old.body), ticket).isEmpty())
        val ack = packet(0x40, 157, echo.seq)
        assertTrue(receive(ack, oldTicket).isEmpty())
        assertTrue(receive(packet(0xc0, 158, echo.seq, body = echo.body), oldTicket).isEmpty())
        assertEquals("LINK", protocol.diagnosticPhase)
        val retry = receive(syn(157), ticket).single()
        assertEquals(echo.seq, retry.seq)
        assertEquals(ticket, protocol.takeSocketWrites().single().ticket)
        assertEquals(listOf(0x1d00), messages(receive(ack, ticket)).map { it.messageId })
        assertTrue(receive(syn(157), ticket).isEmpty())
        assertTrue(messages(receive(ack, ticket)).isEmpty())
        assertEquals(generation + 1, protocol.outputGeneration)
    }

    @Test fun id9ReplacementWithSameSequenceAndDifferentEaDoesNotRenewTheDeadline() {
        val car = Car(profileId = "bmw_id9", controlSession = 175, managedWrites = true)
        fun syn(ea: Int) = packet(0x80, 156, 0, body = Iap2LinkEngine.SynchronizationPayload(
            5, 65535, 0, 0, 0, 0, listOf(Iap2LinkEngine.SessionDescriptor(175, 0, 2),
                Iap2LinkEngine.SessionDescriptor(ea, 2, 1))).encode())
        val started = car.time
        val old = car.feed(syn(234)).single()
        val oldTicket = car.protocol.takeSocketWrites().single().ticket
        car.time += 10_000
        val echo = car.feed(syn(235)).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        assertNotEquals(oldTicket, ticket)
        assertNotEquals(old.seq, echo.seq)
        assertEquals(235, Iap2LinkEngine.SynchronizationPayload.decode(echo.body)?.sessions?.last()?.id)
        assertTrue(car.protocol.feed(packet(0x40, 156, old.seq), car.time++, ticket).isEmpty())
        assertTrue(car.protocol.handshakeDeadlineReached(started + 15_001))
    }

    @Test fun id9SameSequenceNewSessionTableRejectsBothKindsOfLateConfirmation() {
        for (finalSynAck in listOf(false, true)) {
            val car = Car(profileId = "bmw_id9", controlSession = 176, managedWrites = true)
            val protocol = car.protocol
            fun syn(control: Int) = packet(0x80, 156, 0, body = Iap2LinkEngine.SynchronizationPayload(
                5, 65535, 0, 0, 0, 0, listOf(Iap2LinkEngine.SessionDescriptor(control, 0, 2),
                    Iap2LinkEngine.SessionDescriptor(191, 1, 2), Iap2LinkEngine.SessionDescriptor(234, 2, 1))).encode())
            val first = car.feed(syn(175)).single()
            val retired = protocol.takeSocketWrites().single().ticket
            val late = packet(0xc0, 157, first.seq, body = first.body)
            protocol.ingest(late.copyOf(12), car.time++, retired, eventChannel = false)
            val current = car.feed(syn(176), eventChannel = true).single()
            val written = protocol.takeSocketWrites().single().ticket
            fun receive(data: ByteArray, ticket: Long = written, event: Boolean = true) =
                split(protocol.feed(data, car.time++, ticket, eventChannel = event))
            assertTrue(receive(late.copyOfRange(12, late.size), event = false).isEmpty())
            assertTrue(receive(packet(0x40, 156, first.seq)).isEmpty())
            assertTrue(receive(packet(0xc0, 157, current.seq, body = first.body)).isEmpty())
            assertTrue(receive(packet(0x40, 157, current.seq, 175, Iap2Csm.encode(0x1d01))).isEmpty())
            val ack = if (finalSynAck) packet(0xc0, 157, current.seq, body = current.body)
                else packet(0x40, 156, current.seq)
            assertTrue(receive(ack, retired).isEmpty())
            assertEquals("LINK", protocol.diagnosticPhase)
            val result = receive(ack, event = false)
            assertEquals(listOf(0x1d00), messages(result).map { it.messageId })
            assertEquals(176, result.last().session)
            assertTrue(messages(receive(ack)).isEmpty())
        }
    }

    @Test fun id9EaFirstFrameMustMatchTheActualEchoAndCannotActAsControl() {
        val control = Iap2LinkEngine.SessionDescriptor(175, 0, 2)
        val file = Iap2LinkEngine.SessionDescriptor(191, 1, 2)
        val ea = Iap2LinkEngine.SessionDescriptor(234, 2, 1)
        for ((sessions, size, accepted) in listOf(
            Triple(listOf(control, file, ea), 29, true),
            Triple(listOf(control, file, ea), 28, false),
            Triple(listOf(control, file, ea.copy(version = 2)), 65535, false),
            Triple(listOf(control, file, ea, ea.copy(id = 4)), 65535, false),
        )) {
            val car = Car(profileId = "bmw_id9", controlSession = 175)
            val offer = Iap2LinkEngine.SynchronizationPayload(5, size, 0, 0, 0, 0, sessions)
            val echo = car.feed(packet(0x80, car.sequence, 0, body = offer.encode())).single()
            assertEquals(if (accepted) sessions else listOf(control, file),
                Iap2LinkEngine.SynchronizationPayload.decode(echo.body)?.sessions)
            val replyLog = car.logs.single { it.startsWith("LINK ID9 SYN|ACK reply_sessions=") }
            assertEquals(accepted, "234/2/1" in replyLog)
            val data = packet(0x40, car.sequence + 1, echo.seq, ea.id, Iap2Csm.encode(0x1d01))
            val first = messages(car.feed(data))
            if (accepted) {
                assertEquals(listOf(0x1d00), first.map { it.messageId })
                car.sequence++
                assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })
            } else {
                assertTrue(first.isEmpty())
                assertEquals("LINK", car.protocol.diagnosticPhase)
            }
        }
    }

    @Test fun bmwId9CompletesTheIssue294WifiExchangeOnlyForTheCurrentWrittenEcho() {
        val car = Car(profileId = "bmw_id9", deviceUuidProfileId = "bmw_id9", managedWrites = true)
        val offer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(175, 0, 2), Iap2LinkEngine.SessionDescriptor(191, 1, 2),
                Iap2LinkEngine.SessionDescriptor(234, 2, 1)))
        val syn = packet(0x80, 128, 0, body = offer.encode())
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val oldEcho = car.feed(syn).single()
        val oldTicket = car.protocol.takeSocketWrites().single().ticket
        car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
        val echo = car.feed(syn).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        assertEquals(offer.sessions, Iap2LinkEngine.SynchronizationPayload.decode(echo.body)?.sessions)
        assertNotEquals(oldEcho.seq, echo.seq)
        fun ingest(seq: Int, ack: Int, body: ByteArray, written: Long) =
            split(car.protocol.feed(packet(0xc0, seq, ack, body = body), car.time++, written, eventChannel = true))
        assertTrue(ingest(129, oldEcho.seq, oldEcho.body, oldTicket).isEmpty())
        assertTrue(ingest(129, echo.seq, echo.body, oldTicket).isEmpty())
        assertTrue(ingest(128, echo.seq, echo.body, ticket).isEmpty())
        assertTrue(ingest(129, echo.seq, offer.copy(sessions = offer.sessions.take(2)).encode(), ticket).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)

        val out = ingest(129, echo.seq, echo.body, ticket)
        assertEquals(listOf(0, 175), out.map { it.session })
        assertEquals(listOf(0x40, 0x40), out.map { it.control })
        assertEquals(listOf(129, 129), out.map { it.ack })
        assertEquals(listOf(0x1d00), messages(out).map { it.messageId })
        assertTrue(ingest(129, echo.seq, echo.body, ticket).isEmpty())
    }

    @Test fun genericAndBmwWifiStillRequireTheirExistingFinalAck() {
        val peer = Iap2LinkEngine.SynchronizationPayload(64, 8192, 10000, 500, 30, 20,
            listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2)))
        for (profile in listOf("generic", "bmw_id6", "bmw_id85", "audi_mib3")) {
            val car = Car(profileId = profile, managedWrites = true)
            car.protocol.feed(Iap2LinkEngine.MARKER, car.time++)
            val echo = car.feed(packet(0x80, 70, 0, body = peer.encode())).single()
            val ticket = car.protocol.takeSocketWrites().single().ticket
            assertTrue(car.protocol.feed(packet(0xc0, 71, echo.seq, body = echo.body), car.time++, ticket).isEmpty())
            assertEquals("LINK", car.protocol.diagnosticPhase)
            assertEquals(listOf(0x1d00), messages(split(car.protocol.feed(packet(0x40, 70, echo.seq), car.time++, ticket)))
                .map { it.messageId })
        }
    }

    @Test fun passiveWifiDoesNotAcceptAnOldSynAckOrReuseAnEchoAcrossDetect() {
        val car = Car(window = 5, profileId = "bmw_id85")
        car.ready()
        val peer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 37, 73, 1, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        car.feed(Iap2LinkEngine.MARKER)
        assertTrue(car.feed(packet(0xc0, car.sequence, 99, body = peer.encode())).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        val syn = packet(0x80, car.sequence, 0, body = peer.encode())
        val before = car.feed(syn).single()
        car.feed(Iap2LinkEngine.MARKER)
        assertTrue(car.feed(packet(0x40, car.sequence, before.seq)).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        val after = car.feed(syn).single()
        assertNotEquals(before.seq, after.seq)
        assertEquals(0x1d00, messages(car.feed(packet(0x40, car.sequence, after.seq))).single().messageId)
    }

    @Test fun ackBeforeTheSynAckFinishesWritingCannotOpenTheLink() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.feed(Iap2LinkEngine.MARKER)
        val peer = Iap2LinkEngine.SynchronizationPayload(5, 65535, 0, 0, 0, 0,
            listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2)))
        val echo = car.feed(packet(0x80, car.sequence, 0, body = peer.encode())).single()
        val ticket = car.protocol.takeSocketWrites().single().ticket
        val ack = packet(0x40, car.sequence, echo.seq)
        assertTrue(car.protocol.feed(ack, car.time++, ticket - 1).isEmpty())
        assertEquals("LINK", car.protocol.diagnosticPhase)
        assertEquals(0x1d00, messages(split(car.protocol.feed(ack, car.time++, ticket))).single().messageId)
    }

    @Test fun aNecessaryReplyCanWithdrawAnUnwrittenOptionalStartAndUseItsSequence() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42)))).single()
        val write = car.protocol.takeSocketWrites().single()
        car.nativeCapacity = 2
        assertTrue(car.feed(packet(0x40, ++car.sequence, (first.seq - 1) and 255,
            car.controlSession, Iap2Csm.encode(0x4154))).isEmpty())
        assertEquals(listOf(0L to write.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(write.ticket, null)
        val response = car.feed(packet(0x40, car.sequence, (first.seq - 1) and 255)).single()
        assertEquals(first.seq, response.seq)
        assertEquals(0x4155, messages(listOf(response)).single().messageId)
    }

    @Test fun destinationHandoffOnlyEmitsARealOfferOnTheCurrentSubscription() {
        val car = Car()
        car.navigationAllowed = true
        car.ready { assertTrue(car.message(0x10da, Iap2Csm.param(0, byteArrayOf())).isEmpty()) }
        assertTrue(car.authenticationOutput.none { it.messageId == 0x10db })

        val offer = io.github.hypercar.navigation.NavigationDestination("test-trip", 1.0, -2.0, "en_GB",
            name = "Station", address = "Main Road", sourceName = "高德地图")
        val target = car.protocol.destinationTarget!!
        val cue = io.github.hypercar.navigation.NavigationCue("", null, null, destinationToShare = target.authorize(offer))
        car.navigationCue = cue
        val reply = car.message(0x1234).single()
        assertEquals(0x10db, reply.messageId)
        val params = Iap2Csm.parseParams(reply.body).associateBy { it.id }
        val firstWireId = params.getValue(0).asStringOrNull()!!
        assertNotEquals(offer.id, firstWireId)
        assertEquals("en_GB", params.getValue(6).asStringOrNull())
        assertEquals("Main Road", params.getValue(3).asStringOrNull())
        assertArrayEquals("高德地图\u0000".encodeToByteArray(), params.getValue(7).value)
        val coordinates = Iap2Csm.parseParams(params.getValue(2).value)
        assertArrayEquals(byteArrayOf(0, 64, 0, 0), coordinates[0].value)
        assertArrayEquals(byteArrayOf(-1, -128, 0, 0), coordinates[1].value)
        car.message(0x10dd, Iap2Csm.string(0, "another-trip"))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.message(0x10dd, Iap2Csm.string(0, firstWireId) + Iap2Csm.group(2, Iap2Csm.param(2, byteArrayOf())))
        assertTrue(car.logs.any { "DESTINATION: result accepted" in it })
        assertTrue(car.message(0x10da).isEmpty())
        car.message(0x10dc)
        car.navigationCue = cue.copy(destinationToShare = target.authorize(offer))
        assertTrue(car.message(0x1234).isEmpty())
        assertTrue(car.message(0x10da, Iap2Csm.u8(0, 1)).isEmpty())
        car.ready()
        assertTrue(car.authenticationOutput.none { it.messageId == 0x10db })
        assertNull(target.authorize(offer))
        assertTrue(car.message(0x10da).isEmpty())
        car.navigationCue = cue.copy(destinationToShare = car.protocol.destinationTarget!!.authorize(offer))
        val second = car.message(0x1234).single()
        assertEquals(0x10db, second.messageId)
        val secondParams = Iap2Csm.parseParams(second.body)
        assertTrue(secondParams.none { it.id == 7 })
        val secondWireId = secondParams.first().asStringOrNull()!!
        assertNotEquals(firstWireId, secondWireId)
        car.message(0x10dd, Iap2Csm.string(0, firstWireId))
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })
        car.message(0x10dd, Iap2Csm.string(0, secondWireId))
        assertEquals(2, car.logs.count { "DESTINATION: result accepted" in it })
    }

    @Test fun destinationSourceNameIsOmittedWhenTheAuthorizedSourceHasNoName() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        val target = car.protocol.destinationTarget!!
        for (sourceName in listOf(null, "   ")) {
            val destination = io.github.hypercar.navigation.NavigationDestination(
                "A", 1.0, 2.0, "en_GB", name = "Display name", sourceName = sourceName,
            )
            car.navigationCue = io.github.hypercar.navigation.NavigationCue(
                "", null, null, sourceName = "Cue label", destinationToShare = target.authorize(destination),
            )
            val reply = car.message(0x1234).single { it.messageId == 0x10db }
            assertTrue(Iap2Csm.parseParams(reply.body).none { it.id == 7 })
        }
    }

    @Test fun destinationRequestsDuringExplicitDenialDoNotSurviveCapabilityRecovery() {
        val car = Car(profileId = "bmw_id85").apply { navigationAllowed = true }
        val receive = Iap2Messages.IDENT_RECEIVE_IDS
        val supported = Iap2Csm.u16(receive, 0x10db)
        car.ready(supported)
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        car.message(0x1d01, Iap2Csm.u16(receive, 0x5001))
        assertNull(car.protocol.destinationTarget)
        car.message(0x1d01)
        assertNull(car.protocol.destinationTarget)
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        car.message(0x1d01, supported)

        val target = car.protocol.destinationTarget!!
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", sourceName = "Map app")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = target.authorize(destination))
        assertTrue(car.message(0x1234).none { it.messageId == 0x10db })
        val offer = car.message(0x10da, Iap2Csm.param(0, byteArrayOf())).single { it.messageId == 0x10db }
        assertEquals("Map app", Iap2Csm.parseParams(offer.body).single { it.id == 7 }.asStringOrNull())
    }

    @Test fun mfiDestinationDenialGatesRequestsWithoutChangingAuthenticationOrder() {
        for (version in listOf(1, 2)) {
            val car = Car(profileId = "bmw_id85").apply { navigationAllowed = true }
            val supported = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x10db)
            val denied = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5001)
            val start = car.start { it.copy(sessions = it.sessions.map { session ->
                if (session.kind == 0) session.copy(version = version) else session
            }) }
            assertEquals(listOf(if (version == 1) 0xaa00 else 0x1d00), start.map { it.messageId })
            if (version == 2) {
                assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01, supported).map { it.messageId })
                assertTrue(car.message(0x10da, Iap2Csm.param(0, byteArrayOf())).isEmpty())
            }
            if (version == 1) assertTrue(car.message(0x1d01, denied).isEmpty())
            assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
            if (version == 2) assertTrue(car.message(0x1d01, denied).isEmpty())
            assertTrue(car.message(0x10da, Iap2Csm.param(0, byteArrayOf())).isEmpty())
            val greetings = listOf(0x4e0c, 0x4e0a, 0x4e09, 0x4e0b)
            val authentication = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).map { it.messageId }
            assertEquals(listOf(0xaa05, 0x1d02) + if (version == 1) listOf(0x1d00) else greetings, authentication)
            if (version == 2) assertNull(car.protocol.destinationTarget)
            val identification = car.message(0x1d01, supported).map { it.messageId }
            assertEquals(listOf(0x1d02) + if (version == 1) greetings else emptyList(), identification)

            val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", sourceName = "Map app")
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
                destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
            assertTrue(car.message(0x1234).none { it.messageId == 0x10db })
            val offer = car.message(0x10da, Iap2Csm.param(0, byteArrayOf())).single { it.messageId == 0x10db }
            assertEquals("Map app", Iap2Csm.parseParams(offer.body).single { it.id == 7 }.asStringOrNull())
        }
    }

    @Test fun aPartialDestinationWithdrawalHoldsOrCancelsTheUnwrittenFirstFragment() {
        for (staged in listOf(false, true)) {
            val car = Car(managedWrites = true).apply { navigationAllowed = true }
            car.ready()
            car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
            val target = car.protocol.destinationTarget!!
            val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", sourceName = "Map app")
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
                destinationToShare = target.authorize(destination))
            val lastWritten = car.ack
            val stagedTicket = if (staged) {
                assertEquals(0x10db, car.message(0x1234).single().messageId)
                car.protocol.takeSocketWrites().single().ticket
            } else null
            val bareRequest = Iap2Csm.encode(0x10da)
            assertTrue(car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
                bareRequest.copyOfRange(0, 4))).isEmpty())
            if (stagedTicket != null) {
                assertEquals(listOf(0L to stagedTicket), car.cancelledWrites)
                car.protocol.socketWriteFinished(stagedTicket, null)
            }
            val output = car.feed(packet(0x40, ++car.sequence, lastWritten, car.controlSession,
                bareRequest.copyOfRange(4, bareRequest.size))).single()
            assertEquals((lastWritten + 1) and 0xff, output.seq)
            val offer = messages(listOf(output)).single()
            assertEquals(0x10db, offer.messageId)
            assertTrue(Iap2Csm.parseParams(offer.body).none { it.id == 7 })
        }
    }

    @Test fun stalledControlFragmentExpiresTheDestinationSubscriptionWithoutBlockingReplies() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", sourceName = "Map app")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
        val query = Iap2Csm.encode(0x4154)
        assertTrue(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, query.copyOfRange(0, 4))).isEmpty())
        car.time += 1_100
        assertTrue(car.protocol.advance(car.time).isEmpty())
        val complete = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, query.copyOfRange(4, query.size)))
        assertEquals(listOf(0x4155), messages(complete).map { it.messageId })
        val offer = car.message(0x10da).single()
        assertEquals(0x10db, offer.messageId)
        assertTrue(Iap2Csm.parseParams(offer.body).none { it.id == 7 })
    }

    @Test fun completingAnEventLanePrefixDoesNotRestartTheDestinationDeadlineOnControl() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val ack = packet(0x40, car.sequence, car.ack)
        val query = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x4154))
        car.time = 100
        assertTrue(car.feed(ack.copyOf(3), eventChannel = true).isEmpty())
        car.time = 150
        assertTrue(car.feed(query.copyOf(10), eventChannel = false).isEmpty())
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
        car.time = 1_000
        assertTrue(car.feed(ack.copyOfRange(3, ack.size), eventChannel = true).isEmpty())
        assertTrue(car.protocol.advance(1_151).isEmpty())
        car.time = 1_152
        val output = car.feed(query.copyOfRange(10, query.size), eventChannel = false)
        assertEquals(listOf(0x4155), messages(output).map { it.messageId })
        assertEquals(0x10db, car.message(0x10da).single().messageId)
    }

    @Test fun aNewControlPrefixInTheSamePacketGetsItsOwnDeadline() {
        val car = Car(profileId = "bmw_id85").apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        val query = Iap2Csm.encode(0x4154)
        val prefix = query.copyOfRange(0, 4)
        val suffix = query.copyOfRange(4, query.size)
        fun incoming(time: Long, body: ByteArray): List<Int> {
            car.time = time
            return messages(car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, body))).map { it.messageId }
        }
        assertTrue(incoming(1_000, prefix).isEmpty())
        assertEquals(listOf(0x4155), incoming(1_950, suffix + prefix))
        assertTrue(car.protocol.advance(2_001).isEmpty())
        assertEquals(listOf(0x4155), incoming(2_050, suffix))

        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", sourceName = "Map app")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
        val offer = car.message(0x1234).single { it.messageId == 0x10db }
        assertEquals("Map app", Iap2Csm.parseParams(offer.body).single { it.id == 7 }.asStringOrNull())
    }

    @Test fun aSplitBareLinkAckDoesNotExpireTheDestinationSubscription() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val ack = packet(0x40, car.sequence, car.ack)
        assertTrue(car.feed(ack.copyOfRange(0, 4)).isEmpty())
        car.time += 1_100
        assertTrue(car.protocol.advance(car.time).isEmpty())
        assertTrue(car.feed(ack.copyOfRange(4, ack.size)).isEmpty())

        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
        assertEquals(0x10db, car.message(0x1234).single().messageId)
    }

    @Test fun changingTheDestinationSourceNameRequestPreservesOnlyAlreadyWrittenOffers() {
        for (wroteBeforeChange in listOf(false, true)) {
            val car = Car(managedWrites = true).apply { navigationAllowed = true }
            car.ready()
            car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
            val target = car.protocol.destinationTarget!!
            val destination = io.github.hypercar.navigation.NavigationDestination(
                "A", 1.0, 2.0, "en_GB", sourceName = "Map app",
            )
            car.navigationCue = io.github.hypercar.navigation.NavigationCue(
                "", null, null, destinationToShare = target.authorize(destination),
            )
            val offer = car.message(0x1234).single { it.messageId == 0x10db }
            val fields = Iap2Csm.parseParams(offer.body).associateBy { it.id }
            assertEquals("Map app", fields.getValue(7).asStringOrNull())
            val oldId = fields.getValue(0)
            val ticket = car.protocol.takeSocketWrites().single { it.cancellable }
            assertTrue(car.message(0x10da).none { it.messageId == 0x10db })
            assertEquals(listOf(car.protocol.outputGeneration to ticket.ticket), car.cancelledWrites)
            car.protocol.socketWriteFinished(ticket.ticket, car.time.takeIf { wroteBeforeChange })

            val output = car.message(0x10dd, Iap2Csm.param(0, oldId.value))
            if (wroteBeforeChange) {
                assertTrue(output.none { it.messageId == 0x10db })
            } else {
                assertTrue(car.logs.none { "DESTINATION: result" in it })
                val replacement = output.single { it.messageId == 0x10db }
                val newFields = Iap2Csm.parseParams(replacement.body)
                assertTrue(newFields.none { it.id == 7 })
                val newId = newFields.first()
                assertFalse(oldId.value.contentEquals(newId.value))
                val write = car.protocol.takeSocketWrites().single { it.cancellable }
                car.protocol.socketWriteFinished(write.ticket, car.time)
                car.message(0x10dd, Iap2Csm.param(0, newId.value))
            }
            assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })
        }
    }

    @Test fun earlyHudSubscriptionWaitsForAuthenticationAndRealSource() {
        val car = Car()
        car.ready { assertTrue(car.message(0x5200, Iap2Csm.u16(0, 77)).isEmpty()) }
        assertTrue(car.authenticationOutput.none { it.messageId in listOf(0x5201, 0x5202) })
        car.time += 1000
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val replies = car.message(0x4154)
        assertEquals(listOf(0x4155, 0x5202, 0x5201), replies.map { it.messageId })
        val component = Iap2Csm.parseParams(replies.last().body).first { it.id == 0 }.value
        assertArrayEquals(byteArrayOf(0, 77), component)
        car.message(0x5203, Iap2Csm.u16(0, 77))
        car.navigationCue = car.navigationCue!!.copy(distanceMeters = 50)
        assertTrue(car.protocol.advance(car.time + 2000).isEmpty())
    }

    @Test fun replacingAnUnsentDestinationAndReauthorizingItCannotUseAnOldResult() {
        val car = Car().apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val target = car.protocol.destinationTarget!!
        val first = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", name = "First")
        val other = first.copy(id = "B", name = "Other")
        fun display(share: io.github.hypercar.navigation.NavigationDestinationShare?) {
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null, destinationToShare = share)
        }
        fun sentDestination() = Iap2Csm.parseParams(car.message(0x1234).single { it.messageId == 0x10db }.body)
            .associateBy { it.id }
        val old = target.authorize(first)
        car.nativeCapacity = 2
        display(old)
        assertTrue(car.message(0x1234).isEmpty())
        display(target.authorize(other))
        car.nativeCapacity = 64
        val sentOther = sentDestination()
        assertEquals("Other", sentOther.getValue(1).asStringOrNull())
        display(old)
        assertTrue(car.message(0x1234).isEmpty())
        display(target.authorize(first))
        val sentFirst = sentDestination()
        assertEquals("First", sentFirst.getValue(1).asStringOrNull())
        assertNotEquals(sentOther.getValue(0), sentFirst.getValue(0))
        car.message(0x10dd, Iap2Csm.param(0, sentOther.getValue(0).value))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.message(0x10dd, Iap2Csm.param(0, sentFirst.getValue(0).value))
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })
    }

    @Test fun hudReceiveDeclarationGatesSubscriptionAndHeartbeatOnTheActualLink() {
        val car = Car(profileId = "generic")
        val parameter = Iap2Messages.IDENT_RECEIVE_IDS
        car.ready(Iap2Csm.u16(parameter, 0x5001))
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        assertTrue(car.message(0x5200, Iap2Csm.u16(0, 77)).isEmpty())
        assertTrue(car.message(0x1d01, Iap2Csm.param(parameter, byteArrayOf())).none { it.messageId in 0x5201..0x5202 })
        val supported = car.message(0x1d01, Iap2Csm.u16(parameter, 0x5201))
        assertEquals(listOf(0x1d02, 0x5201), supported.map { it.messageId })
        assertArrayEquals(byteArrayOf(0, 77), Iap2Csm.parseParams(supported.last().body).first().value)
        car.message(0x1d01, Iap2Csm.u16(parameter, 0x5001))
        car.time += 10_000
        assertTrue(car.message(0x4154).none { it.messageId in 0x5201..0x5202 })

        // A malformed declaration cannot enable optional navigation; an absent one retains legacy behavior.
        assertTrue(car.message(0x1d01, Iap2Csm.param(parameter, byteArrayOf(0x50))).isEmpty())
        assertEquals(listOf(0x1d02, 0x5202, 0x5201),
            car.message(0x1d01).map { it.messageId })
    }

    @Test fun genericWifiLinkSendsUnchangedHudHeartbeatThenOneClear() {
        val car = Car(profileId = "generic")
        car.ready(Iap2Csm.group(30, Iap2Csm.u16(0, 77), Iap2Csm.u16(2, 64)))
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, estimatedArrivalEpochSeconds = 2_000_000,
            currentRoad = "测试路", remainingDistanceMeters = 1200, remainingTimeSeconds = 60)
        val first = car.message(0x5200, Iap2Csm.u16(0, 77))
        assertEquals(listOf(0x5202, 0x5201), first.map { it.messageId })
        val fields = Iap2Csm.parseParams(first.last().body).associate { it.id to it.value }
        assertArrayEquals("测试路\u0000".encodeToByteArray(), fields[0x03])
        assertArrayEquals(Iap2Csm.u64Bytes(60), fields[0x06])
        assertArrayEquals(Iap2Csm.u32Bytes(1200), fields[0x07])
        car.time += 10_000
        val heartbeat = car.message(0x4154).filter { it.messageId in 0x5201..0x5202 }.single()
        assertEquals(0x5201, heartbeat.messageId)
        assertArrayEquals(first.last().body, heartbeat.body)
        car.navigationCue = null
        car.time += 1_000
        val clear = car.message(0x4154).filter { it.messageId in 0x5201..0x5202 }.single()
        assertEquals(0x5201, clear.messageId)
        assertArrayEquals(byteArrayOf(0, 77), Iap2Csm.parseParams(clear.body).first().value)
        assertArrayEquals(byteArrayOf(0), Iap2Csm.parseParams(clear.body).single { it.id == 1 }.value)
        assertTrue(Iap2Csm.parseParams(clear.body).none { it.id in setOf(0x03, 0x06, 0x07) })
        car.time += 10_000
        assertTrue(car.message(0x4154).none { it.messageId in 0x5201..0x5202 })
    }

    @Test fun lateIdentificationClearsRoadOnceForTheComponentThatLostItsLimit() {
        val car = Car(profileId = "generic")
        val receive = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5201)
        fun roadLimit(id: Int) = Iap2Csm.group(30, Iap2Csm.u16(0, id), Iap2Csm.u16(2, 64))
        fun updates(frames: List<Iap2Csm.Frame>) = frames.filter { it.messageId == 0x5201 }.associate { frame ->
            val fields = Iap2Csm.parseParams(frame.body).associateBy { it.id }
            fields.getValue(0).asU16List().single() to fields
        }
        car.ready(receive + roadLimit(77) + roadLimit(78))
        car.navigationAllowed = true
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000, currentRoad = "测试路")
        val road = "测试路\u0000".encodeToByteArray()
        for (id in 77..79) {
            val first = updates(car.message(0x5200, Iap2Csm.u16(0, id))).getValue(id)
            if (id < 79) assertArrayEquals(road, first.getValue(0x03).value)
            else assertFalse(first.containsKey(0x03))
        }

        val changed = updates(car.message(0x1d01, receive + roadLimit(78)))
        assertArrayEquals(byteArrayOf(1), changed.getValue(77).getValue(1).value)
        assertArrayEquals(byteArrayOf(0), changed.getValue(77)[0x03]?.value)
        assertArrayEquals(road, changed.getValue(78).getValue(0x03).value)
        assertFalse(changed.getValue(79).containsKey(0x03))

        car.time += 10_000
        val heartbeat = updates(car.message(0x4154))
        assertFalse(heartbeat.getValue(77).containsKey(0x03))
        assertArrayEquals(road, heartbeat.getValue(78).getValue(0x03).value)
        assertArrayEquals(road, updates(car.message(0x1d01, receive + roadLimit(77) + roadLimit(78)))
            .getValue(77).getValue(0x03).value)
    }

    @Test fun replanningKeepsThePendingRoadClearUntilTheRouteResumes() {
        val car = Car(profileId = "generic")
        val receive = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x5201)
        val roadLimit = Iap2Csm.group(30, Iap2Csm.u16(0, 77), Iap2Csm.u16(2, 64))
        fun fields(frames: List<Iap2Csm.Frame>) = frames.filter { it.messageId == 0x5201 }.associate { frame ->
            val fields = Iap2Csm.parseParams(frame.body).associateBy { it.id }
            fields.getValue(0).asU16List().single() to fields.mapValues { it.value.value }
        }
        car.ready(receive + roadLimit)
        car.navigationAllowed = true
        val active = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000, currentRoad = "测试路")
        car.navigationCue = active
        val start = fields(car.message(0x5200, Iap2Csm.u16(0, 77))).getValue(77)
        assertArrayEquals("测试路\u0000".encodeToByteArray(), start[0x03])
        val other = fields(car.message(0x5200, Iap2Csm.u16(0, 78))).getValue(78)
        assertFalse(other.containsKey(0x03))

        car.navigationCue = io.github.hypercar.navigation.AmapNotificationParser.parse(listOf("正在重新规划路线"), true)
        car.time += 1000
        val replanning = fields(car.message(0x4154))
        assertArrayEquals(byteArrayOf(5), replanning.getValue(77)[1])
        assertFalse(replanning.getValue(77).containsKey(0x03))

        car.navigationCue = active.copy(currentRoad = "")
        car.time += 1000
        val resumed = fields(car.message(0x4154))
        assertArrayEquals(byteArrayOf(1), resumed.getValue(77)[1])
        assertArrayEquals(byteArrayOf(0), resumed.getValue(77)[0x03])
        assertFalse(resumed.getValue(78).containsKey(0x03))

        car.time += 10_000
        val heartbeat = fields(car.message(0x4154))
        assertEquals(setOf(77, 78), heartbeat.keys)
        assertTrue(heartbeat.values.none { it.containsKey(0x03) })
    }

    @Test fun amapLinkReplanningWinsUntilTheNextFullGuidanceSample() {
        val car = Car(profileId = "generic")
        car.ready(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)) +
            Iap2Csm.group(30, Iap2Csm.u16(0, 77), Iap2Csm.u16(2, 64)))
        car.navigationAllowed = true
        val link = io.github.hypercar.navigation.AmapLinkNavigationState()
        val notifications = io.github.hypercar.navigation.NavigationCueStore()
        val linkToken = link.begin()
        val notificationGeneration = notifications.generation()
        val replan = requireNotNull(io.github.hypercar.navigation.AmapNotificationParser.parse(listOf("正在重新规划路线"), true))
        fun type4(road: String) = org.json.JSONObject()
            .put("curManeuverID", 3).put("segmentRemainDist", 100).put("curRouteName", road)
            .put("routeRemainDist", 3500).put("routeRemainTime", 500)
        fun send(id: Int, body: ByteArray = byteArrayOf()): List<Iap2Csm.Frame> {
            car.navigationCue = link.hudSnapshot(car.time, notifications.clusterRoute(car.time))
            return car.message(id, body).filter { it.messageId in 0x5201..0x5202 }
        }
        fun field(frames: List<Iap2Csm.Frame>, id: Int) = Iap2Csm.parseParams(frames.single { it.messageId == 0x5201 }.body)
            .singleOrNull { it.id == id }?.value

        car.time += 1000
        assertTrue(link.accept(linkToken, 4, type4("旧路"), car.time))
        notifications.put(notificationGeneration, "navigation", replan, car.time - 500)
        val first = send(0x5200, Iap2Csm.u16(0, 77))
        assertArrayEquals("旧路\u0000".encodeToByteArray(), field(first, 0x03))

        car.time += 1000
        val replannedAt = car.time
        notifications.put(notificationGeneration, "navigation", replan, replannedAt)
        val replanning = send(0x4154)
        assertEquals(listOf(0x5201), replanning.map { it.messageId })
        assertArrayEquals(byteArrayOf(5), field(replanning, 1))

        car.time += 1000
        notifications.remove("navigation")
        assertTrue(link.accept(linkToken, 5, org.json.JSONObject().put("maneuverID", 2), car.time))
        assertTrue(send(0x4154).isEmpty()) // A partial turn hint cannot republish the old route.

        car.time += 1000
        assertTrue(link.accept(linkToken, 4, type4(""), car.time))
        notifications.put(notificationGeneration, "navigation", replan, replannedAt)
        val resumed = send(0x4154)
        assertEquals(listOf(0x5202, 0x5201), resumed.map { it.messageId })
        assertArrayEquals(byteArrayOf(1), field(resumed, 1))
        assertArrayEquals(byteArrayOf(0), field(resumed, 0x03))

        car.time += 1000
        assertTrue(link.accept(linkToken, 200, org.json.JSONObject().put("isArrived", true), car.time))
        notifications.put(notificationGeneration, "navigation", replan, car.time + 1)
        car.time += 1
        assertArrayEquals(byteArrayOf(2), field(send(0x4154), 1))
    }

    @Test fun communicationsReplyDoesNotClaimUnimplementedPhoneControlsOrInventSimState() {
        val car = Car()
        car.ready()
        val request = (0..18).fold(byteArrayOf()) { body, id -> body + Iap2Csm.param(id, byteArrayOf()) }
        val reply = car.message(0x4157, request).single()
        assertEquals(0x4158, reply.messageId)
        val params = Iap2Csm.parseParams(reply.body)
        // CatPlay iap2.rs CommunicationsUpdate: carrier requires cellular support;
        // 0/1/2 are optional live modem state, 18 is not a defined parameter.
        assertEquals(setOf(7, 8, 12, 13, 14, 15, 16, 17), params.map { it.id }.toSet())
        params.forEach { assertArrayEquals(byteArrayOf(0), it.value) }
    }

    @Test fun allZeroWifiParametersSendAllGreetingsBeforeNextPeerAck() {
        val car = Car(window = 5)
        car.ready(vehicleMessagesWithWifiRequest + vehicleComponent(3))
        assertEquals(listOf(0xaa05, 0x4e0c, 0xa100, 0x4e0a, 0x4e09, 0x4e0b),
            car.authenticationOutput.map { it.messageId })
        assertTrue(car.protocol.diagnosticSummary.contains("pending=0 outstanding=6 "))
        assertTrue(car.feed(packet(0x40, car.sequence, car.ack)).isEmpty())
        assertTrue(car.protocol.diagnosticSummary.contains("pending=0 outstanding=0 "))
    }

    @Test fun anyNonzeroWifiAckOrRetryParameterKeepsExcessGreetingsQueuedUntilAck() {
        val offers = listOf<(Iap2LinkEngine.SynchronizationPayload) -> Iap2LinkEngine.SynchronizationPayload>(
            { it.copy(retransmissionTimeoutMillis = 1500) },
            { it.copy(acknowledgementTimeoutMillis = 73) },
            { it.copy(maxRetransmissions = 5) },
            { it.copy(maxAcknowledgements = 3) },
        )
        for (offer in offers) {
            val car = Car(window = 5)
            car.start(offer)
            car.message(0x1d01, vehicleMessagesWithWifiRequest + vehicleComponent(3))
            car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
            val greetings = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
            assertEquals(listOf(0xaa05, 0x4e0c, 0xa100, 0x4e0a, 0x4e09), greetings.map { it.messageId })
            val released = messages(car.feed(packet(0x40, car.sequence, car.ack)))
            assertEquals(listOf(0x4e0b), released.map { it.messageId })
        }
    }

    @Test fun readyWaitsForPostAuthenticationGreetingsToLeaveTheLinkBacklog() {
        val car=Car(window=1);car.start { it.copy(acknowledgementTimeoutMillis = 73) };car.message(0x1d01, receivesWifiConfigurationRequest)
        assertEquals(listOf(0xaa00),messages(car.feed(packet(0x40,car.sequence,car.ack))).map { it.messageId })
        assertEquals(0xaa02,car.message(0xaa01,Iap2Csm.param(0,byteArrayOf(1))).single().messageId)
        assertEquals(listOf(0xaa05),car.message(0xaa03,Iap2Csm.param(0,ByteArray(64))).map { it.messageId })
        assertFalse(car.protocol.ready)
        val greetings=listOf(0x4e0c,0x4e0a,0x4e09,0x4e0b)
        greetings.forEachIndexed { index,id ->
            assertEquals(listOf(id),messages(car.feed(packet(0x40,car.sequence,car.ack))).map { it.messageId })
            assertEquals(index==greetings.lastIndex,car.protocol.ready)
        }
    }

    @Test fun wifiWaitsForRealAckEvenWhenPeerDisablesRetransmission() {
        val car=Car(window=1);car.start { it.copy(acknowledgementTimeoutMillis = 73) }
        val accepted=car.message(0x1d01)
        assertEquals(listOf(0x1d02),accepted.map { it.messageId })
        assertEquals(listOf(16),car.commandSizes.last())
        // A delayed ACK inside the bounded wait must still release the window.
        car.time += 1_000
        assertTrue(car.protocol.advance(car.time).isEmpty())
        val cert=messages(car.feed(packet(0x40,car.sequence,car.ack)))
        assertEquals(listOf(0xaa00),cert.map { it.messageId })
        assertFalse(car.protocol.ready)
    }

    @Test fun wifiRetransmitsAtAgreedDeadlineAndStopsAtAgreedCount() {
        val car = Car()
        car.start { it.copy(retransmissionTimeoutMillis = 37, maxRetransmissions = 1) }
        val sentAt = car.time - 1
        val sequence = car.ack

        assertTrue(car.protocol.advance(sentAt + 36).isEmpty())
        val retries = split(car.protocol.advance(sentAt + 37))
        assertEquals(1, retries.size)
        val retried = retries.single()
        assertEquals(sequence, retried.seq)
        assertEquals(0x1d00, messages(listOf(retried)).single().messageId)
        assertTrue(car.protocol.advance(sentAt + 73).isEmpty())
        assertFalse(car.protocol.failed)
        assertTrue(car.protocol.advance(sentAt + 74).isEmpty())
        assertTrue(car.protocol.failed)
    }

    @Test fun wifiRetryBudgetRunsOnlyAfterEachSocketWriteCompletes() {
        val car = Car(managedWrites = true)
        assertEquals(0x1d00, car.start { it.copy(retransmissionTimeoutMillis = 37, maxRetransmissions = 1) }.single().messageId)
        val first = car.protocol.takeSocketWrites().single()
        assertFalse(first.cancellable)
        assertTrue(car.protocol.advance(500).isEmpty())
        car.protocol.socketWriteFinished(first.ticket, 500)
        assertTrue(car.protocol.advance(536).isEmpty())
        assertEquals(0x1d00, messages(split(car.protocol.advance(537))).single().messageId)
        val retry = car.protocol.takeSocketWrites().single()
        assertTrue(car.protocol.advance(900).isEmpty())
        assertFalse(car.protocol.failed)
        car.protocol.socketWriteFinished(retry.ticket, 900)
        assertTrue(car.protocol.advance(936).isEmpty())
        car.protocol.advance(937)
        assertTrue(car.protocol.failed)
    }

    @Test fun cumulativeAckWithdrawsAnUnwrittenRetryAndWithdrawalDoesNotUseTheBudget() {
        val car = Car(managedWrites = true)
        car.start { it.copy(retransmissionTimeoutMillis = 37, maxRetransmissions = 1) }
        val transmitted = car.protocol.takeSocketWrites().single()
        car.protocol.socketWriteFinished(transmitted.ticket, 500)
        car.protocol.advance(537)
        val withdrawn = car.protocol.takeSocketWrites().single()
        assertTrue(withdrawn.cancellable)
        car.protocol.socketWriteFinished(withdrawn.ticket, null)
        car.protocol.advance(538)
        val queuedRetry = car.protocol.takeSocketWrites().single()
        assertFalse(car.protocol.failed)
        car.protocol.ingest(packet(0x40, car.sequence, car.ack), 539)
        assertEquals(listOf(0L to queuedRetry.ticket), car.cancelledWrites)
    }

    @Test fun queuedAckIsAppliedBeforeTheFinalRetryDeadline() {
        val car = Car()
        car.start { it.copy(retransmissionTimeoutMillis = 37, maxRetransmissions = 1) }
        val sentAt = car.time - 1
        assertEquals(0x1d00, messages(split(car.protocol.advance(sentAt + 37))).single().messageId)

        val deadline = sentAt + 74
        val duplicate = packet(0x40, car.sequence, car.ack - 1)
        val confirmation = packet(0x40, car.sequence, car.ack)
        car.protocol.ingest(duplicate, deadline)
        assertTrue(car.protocol.retryDeadlineReached(deadline))
        car.protocol.advance(deadline, allowRetryExpiry = false)
        assertFalse(car.protocol.failed)
        car.protocol.ingest(confirmation, deadline)
        assertFalse(car.protocol.retryDeadlineReached(deadline))
        car.protocol.advance(deadline)
        assertFalse(car.protocol.failed)
    }

    @Test fun fragmentedDestinationOnlyAcceptsItsResultAfterTheLastFragmentIsWritten() {
        val car = Car(packetLength = 64, managedWrites = true).apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val target = car.protocol.destinationTarget!!
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB", name = "A".repeat(500))
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = target.authorize(destination))
        val first = car.feed(packet(0x40, car.sequence, car.ack)).single()
        val id = Iap2Csm.parseParams(first.body.copyOfRange(6, first.body.size)).first()
        val firstWrite = car.protocol.takeSocketWrites().single()
        car.protocol.socketWriteFinished(firstWrite.ticket, car.time)
        val fragments = mutableListOf(first)
        fragments += car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x10dd, Iap2Csm.param(0, id.value))))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        fragments += car.feed(packet(0x40, car.sequence, car.ack))
        assertEquals(0x10db, messages(fragments).single().messageId)
        val finalWrite = car.protocol.takeSocketWrites().single()
        assertFalse(finalWrite.cancellable)
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.protocol.socketWriteFinished(finalWrite.ticket, car.time)
        assertTrue(car.protocol.hasWrittenDestinationOffer)
        car.protocol.advance(car.time, allowDestinationConfirmation = false)
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.protocol.advance(car.time)
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })

    }

    @Test fun aStartedDestinationAndRequiredReplyDrainAcrossAFragmentedStop() {
        val car = Car(packetLength = 64, profileId = "bmw_id85", managedWrites = true).apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da, Iap2Csm.param(0, byteArrayOf()))
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB",
            name = "A".repeat(500), sourceName = "Map app")
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = car.protocol.destinationTarget!!.authorize(destination))
        val first = car.feed(packet(0x40, car.sequence, car.ack)).single()
        val id = Iap2Csm.parseParams(first.body.copyOfRange(6, first.body.size)).first()
        car.protocol.socketWriteFinished(car.protocol.takeSocketWrites().single().ticket, car.time)

        car.nativeCapacity = 2
        car.allowBulkStart = false
        val stop = Iap2Csm.encode(0x10dc)
        val duringStop = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, stop.copyOfRange(0, 4)))
        assertTrue(duringStop.isNotEmpty())
        val output = (listOf(first) + duringStop).toMutableList()
        output += car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            stop.copyOfRange(4, stop.size) + Iap2Csm.encode(0x4154)))
        repeat(12) { output += car.feed(packet(0x40, car.sequence, car.ack)) }
        val messages = messages(output)
        assertEquals(listOf(0x10db, 0x4155), messages.map { it.messageId })
        assertEquals("Map app", Iap2Csm.parseParams(messages.first().body).single { it.id == 7 }.asStringOrNull())
        assertTrue(car.cancelledWrites.isEmpty())
        car.protocol.takeSocketWrites().forEach { car.protocol.socketWriteFinished(it.ticket, car.time) }
        car.message(0x10dd, Iap2Csm.param(0, id.value))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
    }

    @Test fun destinationResultWaitsForWriteConfirmationAndStillChecksTheCurrentAuthorization() {
        val car = Car(managedWrites = true).apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val target = car.protocol.destinationTarget!!
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB")
        fun sendOffer(): Pair<Iap2Csm.Param, Long> {
            car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
                destinationToShare = target.authorize(destination))
            val frame = car.message(0x1234).single()
            return Iap2Csm.parseParams(frame.body).first() to car.protocol.takeSocketWrites().single().ticket
        }
        val (oldId, oldTicket) = sendOffer()
        car.message(0x10dd, Iap2Csm.param(0, oldId.value))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        target.authorize(destination)
        assertEquals(listOf(0L to oldTicket), car.cancelledWrites)
        car.protocol.socketWriteFinished(oldTicket, car.time)
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        val (newId, newTicket) = sendOffer()
        car.message(0x10dd, Iap2Csm.param(0, oldId.value))
        car.message(0x10dd, Iap2Csm.param(0, newId.value))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.protocol.socketWriteFinished(newTicket, car.time)
        car.protocol.advance(car.time)
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })

        val (revokedId, revokedTicket) = sendOffer()
        car.message(0x10dd, Iap2Csm.param(0, revokedId.value))
        car.protocol.socketWriteFinished(revokedTicket, car.time)
        assertTrue(car.protocol.hasWrittenDestinationOffer)
        car.protocol.ingest(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x10dc)), car.time)
        car.protocol.advance(car.time)
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })
    }

    @Test fun stopBeforeWriteFeedbackCannotReuseAnAuthorizationWhoseFirstBytesWereWritten() {
        val car = Car(profileId = "bmw_id85", managedWrites = true).apply { navigationAllowed = true }
        car.ready()
        car.message(0x10da)
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB")
        val target = car.protocol.destinationTarget!!
        car.navigationCue = io.github.hypercar.navigation.NavigationCue("", null, null,
            destinationToShare = target.authorize(destination))
        val oldOffer = car.message(0x1234).single { it.messageId == 0x10db }
        val oldId = Iap2Csm.parseParams(oldOffer.body).first()
        val oldWrite = car.protocol.takeSocketWrites().single()
        val writtenAt = car.time
        assertTrue(car.message(0x10dc).isEmpty())
        assertEquals(listOf(0L to oldWrite.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(oldWrite.ticket, writtenAt)
        assertTrue(car.message(0x10da).none { it.messageId == 0x10db })

        car.navigationCue = car.navigationCue!!.copy(destinationToShare = target.authorize(destination))
        val newOffer = car.message(0x1234).single { it.messageId == 0x10db }
        val newId = Iap2Csm.parseParams(newOffer.body).first()
        assertNotEquals(oldId, newId)
        val newWrite = car.protocol.takeSocketWrites().single()
        car.protocol.socketWriteFinished(newWrite.ticket, car.time)
        car.message(0x10dd, Iap2Csm.param(0, oldId.value))
        assertTrue(car.logs.none { "DESTINATION: result" in it })
        car.message(0x10dd, Iap2Csm.param(0, newId.value))
        assertEquals(1, car.logs.count { "DESTINATION: result accepted" in it })
    }

    @Test fun retiringTheTransportRevokesTheTargetAndItsAlreadyWrittenOffer() {
        val logs = mutableListOf<String>()
        val session = Iap2DestinationSession(logs::add)
        val target = session.target
        val destination = io.github.hypercar.navigation.NavigationDestination("A", 1.0, 2.0, "en_GB")
        session.refreshSource(target.authorize(destination))
        session.handle(Iap2Csm.Frame(0x10da, byteArrayOf()))
        val offer = session.offer()!!
        assertTrue(offer.commitStart!!.invoke())
        offer.onWritten!!.invoke()
        val id = Iap2Csm.parseParams(offer.frame.body).first().value
        session.handle(Iap2Csm.Frame(0x10dd, Iap2Csm.param(0, id)))
        session.retireTransport()
        session.confirmWrittenOffer()
        assertTrue(logs.none { "DESTINATION: result" in it })
        assertNull(target.authorize(destination))
        session.reset()
        assertNull(session.target.authorize(destination))
    }

    @Test fun wifiTimerKeepsEarliestDeadlineWhenAnotherPacketIsSent() {
        val car = Car()
        car.start { it.copy(retransmissionTimeoutMillis = 50, maxRetransmissions = 2) }
        val firstSentAt = car.time - 1
        car.time += 20
        car.feed(packet(0x40, ++car.sequence, car.ack - 1, car.controlSession, Iap2Csm.encode(0x1d01)))

        assertTrue(car.protocol.advance(firstSentAt + 49).isEmpty())
        val retries = split(car.protocol.advance(firstSentAt + 50))
        assertEquals(listOf(0x1d00), messages(retries).map { it.messageId })
    }

    @Test fun activeLinkDoesNotRetryBeyondItsAdvertisedProposal() {
        val engine = Iap2LinkEngine(retransmissionTimeoutMillis = 40, maxRetransmissions = 1, reliableTransport = true)
        engine.start(0)
        val ownSyn = split(engine.takeOutput().drop(6).toByteArray()).single()
        val peer = Iap2LinkEngine.SynchronizationPayload(4, 2048, 80, 30, 2, 3,
            listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2)))
        engine.feed(packet(0xc0, 41, ownSyn.seq, body = peer.encode()), 1)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertTrue(engine.sendControl(Iap2Csm.encode(0x1d00), 2))
        val first = engine.takeOutput()

        engine.advanceTime(42)
        assertArrayEquals(first, engine.takeOutput())
        engine.advanceTime(82)
        assertTrue(engine.isDead)
    }

    @Test fun identificationAckCannotHideFollowingAuthenticationMessagesInOneCommand() {
        val car=Car();car.start()
        assertEquals(listOf(0x1d02,0xaa00),car.message(0x1d01).map { it.messageId })
        assertEquals(listOf(16,16),car.commandSizes.last())
        assertFalse(car.protocol.ready)
    }

    @Test fun bmwAdvertisedSerialUsesBoxFramesWithPiggybackAckThenDirectCertificate() {
        val car = Car(window=5)
        car.start()
        // IdentificationInformation parameter 6: accessory's sent-message list contains AA06.
        val identification = Iap2Csm.param(6, byteArrayOf(0xaa.toByte(), 6))
        val commands = WifiIap2Framing.split(car.protocol.feed(
            packet(0x40, ++car.sequence, car.ack, 1, Iap2Csm.encode(0x1d01, identification)), car.time++))
        // Independently encoded wire fixtures: local seq 102/103, peer seq 87, control session 1.
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(2, commands.size)
        assertArrayEquals(hex("ff5a00104066570199404000061d025b"), commands[0])
        assertArrayEquals(hex("ff5a001440675701944040000aaa0000040000c8"), commands[1])
        car.ack = 103
        val certificate = car.message(0xaa06).single()
        assertEquals(0xaa00, certificate.messageId)
        assertTrue(certificate.body.isEmpty())
        assertEquals(listOf(16), car.commandSizes.last())
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        assertTrue(car.protocol.ready) // All-zero Wi-Fi parameters allow the extra request past the window.
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        assertTrue(car.protocol.ready)
    }

    @Test fun zeroRetryAndAckWifiDefersConfirmationToNextBusinessReply() {
        val car = Car(); car.ready()
        for (id in listOf(0x5200, 0x10da, 0x1234)) {
            val request = packet(0x40, ++car.sequence, car.ack, 1, Iap2Csm.encode(id))
            assertTrue(car.feed(request).isEmpty())
            assertTrue(car.feed(request).isEmpty())
        }
        assertTrue(car.protocol.advance(car.time + 1000).isEmpty())
        val output = car.feed(packet(0x40, ++car.sequence, car.ack, 1, Iap2Csm.encode(0x5000)))
        assertEquals(listOf(0x5001), messages(output).map { it.messageId })
        assertEquals(listOf(1, 2), output.map { it.session }) // 5001 then empty-file SETUP, no standalone ACK.
        assertTrue(output.all { it.ack == car.sequence })
    }

    @Test fun zeroAckMixedRtspLanesReorderWithAnIndependentFragmentOnEachLane() {
        val car = Car()
        car.start()
        fun receive(bytes: ByteArray, event: Boolean) = car.feed(bytes, event)
        assertTrue(receive(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x1234)), true).isEmpty())
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "receiver"))
        val first = packet(0x40, ++car.sequence, car.ack, car.controlSession, identification.copyOfRange(0, 4))
        val second = packet(0x40, ++car.sequence, car.ack, car.controlSession, identification.copyOfRange(4, identification.size))
        assertTrue(receive(first.copyOfRange(0, 10), true).isEmpty())
        assertTrue(receive(second.copyOfRange(0, 11), false).isEmpty())
        assertTrue(receive(second.copyOfRange(11, second.size), false).isEmpty())
        assertTrue(receive(second, false).isEmpty())
        assertFalse(car.protocol.failed)

        val output = receive(first.copyOfRange(10, first.size), true)
        assertEquals(listOf(0x1d02, 0xaa00), messages(output).map { it.messageId })
        assertTrue(output.all { it.control == 0x40 && it.session == car.controlSession && it.ack == car.sequence })
        assertTrue(receive(first, true).isEmpty())
        assertFalse(car.protocol.failed)
    }

    @Test fun standaloneReplyCompletesWithoutBorrowingEitherRtspRequestPrefix() {
        for (event in listOf(true, false)) {
            val car = Car()
            car.start()
            val identification = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "receiver"))
            fun next(body: ByteArray) = packet(0x40, ++car.sequence, car.ack, car.controlSession, body)
            val first = next(identification.copyOfRange(0, 4))
            val second = next(identification.copyOfRange(4, 8))
            val reply = next(identification.copyOfRange(8, identification.size)) + next(Iap2Csm.encode(0x1234))
            assertTrue(car.feed(first.copyOfRange(0, 10), event).isEmpty())
            assertTrue(car.feed(second.copyOfRange(0, 11), !event).isEmpty())
            assertTrue(car.protocol.feed(reply, car.time++, eventChannel = event, standalone = true).isEmpty())
            assertTrue(car.feed(second.copyOfRange(11, second.size), !event).isEmpty())
            val result = car.feed(first.copyOfRange(10, first.size), event)
            assertEquals(listOf(0x1d02, 0xaa00), messages(result).map { it.messageId })
            assertTrue(result.all { it.ack == car.sequence })
            assertFalse(car.protocol.failed)
        }
    }

    @Test fun standaloneRestartRetiresBothRequestPrefixesAndKeepsTheFollowingSyn() {
        for (event in listOf(true, false)) {
            val car = Car()
            car.ready()
            val oldReset = packet(0x10, car.sequence, car.ack)
            for (socket in listOf(true, false)) car.feed(oldReset.copyOfRange(0, 6), socket)
            val offer = Iap2LinkEngine.SynchronizationPayload(32, 65535, 0, 0, 0, 0,
                listOf(Iap2LinkEngine.SessionDescriptor(car.controlSession, 0, 2), car.fileSession))
            val syn = packet(0x80, ++car.sequence, 0, body = offer.encode())
            val marker = Iap2LinkEngine.MARKER
            val reply = car.protocol.feed(marker + syn, car.time++, eventChannel = event, standalone = true)
            assertArrayEquals(marker, reply.copyOfRange(0, marker.size))
            val answer = split(reply.copyOfRange(marker.size, reply.size)).single()
            assertEquals(0xc0, answer.control)
            val generation = car.protocol.outputGeneration
            val ack = packet(0x40, car.sequence, answer.seq)
            val start = split(car.protocol.feed(ack, car.time++, eventChannel = event, standalone = true))
            assertEquals(listOf(0x1d00), messages(start).map { it.messageId })
            car.ack = start.last().seq
            for (socket in listOf(true, false)) car.feed(oldReset.copyOfRange(6, oldReset.size), socket)
            assertEquals(generation, car.protocol.outputGeneration)
            assertEquals(listOf(0x1d02, 0xaa00), car.message(0x1d01).map { it.messageId })
        }
    }

    @Test fun splitControlSocketRecordCannotResetTheNextLinkGeneration() {
        val car = Car()
        car.ready()
        val oldReset = packet(0x10, car.sequence, car.ack)
        car.feed(oldReset.copyOfRange(0, 6), false)
        car.time += 300
        assertEquals(listOf(0x1d00), car.start().map { it.messageId })
        val generation = car.protocol.outputGeneration
        val current = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x1d01))
        val output = car.feed(oldReset.copyOfRange(6, oldReset.size) + current, false)
        assertEquals(generation, car.protocol.outputGeneration)
        assertEquals(listOf(0x1d02, 0xaa00), messages(output).map { it.messageId })
    }

    @Test fun retiredOtherSocketFrameMayFinishOrBeReplacedByAFreshRecord() {
        for (finishOld in listOf(true, false)) {
            val car = Car()
            car.ready()
            val old = packet(0x40, car.sequence + 1, car.ack, 2, ByteArray(5) + Iap2LinkEngine.MARKER + ByteArray(128))
            car.feed(old.copyOfRange(0, 14), false)
            car.time += 300
            car.start()
            val generation = car.protocol.outputGeneration
            val current = packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x1d01))
            if (!finishOld) {
                car.feed(old.copyOfRange(14, 19), false)
                car.feed(byteArrayOf(0xff.toByte()), false)
            }
            val wire = if (finishOld) old.copyOfRange(14, old.size) + current else current
            car.feed(wire.copyOfRange(0, 1), false)
            val output = car.feed(wire.copyOfRange(1, wire.size), false)
            assertEquals(generation, car.protocol.outputGeneration)
            assertEquals(listOf(0x1d02, 0xaa00), messages(output).map { it.messageId })
        }
    }

    @Test fun bufferedStopHoldsCoverDataUntilControlDelivery() {
        for (stop in listOf(true, false)) {
            val car = Car()
            car.nowPlaying = Iap2NowPlaying(title = "track", artwork = ByteArray(30_000) { (it % 251).toByte() })
            car.ready()
            car.message(0x5000)
            fun file(id: Int, op: Int) = car.feed(packet(0x40, ++car.sequence, car.ack, 2, byteArrayOf(id.toByte(), op.toByte())), true)
            file(128, 1)
            car.time += 150
            file(128, 5)
            val before = file(129, 1).filter { it.session == 2 }
            assertTrue(before.isNotEmpty())
            fun control(seq: Int, id: Int) = packet(0x40, seq, car.ack, car.controlSession, Iap2Csm.encode(id))
            val held = car.feed(control(car.sequence + 2, if (stop) 0x5002 else 0x1234), false)
            assertTrue(held.none { it.session == 2 })
            val after = car.feed(control(car.sequence + 1, 0x1234), true).filter { it.session == 2 }
            if (stop) assertArrayEquals(byteArrayOf(129.toByte(), 2), after.single().body)
            else {
                val offset = before.sumOf { it.body.size - 2 }
                assertEquals((offset % 251).toByte(), after.first().body[2])
            }
        }
    }

    @Test fun bufferedStopDefersNowPlayingUntilControlDelivery() {
        for (stop in listOf(true, false)) {
            val car = Car()
            car.ready()
            val title = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
            car.message(0x5000, title)
            car.time += 120
            car.nowPlaying = Iap2NowPlaying(title = "new")
            fun record(seq: Int, id: Int) = packet(0x40, seq, car.ack, car.controlSession, Iap2Csm.encode(id))
            val early = car.feed(record(car.sequence + 2, if (stop) 0x5002 else 0x1234), false)
            assertTrue(messages(early).none { it.messageId == 0x5001 })
            val settled = car.feed(record(car.sequence + 1, 0x1234), true)
            assertEquals(!stop, messages(settled).any { it.messageId == 0x5001 })
        }
    }

    @Test fun bufferedStopRevokesAnUnwrittenNowPlayingFirstByte() {
        val car = Car(managedWrites = true)
        car.ready()
        val title = Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))
        car.message(0x5000, title)
        val generation = car.protocol.outputGeneration
        val ticket = car.protocol.takeSocketWrites().single { it.cancellable }.ticket
        assertTrue(car.protocol.canStartLiveWrite(generation, ticket))
        car.feed(packet(0x40, car.sequence + 2, car.ack, car.controlSession, Iap2Csm.encode(0x5002)), false)
        assertFalse(car.protocol.canStartLiveWrite(generation, ticket))
        assertTrue(generation to ticket in car.cancelledWrites)
        car.protocol.socketWriteFinished(ticket, null)
        val output = car.feed(packet(0x40, car.sequence + 1, car.ack, car.controlSession, Iap2Csm.encode(0x1234)), true)
        assertTrue(messages(output).none { it.messageId == 0x5001 })
    }

    @Test fun zeroAckFirstMissingRecordMayArriveOnAPreviouslyUnusedRtspLane() {
        val car = Car()
        car.start()
        val body = Iap2Csm.encode(0x1234)
        car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, body), true)
        car.feed(packet(0x40, car.sequence + 2, car.ack, car.controlSession, body), true)
        assertFalse(car.protocol.failed)
        car.feed(packet(0x40, car.sequence + 1, car.ack, car.controlSession, body), false)
        assertFalse(car.protocol.failed)
    }

    @Test fun zeroAckSingleRtspLaneClosesWhenTheMissingRecordNeverArrives() {
        val car = Car()
        car.start()
        val at = car.time
        val ahead = packet(0x40, car.sequence + 2, car.ack, car.controlSession, Iap2Csm.encode(0x1234))
        assertTrue(car.feed(ahead, true).isEmpty())
        assertFalse(car.protocol.failed)
        car.protocol.advance(at + 100)
        assertTrue(car.protocol.failed)
    }

    @Test fun zeroAckEachRemainingGapUsesItsOldestBufferedArrival() {
        val car = Car()
        car.start()
        val body = Iap2Csm.encode(0x1234)
        fun receive(delta: Int, at: Long, event: Boolean) {
            car.time = at
            car.feed(packet(0x40, car.sequence + delta, car.ack, car.controlSession, body), event)
        }
        receive(1, 50, true)
        receive(3, 100, false)
        receive(5, 195, false)
        receive(2, 199, true)
        receive(4, 201, true)
        assertFalse(car.protocol.failed)
        assertFalse(car.protocol.retryDeadlineReached(300))
    }

    @Test fun zeroAckMixedLaneGapExpiresWithoutBeingProlongedByDuplicates() {
        val car = Car()
        car.start()
        val body = Iap2Csm.encode(0x1234)
        car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, body), true)
        val missing = packet(0x40, car.sequence + 1, car.ack, car.controlSession, body)
        val ahead = packet(0x40, car.sequence + 2, car.ack, car.controlSession, body)
        val gapAt = car.time
        assertTrue(car.feed(ahead, false).isEmpty())
        car.time = gapAt + 90
        assertTrue(car.feed(ahead, false).isEmpty())
        assertTrue(car.protocol.advance(gapAt + 100, allowRetryExpiry = false).isEmpty())
        assertTrue(car.protocol.retryDeadlineReached(gapAt + 100))
        assertFalse(car.protocol.failed)

        car.time = gapAt + 101
        assertTrue(car.feed(missing, true).isEmpty())
        assertTrue(car.protocol.failed)
    }

    @Test fun zeroAckMixedLaneDoesNotPermitBackwardsDeliveryWithinOneRtspSocket() {
        val car = Car()
        car.start()
        val body = Iap2Csm.encode(0x1234)
        car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, body), true)
        car.feed(packet(0x40, car.sequence + 2, car.ack, car.controlSession, body), false)
        assertFalse(car.protocol.failed)
        car.feed(packet(0x40, car.sequence + 1, car.ack, car.controlSession, body), false)
        assertTrue(car.protocol.failed)
    }

    @Test fun subscribedUpdatesContinuePastEightUnacknowledgedFramesOnZeroAckWifi() {
        val car = Car(window = 5); car.ready()
        car.nowPlaying = Iap2NowPlaying(title = "initial")
        assertEquals(listOf(0x5001), car.message(0x5000).map { it.messageId })
        // No incoming link ACK or other peer packet while the source keeps changing.
        repeat(260) { index ->
            car.nowPlaying = Iap2NowPlaying(title = "track-$index")
            val output = split(car.protocol.advance(car.time + (index + 1) * 1000L))
            assertEquals("update $index", listOf(0x5001), messages(output).map { it.messageId })
            assertTrue(output.all { it.ack == car.sequence })
        }
        assertFalse(car.protocol.failed)
    }

    @Test fun anyNonzeroWifiAckOrRetryParameterStillAcknowledgesSilentRequestsAndDuplicates() {
        val configurations: List<(Iap2LinkEngine.SynchronizationPayload) -> Iap2LinkEngine.SynchronizationPayload> = listOf(
            { it.copy(retransmissionTimeoutMillis = 4000) },
            { it.copy(acknowledgementTimeoutMillis = 73) },
            { it.copy(maxRetransmissions = 1) },
            { it.copy(maxAcknowledgements = 1) },
        )
        for (configure in configurations) {
            val car = Car(); car.start(configure)
            car.message(0x1d01)
            val request = packet(0x40, ++car.sequence, car.ack, 1, Iap2Csm.encode(0xae00))
            repeat(2) {
                val ack = car.feed(request).single()
                assertEquals(0, ack.session)
                assertTrue(ack.body.isEmpty())
                assertEquals(car.sequence, ack.ack)
            }
            assertFalse(car.protocol.ready)
        }
    }

    @Test fun fullWifiSendWindowStillFlushesReceiveAckWithoutSendingQueuedCertificate() {
        val car = Car(window=1); car.start { it.copy(acknowledgementTimeoutMillis = 73) }
        car.message(0x1d01) // 1D02 fills the window; AA00 remains queued.
        val frames = car.feed(packet(0x40, ++car.sequence, car.ack - 1, 1, Iap2Csm.encode(0x4154)))
        assertEquals(1, frames.size)
        assertEquals(0, frames.single().session)
        assertTrue(frames.single().body.isEmpty())
        val certificate = messages(car.feed(packet(0x40, car.sequence, car.ack)))
        assertEquals(listOf(0xaa00), certificate.map { it.messageId })
        assertFalse(car.protocol.ready)
    }

    @Test fun advertisedSerialPeerMayReturnCertificateDirectlyWithoutRestartOnLateSerial() {
        val car = Car(); car.start()
        val request = car.message(0x1d01, Iap2Csm.param(6, byteArrayOf(0xaa.toByte(), 6))).last()
        assertEquals(listOf(0), Iap2Csm.parseParams(request.body).map { it.id })
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        assertTrue(car.message(0xaa06).isEmpty())
        assertFalse(car.protocol.ready)
        car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))
        assertTrue(car.protocol.ready)
    }

    @Test fun wifiDeviceUuidIsRandomAndSharedAcrossRetryInstances() {
        val a=Car();a.ready();val b=Car();b.ready()
        fun device(car: Car) = Iap2Csm.parseParams(car.authenticationOutput.single { it.messageId==0x4e0c }.body).single().asStringOrNull()!!
        val id=device(a)
        assertEquals(id,device(b))
        assertEquals(4,java.util.UUID.fromString(id).version())
        assertNotEquals(java.util.UUID.nameUUIDFromBytes("test-device".toByteArray()).toString().uppercase(),id)
    }

    @Test fun bmwWifiGreetingUsesTheActiveBluetoothLinkUuid() {
        val bluetooth = Iap2DeviceUuid.link()
        val wifi = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85")
        try {
            val expected = bluetooth.connect()
            wifi.ready()
            val greeting = wifi.authenticationOutput.single { it.messageId == 0x4e0c }
            assertEquals(expected, Iap2Csm.parseParams(greeting.body).single().asStringOrNull())
        } finally {
            bluetooth.close()
            wifi.protocol.end()
        }
    }

    @Test fun bmwWifiUsesItsOwnReceiveDeclarationForTransportIdentifiers() {
        val mac = "02:13:24:35:46:57"
        val request = Iap2Csm.param(7, byteArrayOf(0x4e, 0x0e))
        for (requestedAtStart in listOf(true, false)) {
            val car = Car(profileId = "bmw_id85", deviceUuidProfileId = "bmw_id85", deviceId = mac)
            try {
                car.ready(if (requestedAtStart) request else Iap2Csm.param(6, byteArrayOf(0x4e, 0x0e)),
                    expectTransportIdentifier = requestedAtStart)
                val initial = car.authenticationOutput.filter { it.messageId == 0x4e0e }
                assertEquals(if (requestedAtStart) 1 else 0, initial.size)
                val report = if (requestedAtStart) initial.single()
                    else car.message(0x1d01, request).single { it.messageId == 0x4e0e }
                assertArrayEquals(Iap2Csm.string(0, mac) + Iap2Csm.string(1, "84B958C48A71A5C6DDB03B11"), report.body)
                assertFalse(car.message(0x1d01, request).any { it.messageId == 0x4e0e })
            } finally {
                car.protocol.end()
            }
        }
    }

    @Test fun wifiListReplyUsesBoxFieldsThroughAuthenticatedLink() {
        val car = Car(); car.ready()
        val request = byteArrayOf(0,4,0,1) // request field 1 only, independent wire fixture
        val reply = car.message(0x4170, request).single()
        assertEquals(0x4171, reply.messageId)
        assertArrayEquals(byteArrayOf(0,5,0,0,0), reply.body)
        val other = car.message(0x4170, byteArrayOf(0,4,0,6)).single()
        assertArrayEquals(byteArrayOf(0,5,0,5,0), other.body)
        assertTrue(car.protocol.ready)
    }

    @Test fun wifiCallFirstReplyDoesNotBlockOtherRequestsAndUsesTheFirstVerifiedSample() {
        val car = Car(profileId = "bmw_id85")
        car.ready(Iap2Csm.string(1, "MGU-55-BMW") + Iap2Csm.string(2, "BMW Group"))
        car.callSample = Iap2CallSample.Unavailable
        val request = Iap2Csm.param(0, byteArrayOf()) + Iap2Csm.param(2, byteArrayOf())
        assertTrue(car.message(0x4154, request).isEmpty())
        assertEquals(listOf(0x4171), car.message(0x4170).map { it.messageId })
        car.time += 3_000
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        car.callSample = Iap2CallSample.Known(Iap2CallState.RINGING)
        val first = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertEquals(0x4155, first.messageId)
        assertArrayEquals(Iap2Csm.u8(2, 2), first.body)
        car.callSample = Iap2CallSample.Unavailable
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        car.message(0x4156)
        car.callSample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun wifiCallFirstReplyIsCancellableUntilItActuallyWrites() {
        val car = Car(managedWrites = true)
        car.ready()
        assertEquals(0x4155, car.message(0x4154).single().messageId)
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x4156).isEmpty())
        assertEquals(listOf(car.protocol.outputGeneration to first.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(first.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        assertEquals(0x4155, car.message(0x4154).single().messageId)
    }

    @Test fun wifiCallFirstReplyWaitsForARecentSampleAndCanRetryAfterAnExpiredWrite() {
        val car = Car(managedWrites = true)
        car.ready()
        car.callSample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED, car.time - 1)
        assertTrue(car.message(0x4154).isEmpty())
        val sampledAt = car.time
        car.callSample = Iap2CallSample.Known(Iap2CallState.RINGING, sampledAt)
        assertEquals(0x4155, messages(car.feed(packet(0x40, car.sequence, car.ack))).single().messageId)
        val expired = car.protocol.takeSocketWrites().single { it.cancellable }
        assertEquals(sampledAt + 2_500, expired.firstWriteDeadline)
        car.time = expired.firstWriteDeadline
        car.callSample = Iap2CallSample.Unavailable
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        car.protocol.socketWriteFinished(expired.ticket, null)
        car.callSample = Iap2CallSample.Known(Iap2CallState.RINGING, car.time)
        assertEquals(0x4155, messages(car.feed(packet(0x40, car.sequence, car.ack))).single().messageId)
        val current = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(current.ticket, car.time)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun wifiBluetoothConnectionRepliesRequireThisLinksExplicitReceiveDeclaration() {
        val car = Car(profileId = "bmw_id85", bluetoothReceiver = "02:12:34:56:78:01")
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = false, a2dp = false)
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val request = Iap2Csm.u16(0, 0x212) + Iap2Csm.u16(0, 0x105) + Iap2Csm.u16(0, 0x212)
        car.ready()
        assertTrue(car.message(0x4e03, request).isEmpty())
        assertEquals(listOf(0x1d02), car.message(0x1d01, support + bluetoothComponent(0x212, 0x01)).map { it.messageId })
        assertTrue(car.message(0x4e03, Iap2Csm.u8(0, 1)).isEmpty())
        val reply = car.message(0x4e03, request).single()
        assertEquals(0x4e04, reply.messageId)
        assertArrayEquals(Iap2Csm.u16(0, 0x212) + Iap2Csm.param(1, byteArrayOf()), reply.body)
        car.ready()
        assertTrue(car.message(0x4e03, request).isEmpty())
    }

    private fun bluetoothComponent(id: Int, lastOctet: Byte) = Iap2Csm.param(17,
        Iap2Csm.u16(0, id) + Iap2Csm.string(1, "BMW Bluetooth") +
            Iap2Csm.param(3, byteArrayOf(0x02, 0x12, 0x34, 0x56, 0x78, lastOctet)))

    @Test fun wifiBluetoothAnswersRepeatedStartWithUnchangedProfiles() {
        val car = Car(profileId = "bmw_id85", bluetoothReceiver = "02:12:34:56:78:01")
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = false)
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        car.ready(support + bluetoothComponent(9, 0x01))
        val request = Iap2Csm.u16(0, 9)
        val first = car.message(0x4e03, request).single()
        assertEquals(0x4e04, first.messageId)
        assertEquals(first, car.message(0x4e03, request).single())
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
    }

    @Test fun wifiBluetoothReportsProfilesAndChangesOnlyForTheSelectedBmwComponent() {
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val identity = support + bluetoothComponent(0x212, 0x01) + bluetoothComponent(0x105, 0x02)
        val car = Car(profileId = "bmw_id85", bluetoothReceiver = "02:12:34:56:78:01")
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true)
        car.ready(identity)
        val replies = car.message(0x4e03, Iap2Csm.u16(0, 0x212) + Iap2Csm.u16(0, 0x105))
        assertEquals(listOf(0x4e04), replies.map { it.messageId })
        assertArrayEquals(byteArrayOf(0, 6, 0, 0, 0x02, 0x12, 0, 12, 0, 1, 0, 4, 0, 0, 0, 4, 0, 4),
            replies[0].body)

        fun tick() = messages(car.feed(packet(0x40, car.sequence, car.ack)))
        car.bluetoothProfiles = null
        assertTrue(tick().isEmpty())
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = false, a2dp = true)
        assertArrayEquals(Iap2Csm.u16(0, 0x212) + Iap2Csm.param(1, Iap2Csm.param(4, byteArrayOf())), tick().single().body)
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = false, a2dp = false)
        assertArrayEquals(Iap2Csm.u16(0, 0x212) + Iap2Csm.param(1, byteArrayOf()), tick().single().body)
        assertTrue(tick().isEmpty())
        car.message(0x4e05)
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = false)
        assertTrue(tick().isEmpty())
    }

    @Test fun wifiBluetoothDoesNotReportUnboundBmwComponentsAndKeepsOtherProfilesCompatible() {
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val component = Iap2Csm.u16(0, 9)
        for ((profile, identity) in listOf(
            "bmw_id85" to support,
            "bmw_id85" to (support + bluetoothComponent(9, 0x01) + bluetoothComponent(9, 0x02)),
            "bmw_id85" to (support + bluetoothComponent(9, 0x02)),
            "generic" to (support + bluetoothComponent(9, 0x01)),
        )) {
            val car = Car(profileId = profile, bluetoothReceiver = "02:12:34:56:78:01")
            car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true)
            car.ready(identity)
            val replies = car.message(0x4e03, component)
            if (profile == "bmw_id85") assertTrue(replies.isEmpty())
            else assertArrayEquals(component + Iap2Csm.param(1, byteArrayOf()), replies.single().body)
        }
        val motorcycle = Car(profileId = "bmw_id85",
            deviceUuidProfileId = io.github.hypercar.headunit.HeadUnitProfiles.MOTORCYCLE_ID,
            bluetoothReceiver = "02:12:34:56:78:01")
        motorcycle.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true)
        motorcycle.ready(support + bluetoothComponent(9, 0x01))
        assertArrayEquals(component + Iap2Csm.param(1, byteArrayOf()), motorcycle.message(0x4e03, component).single().body)
    }

    @Test fun wifiPbapReportsActualStateForTheMatchingComponentWithoutClassicProfileFlags() {
        for ((profile, deviceProfile) in listOf("mercedes_mbux" to "", "bmw_id85" to "motorcycle_generic", "generic" to "")) {
            val car = Car(profileId = profile, deviceUuidProfileId = deviceProfile,
                bluetoothReceiver = "02:12:34:56:78:01")
            val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
            val target = Iap2Csm.u16(0, 9)
            val other = Iap2Csm.u16(0, 10)
            val pbap = target + Iap2Csm.param(1, Iap2Csm.param(1, byteArrayOf()))
            fun tick() = messages(car.feed(packet(0x40, car.sequence, car.ack)))
            car.ready(support + bluetoothComponent(9, 0x01) + bluetoothComponent(10, 0x02))
            assertTrue(profile, car.message(0x4e03, other).isEmpty())
            assertNull(car.protocol.bluetoothProfileSamplingGeneration)
            assertTrue(profile, car.message(0x4e03, target).isEmpty())
            assertNotNull(car.protocol.bluetoothProfileSamplingGeneration)
            car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true, pbap = true)
            assertArrayEquals(profile, pbap, tick().single().body)
            car.bluetoothProfiles = null
            assertTrue(tick().isEmpty())
            car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true, pbap = false)
            assertArrayEquals(target + Iap2Csm.param(1, byteArrayOf()), tick().single().body)
            car.message(0x4e05)
            car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = true, pbap = true)
            assertTrue(tick().isEmpty())
        }
    }

    @Test fun wifiBluetoothWaitsForAConfirmedBmwSampleAndRecoversAfterReidentification() {
        val car = Car(profileId = "bmw_id85", bluetoothReceiver = "02:12:34:56:78:01")
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val identity = support + bluetoothComponent(9, 0x01)
        val component = Iap2Csm.u16(0, 9)
        fun tick() = messages(car.feed(packet(0x40, car.sequence, car.ack)))
        car.ready(identity)
        assertTrue(car.message(0x4e03, component).isEmpty())
        assertNotNull(car.protocol.bluetoothProfileSamplingGeneration)
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = false)
        assertEquals(0x4e04, tick().single().messageId)

        assertEquals(listOf(0x1d02), car.message(0x1d01, support).map { it.messageId })
        assertNull(car.protocol.bluetoothProfileSamplingGeneration)
        car.bluetoothProfiles = null
        assertEquals(listOf(0x1d02), car.message(0x1d01, identity).map { it.messageId })
        assertNotNull(car.protocol.bluetoothProfileSamplingGeneration)
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = false, a2dp = false)
        assertArrayEquals(component + Iap2Csm.param(1, byteArrayOf()), tick().single().body)
    }

    @Test fun wifiBluetoothRejectsSamplesFromBeforeStopOrDetectRestart() {
        for (restartLink in listOf(false, true)) {
            val car = Car(profileId = "bmw_id85", bluetoothReceiver = "02:12:34:56:78:01")
            val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
            val identity = support + bluetoothComponent(9, 0x01)
            val component = Iap2Csm.u16(0, 9)
            fun tick() = messages(car.feed(packet(0x40, car.sequence, car.ack)))

            car.ready(identity)
            assertTrue(car.message(0x4e03, component).isEmpty())
            val oldGeneration = checkNotNull(car.protocol.bluetoothProfileSamplingGeneration)
            car.bluetoothSample = Iap2BluetoothProfileSample(oldGeneration,
                Iap2BluetoothProfiles(hfp = true, a2dp = false), Long.MAX_VALUE)
            assertEquals(0x4e04, tick().single().messageId)

            if (restartLink) car.ready(identity) else assertTrue(car.message(0x4e05).isEmpty())
            assertNull(car.protocol.bluetoothProfileSamplingGeneration)
            assertTrue(car.message(0x4e03, component).isEmpty())
            val newGeneration = checkNotNull(car.protocol.bluetoothProfileSamplingGeneration)
            assertNotEquals(oldGeneration, newGeneration)
            assertTrue(tick().isEmpty())

            car.bluetoothSample = Iap2BluetoothProfileSample(newGeneration,
                Iap2BluetoothProfiles(hfp = false, a2dp = true), Long.MAX_VALUE)
            assertArrayEquals(component + Iap2Csm.param(1, Iap2Csm.param(4, byteArrayOf())), tick().single().body)
        }
    }

    @Test fun wifiBluetoothRechecksProfileSampleAtFirstWriteAndResamples() {
        val car = Car(profileId = "bmw_id85", managedWrites = true, bluetoothReceiver = "02:12:34:56:78:01")
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val identity = support + bluetoothComponent(9, 0x01)
        val component = Iap2Csm.u16(0, 9)
        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = true, a2dp = false)
        car.ready(identity)
        assertEquals(0x4e04, car.message(0x4e03, component).single().messageId)
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, first.ticket))
        car.bluetoothProfiles = null
        assertFalse(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, first.ticket))
        car.protocol.socketWriteFinished(first.ticket, null, sourceRevoked = true)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        assertTrue(car.protocol.takeSocketWrites().none { it.cancellable })

        car.bluetoothProfiles = Iap2BluetoothProfiles(hfp = false, a2dp = true)
        val current = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertArrayEquals(component + Iap2Csm.param(1, Iap2Csm.param(4, byteArrayOf())), current.body)
        val currentWrite = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x4e05).isEmpty())
        assertFalse(car.protocol.canStartLiveWrite(car.protocol.outputGeneration, currentWrite.ticket))
        assertTrue(car.protocol.outputGeneration to currentWrite.ticket in car.cancelledWrites)
    }

    @Test fun wifiBluetoothBatchStaysBehindReadyAndIdentificationReplies() {
        val car = Car(managedWrites = true)
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val request = Iap2Csm.u16(0, 1) + Iap2Csm.u16(0, 2)
        car.ready(support, beforeChallenge = {
            assertTrue(car.message(0x4e03, request).isEmpty())
        })
        assertTrue(car.transportReadiness.last())
        assertTrue(car.authenticationOutput.none { it.messageId == 0x4e04 })
        assertEquals(listOf(0x4e04), messages(car.feed(packet(0x40, car.sequence, car.ack))).map { it.messageId })
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x1d01, support).isEmpty())
        car.protocol.socketWriteFinished(first.ticket, null)
        assertEquals(listOf(0x1d02, 0x4e04),
            messages(car.feed(packet(0x40, car.sequence, car.ack))).map { it.messageId })
    }

    @Test fun wifiBluetoothRequestsFollowDeferredCapabilityChangesAndStop() {
        val car = Car()
        car.start()
        car.message(0x1d01)
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        val withdrawn = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf())
        fun request(component: Int) = car.message(0x4e03, Iap2Csm.u16(0, component))
        assertTrue(car.message(0x1d01, support).isEmpty())
        assertTrue(request(1).isEmpty())
        assertTrue(car.message(0x1d01, withdrawn).isEmpty())
        assertTrue(request(2).isEmpty())
        assertTrue(car.message(0x1d01, support).isEmpty())
        assertTrue(request(3).isEmpty())
        assertTrue(car.message(0x4e05).isEmpty())
        assertTrue(request(4).isEmpty())
        car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))

        val greetings = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64)))

        assertEquals(listOf(0xaa05, 0x1d02, 0x1d02, 0x1d02, 0x4e0c, 0x4e0a, 0x4e09, 0x4e0b),
            greetings.map { it.messageId })
        val reply = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertEquals(0x4e04, reply.messageId)
        assertArrayEquals(Iap2Csm.u16(0, 4) + Iap2Csm.param(1, byteArrayOf()), reply.body)
    }

    @Test fun wifiBluetoothStopRevokesAnUnwrittenReply() {
        val car = Car(managedWrites = true)
        car.ready(Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04))
        assertEquals(0x4e04, car.message(0x4e03, Iap2Csm.u16(0, 9)).single().messageId)
        val first = car.protocol.takeSocketWrites().single { it.cancellable }
        assertTrue(car.message(0x4e05, Iap2Csm.u16(0, 9)).isEmpty())
        assertEquals(listOf(car.protocol.outputGeneration to first.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(first.ticket, null)
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        assertEquals(0x4e04, car.message(0x4e03, Iap2Csm.u16(0, 9)).single().messageId)
    }

    @Test fun wifiBluetoothStopFinishesTheStartedComponentAndDropsTheRest() {
        val car = Car(packetLength = 24, managedWrites = true)
        car.ready(Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04))
        val first = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession,
            Iap2Csm.encode(0x4e03, Iap2Csm.u16(0, 9) + Iap2Csm.u16(0, 10))))
        assertTrue(messages(first).isEmpty())
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        car.protocol.socketWriteFinished(write.ticket, car.time)
        val tail = car.feed(packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0x4e05)))
        val completed = messages(first + tail).single()
        assertEquals(0x4e04, completed.messageId)
        assertArrayEquals(Iap2Csm.u16(0, 9) + Iap2Csm.param(1, byteArrayOf()), completed.body)
        assertTrue(car.cancelledWrites.isEmpty())
    }

    @Test fun wifiBluetoothConnectionWithdrawalRevokesAnUnwrittenReply() {
        val car = Car(managedWrites = true)
        val support = Iap2Csm.u16(Iap2Messages.IDENT_RECEIVE_IDS, 0x4e04)
        car.ready(support)
        assertEquals(0x4e04, car.message(0x4e03, Iap2Csm.u16(0, 9)).single().messageId)
        val write = car.protocol.takeSocketWrites().single { it.cancellable }
        val withdrawn = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf())
        assertTrue(car.message(0x1d01, withdrawn).none { it.messageId == 0x4e04 })
        assertEquals(listOf(car.protocol.outputGeneration to write.ticket), car.cancelledWrites)
        car.protocol.socketWriteFinished(write.ticket, null)
        assertEquals(listOf(0x1d02), messages(car.feed(packet(0x40, car.sequence, car.ack))).map { it.messageId })
        assertTrue(car.message(0x4e03, Iap2Csm.u16(0, 9)).isEmpty())
    }

    @Test fun wifiPowerReportsEachPartialSourceUpdateWithoutLosingFields() {
        val car = Car()
        car.ready()
        car.message(0xae00, Iap2Csm.param(0, byteArrayOf()) + Iap2Csm.param(1, byteArrayOf()))
        val current = Iap2Csm.u16(0, 300)
        val charging = Iap2Csm.u8(1, 1)
        fun update(field: ByteArray) =
            packet(0x40, ++car.sequence, car.ack, car.controlSession, Iap2Csm.encode(0xae03, field))

        val replies = messages(car.feed(update(current) + update(charging)))

        assertEquals(listOf(0xae01, 0xae01), replies.map { it.messageId })
        assertArrayEquals(current, replies[0].body)
        assertArrayEquals(charging, replies[1].body)
    }

    @Test fun wifiCallReplyRechecksPublishedStateAtNativeFirstWrite() {
        val car = Car(profileId = "bmw_id85", managedWrites = true)
        car.ready()
        car.callSample = Iap2CallSample.Known(Iap2CallState.RINGING)
        assertEquals(0x4155, car.message(0x4154).single().messageId)
        val ticket = car.protocol.takeSocketWrites().single { it.cancellable }.ticket
        val generation = car.protocol.outputGeneration
        assertTrue(car.protocol.needsLiveWrite(generation, ticket))
        assertTrue(car.protocol.canStartLiveWrite(generation, ticket))

        car.callSample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED)

        assertFalse(car.protocol.canStartLiveWrite(generation, ticket))
        car.protocol.socketWriteFinished(ticket, null, sourceRevoked = true)
        val replacement = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertArrayEquals(Iap2Csm.u8(2, Iap2CallState.DISCONNECTED.wireValue), replacement.body)
    }

    @Test fun wifiCommunicationsReplyFiltersRequestedFieldsThroughAuthenticatedLink() {
        val car = Car(); car.ready()
        car.communications = Iap2Communications(cellularSupported = true, carrier = "Carrier", microphoneMuted = false)
        val reply = car.message(0x4157, byteArrayOf(0,4,0,8,0,4,0,5,0,4,0,4)).single()
        assertEquals(0x4158, reply.messageId)
        assertArrayEquals(Iap2Csm.string(4, "Carrier") + Iap2Csm.u8(5, 1) + Iap2Csm.u8(8, 0), reply.body)

        car.time += 2_000L
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        car.communications = car.communications.copy(carrier = "New Carrier", microphoneMuted = true)
        car.time += 2_000L
        val update = messages(car.feed(packet(0x40, car.sequence, car.ack))).single()
        assertEquals(0x4158, update.messageId)
        assertArrayEquals(Iap2Csm.string(4, "New Carrier"), update.body)
        assertTrue(car.message(0x4159).isEmpty())
        car.communications = car.communications.copy(carrier = "After Stop")
        car.time += 2_000L
        assertTrue(messages(car.feed(packet(0x40, car.sequence, car.ack))).isEmpty())
        assertTrue(car.protocol.ready)
    }

    @Test fun boxWifiSequenceUsesNegotiatedControlSessionAndRespondsToSubscriptions() {
        val car = Car()
        car.ready()
        val power = car.message(0xae00)
        assertEquals(listOf(0xae01), power.map { it.messageId })
        power.forEach { frame ->
            val parsed = Iap2Csm.parseParams(frame.body)
            assertEquals(frame.body.size, parsed.sumOf { it.value.size + 4 })
        }
        assertEquals(0x4155, car.message(0x4154).single().messageId)
        assertEquals(0x4158, car.message(0x4157).single().messageId)
        assertEquals(0x4171, car.message(0x4170).single().messageId)
        assertEquals(0x5001, car.message(0x5000).single().messageId)
        assertEquals(0xad01, car.message(0xad00).single().messageId)
        assertTrue(car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
        assertTrue(car.protocol.advance(1000).isEmpty()) // No Bluetooth-style bare ACK timer on reliable WLAN.
        assertFalse(car.logs.any { it.contains("070707") || it.contains("090909") })
    }

    @Test fun fragmentedCsmAndTimeoutDoNotEmitPrematureAuthenticationSuccess() {
        val car = Car()
        car.start()
        val csm = Iap2Csm.encode(0x1d01)
        assertTrue(messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, csm.copyOfRange(0, 3)))).isEmpty())
        assertEquals(listOf(0x1d02, 0xaa00), messages(car.feed(packet(0x40, ++car.sequence, car.ack, 1, csm.copyOfRange(3, csm.size)))).map { it.messageId })
        assertTrue(car.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
        car.protocol.advance(20_000)
        assertTrue(car.protocol.failed)
        assertTrue(car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).isEmpty())
    }

    @Test fun earlySubscriptionsAreAnsweredAfterAuthenticationAndCanBeCancelled() {
        for (cancel in listOf(false, true)) {
            val car = Car()
            car.start()
            car.message(0x1d01)
            assertTrue(car.message(0xae00).isEmpty())
            assertTrue(car.message(0x4154).isEmpty())
            if (cancel) assertTrue(car.message(0xae02).isEmpty())
            car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
            val result = car.message(0xaa03, Iap2Csm.param(0, ByteArray(64) { 1 }))
            assertTrue(car.protocol.ready)
            assertEquals(if (cancel) 0 else 1, result.count { it.messageId == 0xae01 })
            assertEquals(1, result.count { it.messageId == 0x4155 })
            assertTrue(car.logs.any { it.startsWith("DEFER") })
            car.message(0x1234)
            assertTrue(car.logs.any { it.startsWith("ACK-only id=0x1234") })
        }
    }

    @Test fun certificateCanArriveDirectlyWithoutSerialRoundTrip() {
        val car = Car()
        car.start()
        val request = car.message(0x1d01).last()
        assertEquals(0xaa00, request.messageId)
        assertTrue(request.body.isEmpty())
        assertEquals(0xaa02, car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        assertTrue(car.message(0xaa06).isEmpty()) // Late serial must not restart challenge.
        car.message(0xaa03, Iap2Csm.param(0, ByteArray(64) { 1 }))
        assertTrue(car.protocol.ready)
    }

    @Test fun newGenerationNegotiatesItsOwnSessionAndCannotReuseOldAuthentication() {
        val old = Car(controlSession = 1)
        old.ready()
        assertTrue(old.protocol.ready)
        val fresh = Car(controlSession = 7)
        assertEquals(listOf(0x1d00), fresh.start().map { it.messageId })
        // A late signature alone cannot authenticate a fresh Wi-Fi link.
        assertTrue(fresh.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())
        assertFalse(fresh.protocol.ready)
        assertEquals(listOf(0x1d02, 0xaa00), fresh.message(0x1d01).map { it.messageId })
        assertEquals(0xaa02, fresh.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1))).single().messageId)
        assertTrue(fresh.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).any { it.messageId == 0xaa05 })
        val replies = fresh.feed(packet(0x40, ++fresh.sequence, fresh.ack, 7, Iap2Csm.encode(0x4157)))
        assertTrue(replies.filter { it.body.isNotEmpty() }.all { it.session == 7 })
        assertEquals(listOf(0x4158), messages(replies).map { it.messageId })
    }

    @Test fun malformedAuthenticationPayloadCannotReachReadyOrBeReused() {
        val emptyCertificate = Car()
        emptyCertificate.start(); emptyCertificate.message(0x1d01)
        assertTrue(emptyCertificate.message(0xaa01, Iap2Csm.param(0, byteArrayOf())).isEmpty())
        assertTrue(emptyCertificate.protocol.failed)
        assertFalse(emptyCertificate.protocol.ready)
        assertTrue(emptyCertificate.message(0xaa03, Iap2Csm.param(0, ByteArray(64))).isEmpty())

        val emptySignature = Iap2Csm.param(0, byteArrayOf())
        val truncatedSignature = Iap2Csm.param(0, byteArrayOf(1)).copyOf(4)
        for (signature in listOf(emptySignature, truncatedSignature)) {
            val car = Car()
            car.start()
            car.message(0x1d01)
            car.message(0xaa01, Iap2Csm.param(0, byteArrayOf(1)))
            assertTrue(car.message(0xaa03, signature).isEmpty())
            assertTrue(car.protocol.failed)
            assertFalse(car.protocol.ready)
            assertTrue(car.protocol.diagnosticSummary.contains("aa03_rx=true"))
            assertTrue(car.logs.contains("FAILED invalid challenge response parameter"))
        }
    }

    @Test fun splitAndRepeatedDetectionMarkersAreAnsweredWithoutCompetingSyn() {
        val p = WifiIap2Protocol("test", {})
        assertTrue(p.feed(Iap2LinkEngine.MARKER.copyOfRange(0, 2), 1).isEmpty())
        assertArrayEquals(Iap2LinkEngine.MARKER, p.feed(Iap2LinkEngine.MARKER.copyOfRange(2, 6), 2))
        assertArrayEquals(Iap2LinkEngine.MARKER, p.feed(Iap2LinkEngine.MARKER, 1000))
        assertTrue(p.advance(2000).isEmpty())
    }
}
