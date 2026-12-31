package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackPositionAnchor
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.session.CarHotspotReconnect
import io.github.hypercar.session.verifiedAirplayEndpoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class Iap2MediaBluetoothTest {
    @Test fun negotiationDistinguishesEarlyDisconnectLocalStopAndActualTimeout() {
        fun failure(alive: Boolean, stopped: Boolean = false): java.io.IOException {
            val transport = Channel()
            val channel = object : Iap2LinkChannel by transport {
                override fun awaitReadyGeneration(timeoutMillis: Long): Long? {
                    transport.open = alive
                    return null
                }
                override val localStopRequested get() = stopped
                override val closeReason get() = "Broken pipe"
            }
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.HONDA_HFT1,
                nanoTime = { transport.time }, verifyAccessory = ::fixtureProof)
            return assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
        }
        assertTrue(failure(false).message.orEmpty().contains("Broken pipe"))
        assertTrue(failure(false, stopped = true) is java.io.InterruptedIOException)
        assertEquals("iAP2 链路协商超时", failure(true).message)
    }

    @Test fun linkRestartAtDeadlineReportsTheActualTransportOutcome() {
        fun failure(alive: Boolean, stopped: Boolean = false): java.io.IOException {
            val transport = Channel()
            val channel = object : Iap2LinkChannel by transport {
                override val localStopRequested get() = stopped && transport.linkGeneration > 0L
                override val closeReason get() = "EOF"
                override fun recvControl(timeoutMillis: Long): ByteArray? {
                    transport.time += 10_000_000_000L
                    transport.linkGeneration++
                    transport.open = alive
                    return null
                }
            }
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.HONDA_HFT1,
                nanoTime = { transport.time }, verifyAccessory = ::fixtureProof)
            return assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
        }
        assertTrue(failure(false).message.orEmpty().contains("EOF"))
        assertTrue(failure(false, stopped = true) is java.io.InterruptedIOException)
        assertEquals("iAP2 链路重协商超时", failure(true).message)
    }

    @Test fun bluetoothSeekIsRevokedAsSoonAsTheLinkGenerationChangesBeforeTheWorkerResets() {
        val channel = Channel(subscribeEarly = true)
        val requests = mutableListOf<() -> Boolean>()
        val keys = mutableListOf<() -> Boolean>()
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof,
            nowPlayingProvider = { Iap2NowPlaying(title = "same", canSeek = true) },
            onGuardedMediaKey = { _, _, current -> keys += current },
            onSeek = { _, _, current -> requests += current })
        session.run(10_000)
        channel.queue += Iap2Csm.encode(0x5003, Iap2Csm.u32(0, 1000))
        var restarts = 0
        channel.onIdleRead = {
            if (restarts++ == 0) {
                assertTrue(requests.single()())
                assertTrue(keys.single()())
                channel.linkGeneration++ // The main-thread request can run before pumpIncomingForever resets.
                assertFalse(requests.single()())
                assertFalse(keys.single()())
            } else {
                assertFalse(requests.single()())
                assertFalse(keys.first()())
                assertTrue(keys.last()())
                channel.open = false
            }
        }
        session.pumpIncomingForever()
    }

    @Test fun bmwTrackEvidenceUsesTheEarliestFragmentAndKeepsTheNextCompletePress() {
        for (oldPart in 0..2) checkTrackFragments(oldPart)
    }

    private fun checkTrackFragments(oldPart: Int) {
        val channel = Channel(identificationExchange = identity())
        val physicalOrder = ArrayDeque<Long>()
        val link = object : Iap2LinkChannel by channel {
            override var controlIngressOrder = 0L
            override var trackIngressBoundary = 0L
            override fun recvControl(timeoutMillis: Long): ByteArray? =
                channel.recvControl(timeoutMillis)?.also {
                    controlIngressOrder = physicalOrder.removeFirstOrNull() ?: (controlIngressOrder + 1)
                }
        }
        val keys = mutableListOf<Int>()
        val sender = Iap2SenderSession(link, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof,
            onGuardedMediaKey = { usage, _, _ -> keys += usage })
        sender.run(10_000)
        val press = report(1)
        // RFCOMM sequence repair may deliver an earlier physical fragment last.
        // Split inside the marker and the message ID, before the usage is known.
        val cutoff = link.controlIngressOrder + 1
        link.trackIngressBoundary = cutoff
        for (part in 0..2) physicalOrder.addLast(if (part == oldPart) cutoff else cutoff + 1 + part)
        channel.queue += start() + press.copyOf(1)
        channel.queue += press.copyOfRange(1, 5)
        val tail = press.copyOfRange(5, press.size)
        if (oldPart == 2) {
            physicalOrder.addLast(cutoff + 4)
            channel.queue += tail
            channel.queue += report(2)
        } else {
            // The next key starts inside the same fresh link packet as the old tail.
            channel.queue += tail + report(2)
        }
        channel.onIdleRead = {
            assertEquals("previous", sender.trackKeys()!!.observedSince(Long.MIN_VALUE))
            assertNull(sender.trackKeys(Iap2EndpointGeneration()))
        }
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertEquals(listOf(0xb6), keys)
        assertNull(sender.trackKeys())
    }

    @Test fun bluetoothSeekAfterAuthenticationIsRevokedByStop() {
        val channel = Channel(subscribeEarly = true)
        val state = Iap2NowPlaying(title = "seekable", status = 2, canSeek = true, durationMs = 60000)
        val seeks = mutableListOf<Triple<Long, Iap2NowPlayingTrack, () -> Boolean>>()
        val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, nowPlayingProvider = { state }, verifyAccessory = ::fixtureProof,
            onSeek = { position, track, current -> seeks += Triple(position, track, current) })
        session.run(10_000)
        channel.queue += Iap2Csm.encode(0x5003, Iap2Csm.u32(0, 25000)) + Iap2Csm.encode(0x5002) +
            Iap2Csm.encode(0x5003, Iap2Csm.u32(0, 30000))
        channel.endWhenEmpty = true
        session.pumpIncomingForever()
        assertEquals(25000L, seeks.single().first)
        assertFalse(seeks.single().third())
    }
    @Test fun id85SkipsInvalidInitialAndLateIdentificationWithoutReplacingCapabilities() {
        val invalid = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "bad-model") +
            Iap2Csm.u16(7, 0x5702) + Iap2Csm.u16(7, 0x4300))
        val channel = Channel(identificationExchange = invalid + identity())
        val models = mutableListOf<String?>()
        val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            onIdentification = { models += it.model }, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        channel.queue += invalid
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertEquals(listOf("MGU-fixture"), models)
        assertEquals(1, channel.sent.count { it == 0x1d02 })
    }

    @Test fun invalidEarly5703IsSkippedAndSecurityChangeClearsOld4301Route() {
        val invalid = Iap2Csm.encode(0x5703, Iap2Csm.string(1, "wrong-ap") + Iap2Csm.string(1, "fixture-ap") +
            Iap2Csm.string(2, "wrong-password"))
        val channel = Channel(wifiReply = invalid + wifiCredentials("fixture-ap"))
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        val legacy = sender.run(10_000)
        assertEquals("fixture-pass", legacy.passphrase)
        assertTrue(legacy.legacyWifiConfiguration)
        assertTrue(endpoints.any { it.ssid == "fixture-ap" && it.legacyWifiConfiguration })
        channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
            Iap2Csm.u32(2, 7000)) + Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, "fixture-pass"), Iap2Csm.u8(4, 4))) + Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, "fixture-pass"),
                Iap2Csm.string(3, "192.168.5.2"), Iap2Csm.u8(4, 2)) + Iap2Csm.u32(2, 7000))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertEquals(listOf("192.168.5.2"), endpoints[endpoints.lastIndex - 1].ipAddresses)
        assertEquals(4, endpoints.last().wifiSecurityType)
        assertEquals(0, endpoints.last().airPlayPort)
        assertTrue(endpoints.last().ipAddresses.isEmpty())
        assertFalse(endpoints.last().legacyWifiConfiguration)
        assertFalse(endpoints.last().matchesLive5703)
        assertTrue(endpoints.none { it.passphrase == "wrong-password" })
    }
    private val descriptor=byteArrayOf(5,12,9,1,0xa1.toByte(),1,0x15,0,0x25,2,9,0,9,0xb5.toByte(),9,0xb6.toByte(),0x75,8,0x95.toByte(),1,0x81.toByte(),0,0xc0.toByte())
    private fun start(d:ByteArray=descriptor)=Iap2Csm.encode(0x6800,Iap2Csm.u16(0,1)+Iap2Csm.param(4,d))
    private fun report(value:Int)=Iap2Csm.encode(0x6802,Iap2Csm.u16(0,1)+Iap2Csm.param(1,byteArrayOf(value.toByte())))
    private fun wifiCredentials(ssid: String, password: String = "fixture-pass") = Iap2Csm.encode(
        0x5703, Iap2Csm.string(1, ssid) + Iap2Csm.string(2, password) + Iap2Csm.u8(3, 2) + Iap2Csm.u8(4, 6),
    )
    private fun Iap2WifiCredentialHistory.Receiver.acceptStart(
        start: Iap2Messages.StartSession, current: Iap2Messages.WifiConfiguration?,
    ): Iap2WifiCredentialHistory.Receiver.Resolution = checkNotNull(resolve(start, current)).also(::commitStart)
    private fun legacyBmwIdentification(model: String) = Iap2Csm.encode(0x1d01,
        Iap2Csm.string(1, model) + Iap2Csm.string(2, "BMW Group") +
            Iap2Csm.param(6, byteArrayOf(0x57, 3, 0xea.toByte(), 3, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2, 0xea.toByte(), 0)) +
            Iap2Csm.group(10, Iap2Csm.u8(0, 8), Iap2Csm.string(1, "com.bmw.carplay")) +
            Iap2Csm.group(0x12, Iap2Csm.u16(0, 1), Iap2Csm.u8(2, 1)))
    private fun identity(serial:Boolean=false, manufacturer: String? = null)=Iap2Csm.encode(0x1d01,
        Iap2Csm.string(0,"BMW-test")+Iap2Csm.string(1,"MGU-fixture")+
        (manufacturer?.let { Iap2Csm.string(2, it) } ?: byteArrayOf())+
        Iap2Csm.param(6,byteArrayOf(0x57,3,0x68,0,0x68,2,0x68,3)+(if(serial) byteArrayOf(0xaa.toByte(),6) else byteArrayOf()))+
        Iap2Csm.param(7,byteArrayOf(0x57,2,0x41,0x55))+
        Iap2Csm.group(0x12,Iap2Csm.u16(0,1),Iap2Csm.u8(2,1)))
    private inner class Channel(val subscribeEarly: Boolean = false,
        val serial:Boolean=false,val statusEarly:Boolean=false,val rejectIdentification:Boolean=false,
        val certificateBody:ByteArray=Iap2Csm.param(0,byteArrayOf(1)),
        val signatureBody:ByteArray=Iap2Csm.param(0,byteArrayOf(1)),
        val communicationsBody:ByteArray=byteArrayOf(),
        val identificationExchange:ByteArray?=null, val afterGreetings:ByteArray?=null,
        var controlVersion: Int? = null, val silentChallenge: Boolean = false,
        val wifiReply:ByteArray=wifiCredentials("fixture-ap"),
        val signChallenge: ((ByteArray) -> ByteArray)? = null,
        val duringChallenge: ByteArray = byteArrayOf(),
        val afterChallenge: ByteArray = byteArrayOf()) : Iap2LinkChannel {
        val queue=ArrayDeque<ByteArray>()
        val sent=mutableListOf<Int>()
        val updates=mutableListOf<Iap2Csm.Frame>()
        val deviceUuids=mutableListOf<String>()
        val statusUpdates=mutableListOf<Iap2Csm.Frame>()
        val maneuverInstructions = mutableListOf<String>()
        var time=1_000_000L
        var onIdleRead: (() -> Unit)? = null
        var onControlSent: ((Int) -> Unit)? = null
        var open=true
        var endWhenEmpty=false
        override var linkGeneration = 0L
        var nextReady: (() -> Unit)? = null
        var closeCount = 0
        override val isAlive get()=open
        override fun awaitReady(timeoutMillis:Long): Boolean {
            nextReady?.also { nextReady = null }?.invoke()
            return open
        }
        override fun peerMaxControlPayload()=65525
        override val peerControlVersion get() = controlVersion
        override var fileTransferVersion: Int? = null
        val files = mutableListOf<ByteArray>()
        override fun sendFileTransfer(bytes: ByteArray): Boolean {
            assertTrue("Artwork must follow metadata after authentication", updates.isNotEmpty())
            return files.add(bytes)
        }
        override fun close(){closeCount++;open=false}
        override fun sendRequestAtBoundary(bytes: ByteArray, awaitAck: Boolean, mfi: Boolean): Long? {
            val pending = queue.sumOf { it.size.toLong() }
            return super.sendRequestAtBoundary(bytes, awaitAck, mfi)?.let { pending }
        }
        override fun recvControl(timeoutMillis:Long):ByteArray? {
            if(queue.isNotEmpty())return queue.removeFirst()
            time+=timeoutMillis*1_000_000
            onIdleRead?.invoke()
            if(endWhenEmpty)open=false
            return null
        }
        override fun sendControl(bytes:ByteArray,awaitAck:Boolean):Boolean {
            for(frame in Iap2Csm.Parser().offer(bytes)) {
                if(frame.messageId==0x4e0c) deviceUuids += Iap2Csm.parseParams(frame.body).single().asStringOrNull()!!
                if(frame.messageId in listOf(0x4155,0x4158,0x4171,0xae01)) {
                    assertTrue("Status subscriptions must wait for auth",0xaa05 in sent)
                    statusUpdates += frame
                }
                if(frame.messageId==0x5001) {
                    assertTrue("Metadata must wait for authentication",0xaa05 in sent)
                    updates+=frame
                }
                if (frame.messageId == 0x5202) {
                    Iap2Csm.parseParams(frame.body).firstOrNull { it.id == 2 }?.asStringOrNull()?.let(maneuverInstructions::add)
                }
                sent+=frame.messageId
                when(frame.messageId){
                    0x1d00 -> {
                        val response = if (rejectIdentification) Iap2Csm.encode(0x1d03) else identity(serial)
                        val subscription = if (subscribeEarly) Iap2Csm.encode(0x5000) else byteArrayOf()
                        val statuses = if (statusEarly) listOf(0x4154,0x4157,0x4170,0xae00).fold(byteArrayOf()) { bytes,id ->
                            bytes + Iap2Csm.encode(id, if (id == 0x4157) communicationsBody else byteArrayOf())
                        } else byteArrayOf()
                        queue += identificationExchange ?: (response + start() + report(1) + subscription + statuses)
                    }
                    0xaa00->queue+=if(serial && frame.body.isNotEmpty()) Iap2Csm.encode(0xaa06,Iap2Csm.param(0,byteArrayOf(1)))
                        else Iap2Csm.encode(0xaa01,certificateBody)
                    0xaa02->if (!silentChallenge) {
                        val signature = signChallenge?.invoke(Iap2Csm.parseParams(frame.body).single().value)
                        queue += duringChallenge + Iap2Csm.encode(0xaa03, signature?.let { Iap2Csm.param(0, it) } ?: signatureBody) + afterChallenge
                    }
                    0x4e0b -> afterGreetings?.let { queue += it }
                    0x5702 -> if (wifiReply.isNotEmpty()) queue += wifiReply
                }
                onControlSent?.invoke(frame.messageId)
            }
            return open
        }
    }
    private fun appsIdentification() = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "MGU-55-BMW") + Iap2Csm.string(2, "BMW Group") +
            Iap2Csm.param(6, byteArrayOf(0xea.toByte(), 3, 0x4c, 0)) +
            Iap2Csm.param(7, byteArrayOf(0xea.toByte(), 0, 0x4e, 0x0d, 0x4c, 1)) +
            Iap2Csm.group(10, Iap2Csm.u8(0, 1), Iap2Csm.string(1, "de.bmw.a4a.pairing")))

    @Test fun aFragmentedRouteStopBlocksHudBeforeDispatchAndAResubscribeRestoresIt() {
        checkFragmentedRouteStop(Iap2Csm.encode(0x5203, Iap2Csm.u16(0, 42)))
    }

    @Test fun aFragmentedEmptyRouteStopAlsoBlocksBluetoothHudUntilResubscribed() {
        checkFragmentedRouteStop(Iap2Csm.encode(0x5203))
    }

    private fun checkFragmentedRouteStop(stop: ByteArray) {
        for (splitAt in 1..Iap2Csm.HEADER_BYTES) {
            val identity = Iap2Csm.encode(0x1d01,
                Iap2Csm.string(1, "MGU-fixture") +
                    Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x52, 0, 0x52, 3)) +
                    Iap2Csm.param(7, byteArrayOf(0x57, 2, 0x52, 1, 0x52, 2, 0x41, 0x55)))
            val channel = Channel(identificationExchange = identity)
            val subscribe = Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42))
            val prefix = stop.copyOf(splitAt)
            val resume = stop.copyOfRange(splitAt, stop.size) + Iap2Csm.encode(0x4154)
            var cue = NavigationCue("first maneuver", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
            var pauseReads = 0
            val incoming = object : Iap2LinkChannel by channel {
                override fun recvControl(timeoutMillis: Long): ByteArray? {
                    if (pauseReads > 0) {
                        pauseReads--
                        // The known STOP stalls beyond the uncertain-prefix deadline.
                        channel.time += (if (splitAt == Iap2Csm.HEADER_BYTES) 800L else 50L) * 1_000_000
                        return null
                    }
                    return channel.recvControl(timeoutMillis).also { bytes ->
                        if (bytes === prefix) {
                            channel.time += 1_000_000_000L
                            cue = cue.copy(instruction = "stale maneuver")
                            pauseReads = 3
                        }
                        if (bytes === resume) cue = cue.copy(instruction = "fresh maneuver")
                    }
                }
            }
            val sender = Iap2SenderSession(incoming, {}, pairedReceiver = true, nanoTime = { channel.time },
                navigationEnabled = { true }, navigationCue = { cue }, verifyAccessory = ::fixtureProof)
            sender.run(10_000L)
            channel.queue += subscribe
            channel.queue += prefix
            channel.queue += resume
            channel.queue += subscribe
            channel.endWhenEmpty = true
            sender.pumpIncomingForever()

            assertEquals("STOP split at $splitAt", listOf("first maneuver", "fresh maneuver"),
                channel.maneuverInstructions)
            assertTrue(0x4155 in channel.sent)
        }
    }

    @Test fun detectRenegotiatesBluetoothBusinessOrderUsingTheNewControlVersion() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        for ((before, after) in listOf(2 to 1, 1 to 2)) {
            val channel = Channel(identificationExchange = appsIdentification(), controlVersion = before,
                signChallenge = { challenge ->
                    Signature.getInstance("NONEwithECDSAinP1363Format").run {
                        initSign(keys.private)
                        update(challenge)
                        sign()
                    }
                })
            val session = Iap2SenderSession(channel, {}, pairedReceiver = true, bondedBmwInbound = true,
                nanoTime = { channel.time }, verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)
            session.run(10_000)
            val originalMessages = channel.sent.size
            channel.queue += byteArrayOf()
            channel.endWhenEmpty = true
            channel.nextReady = { channel.controlVersion = after }
            session.pumpIncomingForever()

            val secondRound = channel.sent.drop(originalMessages)
            val order = if (after == 1) listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02)
                else listOf(0x1d00, 0x1d02, 0xaa00, 0xaa02, 0xaa05)
            assertEquals(order, secondRound.take(5))
            assertEquals(1, secondRound.count { it == 0x4e0c })
            assertEquals(0, channel.closeCount)
        }
    }
    @Test fun bmwId85V1RequiresVerifiedCertificateBeforeIdentificationRegardlessOfPairingHistory() {
        for ((paired, version) in listOf(true to 1, true to 2, false to 1)) {
            val channel = Channel(identificationExchange = appsIdentification(), controlVersion = version)
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, pairedReceiver = paired, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            val result = runCatching { session.run(10_000) }
            if (version == 1) {
                assertTrue(result.exceptionOrNull() is java.io.IOException)
                assertEquals(listOf(0xaa00, 0xaa04), channel.sent)
            } else {
                assertEquals(listOf(0x1d00, 0x1d02, 0xaa00), channel.sent.take(3))
                assertTrue(0xaa05 in channel.sent)
            }
        }
    }

    @Test fun mgu48LegacyCertificateReachesTheTwentyByteChallengeAndRejectsAnInvalidSignature() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi2-leaf.der")!!.use { it.readBytes() }
        val channel = Channel(controlVersion = 1, certificateBody = Iap2Csm.param(0, leaf),
            identificationExchange = legacyBmwIdentification("MGU-48-P"), signChallenge = {
                assertEquals(20, it.size)
                ByteArray(128)
            })
        val session = Iap2SenderSession(channel, {}, pairedReceiver = true, nanoTime = { channel.time })
        assertThrows(java.io.IOException::class.java) { session.run(10_000) }
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent)
    }

    @Test fun bmwAppsAndClassicCarPlayChooseMfi2FromTheVerifiedRsaKey() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val digestInfo = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0, 0x04, 0x14)
        val cases = listOf(
            Triple(1, appsIdentification(), null),
            Triple(1, legacyBmwIdentification("MGU-48-P"), "fixture-ap"),
            Triple(2, legacyBmwIdentification("MGU-55-BMW"), "fixture-ap"),
            Triple(2, legacyBmwIdentification("MGU-86-BMW"), "fixture-ap"),
        )
        for ((version, identity, ssid) in cases) {
            for (valid in listOf(true, false)) {
                val channel = Channel(controlVersion = version, identificationExchange = identity,
                    signChallenge = { challenge ->
                        assertEquals(20, challenge.size)
                        val signed = challenge.copyOf()
                        if (!valid) signed[0] = (signed[0].toInt() xor 1).toByte()
                        Signature.getInstance("NONEwithRSA").run {
                            initSign(keys.private)
                            update(digestInfo + signed)
                            sign()
                        }
                    })
                val session = Iap2SenderSession(channel, {}, pairedReceiver = true, nanoTime = { channel.time },
                    verifyHardwareCertificate = { keys.public })
                val resultId = if (valid) 0xaa05 else 0xaa04
                if (valid) assertEquals(ssid, session.run(10_000).ssid)
                else assertThrows(java.io.IOException::class.java) { session.run(10_000) }
                val authentication = listOf(0xaa00, 0xaa02, resultId)
                val identification = listOf(0x1d00, 0x1d02)
                val expected = if (version == 2) identification + authentication
                    else authentication + if (valid) identification else emptyList()
                assertEquals(expected, channel.sent.take(expected.size))
                assertEquals(valid && ssid != null, 0x5702 in channel.sent)
                assertEquals(valid, 0xaa05 in channel.sent)
            }
        }
    }

    @Test fun bmwId85V1AuthenticatesBeforeIdentificationOnFirstPairingAndOutboundReconnect() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        for (paired in listOf(false, true)) {
            val channel = Channel(identificationExchange = appsIdentification(), controlVersion = 1, signChallenge = {
                Signature.getInstance("NONEwithECDSAinP1363Format").run { initSign(keys.private); update(it); sign() }
            })
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID85,
                pairedReceiver = paired, nanoTime = { channel.time },
                verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)
            assertNull(session.run(10_000).ssid)
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(5))
        }
    }

    @Test fun outboundPairedAppsV1StillRequiresVerifiedAuthenticationAfterDetect() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        var validSignature = true
        val channel = Channel(identificationExchange = appsIdentification(), controlVersion = 1,
            signChallenge = { challenge ->
                if (validSignature) Signature.getInstance("NONEwithECDSAinP1363Format").run {
                    initSign(keys.private)
                    update(challenge)
                    sign()
                } else ByteArray(64)
            })
        val session = Iap2SenderSession(channel, {}, pairedReceiver = true,
            nanoTime = { channel.time }, verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        assertEquals(1, channel.sent.count { it == 0xaa05 })
        val originalMessages = channel.sent.size
        validSignature = false
        channel.linkGeneration++
        channel.endWhenEmpty = true
        assertThrows(java.io.IOException::class.java) { session.pumpIncomingForever() }
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent.drop(originalMessages))
    }

    private fun cronyIdentification() = Iap2Csm.encode(0x1d01,
        Iap2Csm.string(0, "CITROEN_CAR") + Iap2Csm.string(1, "Crony 1.2") +
            Iap2Csm.string(2, "Visteon Electronics India Private Limited") +
            Iap2Csm.u16(6, 0x5703) +
            Iap2Csm.param(7, byteArrayOf(0x4e, 9, 0x4e, 12, 0x4e, 13, 0x4e, 14, 0x57, 2)))

    private class CronyAccessory {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        fun sign(challenge: ByteArray): ByteArray = Signature.getInstance("NONEwithECDSAinP1363Format").run {
            initSign(keys.private)
            update(challenge)
            sign()
        }
    }

    @Test fun cronyV1VerifiesBeforeIdentificationOnFirstPairAndReconnectThenAcceptsWifiWithout4301() {
        val profile = HeadUnitProfiles.builtin.single { it.id == "citroen_visteon" }
        val accessory = CronyAccessory()
        for (paired in listOf(false, true)) {
            val channel = Channel(identificationExchange = cronyIdentification(), controlVersion = 1, signChallenge = accessory::sign)
            val sender = Iap2SenderSession(channel, {}, profile = profile, pairedReceiver = paired,
                nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public },
                verifyAccessory = { error("unexpected compatibility authentication") })
            val endpoint = sender.run(10_000)
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(5))
            for (id in listOf(0xaa00, 0xaa05, 0x5702, 0x4300, 0x4e0e)) {
                assertEquals(channel.sent.toString(), 1, channel.sent.count { it == id })
            }
            assertEquals("fixture-ap", endpoint.ssid)
        }
    }

    @Test fun cronyV1UsesOnlyTheRequestedIdentityEvenAcrossAFragmentedChallengeRead() {
        val accessory = CronyAccessory()
        val early = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "pre-auth") + Iap2Csm.u16(6, 0x5703) + Iap2Csm.u16(7, 0x5702))
        fun checkIdentity(before: ByteArray = byteArrayOf(), after: ByteArray = byteArrayOf(), tail: ByteArray = byteArrayOf()) {
            val models = mutableListOf<String?>()
            val channel = Channel(controlVersion = 1, signChallenge = accessory::sign,
                duringChallenge = before, afterChallenge = after, identificationExchange = tail + cronyIdentification())
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
                nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public },
                onIdentification = { models += it.model })
            assertEquals("fixture-ap", sender.run(10_000).ssid)
            assertEquals(listOf("Crony 1.2"), models)
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(5))
        }
        checkIdentity(before = early)
        checkIdentity(after = early)
        for (split in 1 until early.size) {
            checkIdentity(after = early.copyOf(split), tail = early.copyOfRange(split, early.size))
        }
        checkIdentity(tail = Iap2Csm.encode(0x1d01))
    }

    @Test fun cronyV1KeepsTheFirstSolicitedFrameAfterQueuedPreAuthFragments() {
        val accessory = CronyAccessory()
        val early = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, "queued") + Iap2Csm.u16(6, 0x5703) + Iap2Csm.u16(7, 0x5702))
        val actual = cronyIdentification()
        for (split in listOf(0, 1, 5, 6, early.lastIndex, early.size)) {
            val channel = Channel(controlVersion = 1, signChallenge = accessory::sign,
                afterChallenge = early.copyOf(2),
                identificationExchange = (if (split == 0) byteArrayOf() else early.copyOfRange(split, early.size)) + actual.copyOf(1))
            channel.onControlSent = { id ->
                when (id) {
                    0xaa02 -> channel.queue += early.copyOfRange(2, early.size)
                    0xaa05 -> if (split > 0) channel.queue += early.copyOf(split)
                    0x1d00 -> channel.queue += actual.copyOfRange(1, actual.size)
                }
            }
            val models = mutableListOf<String?>()
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
                nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public },
                onIdentification = { models += it.model })
            assertEquals("fixture-ap", sender.run(10_000).ssid)
            assertEquals("split=$split", listOf("Crony 1.2"), models)
            assertEquals(1, channel.sent.count { it == 0x1d02 })
        }
    }

    @Test fun cronyV1IgnoresOldChallengeResponseBeforeNewChallengeAfterRestart() {
        val first = CronyAccessory()
        val second = CronyAccessory()
        var checks = 0
        lateinit var oldResponse: ByteArray
        val channel = Channel(controlVersion = 1, identificationExchange = cronyIdentification(),
            signChallenge = { challenge ->
                if (checks == 1) first.sign(challenge).also {
                    oldResponse = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, it))
                } else second.sign(challenge)
            })
        channel.onControlSent = { id ->
            if (id == 0xaa05 && checks == 1) {
                channel.linkGeneration++
            } else if (id == 0xaa00 && checks == 1) {
                channel.queue += oldResponse
            }
        }
        val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
            pairedReceiver = true, nanoTime = { channel.time }, verifyHardwareCertificate = {
                if (++checks == 1) first.keys.public else second.keys.public
            })
        val endpoint = sender.run(10_000)
        assertEquals(second.keys.public, endpoint.sourceGeneration?.mfiKey())
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(8))
    }

    private fun restartedCrony(
        accessory: CronyAccessory,
        first: CronyAccessory = accessory,
        replies: (old: ByteArray, current: ByteArray) -> List<ByteArray>,
    ): Pair<Channel, Iap2SenderSession> {
        var checks = 0
        lateinit var old: ByteArray
        val channel = Channel(controlVersion = 1, identificationExchange = cronyIdentification(),
            signChallenge = { (if (checks == 1) first else accessory).sign(it) })
        channel.onControlSent = { id ->
            if (id == 0xaa02) {
                val reply = channel.queue.removeFirst()
                if (checks == 1) {
                    old = reply
                    channel.linkGeneration++
                } else {
                    channel.queue.addAll(replies(old, reply))
                }
            }
        }
        return channel to Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
            pairedReceiver = true, nanoTime = { channel.time }, verifyHardwareCertificate = {
                if (++checks == 1) first.keys.public else accessory.keys.public
            })
    }

    @Test fun cronyV1LateRejectionBeforeNewCertificateCannotEndOrAuthenticateTheNewLink() {
        val accessory = CronyAccessory()
        for (mode in listOf("valid", "silence", "bad_signature", "explicit_rejection", "first_link")) {
            val channel = Channel(controlVersion = 1, identificationExchange = cronyIdentification(),
                signChallenge = accessory::sign)
            channel.onControlSent = { id ->
                if (id == 0xaa02 && channel.linkGeneration == 0L) {
                    channel.queue.clear()
                    channel.linkGeneration++
                } else if (id == 0xaa00 && (channel.linkGeneration > 0 || mode == "first_link")) {
                    val cert = channel.queue.removeFirst()
                    val body = if (mode == "explicit_rejection") Iap2Csm.u8(0, 1) else byteArrayOf()
                    val failure = Iap2Csm.encode(0xaa04, body)
                    channel.queue += failure.copyOfRange(0, 3)
                    channel.queue += failure.copyOfRange(3, failure.size) +
                        if (mode == "silence") byteArrayOf() else cert
                } else if (id == 0xaa02 && mode == "bad_signature") {
                    val reply = channel.queue.removeFirst()
                    reply[reply.lastIndex] = (reply.last().toInt() xor 1).toByte()
                    channel.queue += reply
                }
            }
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
                nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public })
            if (mode == "valid") {
                assertEquals("fixture-ap", sender.run(10_000).ssid)
                assertEquals(listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02, 0xaa05, 0x1d00), channel.sent.take(6))
            } else {
                assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
                assertFalse(0xaa05 in channel.sent || 0x1d00 in channel.sent)
                assertEquals(when (mode) {
                    "first_link" -> listOf(0xaa00)
                    "bad_signature" -> listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02, 0xaa04)
                    else -> listOf(0xaa00, 0xaa02, 0xaa00)
                }, channel.sent)
            }
        }
    }

    @Test fun cronyV1LateSignedReplyAfterRestartCannotConsumeTheNewChallenge() {
        val accessory = CronyAccessory()
        for (first in listOf(accessory, CronyAccessory())) {
            val (channel, sender) = restartedCrony(accessory, first) { old, current ->
                listOf(old.copyOf(5), old.copyOfRange(5, old.size) + current)
            }
            assertEquals(accessory.keys.public, sender.run(10_000).sourceGeneration?.mfiKey())
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(7))
        }
    }

    @Test fun cronyV1LateRejectionAfterRestartStillRequiresFreshProofWithinOriginalDeadline() {
        val accessory = CronyAccessory()
        val rejected = Iap2Csm.encode(0xaa04)
        val (channel, sender) = restartedCrony(accessory) { old, current -> listOf(rejected, old + current) }
        assertEquals(accessory.keys.public, sender.run(10_000).sourceGeneration?.mfiKey())
        assertEquals(1, channel.sent.count { it == 0xaa05 })
        assertFalse(0xaa04 in channel.sent)

        val (silent, waiting) = restartedCrony(accessory) { _, _ -> listOf(rejected) }
        val start = silent.time
        var repeated = false
        silent.onIdleRead = {
            if (!repeated && silent.time - start >= 1_000_000_000L) {
                repeated = true
                silent.queue += rejected
            }
        }
        assertThrows(java.io.IOException::class.java) { waiting.run(10_000) }
        assertTrue(repeated)
        assertTrue(silent.time - start <= 3_000_000_000L)
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02), silent.sent)
    }

    @Test fun peerRejectionIsFinalWithoutAnEarlierVisteonChallengeOnThisSocket() {
        val accessory = CronyAccessory()
        for (profile in listOf(HeadUnitProfiles.CITROEN_VISTEON, HeadUnitProfiles.BMW_ID85)) {
            val channel = Channel(controlVersion = 1, signChallenge = accessory::sign,
                duringChallenge = Iap2Csm.encode(0xaa04), identificationExchange = cronyIdentification())
            if (profile == HeadUnitProfiles.BMW_ID85) {
                channel.onControlSent = { id ->
                    if (id == 0xaa02 && channel.linkGeneration == 0L) {
                        channel.queue.clear()
                        channel.linkGeneration++
                    }
                }
            }
            val start = channel.time
            val sender = Iap2SenderSession(channel, {}, profile = profile, pairedReceiver = true,
                nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public })
            assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
            assertEquals(start, channel.time)
            assertEquals(if (profile == HeadUnitProfiles.BMW_ID85) 2 else 1, channel.sent.count { it == 0xaa02 })
            assertFalse(0xaa05 in channel.sent || 0x1d00 in channel.sent)
        }
    }

    @Test fun cronyV1BadProofAfterRestartIsFatalEvenWhenGoodProofFollows() {
        val accessory = CronyAccessory()
        for (invalid in listOf(ByteArray(64), accessory.sign(ByteArray(32)))) {
            val bad = Iap2Csm.encode(0xaa03, Iap2Csm.param(0, invalid))
            val (channel, sender) = restartedCrony(accessory) { old, current ->
                listOf(Iap2Csm.encode(0xaa04) + old + bad + current)
            }
            val start = channel.time
            assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
            assertEquals(start, channel.time)
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02, 0xaa04), channel.sent)
        }
        val (channel, sender) = restartedCrony(accessory) { old, _ -> listOf(old) }
        assertThrows(java.io.IOException::class.java) { sender.run(10_000) }
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa00, 0xaa02, 0xaa04), channel.sent)
    }

    @Test fun cronyV1RestartRetiresMatchedRepliesBeforeTheyCanEndOrIdentifyTheNewLink() {
        val accessory = CronyAccessory()
        for (resetAt in listOf("AA04 peer_rejected", "AA03 signature=verified", "MATCH phase=IDENTIFICATION id=0x1d01")) {
            val channel = Channel(controlVersion = 1, signChallenge = accessory::sign, identificationExchange = cronyIdentification())
            channel.onControlSent = { id ->
                if (id == 0xaa02 && channel.linkGeneration == 0L && resetAt.startsWith("AA04")) {
                    channel.queue.clear()
                    channel.queue += Iap2Csm.encode(0xaa04)
                }
            }
            val identified = mutableListOf<Long>()
            val sender = Iap2SenderSession(channel, { line ->
                if (channel.linkGeneration == 0L && resetAt in line) channel.linkGeneration++
            }, profile = HeadUnitProfiles.CITROEN_VISTEON, nanoTime = { channel.time },
                verifyHardwareCertificate = { accessory.keys.public }, onIdentification = { identified += channel.linkGeneration })
            assertEquals("fixture-ap", sender.run(10_000).ssid)
            assertEquals(resetAt, listOf(1L), identified)
            assertEquals(2, channel.sent.count { it == 0xaa00 })
            assertEquals(1, channel.sent.count { it == 0x1d02 })
            assertEquals(if (resetAt.startsWith("MATCH")) 2 else 1, channel.sent.count { it == 0xaa05 })
        }
    }

    @Test fun cronyV1RestartsAuthenticationIfLinkResetsDuringCertificateVerification() {
        val accessory = CronyAccessory()
        val channel = Channel(controlVersion = 1, signChallenge = accessory::sign, identificationExchange = cronyIdentification())
        var checks = 0
        val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.CITROEN_VISTEON,
            pairedReceiver = true, nanoTime = { channel.time }, verifyHardwareCertificate = {
                if (++checks == 1) channel.linkGeneration++
                accessory.keys.public
            })
        assertEquals("fixture-ap", sender.run(10_000).ssid)
        assertEquals(2, checks)
        assertEquals(listOf(0xaa00, 0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(6))
    }

    @Test fun cronyV1RejectsBadSignatureAndOtherControlVersionsAndMarelliKeepIdentificationFirst() {
        val crony = HeadUnitProfiles.builtin.single { it.id == "citroen_visteon" }
        val bad = Channel(controlVersion = 1, certificateBody = Iap2Csm.param(0,
            javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }),
            signatureBody = Iap2Csm.param(0, ByteArray(64)))
        assertThrows(java.io.IOException::class.java) {
            Iap2SenderSession(bad, {}, profile = crony, nanoTime = { bad.time }).run(10_000)
        }
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), bad.sent)
        for ((profile, version) in listOf(crony to 2, crony to null, HeadUnitProfiles.CITROEN to 1)) {
            val probe = Channel(controlVersion = version, rejectIdentification = true)
            assertThrows(java.io.IOException::class.java) {
                Iap2SenderSession(probe, {}, profile = profile, nanoTime = { probe.time }).run(10_000)
            }
            assertEquals(listOf(0x1d00), probe.sent)
        }
    }

    @Test fun pairedBmwV1IgnoresOobDeclarationsStartedBeforeIdentificationEvenIfStillQueued() {
        val accessory = CronyAccessory()
        val early = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0, 0xb1.toByte(), 0, 0xb3.toByte())) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2, 0, 0xb0.toByte(), 0, 0xb2.toByte(), 0, 0xb4.toByte())))
        val info = Iap2Csm.encode(0xb1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1))
        val current = Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0x5703) + Iap2Csm.u16(7, 0x5702))
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9)) {
            for (alreadyRead in listOf(true, false)) {
                val prefix = early.copyOf(3)
                val channel = Channel(controlVersion = 1, signChallenge = accessory::sign,
                    afterChallenge = if (alreadyRead) prefix else byteArrayOf(),
                    identificationExchange = early.copyOfRange(prefix.size, early.size) + info + current + info)
                channel.onControlSent = { if (it == 0xaa05 && !alreadyRead) channel.queue += prefix }
                val lines = mutableListOf<String>()
                val session = Iap2SenderSession(channel, lines::add, profile = profile, pairedReceiver = true,
                    bondedBmwInbound = true, nanoTime = { channel.time }, verifyHardwareCertificate = { accessory.keys.public })
                assertEquals(profile.id, "fixture-ap", session.run(10_000).ssid)
                val events = lines.filter { "iap2 OOB transport=bt" in it }
                assertFalse(events.any { "capability=full" in it })
                val reports = events.filter { "rx=0x00b1" in it }
                assertEquals(profile.id, 2, reports.size)
                assertTrue("capability=unknown" in reports.first())
                assertTrue("capability=none" in reports.last())
                assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00), channel.sent.take(4))
                assertFalse(channel.sent.any { Iap2MessageIds.isOob(it) })
            }
        }
    }

    @Test fun audiV1KeepsInitialAndRestartAuthOrderWithoutAdoptingQueuedOobFlags() {
        val stale = Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0x5703) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2, 0, 0xb0.toByte())))
        val current = Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0x5703) + Iap2Csm.u16(7, 0x5702))
        val info = Iap2Csm.encode(0xb1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1))
        for (restart in listOf(false, true)) {
            val channel = Channel(controlVersion = 1, identificationExchange =
                stale.copyOfRange(1, stale.size) + info + current + info)
            if (restart) {
                channel.linkGeneration = 1L
                channel.onControlSent = { if (it == 0xaa05) channel.queue += stale.copyOf(1) }
            } else channel.queue += stale.copyOf(1)
            val lines = mutableListOf<String>()
            val session = Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.AUDI_MIB3,
                pairedReceiver = restart, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            assertEquals("fixture-ap", session.run(10_000).ssid)
            val reports = lines.filter { "iap2 OOB transport=bt rx=0x00b1" in it }
            assertEquals(2, reports.size)
            assertTrue("capability=unknown" in reports.first() && "capability=none" in reports.last())
            val auth = listOf(0xaa00, 0xaa02, 0xaa05)
            val expected = if (restart) auth + 0x1d00 else listOf(0x1d00) + auth
            assertEquals(expected, channel.sent.filter { it in expected })
            assertFalse(channel.sent.any { Iap2MessageIds.isOob(it) })
        }
    }

    @Test fun earlyAuthenticatedWirelessV1ContinuesWifiAndOrdinaryAppsWaits() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        for (wireless in listOf(true, false)) {
            val identification = if (wireless) legacyBmwIdentification("NBT Evo") else appsIdentification()
            val channel = Channel(identificationExchange = identification, controlVersion = 1, signChallenge = {
                Signature.getInstance("NONEwithECDSAinP1363Format").run {
                    initSign(keys.private)
                    update(it)
                    sign()
                }
            })
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID6,
                pairedReceiver = true, nanoTime = { channel.time }, bondedBmwInbound = true,
                verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)
            val endpoint = session.run(10_000)
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d00, 0x1d02), channel.sent.take(5))
            assertEquals(1, channel.sent.count { it == 0xaa00 })
            assertEquals(wireless, 0x5702 in channel.sent)
            assertEquals(if (wireless) "fixture-ap" else null, endpoint.ssid)
        }
    }

    @Test fun verifiedAppsCertificateWithBadSignatureOrSilenceNeverSendsSuccess() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        for (silent in listOf(false, true)) {
            val channel = Channel(identificationExchange = appsIdentification(), controlVersion = 1,
                certificateBody = Iap2Csm.param(0, leaf), signatureBody = Iap2Csm.param(0, ByteArray(64)),
                silentChallenge = silent)
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, pairedReceiver = true, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            assertThrows(java.io.IOException::class.java) { session.run(10_000) }
            assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent)
        }
    }

    @Test fun ordinaryAppsAuthenticatesFirstOnEveryPairedBmwInboundV1Profile() {
        val cases = listOf(
            Triple(HeadUnitProfiles.BMW_ID85, true, 1),
            Triple(HeadUnitProfiles.BMW_ID6, true, 1),
            Triple(HeadUnitProfiles.BMW_ID9, true, 1),
            Triple(HeadUnitProfiles.BMW_ID9.copy(id = "bmw_fixture"), true, 1),
            Triple(HeadUnitProfiles.BMW_ID85, true, 2),
            Triple(HeadUnitProfiles.BMW_ID6, true, 2),
            Triple(HeadUnitProfiles.BMW_ID9, true, 2),
            Triple(HeadUnitProfiles.BMW_ID85, true, null),
            Triple(HeadUnitProfiles.BMW_ID85, false, 1),
            Triple(HeadUnitProfiles.WINPLAY, true, 1),
        )
        for ((profile, paired, version) in cases) {
            val channel = Channel(identificationExchange = appsIdentification(), controlVersion = version)
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = profile,
                pairedReceiver = paired, nanoTime = { channel.time }, bondedBmwInbound = true, verifyAccessory = ::fixtureProof)
            val result = runCatching { session.run(10_000) }
            if (version == 1 && (profile.id == HeadUnitProfiles.BMW_ID85.id || profile.id.startsWith("bmw_") && paired)) {
                assertTrue(result.exceptionOrNull() is java.io.IOException)
                assertEquals(listOf(0xaa00, 0xaa04), channel.sent)
            } else {
                assertEquals(listOf(0x1d00, 0x1d02, 0xaa00), channel.sent.take(3))
            }
        }
    }

    @Test fun authFirstRequestsV1SignatureBeforeIdentification() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        val channel = Channel(identificationExchange = appsIdentification(), controlVersion = 1,
            certificateBody = Iap2Csm.param(0, leaf), signatureBody = Iap2Csm.param(0, ByteArray(64)))
        val session = Iap2SenderSession(channel, {}, onEndpoint = {}, pairedReceiver = true,
            nanoTime = { channel.time }, bondedBmwInbound = true, verifyAccessory = ::fixtureProof)
        assertThrows(java.io.IOException::class.java) { session.run(10_000) }
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent)
    }

    @Test fun returningMguKeepsAppsLinkAndAcceptsCarPlayOnReidentification() {
        val channel = Channel(identificationExchange = appsIdentification())
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, pairedReceiver = true, verifyAccessory = ::fixtureProof)
        assertNull(session.run(10_000).ssid)
        assertTrue(channel.isAlive)
        assertTrue(channel.sent.none { it in setOf(0xea00, 0x4300, 0x5702, 0x4e0e) })
        assertTrue(0x4e0d in channel.sent)
        channel.queue += Iap2Csm.encode(0x4c00) + legacyBmwIdentification("MGU-55-BMW")
        channel.endWhenEmpty = true
        session.pumpIncomingForever()
        assertTrue(0x4c01 in channel.sent)
        assertEquals(listOf(0x1d02, 0x1d02, 0x5702), channel.sent.filter { it in setOf(0x1d02, 0xea00, 0x5702) })
        assertEquals(listOf("fixture-ap"), endpoints.map { it.ssid })
        assertEquals(2, endpoints.single().wifiSecurityType)
        assertEquals(6, endpoints.single().wifiChannel)
    }

    @Test fun id85AcceptsWirelessIdentificationDuringChallengeBeforeRequestingWifi() {
        val channel = Channel(identificationExchange = appsIdentification(), controlVersion = 2,
            duringChallenge = legacyBmwIdentification("MGU-55-BMW"))
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, pairedReceiver = true, verifyAccessory = ::fixtureProof)

        assertEquals("fixture-ap", session.run(10_000).ssid)
        assertEquals(listOf(0x1d02, 0xaa02, 0x1d02, 0xaa05, 0x5702),
            channel.sent.filter { it in setOf(0x1d02, 0xaa02, 0xaa05, 0x5702) })
    }

    @Test fun id85AcknowledgesIdentityThatArrivesWithItsWifiCredentials() {
        val update = legacyBmwIdentification("MGU-55-BMW")
        val channel = Channel(identificationExchange = update, wifiReply = update + wifiCredentials("fixture-ap"))
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, pairedReceiver = true, verifyAccessory = ::fixtureProof)

        assertEquals("fixture-ap", session.run(10_000).ssid)
        assertEquals(listOf(0x1d02, 0x5702, 0x1d02),
            channel.sent.filter { it in setOf(0x1d02, 0x5702, 0x4300) })
    }

    @Test fun id85V1UsesSolicitedIdentityAfterAuthenticationEvenWhenAppsIdentityArrivesEarly() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        for (valid in listOf(true, false)) {
            val channel = Channel(identificationExchange = legacyBmwIdentification("MGU-55-BMW"),
                controlVersion = 1, duringChallenge = appsIdentification(), signChallenge = { challenge ->
                    if (!valid) ByteArray(64) else Signature.getInstance("NONEwithECDSAinP1363Format").run {
                        initSign(keys.private)
                        update(challenge)
                        sign()
                    }
                })
            val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
                nanoTime = { channel.time }, pairedReceiver = true, verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)

            if (valid) {
                assertEquals("fixture-ap", session.run(10_000).ssid)
                assertEquals(listOf(0xaa00, 0xaa02, 0xaa05, 0x1d02, 0x1d00, 0x1d02), channel.sent.take(6))
                assertTrue(0x5702 in channel.sent)
            } else {
                assertThrows(java.io.IOException::class.java) { session.run(10_000) }
                assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent)
            }
        }
    }

    @Test fun mgu55ClassicCarPlayV2RequiresSignatureOverTheCurrentChallenge() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        for (valid in listOf(true, false)) {
            val channel = Channel(identificationExchange = legacyBmwIdentification("MGU-55-BMW"),
                controlVersion = 2, signChallenge = { challenge ->
                    assertEquals(32, challenge.size)
                    val signed = challenge.copyOf()
                    if (!valid) signed[0] = (signed[0].toInt() xor 1).toByte()
                    Signature.getInstance("NONEwithECDSAinP1363Format").run {
                        initSign(keys.private)
                        update(signed)
                        sign()
                    }
                })
            val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
                nanoTime = { channel.time }, verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)

            if (valid) assertEquals("fixture-ap", session.run(10_000).ssid)
            else assertThrows(java.io.IOException::class.java) { session.run(10_000) }
            assertEquals(listOf(0xaa00, 0xaa02, if (valid) 0xaa05 else 0xaa04),
                channel.sent.filter { it in 0xaa00..0xaa05 })
            assertEquals(valid, 0x5702 in channel.sent)
        }
    }

    @Test fun mgu55ClassicCarPlayV2RejectsAnUntrustedCertificateBeforeSendingAChallenge() {
        val channel = Channel(identificationExchange = legacyBmwIdentification("MGU-55-BMW"), controlVersion = 2)
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)

        assertThrows(java.io.IOException::class.java) { session.run(10_000) }
        assertEquals(listOf(0x1d00, 0x1d02, 0xaa00, 0xaa04), channel.sent)
    }

    @Test fun motorcycleUsingBmwProtocolKeepsClassicV2Compatibility() {
        val channel = Channel(identificationExchange = legacyBmwIdentification("MGU-55-BMW"), controlVersion = 2)
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.MOTORCYCLE,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)

        session.run(10_000)
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa05), channel.sent.filter { it in 0xaa00..0xaa05 })
    }

    @Test fun id85IgnoresTruncatedReidentificationWithoutRetiringTheAcceptedIdentity() {
        val original = legacyBmwIdentification("MGU-55-BMW")
        val truncated = Iap2Csm.encode(0x1d01, byteArrayOf(0, 5, 0, 1))
        val channel = Channel(identificationExchange = original, duringChallenge = truncated)
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, pairedReceiver = true, verifyAccessory = ::fixtureProof)

        assertEquals("fixture-ap", session.run(10_000).ssid)
        assertEquals(1, channel.sent.count { it == 0x1d02 })
    }

    @Test fun id85StopsLegacyWifiExchangeWhenTheCarClosesItsWindow() {
        val channel = Channel(identificationExchange = legacyBmwIdentification("MGU-55-BMW"),
            wifiReply = appsIdentification() + wifiCredentials("retired-ap"))
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, pairedReceiver = true, onEndpoint = endpoints::add, verifyAccessory = ::fixtureProof)

        assertNull(session.run(10_000).ssid)
        assertTrue(endpoints.isEmpty())
        assertEquals(listOf(0x1d02, 0x5702, 0x1d02), channel.sent.filter { it in setOf(0x1d02, 0x5702, 0x4300) })
    }

    @Test fun onlyTheReportDeclaringTransitionCanAuthorizeSaeNotAnInheritedSecurityType() {
        val channel = Channel()
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        endpoints.clear()
        val ap = Iap2Csm.string(0, "new-ap") + Iap2Csm.string(1, "new-password") + Iap2Csm.u8(2, 157)
        channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1, ap + Iap2Csm.u8(4, 3))) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, ap)) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.6.2")) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertEquals(listOf(3, 3, 3), endpoints.map { it.wifiSecurityType })
        assertEquals(listOf(true, false, false), endpoints.map { it.declaresTransition })
    }

    @Test fun newHotspotCapabilitiesSurviveAddressOnlyReportsAndDoNotRestoreOldSecurity() {
        val channel = Channel()
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "new-ap"), Iap2Csm.string(1, "new-password"),
            Iap2Csm.u8(2, 157), Iap2Csm.u8(4, 4))) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.6.2")) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        for (endpoint in endpoints.takeLast(2)) {
            assertEquals("new-ap", endpoint.ssid)
            assertEquals(4, endpoint.wifiSecurityType)
            assertEquals(157, endpoint.wifiChannel)
        }
    }

    @Test fun returningMguCarPlayConnectionRequestsCredentialsWithoutOpeningEa() {
        for (model in listOf("MGU-55-BMW", "MGU-86-BMW")) {
            val channel = Channel(identificationExchange = legacyBmwIdentification(model))
            val start = channel.time
            val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID85,
                nanoTime = { channel.time }, pairedReceiver = true, verifyAccessory = ::fixtureProof)
            assertEquals("fixture-ap", session.run(10_000).ssid)
            assertEquals(100L, (channel.time - start) / 1_000_000)
            assertFalse(0xea00 in channel.sent)
            assertEquals(1, channel.sent.count { it == 0x5702 })
        }
    }

    @Test fun declaredBmwLegacyWifiUsesTheBoxSequenceRegardlessOfModel() {
        for ((model, paired) in listOf("MGU-55-BMW" to false, "MGU-55-BMW" to true, "MGU-86-BMW" to false)) {
            val lateStatus = Iap2Csm.encode(0xea03, Iap2Csm.u16(0, 1) + Iap2Csm.u8(1, 0))
            val hid = start() + report(1)
            val earlyHid = model == "MGU-55-BMW"
            val channel = Channel(identificationExchange = legacyBmwIdentification(model),
                afterGreetings = hid.takeIf { earlyHid },
                wifiReply = lateStatus + (if (earlyHid) byteArrayOf() else hid) + wifiCredentials("fixture-ap"))
            val logs = mutableListOf<String>()
            val keys = mutableListOf<Int>()
            val startTime = channel.time
            val session = Iap2SenderSession(channel, logs::add, onEndpoint = {},
                profile = HeadUnitProfiles.BMW_ID85, pairedReceiver = paired, nanoTime = { channel.time },
                onMediaKey = keys::add, verifyAccessory = ::fixtureProof)
            assertEquals("fixture-ap", session.run(10_000).ssid)
            assertEquals(model, 100L, (channel.time - startTime) / 1_000_000)
            val boxSequence = listOf(0xaa05, 0x4e0c, 0x4e0d, 0x4e0a, 0x4e09, 0x4e0b, 0x5702)
            assertEquals(boxSequence, channel.sent.filter { it in boxSequence || it == 0xea00 || it == 0x4300 })
            channel.endWhenEmpty = true
            session.pumpIncomingForever()
            assertTrue(logs.any { "0xea03 accepted=false" in it })
            assertEquals(listOf(0xb5), keys)
        }
    }
    @Test fun mgu55ReceivesCredentialsBeforeItsRequestOrAfterTheInitialExchange() {
        for (early in listOf(true, false)) {
            val identity = legacyBmwIdentification("MGU-55-BMW")
            val channel = Channel(identificationExchange = identity,
                afterGreetings = if (early) wifiCredentials("early") else null, wifiReply = byteArrayOf())
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val session = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
                profile = HeadUnitProfiles.BMW_ID85, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            assertEquals(if (early) "early" else null, session.run(10_000).ssid)
            assertFalse(0x4300 in channel.sent)
            if (!early) channel.queue += wifiCredentials("late")
            channel.endWhenEmpty = true
            session.pumpIncomingForever()
            assertEquals(listOf(if (early) "early" else "late"), endpoints.mapNotNull { it.ssid })
        }
    }
    @Test fun bluetoothUsesTheSameRandomDeviceUuidAsTheWifiTransport() {
        val channel=Channel()
        Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,
            nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
        assertTrue(channel.deviceUuids.isNotEmpty())
        assertEquals(1, channel.deviceUuids.distinct().size)
        assertEquals(4,java.util.UUID.fromString(channel.deviceUuids.first()).version())
    }

    @Test fun bmwBluetoothGreetingUsesTheConnectedWifiUuid() {
        val wifi = Iap2DeviceUuid.link()
        val channel = Channel()
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        try {
            val expected = wifi.connect()
            session.run(10_000)
            assertEquals(listOf(expected), channel.deviceUuids.distinct())
        } finally {
            session.deviceUuidLink.close()
            wifi.close()
        }
    }

    @Test fun bluetoothKeepAliveServicesTheBmwMediaLibraryExchange() {
        val channel = Channel()
        val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        val flags = intArrayOf(4, 5, 6).map { Iap2Csm.param(it, byteArrayOf()) }
        channel.queue += Iap2Csm.encode(0x4c00) + Iap2Csm.encode(0x4c03,
            Iap2Csm.string(0, Iap2MediaLibrary.identifier) + flags.reduce { body, flag -> body + flag })
        channel.endWhenEmpty = true
        session.pumpIncomingForever()
        assertEquals(listOf(0x4c01, 0x4c04, 0x4c04, 0x4c04), channel.sent.filter { it in 0x4c00..0x4c05 })
    }

    @Test fun bluetoothPowerStopRevokesQueuedUpdateBeforeTheAckReopensTheWindow() {
        for (split in 0 until Iap2Csm.HEADER_BYTES) {
            stopCancelsUnwrittenStatus(stopCarriesAck = true, csmSplit = split,
                start = Iap2Csm.encode(0xae00), stopId = 0xae02)
        }
        stopCancelsUnwrittenStatus(stopCarriesAck = false, start = Iap2Csm.encode(0xae00), stopId = 0xae02)
        stopCancelsUnwrittenStatus(stopCarriesAck = true, linkSplit = 8,
            start = Iap2Csm.encode(0xae00), stopId = 0xae02)
    }

    @Test fun bluetoothCallStopCancelsUnwrittenStatusInAFullLinkWindow() {
        for (stopCarriesAck in listOf(false, true)) callStopCancelsUnwrittenStatus(stopCarriesAck)
    }

    @Test fun bluetoothCallStopSpanningControlPacketsCancelsUnwrittenStatus() {
        for (split in 1 until Iap2Csm.HEADER_BYTES) {
            callStopCancelsUnwrittenStatus(stopCarriesAck = true, csmSplit = split)
        }
    }

    @Test fun bluetoothCallStopInAPartialLinkPacketCancelsUnwrittenStatus() {
        callStopCancelsUnwrittenStatus(stopCarriesAck = true, linkSplit = 8)
    }

    @Test fun bmwRfcommCommunicationsStopCancelsAnUnwrittenReplyInAFullWindow() {
        for (split in 0 until Iap2Csm.HEADER_BYTES) {
            stopCancelsUnwrittenStatus(stopCarriesAck = true, csmSplit = split,
                start = Iap2Csm.encode(0x4157, Iap2Csm.param(17, byteArrayOf())), stopId = 0x4159,
                identity = identity(manufacturer = "BMW Group") + start() + report(1))
        }
    }

    @Test fun lateActivationCancelsBlockedAvailabilityAtFirstWriteWithoutSpendingSequence() {
        val link = Iap2LinkEngine(rfcommWriteFeedback = true, declaredWindow = 1)
        val transport = RfcommTransport(java.io.Closeable {})
        fun takeWire(): List<ByteArray> = buildList {
            transport.writeOutput(link) { addAll(WifiIap2Framing.split(it)) }
        }
        fun sequence(packet: ByteArray) = packet[5].toInt() and 255
        link.start(0, passive = true)
        val offer = Iap2LinkEngine.SynchronizationPayload(1, 256, 4000, 1000, 4, 1,
            listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2))).encode()
        link.feed(rfcommPacket(0x80, 40, 0, body = offer), 1)
        val initial = sequence(takeWire().single())
        link.feed(rfcommPacket(0x40, 40, initial), 2,
            writtenSynAck = transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        takeWire()
        val first = Iap2Csm.encode(0x4300, Iap2Messages.carPlayAvailability("A2:B3:C4:D5:E6:F7"))
        assertTrue(link.sendControl(first, 3, awaitAck = false))
        val seq = sequence(takeWire().single())
        var active = false
        var discarded = 0
        val retry = Iap2Csm.encode(0x4300, checkNotNull(Iap2Messages.alternateAvailability("A2:B3:C4:D5:E6:F7", false)))
        assertTrue(link.queueBulkControl(retry, false, 0, { !active }, ordered = true,
            onDiscarded = { discarded++ }, onWritten = { fail("retired 4300 was written") }))
        link.flushBulkControl(4, 8)
        assertTrue(takeWire().isEmpty())
        link.feed(rfcommPacket(0x40, 40, seq), 5)
        link.flushBulkControl(6, 8)
        assertEquals(0, transport.writeOutputFrom(link) {
            active = true
            java.io.ByteArrayOutputStream()
        })
        assertEquals(1, discarded)
        assertTrue(link.sendControl(Iap2Csm.encode(0x4c01), 7, awaitAck = false))
        assertEquals((seq + 1) and 255, sequence(takeWire().single()))
    }

    @Test fun bluetoothCallStopFinishesAStartedStatusBeforeSendingTheNextMessage() {
        val link = Iap2LinkEngine(rfcommWriteFeedback = true, declaredWindow = 1)
        val transport = RfcommTransport(java.io.Closeable {})
        fun takeWire(): List<ByteArray> = buildList {
            transport.writeOutput(link) { addAll(WifiIap2Framing.split(it)) }
        }
        fun sequence(packet: ByteArray) = packet[5].toInt() and 255
        fun payload(packet: ByteArray) = packet.copyOfRange(Iap2LinkEngine.HEADER_BYTES, packet.size - 1)

        link.start(0, passive = true)
        val offer = Iap2LinkEngine.SynchronizationPayload(1, 24, 4000, 1000, 4, 1,
            listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2))).encode()
        link.feed(rfcommPacket(0x80, 40, 0, body = offer), 1)
        val initialSequence = sequence(takeWire().single())
        link.feed(rfcommPacket(0x40, 40, initialSequence), 2,
            writtenSynAck = transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        takeWire()

        val calls = Iap2StatusSubscriptions()
        calls.authenticated()
        assertTrue(calls.handle(Iap2Csm.Frame(0x4154, byteArrayOf())))
        val report = Iap2Csm.encode(0x4155, Iap2Csm.string(0, "5550100") + Iap2Csm.u8(2, 2))
        assertTrue(link.queueBulkControl(report, false, 0, calls.rfcommCallWriteGuard(), ordered = true,
            rfcommStopMessageId = 0x4156))
        link.flushBulkControl(3, 8)
        val first = takeWire().single()
        assertEquals(14, payload(first).size)
        assertEquals(1, link.queuedControlPackets)

        link.feed(rfcommPacket(0x40, 41, sequence(first), 10, Iap2Csm.encode(0x4156)), 4)
        val stop = (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes
        assertTrue(calls.handle(Iap2Csm.Parser().offer(stop).single()))
        link.discardUnstartedBulkControl()
        val next = Iap2Csm.encode(0x4e09)
        assertTrue(link.sendControl(next, 4, awaitAck = false))
        link.flushBulkControl(4, 8)
        val last = takeWire().single { it.size > Iap2LinkEngine.HEADER_BYTES }
        assertArrayEquals(report, payload(first) + payload(last))
        assertEquals((sequence(first) + 1) and 255, sequence(last))

        link.feed(rfcommPacket(0x40, 41, sequence(last)), 5)
        val nextPacket = takeWire().single()
        assertArrayEquals(next, payload(nextPacket))
        assertEquals((sequence(last) + 1) and 255, sequence(nextPacket))
    }

    private fun callStopCancelsUnwrittenStatus(stopCarriesAck: Boolean, csmSplit: Int = 0, linkSplit: Int = 0) =
        stopCancelsUnwrittenStatus(stopCarriesAck, csmSplit, linkSplit,
            start = Iap2Csm.encode(0x4154), stopId = 0x4156)

    private fun stopCancelsUnwrittenStatus(stopCarriesAck: Boolean, csmSplit: Int = 0, linkSplit: Int = 0,
        start: ByteArray, stopId: Int, identity: ByteArray? = null) {
        val handshake = Channel(identificationExchange = identity)
        val link = Iap2LinkEngine(rfcommHudWriteFeedback = true)
        val wire = mutableListOf<ByteArray>()
        val stop = Iap2Csm.encode(stopId)
        var negotiated = false
        var read = 0
        var initialSequence = 0
        var lastSequence = 0
        val channel = object : Iap2LinkChannel by handshake {
            override fun sendControl(bytes: ByteArray, awaitAck: Boolean): Boolean =
                if (negotiated) link.sendControl(bytes, handshake.time / 1_000_000, awaitAck)
                else handshake.sendControl(bytes, awaitAck)

            override fun queueGuardedControl(
                bytes: ByteArray, canStart: () -> Boolean, hudMessageId: Int, ordered: Boolean,
                commitStart: (() -> Boolean)?, onDiscarded: (() -> Unit)?, stopMessageId: Int, onWritten: (() -> Unit)?,
            ): Boolean = link.queueBulkControl(bytes, awaitAck = false, hudMessageId, canStart, commitStart,
                onWritten = onWritten, onDiscarded = onDiscarded, ordered = ordered, rfcommStopMessageId = stopMessageId)

            override fun flushGuardedControl(
                allowHudStart: Boolean, discardUnstartedHud: Boolean, isStatusStopPending: (Int) -> Boolean,
            ) {
                if (!negotiated) return
                link.discardUnstartedBulkControl(discardHud = discardUnstartedHud)
                link.flushBulkControl(handshake.time / 1_000_000, 8, allowHudStart = allowHudStart,
                    isRfcommStopPending = isStatusStopPending)
                wire += WifiIap2Framing.split(link.takeOutput())
            }

            override fun recvControl(timeoutMillis: Long): ByteArray? {
                if (!negotiated) return handshake.recvControl(timeoutMillis)
                val stopPacket = rfcommPacket(0x40, 42, lastSequence, 10, stop)
                val inbound = when (read++) {
                    0 -> rfcommPacket(0x40, 41, initialSequence, 10,
                        start + Iap2Csm.encode(0x4c00))
                    1 -> {
                        assertEquals(2, link.queuedControlPackets)
                        when {
                            csmSplit != 0 -> rfcommPacket(0x40, 42, lastSequence, 10, stop.copyOf(csmSplit))
                            linkSplit != 0 -> rfcommPacket(0x40, 41, lastSequence) + stopPacket.copyOf(linkSplit)
                            stopCarriesAck -> stopPacket
                            else -> rfcommPacket(0x40, 42, initialSequence, 10, stop)
                        }
                    }
                    2 -> when {
                        csmSplit != 0 -> rfcommPacket(0x40, 43, lastSequence, 10, stop.copyOfRange(csmSplit, stop.size))
                        linkSplit != 0 -> stopPacket.copyOfRange(linkSplit, stopPacket.size)
                        else -> rfcommPacket(0x40, 42, lastSequence)
                    }
                    else -> {
                        handshake.open = false
                        return null
                    }
                }
                link.feed(inbound, handshake.time / 1_000_000)
                wire += WifiIap2Framing.split(link.takeOutput())
                handshake.time += 1_000_000
                return (link.pollEvent() as? Iap2LinkEngine.Event.Control)?.bytes
            }
        }
        val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { handshake.time }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        link.start(0, passive = true)
        val offer = Iap2LinkEngine.SynchronizationPayload(4, 65535, 4000, 1000, 4, 1,
            listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2))).encode()
        link.feed(rfcommPacket(0x80, 40, 0, body = offer), 1)
        initialSequence = link.takeOutput()[5].toInt() and 255
        link.feed(rfcommPacket(0x40, 40, initialSequence), 2)
        link.takeOutput()
        repeat(4) { assertTrue(link.sendControl(Iap2Csm.encode(0x4e09), 3, awaitAck = false)) }
        lastSequence = WifiIap2Framing.split(link.takeOutput()).last()[5].toInt() and 255

        negotiated = true
        sender.pumpIncomingForever()

        val data = wire.filter { it.size > Iap2LinkEngine.HEADER_BYTES && it[7].toInt() == 10 }
        val parser = Iap2Csm.Parser()
        val replies = data.flatMap { parser.offer(it.copyOfRange(Iap2LinkEngine.HEADER_BYTES, it.size - 1)) }
        assertEquals(listOf(0x4c01), replies.map { it.messageId })
        assertEquals((lastSequence + 1) and 255, data.first()[5].toInt() and 255)
    }

    private fun rfcommPacket(control: Int, sequence: Int, ack: Int, session: Int = 0, body: ByteArray = byteArrayOf()): ByteArray {
        val size = Iap2LinkEngine.HEADER_BYTES + if (body.isEmpty()) 0 else body.size + 1
        val header = byteArrayOf(0xff.toByte(), 0x5a, (size shr 8).toByte(), size.toByte(), control.toByte(),
            sequence.toByte(), ack.toByte(), session.toByte(), 0)
        header[8] = (-header.sumOf { it.toInt() and 255 }).toByte()
        return if (body.isEmpty()) header else header + body + (-body.sumOf { it.toInt() and 255 }).toByte()
    }

    @Test fun bluetoothEarlyCommunicationsSubscriptionUsesTheSharedFilteredReply() {
        val channel = Channel(statusEarly=true, communicationsBody=byteArrayOf(0,4,0,17,0,4,0,6))
        Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,
            nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
        assertArrayEquals(Iap2Csm.u8(17, 0),
            channel.statusUpdates.single { it.messageId==0x4158 }.body)
    }

    @Test fun identificationRejectionFailsImmediatelyInsteadOfWaitingForTimeout() {
        val channel=Channel(rejectIdentification=true)
        val session=Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,nanoTime={channel.time}, verifyAccessory = ::fixtureProof)
        try {session.run(10_000);fail("rejected identity") } catch(expected:java.io.IOException) {
            assertTrue(expected.message!!.contains("拒绝"))
        }
        assertEquals(listOf(0x1d00),channel.sent)
        assertEquals(1_000_000L,channel.time)
    }

    @Test fun serialCertificateFlowAndEarlyStatusesSurviveBluetoothBringup() {
        val channel=Channel(serial=true,statusEarly=true)
        val session=Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,nanoTime={channel.time}, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        assertEquals(2,channel.sent.count{it==0xaa00})
        assertEquals(1,channel.sent.count{it==0x4155})
        assertEquals(1,channel.sent.count{it==0x4158})
        assertEquals(1,channel.sent.count{it==0x4171})
        assertEquals(1,channel.sent.count{it==0xae01})
        assertTrue(channel.sent.indexOf(0x4e09)<channel.sent.indexOf(0x4155))
    }
    @Test fun malformedCertificateOrSignatureNeverProducesAuthenticationSuccess() {
        for(channel in listOf(Channel(certificateBody=byteArrayOf()),Channel(signatureBody=byteArrayOf()),
                Channel(signatureBody=Iap2Csm.param(0,byteArrayOf(1))+byteArrayOf(0)))) {
            val session=Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,nanoTime={channel.time}, verifyAccessory = ::fixtureProof)
            try { session.run(10_000);fail("invalid auth data must fail") } catch(expected:java.io.IOException) { }
            assertFalse(0xaa05 in channel.sent)
        }
    }
    @Test fun updated5703IsPublishedBefore4301WithoutWaitingForTheIncomingPump() {
        val startSession = Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"),
            Iap2Csm.string(1, "final-password"), Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2)))
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x43, 1, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2)))
        val frames = wifiCredentials("fixture-ap") + wifiCredentials("fixture-ap", "updated-password") + startSession
        for (bufferedEarly in listOf(false, true)) {
            val channel = if (bufferedEarly) Channel(identificationExchange = identification,
                afterGreetings = frames, wifiReply = byteArrayOf())
                else Channel(identificationExchange = identification, wifiReply = frames)
            val passwords = mutableListOf<String>()
            val logs = mutableListOf<String>()
            val session = Iap2SenderSession(channel, logs::add, onEndpoint = { it.passphrase?.let(passwords::add) },
                receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            assertEquals("bufferedEarly=$bufferedEarly", "final-password", session.run(10_000).passphrase)
            assertEquals("bufferedEarly=$bufferedEarly", listOf("fixture-pass", "updated-password", "final-password"), passwords)
            channel.endWhenEmpty = true
            session.pumpIncomingForever()
            assertEquals("final-password", passwords.last())
            assertTrue(logs.any { it.contains("0x4301") })
            for (password in passwords) {
                val hex = password.encodeToByteArray().joinToString("") { "%02x".format(it) }
                assertFalse(logs.any { it.contains(password) || it.contains(hex) })
            }
        }
    }

    @Test fun repeated4301CanRefreshTheEndpointWithoutRestoringTheOldPassword() {
        fun startSession(host: String, port: Int) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, "fixture-pass"),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, host)) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port.toLong()))
        val channel = Channel()
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        channel.queue += startSession("192.168.5.1", 7000) +
            wifiCredentials("fixture-ap", "new-password") + startSession("192.168.5.2", 7100)
        channel.endWhenEmpty = true
        session.pumpIncomingForever()
        assertEquals("new-password", endpoints.last().passphrase)
        assertEquals(listOf("192.168.5.2"), endpoints.last().ipAddresses)
        assertEquals(7100, endpoints.last().airPlayPort)
    }

    @Test fun conflicting4301DoesNotPublishOrContaminateNextValidEndpoint() {
        val channel = Channel()
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        endpoints.clear()
        val rejected = Iap2Csm.group(1, Iap2Csm.string(0, "wrong-ap"), Iap2Csm.string(1, "wrong-password"),
            Iap2Csm.string(3, "192.168.88.1")) + Iap2Csm.u32(2, 7200) + Iap2Csm.u32(2, 7300)
        val accepted = Iap2Csm.group(1, Iap2Csm.string(3, "192.168.77.1")) +
            Iap2Csm.group(1, Iap2Csm.string(3, "fe80::7")) + Iap2Csm.u32(2, 7000)
        channel.queue += Iap2Csm.encode(0x4301, rejected) + Iap2Csm.encode(0x4301, accepted)
        channel.endWhenEmpty = true
        session.pumpIncomingForever()
        val endpoint = endpoints.single()
        assertEquals(listOf("192.168.77.1", "fe80::7"), endpoint.ipAddresses)
        assertEquals(7000, endpoint.airPlayPort)
        assertFalse(endpoint.ssid == "wrong-ap")
    }

    @Test fun replayOfAnEarlier4301KeepsThe5703PasswordAndUpdatesTheEndpoint() {
        fun startSession(password: String, host: String, port: Int, sourceVersion: String) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, password),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, host)) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port.toLong()) +
                Iap2Csm.string(Iap2Messages.START_SESSION_SOURCE_VERSION, sourceVersion))
        val channel = Channel()
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        channel.queue += startSession("older-passphrase", "192.168.5.1", 7000, "900.0") +
            startSession("interim-passphrase", "192.168.5.1", 7100, "901.0") +
            wifiCredentials("fixture-ap", "current-passphrase") +
            startSession("older-passphrase", "192.168.5.2", 7200, "900.0")
        channel.endWhenEmpty = true
        session.pumpIncomingForever()

        assertEquals(listOf("older-passphrase", "interim-passphrase", "current-passphrase", "current-passphrase"),
            endpoints.takeLast(4).map { it.passphrase })
        assertEquals(listOf("192.168.5.2"), endpoints.last().ipAddresses)
        assertEquals(7200, endpoints.last().airPlayPort)
        assertEquals("901.0", endpoints.last().sourceVersion)
    }

    @Test fun rfcommReconnectUsesTheSameReceiverAndSsidCredentialHistory() {
        val history = Iap2WifiCredentialHistory()
        val receiver = "00:11:22:33:44:55"
        fun start(password: String, host: String, port: Int, version: String) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, password),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, host)) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port.toLong()) +
                Iap2Csm.string(Iap2Messages.START_SESSION_SOURCE_VERSION, version))
        fun publish(channel: Channel, peer: String, frames: ByteArray, scope: Iap2WifiCredentialHistory = history): CarPlayEndpoint {
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, receiverAddress = peer,
                profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, wifiHistory = scope.forReceiver(peer), verifyAccessory = ::fixtureProof)
            sender.run(10_000)
            channel.queue += frames
            channel.endWhenEmpty = true
            sender.pumpIncomingForever()
            return endpoints.last()
        }
        val earlier = start("fixture-pass", "192.168.5.1", 7000, "900.0")
        val current = start("interim-passphrase", "192.168.5.1", 7100, "901.0")
        publish(Channel(), receiver, earlier + current + wifiCredentials("fixture-ap", "current-passphrase"))

        val replay = start("fixture-pass", "192.168.5.2", 7200, "900.0")
        val resumed = publish(Channel(wifiReply = byteArrayOf()), receiver, replay)
        assertEquals("current-passphrase", resumed.passphrase)
        assertEquals(listOf("192.168.5.2"), resumed.ipAddresses)
        assertEquals(7200, resumed.airPlayPort)
        assertEquals("901.0", resumed.sourceVersion)
        assertEquals("fixture-pass", publish(Channel(), "00:11:22:33:44:66", replay).passphrase)
        assertEquals("fixture-pass", publish(Channel(), receiver, replay, Iap2WifiCredentialHistory()).passphrase)
    }

    @Test fun verifiedCachedPasswordCannotOverwriteTheFirst5703PasswordAfterRfcommReconnect() {
        val receiver = "00:11:22:33:44:aa"
        val cached = Iap2Messages.WifiConfiguration("fixture-ap", "cached-passphrase", 6, 2)
        val fresh = cached.copy(passphrase = "new-passphrase")
        val replay = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), cached)

        for (cacheRecordedFirst in listOf(true, false)) {
            val history = Iap2WifiCredentialHistory()
            val initial = history.forReceiver(receiver)
            if (cacheRecordedFirst) initial.rememberAppliedCache(cached.ssid, cached.passphrase)
            initial.remember(fresh)
            if (!cacheRecordedFirst) initial.rememberAppliedCache(cached.ssid, cached.passphrase)

            val resumed = history.forReceiver(receiver.uppercase()).acceptStart(replay, null)
            assertTrue(resumed.replayedPassword)
            assertEquals(fresh, resumed.credential)
            assertEquals(7200, resumed.start.airPlayPort)
            assertEquals(listOf("192.168.5.2"), resumed.start.ipAddresses)
            assertEquals(cached, history.forReceiver("00:11:22:33:44:66").acceptStart(replay, null).credential)
            val otherSsid = replay.copy(wirelessAp = cached.copy(ssid = "other-car-ap"))
            assertEquals(otherSsid.wirelessAp, initial.acceptStart(otherSsid, null).credential)
        }
    }

    @Test fun unobservedCachedPasswordIsCommittedOnlyWhenBindingSucceeds() {
        val receiver = "00:11:22:33:44:aa"
        val cached = Iap2Messages.WifiConfiguration("fixture-ap", "cached-passphrase", 6, 2)
        val fresh = cached.copy(passphrase = "new-passphrase")
        val replay = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), cached)
        for (bound in listOf(false, true)) {
            val history = Iap2WifiCredentialHistory()
            val initial = history.forReceiver(receiver)
            val binding = initial.beginCacheBinding(cached.ssid, cached.passphrase)
            val reconnected = history.forReceiver(receiver.uppercase())

            initial.finishCacheBinding(binding, bound)
            initial.remember(fresh)
            val after = reconnected.acceptStart(replay, null)
            assertEquals(bound, after.replayedPassword)
            assertEquals(if (bound) fresh else cached, after.credential)
        }
    }

    @Test fun legacy5703WithSamePasswordAsBoundCacheIsAcceptedUntilSupersededByNewerPassword() {
        val receiver = "58:E4:03:85:28:FB"
        val cached = Iap2Messages.WifiConfiguration("Audi_MMI_7711", "cached-passphrase", 36, 2)
        val fresh = cached.copy(passphrase = "new-passphrase")
        val history = Iap2WifiCredentialHistory().forReceiver(receiver)

        // Cached hotspot binds before the first Bluetooth 0x5703 arrives.
        val binding = history.beginCacheBinding(cached.ssid, cached.passphrase)
        history.finishCacheBinding(binding, bound = true)

        // Live 0x5703 carrying the same still-valid password must be accepted, not treated as superseded.
        assertEquals(cached, history.resolveLegacy(cached, null))
        history.remember(cached)
        assertEquals(cached, history.resolveLegacy(cached, cached))

        // Once a newer Bluetooth 0x5703 replaces it, replaying the old cached password is rejected.
        assertEquals(fresh, history.resolveLegacy(fresh, cached))
        history.remember(fresh)
        assertNull(history.resolveLegacy(cached, fresh))
    }

    @Test fun cancelledCacheBindingStillProtectsThe5703PasswordAcrossRfcommReconnect() {
        val history = Iap2WifiCredentialHistory()
        val peer = "00:11:22:33:44:55"
        val receiver = history.forReceiver(peer)
        val cached = Iap2Messages.WifiConfiguration("fixture-ap", "cached-passphrase", 6, 2)
        val fresh = cached.copy(passphrase = "new-passphrase")
        val first = Iap2Messages.StartSession(7000, null, null, "901.0", listOf("192.168.5.1"), fresh)
        val replay = first.copy(airPlayPort = 7200, sourceVersion = "900.0", ipAddresses = listOf("192.168.5.2"), wirelessAp = cached)
        val binding = receiver.beginCacheBinding(cached.ssid, cached.passphrase)
        receiver.remember(fresh)
        receiver.acceptStart(first, fresh)
        assertTrue(receiver.acceptStart(replay, fresh).replayedPassword)
        receiver.finishCacheBinding(binding, bound = false)

        val after = history.forReceiver(peer.uppercase()).acceptStart(replay, null)
        assertTrue(after.replayedPassword)
        assertEquals(fresh, after.credential)
        assertEquals(7200, after.start.airPlayPort)
        assertEquals(listOf("192.168.5.2"), after.start.ipAddresses)
        assertEquals("901.0", after.start.sourceVersion)

        val failedWithoutUpdate = history.forReceiver("00:11:22:33:44:66")
        val failed = failedWithoutUpdate.beginCacheBinding(cached.ssid, cached.passphrase)
        failedWithoutUpdate.finishCacheBinding(failed, bound = false)
        failedWithoutUpdate.remember(fresh)
        assertFalse(failedWithoutUpdate.acceptStart(replay, null).replayedPassword)
    }

    @Test fun cancelledCacheCannotPublishTheOldSsidOrItsAddressAfterA5703Switch() {
        val peer = "00:11:22:33:44:55"
        val history = Iap2WifiCredentialHistory()
        val receiver = history.forReceiver(peer)
        val cached = Iap2Messages.WifiConfiguration("previous-ap", "fixture-pass", 6, 2)
        val binding = receiver.beginCacheBinding(cached.ssid, cached.passphrase)
        val channel = Channel(wifiReply = wifiCredentials(cached.ssid))
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = { endpoint ->
            endpoints.add(endpoint)
            if (endpoint.ssid == "replacement-ap") receiver.finishCacheBinding(binding, bound = false)
        }, receiverAddress = peer, profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, wifiHistory = receiver, verifyAccessory = ::fixtureProof)
        fun start(ssid: String, password: String, host: String, port: Long) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.string(1, password),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, host)) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port))
        sender.run(10_000)
        val swap = endpoints.size
        channel.queue += start(cached.ssid, cached.passphrase, "192.168.5.1", 7000) +
            wifiCredentials("replacement-ap", "replacement-password") +
            start(cached.ssid, cached.passphrase, "192.168.5.2", 7100) +
            start("replacement-ap", "replacement-password", "192.168.6.2", 7200)
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()

        val after = endpoints.drop(swap)
        assertEquals(listOf(cached.ssid, "replacement-ap", "replacement-ap"), after.map { it.ssid })
        assertTrue(after[1].ipAddresses.isEmpty())
        assertEquals(0, after[1].airPlayPort)
        assertEquals(listOf("192.168.6.2"), after.last().ipAddresses)
        assertEquals(7200, after.last().airPlayPort)
    }

    @Test fun queuedOld5703DoesNotReplaceTheCredentialsSelectedForRecovery() = runTest {
        val peer = "00:11:22:33:44:55"
        val ssid = "fixture-ap"
        val old = "fixture-pass"
        val fresh = "new-passphrase"
        val history = Iap2WifiCredentialHistory().forReceiver(peer)
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { 100L },
            hasFreshCredentials = { it.bluetoothHotspot?.peer == peer && it.passphrase != null })
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x43, 1, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2)))
        val lost = CarWifiRequestIdentity(ssid, old)
        val channel = Channel(identificationExchange = identification,
            wifiReply = wifiCredentials(ssid, old) + wifiCredentials(ssid, fresh) + wifiCredentials(ssid, old))
        val sender = Iap2SenderSession(channel, {}, receiverAddress = peer, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, wifiHistory = history,
            publishEndpoint = { propose -> propose()?.let { inbox.offer(it.endpoint, onAccept = it.commit) } == true }, verifyAccessory = ::fixtureProof)
        assertEquals(fresh, sender.run(10_000).passphrase)
        assertEquals(fresh, inbox.awaitReplacementCredentials(lost, 12_000, onSelected = {
            history.restoreSelected(checkNotNull(it.ssid), checkNotNull(it.passphrase))
        })?.passphrase)
        assertEquals(fresh, inbox.poll()?.passphrase)
        assertNull(inbox.poll())

        channel.queue += Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.string(1, fresh),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, "192.168.5.2")) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val endpoint = checkNotNull(inbox.poll())
        assertEquals(fresh, endpoint.passphrase)
        assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
        assertEquals(7200, endpoint.airPlayPort)
    }

    @Test fun addressOnly4301UsesOnlyAddressesOnTheCurrentlyBoundHotspot() {
        val channel = Channel(wifiReply = wifiCredentials("old-ap"))
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add,
            receiverAddress = "00:11:22:33:44:55", profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        fun addressOnly(address: String, port: Long) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(3, address)) + Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port))
        channel.queue += wifiCredentials("new-ap", "replacement-password") +
            addressOnly("192.168.5.2", 7200) + addressOnly("192.168.6.2", 7300)
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val (oldAddress, newAddress) = endpoints.takeLast(2)
        assertNull(oldAddress.verifiedAirplayEndpoint("new-ap", 2L) { it.startsWith("192.168.6.") })
        assertNull(oldAddress.verifiedAirplayEndpoint("new-ap", 2L, setOf("192.168.5.2")) { true })
        assertNull(newAddress.verifiedAirplayEndpoint("old-ap", 1L) { true })
        assertNull(newAddress.verifiedAirplayEndpoint("new-ap", 2L) { false })
        val verified = checkNotNull(newAddress.verifiedAirplayEndpoint("new-ap", 2L) { it.startsWith("192.168.6.") })
        assertEquals(listOf("192.168.6.2"), verified.ipAddresses)
        assertEquals(7300, verified.airPlayPort)
    }

    @Test fun addressOnly4301WithoutAnSsidKeepsItsFirstVerifiedNetwork() {
        val route = CarPlayEndpoint(null, null, 7200, null, null, null, listOf("192.168.5.2"), null,
            requiresBoundAirplayRoute = true)
        val verified = checkNotNull(route.verifiedAirplayEndpoint("car-old", 11L) { true })
        assertEquals(11L, verified.verifiedAirplayNetworkHandle)
        assertNotNull(verified.verifiedAirplayEndpoint("car-old", 11L) { true })
        assertNull(verified.verifiedAirplayEndpoint("car-new", 12L) { true })
    }

    @Test fun repeated5703CannotVerifyAnEarlier4301OnAReplacementNetwork() {
        val ssid = "fixture-ap"
        val channel = Channel()
        val reports = mutableListOf<CarPlayEndpoint>()
        var network = 11L
        val sender = Iap2SenderSession(channel, {}, receiverAddress = "00:11:22:33:44:55",
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, publishEndpoint = { propose ->
                val update = checkNotNull(propose())
                update.endpoint.verifiedAirplayEndpoint(ssid, network) { true }
                update.commit()
                reports.add(update.endpoint)
                if (update.endpoint.addressOnlyAirplayReport) network = 12L
                true
            }, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
            Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200)) + wifiCredentials(ssid)
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val (first, repeated) = reports.takeLast(2)
        assertEquals(11L, first.verifiedAirplayNetworkHandle)
        assertEquals(11L, repeated.verifiedAirplayNetworkHandle)
        assertNull(repeated.verifiedAirplayEndpoint(ssid, 12L) { true })
    }

    @Test fun recoveryKeepsTheInitiallyLostPasswordRetiredAfterReleasingNewCredentials() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val lost = Iap2Messages.WifiConfiguration("fixture-ap", "lost-passphrase", 6, 2)
        val selected = lost.copy(passphrase = "selected-passphrase")
        val replacement = selected.copy(passphrase = "replacement-passphrase")
        history.remember(lost)
        history.remember(selected)
        history.restoreSelected(selected.ssid, selected.passphrase, CarWifiRequestIdentity(lost.ssid, lost.passphrase))
        history.retireRecoveryCredential(selected.ssid, selected.passphrase)
        history.remember(replacement)
        val replay = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), lost)
        assertNull(history.resolve(replay, replacement))
        assertNull(history.resolve(replay.copy(wirelessAp = selected), replacement))
    }

    @Test fun retiringWpa2StillAllowsFreshSaeFrom5703And4301() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val wpa2 = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2)
        val sae = wpa2.copy(securityType = 4)
        history.remember(wpa2)
        history.retireRecoveryCredential(wpa2.ssid, wpa2.passphrase, wpa2.securityType)
        assertFalse(history.isRetiredRecoveryCredential(sae.ssid, sae.passphrase, sae.securityType))
        history.remember(sae)
        history.remember(wpa2)
        val route = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), null)
        assertEquals(sae, history.resolve(route, null)?.credential)
        assertEquals(sae, history.resolve(route.copy(wirelessAp = sae), null)?.credential)
        assertNull(history.resolve(route.copy(wirelessAp = wpa2), null))
    }

    @Test fun securityUpdateFrom4301RejectsAReplayOfTheEarlierSecurityMode() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val wpa2 = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2)
        val sae = wpa2.copy(securityType = 4)
        val route = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), null)
        history.commitStart(checkNotNull(history.resolve(route.copy(wirelessAp = wpa2), null)))
        history.commitStart(checkNotNull(history.resolve(route.copy(wirelessAp = sae), null)))

        assertNull(history.resolve(route.copy(wirelessAp = wpa2), null))
        assertNull(history.resolve(route.copy(wirelessAp = wpa2.copy(securityType = 3)), null))
        assertEquals(sae, history.resolve(route.copy(wirelessAp = sae), null)?.credential)
        assertEquals(sae, history.resolve(route, null)?.credential)
    }

    @Test fun omitted4301SecurityAndLate5703CannotReplaceKnownSae() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val wpa2 = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2)
        val sae = wpa2.copy(securityType = 4)
        val route = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), null)
        history.remember(wpa2)
        history.commitStart(checkNotNull(history.resolve(route.copy(wirelessAp = sae), null)))
        val omittedSecurity = checkNotNull(Iap2Messages.parseStartSession(Iap2Csm.group(1,
            Iap2Csm.string(0, sae.ssid), Iap2Csm.string(1, sae.passphrase), Iap2Csm.u8(2, 6))))
        assertEquals(4, history.resolve(omittedSecurity, null)?.credential?.securityType)
        history.remember(wpa2)
        assertEquals(sae, history.resolve(route, null)?.credential)
    }

    @Test fun oldPasswordCannotReplaceTheCurrentSameSsidThrough5703() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val old = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-old", 6, 2)
        val fresh = old.copy(passphrase = "fixture-new")
        history.remember(old)
        history.remember(fresh)
        assertNull(history.resolveLegacy(old))
        history.remember(old)
        assertEquals(fresh, history.resolve(Iap2Messages.StartSession(7200, null, null, null,
            listOf("192.168.5.2"), null), null)?.credential)
    }

    @Test fun partialChannelCompletesOnlyTheCurrentUnknownChannel() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val current = Iap2Messages.WifiConfiguration("test-net", "fixture-pass", 0, 2)
        history.remember(current)
        fun report(channel: Int, ssid: String = current.ssid) = checkNotNull(Iap2Messages.parseStartSession(
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.u8(2, channel), Iap2Csm.string(3, "192.168.5.2"))))
        assertNull(history.resolve(report(36, "another-net"), null))
        val accepted = history.acceptStart(report(36), null)
        assertEquals(listOf("192.168.5.2"), accepted.start.ipAddresses)
        assertEquals(current.copy(channel = 36), accepted.credential)
        assertNull(history.resolve(report(48), null))
    }

    @Test fun partial4301MustAgreeWithCurrentHotspotBeforeLendingAddresses() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val live = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2, bssid = "12:00:00:00:00:AA")
        history.remember(live)
        val address = Iap2Csm.string(3, "192.168.5.2")
        fun resolve(vararg fields: ByteArray) = history.resolve(
            checkNotNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, *fields))), null)
        assertNull(resolve(Iap2Csm.string(0, "another-ap"), address))
        assertNull(resolve(Iap2Csm.string(1, "another-password"), address))
        assertNull(resolve(Iap2Csm.u8(4, 4), address))
        assertNull(resolve(Iap2Csm.param(0, byteArrayOf(0x12, 0, 0, 0, 0, 0xBB.toByte())),
            Iap2Csm.string(5, "192.168.5.2")))
        assertEquals(live, resolve(Iap2Csm.string(0, live.ssid), address)?.credential)
        assertEquals(live, resolve(address)?.credential)
    }

    @Test fun unusableHotspotIsNotReportedAsMissingOrPublishedOnLateReplay() {
        val invalid = "q".repeat(64)
        val start = Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "rejected-ap"), Iap2Csm.string(1, invalid),
            Iap2Csm.string(3, "192.168.5.2"), Iap2Csm.u8(4, 2)) + Iap2Csm.u32(2, 7000))
        val channel = Channel(wifiReply = wifiCredentials("rejected-ap", invalid) + start)
        val lines = mutableListOf<String>()
        val reports = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, lines::add, onEndpoint = reports::add,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        assertTrue(sender.run(30_000).ssid.isNullOrEmpty())
        assertTrue(lines.any { "已收到 0x4301" in it && "未取得可用端点" in it })
        for (id in listOf("0x5703", "0x4301")) {
            assertTrue(lines.any { id in it && "unsupported_passphrase_length" in it })
        }
        assertTrue(reports.isEmpty())
        channel.queue += start
        channel.queue += wifiCredentials("valid-ap")
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertEquals("valid-ap", reports.single().ssid)
        assertTrue(reports.single().ipAddresses.isEmpty())
        assertFalse(lines.any { invalid in it || "rejected-ap" in it || "仍回调端点" in it })
    }

    @Test fun supportedRawWpaKeyIsPublishedInCanonicalFormAndStaysOutOfTheLog() {
        val key = "0123456789abcdef".repeat(4)
        val channel = Channel(wifiReply = wifiCredentials("raw-key-ap", key.uppercase()))
        val lines = mutableListOf<String>()
        val reports = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, lines::add, onEndpoint = reports::add,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof,
            rawWifiRequestSupported = { it.passphrase == key && it.securityType == 2 })
        assertEquals("raw-key-ap", sender.run(10_000).ssid)
        assertEquals(key, reports.last().passphrase)
        assertFalse(lines.any { it.contains(key, ignoreCase = true) || "credentials ignored" in it })
    }

    @Test fun unsupportedRawRequestCannotRetireWorkingCredentialsOrPublishItsRoute() {
        val key = "0123456789ABCDEF".repeat(4)
        val lines = mutableListOf<String>()
        val reports = mutableListOf<CarPlayEndpoint>()
        val channel = Channel()
        val sender = Iap2SenderSession(channel, lines::add, onEndpoint = reports::add,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof,
            rawWifiRequestSupported = { false })
        assertEquals("fixture-ap", sender.run(10_000).ssid)
        reports.clear()
        channel.queue += wifiCredentials("fixture-ap", key) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"),
                Iap2Csm.string(1, key), Iap2Csm.string(3, "192.168.5.8"), Iap2Csm.u8(4, 3)) +
                Iap2Csm.u32(2, 7000)) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) + Iap2Csm.u32(2, 7000))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val route = reports.single()
        assertEquals("fixture-pass", route.passphrase)
        assertEquals(listOf("192.168.5.2"), route.ipAddresses)
        for (message in listOf("5703", "4301"))
            assertTrue(lines.any { message in it && "raw_wpa_key_unsupported" in it })
        assertFalse(lines.any { it.contains(key, ignoreCase = true) })
    }

    @Test fun unsupportedSecurityNeverPublishesOrReplacesTheCurrentRoute() {
        val peer = "00:11:22:33:44:55"
        val history = Iap2WifiCredentialHistory().forReceiver(peer)
        val reports = mutableListOf<CarPlayEndpoint>()
        val channel = Channel()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = reports::add, receiverAddress = peer,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, wifiHistory = history,
            verifyAccessory = ::fixtureProof, wifiSecuritySupported = { security, _ -> security == 2 })
        assertEquals("fixture-ap", sender.run(10_000).ssid)
        reports.clear()
        channel.queue += Iap2Csm.encode(0x5703, Iap2Csm.string(1, "other-ap") + Iap2Csm.string(2, "fixture-wep") +
            Iap2Csm.u8(3, 1)) + Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, "fixture-sae"), Iap2Csm.u8(4, 4))) +
            Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) + Iap2Csm.u32(2, 7000))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val route = reports.single()
        assertEquals("fixture-pass", route.passphrase)
        assertEquals(2, route.wifiSecurityType)
        assertEquals(listOf("192.168.5.2"), route.ipAddresses)
    }

    @Test fun completeHotspotReportsOnlyPinTheirOwnBssid() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val old = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2, bssid = "12:00:00:00:00:AA")
        history.remember(old)
        val renewed = old.copy(channel = 36, bssid = null)
        val start = Iap2Messages.StartSession(7000, null, null, null, emptyList(), renewed)
        assertEquals(renewed, history.resolveLegacy(renewed))
        assertEquals(renewed, history.resolve(start, old)?.credential)
        val explicit = renewed.copy(bssid = "12:00:00:00:00:BB")
        assertEquals(explicit, history.resolve(start.copy(wirelessAp = explicit), old)?.credential)
        history.remember(renewed)
        assertEquals(renewed, history.resolve(start.copy(wirelessAp = null), old)?.credential)
        fun endpoint(ap: Iap2Messages.WifiConfiguration) = CarPlayEndpoint(ap.ssid, ap.passphrase, 0,
            null, null, null, emptyList(), null, bluetoothHotspot =
                io.github.hypercar.net.BluetoothHotspot.fromPeer("00:11:22:33:44:55", ap.ssid, ap.bssid))
        assertFalse(endpoint(old).matchesHotspotRequest(endpoint(renewed)))
        assertTrue(endpoint(old).matchesHotspotRequest(endpoint(renewed), associated = true))
        assertFalse(endpoint(old).matchesHotspotRequest(endpoint(explicit), associated = true))
    }

    @Test fun historyRetiresOnlyTheKnownLostBssidWhenTheNewReportNamesAnotherOne() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val live = Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", 6, 2, bssid = "12:00:00:00:00:AA")
        history.remember(live)
        history.retireRecoveryCredential(live.ssid, live.passphrase, live.securityType, live.bssid)
        val start = Iap2Messages.StartSession(7000, null, null, null, listOf("192.168.5.2"), live)
        assertNull(history.resolve(start, null))
        assertNull(history.resolve(start.copy(wirelessAp = live.copy(bssid = null)), null))
        val replacement = live.copy(bssid = "12:00:00:00:00:BB")
        history.acceptStart(start.copy(wirelessAp = replacement), null)
        assertNull(history.resolve(start, null))
        assertEquals(replacement, history.resolve(start.copy(wirelessAp = null), null)?.credential)
    }

    @Test fun retired5703AndItsFollowing4301CannotUndoTheRecoveryHandoff() {
        val ssid = "fixture-ap"
        val peer = "00:11:22:33:44:55"
        val history = Iap2WifiCredentialHistory().forReceiver(peer)
        val oldPassword = "selected-passphrase"
        val newPassword = "replacement-passphrase"
        val channel = Channel(wifiReply = wifiCredentials(ssid, newPassword))
        val reports = mutableListOf<CarPlayEndpoint>()
        val sender = Iap2SenderSession(channel, {}, onEndpoint = reports::add, receiverAddress = peer,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, wifiHistory = history, verifyAccessory = ::fixtureProof)
        sender.run(10_000)
        history.retireRecoveryCredential(ssid, oldPassword)
        reports.clear()
        channel.queue += wifiCredentials(ssid, oldPassword) + Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.string(1, oldPassword),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, "192.168.5.2")) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        assertTrue(reports.isEmpty())
        val routeOnly = Iap2Messages.StartSession(7300, null, null, null, listOf("192.168.5.3"), null)
        assertEquals(newPassword, history.resolve(routeOnly, null)?.credential?.passphrase)
    }

    @Test fun releasingAnotherPasswordRetiresTheSelectedPasswords4301Endpoints() {
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val selected = Iap2Messages.WifiConfiguration("fixture-ap", "selected-passphrase", 6, 2)
        val replacement = selected.copy(passphrase = "replacement-passphrase")
        val replay = Iap2Messages.StartSession(7200, null, null, null, listOf("192.168.5.2"), selected)
        history.remember(selected)
        history.acceptStart(replay, selected)
        history.retireRecoveryCredential(selected.ssid, selected.passphrase)
        history.remember(replacement)
        assertNull(history.resolve(replay, replacement))

        val current = replay.copy(wirelessAp = replacement, airPlayPort = 7300, ipAddresses = listOf("192.168.5.3"))
        val resolved = history.acceptStart(current, replacement)
        assertEquals(replacement, resolved.credential)
        assertEquals(7300, resolved.start.airPlayPort)
        assertEquals(listOf("192.168.5.3"), resolved.start.ipAddresses)
    }

    @Test fun late5703KeepsTheSelected4301IntactUntilTheRecoveryJoinEnds() = runTest {
        val peer = "00:11:22:33:44:55"
        val ssid = "fixture-ap"
        val selectedPassword = "selected-passphrase"
        val latePassword = "later-passphrase"
        val lost = CarWifiRequestIdentity(ssid, "fixture-pass")
        val history = Iap2WifiCredentialHistory().forReceiver(peer)
        var time = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time },
            hasFreshCredentials = { it.bluetoothHotspot?.peer == peer && it.passphrase != null })
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x43, 1, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2)))
        val channel = Channel(identificationExchange = identification,
            wifiReply = wifiCredentials(ssid, selectedPassword) + wifiCredentials(ssid, latePassword))
        inbox.beginWifiRecovery(lost, 12_000)
        val sender = Iap2SenderSession(channel, {}, receiverAddress = peer, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, wifiHistory = history, publishEndpoint = { propose ->
                propose()?.let { update ->
                    inbox.offer(update.endpoint, onDeferredAccept = update.commitDeferred, onAccept = update.commit).also {
                        if (it && update.endpoint.passphrase == selectedPassword) time = 12_001
                    }
                } == true
            }, verifyAccessory = ::fixtureProof)
        assertEquals(selectedPassword, sender.run(10_000).passphrase)
        val selected = checkNotNull(inbox.awaitReplacementCredentials(lost, 12_000, onSelected = {
            history.restoreSelected(ssid, checkNotNull(it.passphrase))
        }))
        assertEquals(selectedPassword, selected.passphrase)
        channel.queue += Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.string(1, selectedPassword),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, "192.168.6.2")) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val refreshed = inbox.newestCredentials(selected)
        assertEquals(selectedPassword, refreshed.passphrase)
        assertEquals(listOf("192.168.6.2"), refreshed.ipAddresses)
        assertEquals(7200, refreshed.airPlayPort)

        inbox.finishRecoveryJoin()
        val late = inbox.newestCredentials(selected)
        assertEquals(latePassword, late.passphrase)
        assertTrue(late.ipAddresses.isEmpty())
        assertEquals(0, late.airPlayPort)
    }

    @Test fun detectDropsDeferredCredentialsFromTheOldBluetoothControlGeneration() = runTest {
        val peer = "00:11:22:33:44:55"
        val ssid = "fixture-ap"
        val selectedPassword = "selected-passphrase"
        val stalePassword = "stale-passphrase"
        val lost = CarWifiRequestIdentity(ssid, "fixture-pass")
        val history = Iap2WifiCredentialHistory().forReceiver(peer)
        var time = 11_999L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { time },
            hasFreshCredentials = { it.bluetoothHotspot?.peer == peer && it.passphrase != null })
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x43, 1, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2)))
        val channel = Channel(identificationExchange = identification,
            wifiReply = wifiCredentials(ssid, selectedPassword) + wifiCredentials(ssid, stalePassword))
        inbox.beginWifiRecovery(lost, 12_000)
        val sender = Iap2SenderSession(channel, {}, receiverAddress = peer, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, wifiHistory = history, publishEndpoint = { propose ->
                propose()?.let { update ->
                    inbox.offer(update.endpoint, onDeferredAccept = update.commitDeferred, onAccept = update.commit).also {
                        if (it && update.endpoint.passphrase == selectedPassword) time = 12_001
                    }
                } == true
            }, verifyAccessory = ::fixtureProof)
        assertEquals(selectedPassword, sender.run(10_000).passphrase)
        val selected = checkNotNull(inbox.awaitReplacementCredentials(lost, 12_000))

        // The reader has processed DETECT while the old business worker is still unwinding.
        channel.linkGeneration++
        inbox.finishRecoveryJoin()

        assertNull(inbox.poll())
        assertEquals(selectedPassword, inbox.newestCredentials(selected).passphrase)
        val addressOnly = Iap2Messages.StartSession(7300, null, null, null, listOf("192.168.5.3"), null)
        assertEquals(selectedPassword, history.resolve(addressOnly, null)?.credential?.passphrase)
    }

    @Test fun rejected5703DoesNotOverwriteHistoryOrHideTheNext4301Address() = runTest {
        val receiver = "00:11:22:33:44:55"
        val ssid = "fixture-ap"
        val initial = "fixture-pass"
        val fresh = "new-passphrase"
        val history = Iap2WifiCredentialHistory().forReceiver(receiver)
        var elapsed = 0L
        val inbox = CarHotspotReconnect.EndpointInbox(nowMillis = { elapsed },
            hasFreshCredentials = { it.bluetoothHotspot?.peer == receiver && it.passphrase != null })
        fun startWithNewPassword(port: Int, host: String) = Iap2Csm.encode(0x4301,
            Iap2Csm.group(1, Iap2Csm.string(0, ssid), Iap2Csm.string(1, fresh),
                Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2), Iap2Csm.string(3, host)) +
                Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, port.toLong()))
        val identification = Iap2Csm.encode(0x1d01, Iap2Csm.param(6, byteArrayOf(0x57, 3, 0x43, 1, 0x68, 0)) +
            Iap2Csm.param(7, byteArrayOf(0x57, 2)))
        val channel = Channel(identificationExchange = identification, wifiReply = wifiCredentials(ssid, initial) +
            wifiCredentials(ssid, fresh) + startWithNewPassword(7000, "192.168.5.1"))
        val sender = Iap2SenderSession(channel, {}, onEndpoint = {}, receiverAddress = receiver,
            profile = HeadUnitProfiles.WINPLAY, nanoTime = { channel.time }, wifiHistory = history,
            publishEndpoint = { propose -> propose()?.let { inbox.offer(it.endpoint, onAccept = it.commit) } == true }, verifyAccessory = ::fixtureProof)
        assertEquals(fresh, sender.run(10_000).passphrase)
        assertEquals(fresh, inbox.awaitReplacementCredentials(CarWifiRequestIdentity(ssid, initial), 12_000)?.passphrase)
        while (inbox.poll() != null) { }
        elapsed = 12_001
        channel.queue += wifiCredentials(ssid, initial) + startWithNewPassword(7200, "192.168.5.2")
        channel.endWhenEmpty = true
        sender.pumpIncomingForever()
        val endpoint = checkNotNull(inbox.poll())
        assertEquals(fresh, endpoint.passphrase)
        assertEquals(7200, endpoint.airPlayPort)
        assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
        assertNull(inbox.poll())
    }

    @Test fun lateStartSessionApOverridesPreviousConfigurationFromSameBluetoothSession() {
        val channel=Channel();val endpoints=mutableListOf<CarPlayEndpoint>()
        val session=Iap2SenderSession(channel,{},onEndpoint=endpoints::add,receiverAddress="00:11:22:33:44:55",
            profile=HeadUnitProfiles.WINPLAY,nanoTime={channel.time}, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        assertEquals("fixture-ap",endpoints.last().ssid)
        channel.queue+=Iap2Csm.encode(0x4301,Iap2Csm.group(1,Iap2Csm.string(0,"new-ap"),
            Iap2Csm.string(1,"new-password"),Iap2Csm.u8(2,1),Iap2Csm.u8(4,2)))
        channel.endWhenEmpty=true;session.pumpIncomingForever()
        assertEquals("new-ap",endpoints.last().ssid);assertEquals("new-password",endpoints.last().passphrase)
        assertEquals("new-ap", endpoints.last().bluetoothHotspot?.ssid)
    }

    @Test fun bluetoothWithdrawnNowPlayingOnReidentificationCancelsEvenWithAnAckOpeningTheWindow() {
        fun declaration(advertise: Boolean) = Iap2Csm.encode(0x1d01,
            Iap2Csm.string(1, "MGU-fixture") + Iap2Csm.param(6, byteArrayOf(0x57, 3)) +
                Iap2Csm.param(7, if (advertise) byteArrayOf(0x57, 2, 0x50, 1) else byteArrayOf(0x57, 2)))
        val subscribe = Iap2Csm.encode(0x5000)
        val state = Iap2NowPlaying(title = "track", artwork = byteArrayOf(7, 8, 9))
        for (profile in listOf(HeadUnitProfiles.WINPLAY, HeadUnitProfiles.BMW_ID85)) {
            val peer = Channel(identificationExchange = declaration(true) + subscribe).apply { fileTransferVersion = 2 }
            val link = Iap2LinkEngine(rfcommWriteFeedback = true)
            val transport = RfcommTransport(java.io.Closeable {})
            val data = mutableListOf<ByteArray>()
            fun take() {
                transport.writeOutput(link) { data += WifiIap2Framing.split(it).filter { frame -> frame.size > 9 } }
            }
            link.start(0, passive = true)
            val proposal = Iap2LinkEngine.SynchronizationPayload(1, 256, 4000, 1000, 4, 1,
                listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2), Iap2LinkEngine.SessionDescriptor(37, 1, 2)))
            link.feed(rfcommPacket(0x80, 40, 0, body = proposal.encode()), 1)
            take()
            val ack = data.single()[5].toInt() and 255
            data.clear()
            link.feed(rfcommPacket(0x40, 40, ack), 2, transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
            assertTrue(link.sendControl(Iap2Csm.encode(0x4e09), 3, awaitAck = false))
            take()
            val last = data.single()[5].toInt() and 255
            data.clear()
            val incoming = object : Iap2LinkChannel by peer {
                override fun flushGuardedControl(allowHudStart: Boolean, discardUnstartedHud: Boolean,
                    isStatusStopPending: (Int) -> Boolean) {
                    link.discardUnstartedBulkControl()
                    link.flushBulkControl(peer.time / 1_000_000L, 8, allowBulkStart = peer.queue.isEmpty(),
                        isRfcommStopPending = isStatusStopPending)
                    take()
                }
            }
            val sender = Iap2SenderSession(incoming, {}, profile = profile, nanoTime = { peer.time },
                nowPlayingProvider = { state }, verifyAccessory = ::fixtureProof,
                mediaOutput = RfcommMediaOutput(link, Any(), { true }, { state.track() }, { state.status }))
            sender.run(10_000)
            assertEquals(2, link.queuedControlPackets)
            val withdrawal = declaration(false)
            val split = if (profile == HeadUnitProfiles.BMW_ID85) withdrawal.size - 1 else withdrawal.size
            link.feed(rfcommPacket(0x40, 41, last, 10, withdrawal.copyOf(split)), 4)
            take()
            peer.queue += (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes
            var step = if (split < withdrawal.size) 0 else 1
            peer.onIdleRead = {
                when (step++) {
                    0 -> {
                        assertTrue(data.isEmpty())
                        assertEquals(2, link.queuedControlPackets)
                        peer.queue += withdrawal.copyOfRange(split, withdrawal.size)
                    }
                    1 -> {
                        assertTrue(data.isEmpty())
                        assertEquals(0, link.queuedControlPackets)
                        peer.queue += subscribe + declaration(true)
                    }
                    2 -> {
                        assertTrue(data.isEmpty())
                        peer.queue += subscribe
                    }
                    else -> peer.open = false
                }
            }
            sender.pumpIncomingForever()
            assertEquals((last + 1) and 255, data.single()[5].toInt() and 255)
        }
    }

    @Test fun bluetoothUsesTheFileSessionVersionIndependentlyOfTheControlVersion() {
        for (version in listOf(1, 2, null)) {
            val channel = Channel(subscribeEarly = true, controlVersion = 2).apply { fileTransferVersion = version }
            val state = Iap2NowPlaying(title = "track", artwork = byteArrayOf(7, 8, 9))
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.WINPLAY,
                nanoTime = { channel.time }, nowPlayingProvider = { state }, verifyAccessory = ::fixtureProof)
            sender.run(10_000)
            val item = Iap2Csm.parseParams(channel.updates.single().body).single { it.id == 0 }
            val id = Iap2Csm.parseParams(item.value).singleOrNull { it.id == 26 }?.value?.single()
            if (version == null) {
                assertNull(id)
                assertTrue(channel.files.isEmpty())
            } else {
                assertNotNull(id)
                val base = byteArrayOf(id!!, 4, 0, 0, 0, 0, 0, 0, 0, 3)
                assertArrayEquals(if (version == 1) base else base + byteArrayOf(0, 2), channel.files.single())
            }
        }
    }

    @Test fun bluetoothEarlySubscriptionPublishesRealMetadataAfterAuthAndHonoursStop() {
        val channel=Channel(subscribeEarly=true)
        var state=Iap2NowPlaying(title="track",artist="artist",album="album",status=1)
        val session=Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,
            nanoTime={channel.time},nowPlayingProvider={state}, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        assertEquals(1,channel.updates.size)
        val item=Iap2Csm.parseParams(Iap2Csm.parseParams(channel.updates.single().body).first { it.id==0 }.value)
        assertEquals("track",item.first { it.id==1 }.asStringOrNull())
        assertEquals("album",item.first { it.id==6 }.asStringOrNull())
        assertTrue(item.none { it.id==26 }) // Fake link has no file-transfer capability.
        channel.queue+=Iap2Csm.encode(0x5002)
        state=state.copy(title="next");channel.endWhenEmpty=true
        session.pumpIncomingForever()
        assertEquals(1,channel.updates.size)
    }

    @Test fun idleBluetoothLinkPublishesProgressPauseSeekAndTrackChangesPromptly() {
        val channel = Channel(subscribeEarly = true)
        var state = Iap2NowPlaying(title = "first", status = 1)
        val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, nowPlayingProvider = { state }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        val started = channel.time
        channel.onIdleRead = {
            val elapsed = (channel.time - started) / 1_000_000
            state = when {
                elapsed >= 1700 -> Iap2NowPlaying(title = "next", status = 1)
                elapsed >= 1500 -> Iap2NowPlaying(title = "first", status = 2, elapsedMs = 23_000)
                elapsed >= 1300 -> Iap2NowPlaying(title = "first", status = 2, elapsedMs = 1_000)
                elapsed >= 1000 -> Iap2NowPlaying(title = "first", status = 1, elapsedMs = 1_000)
                else -> state
            }
            if (elapsed >= 1900) channel.open = false
        }
        session.pumpIncomingForever()

        assertEquals(5, channel.updates.size)
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u32(1, 1000)), channel.updates[1].body)
        assertArrayEquals(Iap2NowPlaying(title = "first", status = 2, elapsedMs = 1000).body(null), channel.updates[2].body)
        assertArrayEquals(Iap2NowPlaying(title = "first", status = 2, elapsedMs = 23000).body(null), channel.updates[3].body)
        assertArrayEquals(state.body(null), channel.updates[4].body)
    }

    @Test fun idleBluetoothLinkAdvancesTheSamePlaybackSampleAtThePlayerRate() {
        val channel = Channel(subscribeEarly = true)
        val state = Iap2NowPlaying(title = "track", status = 1, durationMs = 3_400, elapsedMs = 1_500,
            positionAnchor = MediaPlaybackPositionAnchor(1_500, channel.time / 1_000_000, 1.5f))
        val session = Iap2SenderSession(channel, {}, onEndpoint = {}, profile = HeadUnitProfiles.WINPLAY,
            nanoTime = { channel.time }, nowPlayingProvider = { state }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        val started = channel.time
        channel.onIdleRead = {
            if (channel.time - started >= 2_200_000_000L) channel.open = false
        }
        session.pumpIncomingForever()

        assertEquals(3, channel.updates.size)
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u32(1, 3_000)), channel.updates[1].body)
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u32(1, 3_400)), channel.updates[2].body)
    }

    @Test fun authenticatedBluetoothVoiceEdgesUseTheSameCallbackAsWifiCsm() {
        val channel=Channel();val keys=mutableListOf<Int>()
        val session=Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.WINPLAY,
            nanoTime={channel.time},onMediaKey={keys+=it}, verifyAccessory = ::fixtureProof)
        session.run(10_000);keys.clear()
        val voice=byteArrayOf(5,12,9,1,0xa1.toByte(),1,0x15,0,0x25,1,0x75,1,0x95.toByte(),1,9,0xcf.toByte(),0x81.toByte(),2,0xc0.toByte())
        channel.queue+=start(voice)+report(1)+report(1)+report(0)
        channel.endWhenEmpty=true;session.pumpIncomingForever()
        assertEquals(listOf(0xcf,0x100cf),keys)
    }

    @Test fun bluetoothSameReadRegistrationWaitsForAuthAndLateRestartRemainsLive() {
        val channel=Channel();val keys=mutableListOf<Int>()
        val session=Iap2SenderSession(channel,{},onEndpoint={},
            profile=HeadUnitProfiles.WINPLAY, nanoTime={channel.time}, onMediaKey={
                assertTrue("Media must not dispatch before authentication",0xaa05 in channel.sent)
                keys+=it
            }, verifyAccessory = ::fixtureProof)
        val endpoint=session.run(10_000)
        assertEquals("fixture-ap",endpoint.ssid)
        assertEquals(listOf(0xb5),keys)
        assertFalse("StartHID is not an output-report request",0x6801 in channel.sent)
        channel.queue+=Iap2Csm.encode(0x6803,Iap2Csm.u16(0,1))+report(2)+start()+report(2)
        channel.endWhenEmpty=true
        session.pumpIncomingForever()
        assertEquals(listOf(0xb5,0xb6),keys)
    }
}
