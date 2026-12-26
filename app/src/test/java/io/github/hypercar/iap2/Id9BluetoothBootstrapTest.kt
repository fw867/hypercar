package io.github.hypercar.iap2

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.Hcp3Trial
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before

class Id9BluetoothBootstrapTest {
    private fun oobChannel() = Channel(
        extraReceiveIds = byteArrayOf(0, 0xb0.toByte(), 0, 0xb2.toByte(), 0, 0xb4.toByte()),
        extraSendIds = byteArrayOf(0, 0xb1.toByte(), 0, 0xb3.toByte()),
        extraIdentity = Iap2Csm.string(3, "serial-sentinel") +
            Iap2Csm.group(17, Iap2Csm.u16(0, 1), Iap2Csm.param(3, byteArrayOf(2, 42, 77, 11, 33, 7))),
    )

    @Test fun pairedId9OobIsPassiveDuringIdentificationAndMfiEvenWhenFragmentedOrRepeated() {
        fun runPaired(channel: Channel, log: (String) -> Unit) =
            Iap2SenderSession(channel, log, profile = HeadUnitProfiles.BMW_ID9, pairedReceiver = true,
                receiverAddress = testMac, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)

        val baseline = Channel()
        runPaired(baseline) {}
        val channel = oobChannel()
        val lines = mutableListOf<String>()
        val info = Iap2Csm.encode(0x00b1, Iap2Csm.u16(0, 1) + Iap2Csm.param(1, byteArrayOf(5, 6, 7, 8)))
        val sensitive = Iap2Csm.encode(0x00b2, ByteArray(24) { 0x5a })
        channel.onSend = { frame ->
            when (frame.messageId) {
                0x1d00 -> channel.queue += channel.queue.removeFirst() + info
                0xaa02 -> {
                    val reply = channel.queue.removeFirst()
                    val burst = ByteArray(256 * sensitive.size) { sensitive[it % sensitive.size] }
                    channel.queue += burst.copyOf(9)
                    channel.queue += burst.copyOfRange(9, burst.size) + reply + Iap2Csm.encode(0x00b3, Iap2Csm.u8(0, 0))
                }
            }
        }
        runPaired(channel, lines::add)
        assertEquals(baseline.sent.map { it.messageId }, channel.sent.map { it.messageId })
        assertEquals(baseline.time, channel.time)
        val diagnostics = lines.filter { it.startsWith("iap2 OOB transport=bt") }
        assertTrue(diagnostics.any { "capability=full" in it })
        assertTrue(diagnostics.any { "rx=0x00b1" in it && "phase=IDENTIFICATION" in it && "componentKnown=true" in it })
        assertEquals(1, diagnostics.count { "rx=0x00b2" in it && "phase=MFI_EXCHANGE" in it })
        assertTrue(diagnostics.any { "rx=0x00b3" in it && "action=observe-only" in it })
        assertTrue(lines.any { "0x1d01 bytes=" in it && "bluetoothComponents=1" in it })
        assertFalse(lines.any { "0x1d01 原始体" in it || "serial-sentinel" in it ||
            it.contains("022a4d0b2107", true) || it.contains("02:2a:4d:0b:21:07", true) ||
            it.contains("5a5a5a5a", true) || "暂存区超过" in it || "逐帧摘要达到" in it })
    }

    @Test fun oobDeclarationFollowsWireOrderAndNeverCarriesAcrossLinkReset() {
        val channel = oobChannel()
        val lines = mutableListOf<String>()
        val info = Iap2Csm.encode(0x00b1, byteArrayOf())
        channel.onSend = { frame ->
            when (frame.messageId) {
                0x1d00 -> {
                    val initial = channel.queue.removeFirst()
                    channel.queue += if (channel.linkGeneration == 0L) {
                        initial + Iap2Csm.encode(0x1d01, byteArrayOf(1)) + info
                    } else {
                        info + updatedIdentity(legacy = false)
                    }
                }
                0x4300 -> if (channel.linkGeneration == 0L) {
                    channel.queue.clear()
                    channel.linkGeneration++
                }
            }
        }
        val sender = Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.BMW_ID9,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        sender.run(15_000)
        val received = lines.filter { "iap2 OOB transport=bt" in it && "rx=0x00b1" in it }
        assertEquals(2, received.size)
        assertTrue(lines.any { "iap2 OOB transport=bt" in it && "capability=invalid" in it })
        assertTrue("capability=unknown" in received.first() && "declaredTx=unknown" in received.first())
        assertTrue("capability=unknown" in received.last())
        channel.queue += updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0, 0xb0.toByte())) +
            Iap2Csm.encode(0x00b1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 0))
        channel.closeAtNanos = channel.time + 1_000_000_000L
        sender.pumpIncomingForever()
        assertTrue(lines.any { "rx=0x00b1" in it && "capability=partial" in it })
        assertFalse(channel.sent.any { Iap2MessageIds.isOob(it.messageId) })
    }

    @Test fun pairedId9RequiresEveryLinkFragmentToHaveStartedAfterOobRequestBoundary() {
        val info = Iap2Csm.encode(0xb1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1))
        for (early in -1..2) {
            val channel = oobChannel()
            channel.oobIdentificationBoundary = 100L
            channel.onSend = { frame ->
                if (frame.messageId == 0x1d00) {
                    val identity = channel.queue.removeFirst()
                    channel.queue += identity.copyOf(1)
                    channel.queue += identity.copyOfRange(1, 8)
                    channel.queue += identity.copyOfRange(8, identity.size)
                    channel.queue += info
                    repeat(3) { channel.orders += if (it == early) 100L else 101L + it }
                    channel.orders += 104L
                }
            }
            val lines = mutableListOf<String>()
            Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.BMW_ID9, pairedReceiver = true,
                receiverAddress = testMac, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            val report = lines.single { "iap2 OOB transport=bt rx=0x00b1" in it }
            if (early == -1) assertTrue("capability=full" in report && "componentKnown=true" in report)
            else assertTrue("capability=unknown" in report && "componentKnown=unknown" in report)
            assertEquals(1, channel.sent.count { it.messageId == 0xaa05 })
            assertFalse(channel.sent.any { Iap2MessageIds.isOob(it.messageId) })
        }
    }

    @Test fun reorderedBluetoothUpdatesCannotReinstateOldOobOrConsumeNewResults() {
        val channel = oobChannel()
        val lines = mutableListOf<String>()
        val session = Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.BMW_ID9,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        session.run(10_000)
        lines.clear()
        fun receive(order: Long, bytes: ByteArray) {
            channel.queue += bytes
            channel.orders += order
        }
        val old = updatedIdentity(legacy = false)
        val info = Iap2Csm.encode(0xb1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1))
        fun result(code: Int) = Iap2Csm.encode(0xb3, Iap2Csm.u8(0, code))
        receive(2000, updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0, 0xb0.toByte())))
        receive(2100, old.copyOf(4))
        receive(1900, old.copyOfRange(4, old.size))
        receive(1800, info.copyOf(3))
        receive(2200, info.copyOfRange(3, info.size) + info + result(7))
        receive(2300, result(7) + result(0))
        channel.closeAtNanos = channel.time + 1_000_000_000L
        session.pumpIncomingForever()
        val reports = lines.filter { "iap2 OOB transport=bt" in it }
        assertFalse(reports.any { "capability=none" in it })
        assertEquals(1, reports.count { "rx=0x00b1" in it && "beforeIdentification=true" in it && "capability=unknown" in it })
        assertEquals(1, reports.count { "rx=0x00b1" in it && "capability=partial" in it })
        val outcomes = reports.filter { "rx=0x00b3" in it }
        assertEquals(listOf("7", "0"), outcomes.map { it.substringAfter("peerResult=").substringBefore(' ') })
        assertTrue(outcomes.all { "association=unverified" in it && "capability=" !in it && "declaredTx=" !in it })
        assertFalse(channel.sent.any { Iap2MessageIds.isOob(it.messageId) })
    }

    @Test fun resetInTheMiddleOfOneControlReadRetiresRemainingOobMessages() {
        val channel = oobChannel()
        val lines = mutableListOf<String>()
        val info = Iap2Csm.encode(0xb1, Iap2Csm.u16(0, 1) + Iap2Csm.u32(1, 1))
        channel.onSend = { frame ->
            if (frame.messageId == 0x1d00) {
                val initial = channel.queue.removeFirst()
                channel.queue += if (channel.linkGeneration == 0L) initial + info else info + initial
            }
        }
        Iap2SenderSession(channel, { line ->
            lines += line
            if (channel.linkGeneration == 0L && "iap2 OOB transport=bt capability=full" in line) {
                channel.linkGeneration++
            }
        }, profile = HeadUnitProfiles.BMW_ID9, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        val current = lines.single { "iap2 OOB transport=bt rx=0x00b1" in it }
        assertTrue("capability=unknown" in current)
        assertEquals(1, channel.sent.count { it.messageId == 0xaa05 })
    }

    @Test fun orphanedPairingTailWithEmbeddedHeaderCannotReachRawDiagnostics() {
        val channel = oobChannel()
        val lines = mutableListOf<String>()
        val marker = "private-pairing-fragment".encodeToByteArray()
        val falseFrame = Iap2Csm.encode(0x7a18, marker)
        val sensitive = Iap2Csm.encode(0xb2, Iap2Csm.param(0, falseFrame + falseFrame))
        val split = Iap2Csm.HEADER_BYTES + Iap2Csm.PARAM_HEADER_BYTES
        channel.onSend = { frame ->
            when (frame.messageId) {
                0x1d00 -> {
                    val identity = channel.queue.removeFirst()
                    channel.queue += if (channel.linkGeneration == 0L) identity + sensitive.copyOf(split)
                        else sensitive.copyOfRange(split, sensitive.size) + identity
                }
                0x1d02 -> if (channel.linkGeneration == 0L) channel.linkGeneration++
            }
        }
        Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.BMW_ID9,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        val hex = marker.joinToString("") { "%02x".format(it) }
        assertEquals(1, lines.count { "iap2 0x7a18 bytes=${marker.size}" in it })
        assertFalse(lines.any { "private-pairing" in it || hex in it.lowercase() || "原始体" in it })
        assertEquals(1, channel.sent.count { it.messageId == 0xaa05 })
        assertFalse(channel.sent.any { Iap2MessageIds.isOob(it.messageId) })
    }

    @Test fun pairedId9RequiresModelFrameToBeginAfterTheIdentificationRequest() {
        for (pendingBytes in listOf(0L, 3L)) {
            val channel = Channel(model = Iap2Messages.ID9_U12_MODEL)
            val link = Iap2EndpointGeneration()
            val tracked = object : Iap2LinkChannel by channel {
                override fun endpointGeneration(expected: Long) = link
                override fun sendRequestAtBoundary(bytes: ByteArray, awaitAck: Boolean, mfi: Boolean): Long {
                    check(channel.sendControl(bytes, awaitAck))
                    if (pendingBytes > 0) {
                        val reply = channel.queue.removeFirst()
                        channel.queue += reply.copyOf(3)
                        channel.queue += reply.copyOfRange(3, reply.size)
                    }
                    return pendingBytes
                }
            }
            Iap2SenderSession(tracked, {}, profile = HeadUnitProfiles.BMW_ID9, pairedReceiver = true,
                receiverAddress = testMac, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            assertEquals(pendingBytes == 0L, link.confirmsId9U12(testMac))
            assertEquals(1, channel.sent.count { it.messageId == 0xaa05 })
        }
    }

    @Test fun id9DeferredAndMalformedUpdatesCannotReviveAnOlderBoxModel() {
        for (paired in listOf(false, true)) {
            val channel = Channel(model = Iap2Messages.ID9_U12_MODEL)
            val link = Iap2EndpointGeneration()
            val tracked = object : Iap2LinkChannel by channel {
                override fun endpointGeneration(expected: Long) = link
            }
            val update = Iap2Csm.encode(0x1d01, Iap2Csm.string(1, Iap2Messages.ID9_U12_MODEL))
            val invalid = Iap2Csm.encode(0x1d01, byteArrayOf(1))
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0xaa02 -> {
                        assertTrue(link.confirmsId9U12(testMac))
                        val response = channel.queue.removeFirst()
                        channel.queue += update + invalid.copyOf(4)
                        channel.queue += invalid.copyOfRange(4, invalid.size) + response
                    }
                    0xaa05 -> assertFalse(link.confirmsId9U12(testMac))
                }
            }
            Iap2SenderSession(tracked, {}, profile = HeadUnitProfiles.BMW_ID9,
                receiverAddress = testMac, pairedReceiver = paired, nanoTime = { channel.time },
                verifyAccessory = ::fixtureProof).run(10_000)
            assertTrue(channel.sent.any { it.messageId == 0xaa05 })
            assertFalse(link.confirmsId9U12(testMac))
        }
    }

    @Test fun pairedId9RevalidatesTheLegacyCacheAndNeverReusesAChallengeAfterCancellation() {
        val peer = "00:11:22:33:44:55"
        val bytes = mfi3SignedDataFixture(legacy = true)
        val leaf = CertificateFactory.getInstance("X.509").generateCertificates(bytes.inputStream()).single() as X509Certificate
        val serial = leaf.serialNumber.toByteArray()
        val body = Iap2Csm.param(0, bytes)
        fun reconnect(cancel: Boolean = false): Channel {
            val channel = Channel(serial = serial, cancelOnChallenge = cancel,
                signature = Iap2Csm.param(0, ByteArray(64) { 1 })).apply { peerControlVersion = 2 }
            // Use the production verifier. The normal transport fixture accepts any nonempty AA03.
            val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID9,
                pairedReceiver = true, bondedBmwInbound = true, receiverAddress = peer, nanoTime = { channel.time })
            assertThrows(IOException::class.java) { session.run(10_000) }
            assertTrue(channel.sent.single { it.messageId == 0xaa00 }.body.isNotEmpty())
            assertFalse(channel.sent.any { it.messageId == 0xaa05 || it.messageId == 0x4300 })
            assertEquals(if (cancel) 0 else 1, channel.sent.count { it.messageId == 0xaa04 })
            return channel
        }
        fun challenge(channel: Channel) = Iap2Csm.parseParams(channel.sent.single { it.messageId == 0xaa02 }.body)
            .single().value.also { assertEquals(32, it.size) }

        assertTrue(MfiCertificateCache.remember(null, peer, serial, body))
        val first = challenge(reconnect(cancel = true))
        assertArrayEquals(body, MfiCertificateCache.load(null, peer, serial))
        assertFalse(first.contentEquals(challenge(reconnect())))
        assertNull(MfiCertificateCache.load(null, peer, serial))

        // Same serial and validity, damaged certificate signature. Reject before sending AA02.
        val tampered = body.copyOf()
        val lastSignatureByte = tampered.lastIndex - 4 // empty CRL and signerInfos follow the leaf
        tampered[lastSignatureByte] = (tampered[lastSignatureByte].toInt() xor 1).toByte()
        assertTrue(MfiCertificateCache.remember(null, peer, serial, tampered))
        assertTrue(challengeLengths(reconnect()).isEmpty())
        assertNull(MfiCertificateCache.load(null, peer, serial))
    }

    @Test fun pairedId85InboundV1VerifiesLegacyProofBeforeIdentification() {
        val channel = Channel(certificate = Iap2Csm.param(0, mfi3SignedDataFixture(legacy = true)),
            signature = Iap2Csm.param(0, ByteArray(64) { 1 })).apply { peerControlVersion = 1 }
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            pairedReceiver = true, bondedBmwInbound = true, nanoTime = { channel.time })
        assertThrows(IOException::class.java) { session.run(10_000) }
        assertEquals(listOf(32), challengeLengths(channel))
        assertEquals(listOf(0xaa00, 0xaa02, 0xaa04), channel.sent.map { it.messageId })
    }

    @Test fun legacyEcLeafStillRequiresTheCurrentBluetoothChallenge() {
        for (profile in listOf(HeadUnitProfiles.AUDI_HCP3, HeadUnitProfiles.BMW_ID85)) {
            val channel = Channel(certificate = Iap2Csm.param(0, mfi3SignedDataFixture(legacy = true)),
                signature = Iap2Csm.param(0, ByteArray(64) { 1 }))
            val sender = Iap2SenderSession(channel, {}, profile = profile, nanoTime = { channel.time })
            assertThrows(IOException::class.java) { sender.run(10_000) }
            val challenge = channel.sent.single { it.messageId == 0xaa02 }
            assertEquals(32, Iap2Csm.parseParams(challenge.body).single().value.size)
            assertEquals(1, channel.sent.count { it.messageId == 0xaa04 })
            assertFalse(channel.sent.any { it.messageId == 0xaa05 || it.messageId == 0x4300 })
        }
    }

    @Test fun hcp3ClassifiesAa01BeforeRejectingAndNeverActivatesOnFailedProof() {
        val envelope = mfi3SignedDataFixture()
        for (truncated in listOf(true, false)) {
            val certificate = if (truncated) envelope.copyOf(606) else envelope
            val channel = Channel(serial = ByteArray(16) { 3 }, certificate = Iap2Csm.param(0, certificate),
                model = "MMI", manufacturer = "Harman", signature = Iap2Csm.param(0, ByteArray(64)))
            val lines = mutableListOf<String>()
            val sender = Iap2SenderSession(channel, lines::add, profile = HeadUnitProfiles.AUDI_HCP3,
                nanoTime = { channel.time })
            assertThrows(IOException::class.java) { sender.run(10_000) }
            val messages = channel.sent.map { it.messageId }
            assertEquals(2, messages.count { it == 0xaa00 })
            assertEquals(if (truncated) 0 else 1, messages.count { it == 0xaa02 })
            assertEquals(1, messages.count { it == 0xaa04 })
            assertFalse(0xaa05 in messages || 0x4300 in messages)
            val boundary = if (truncated) "truncated" else "exact"
            assertTrue(lines.any { "certificateSource=aa01" in it && "certificateFormat=pkcs7_signed_data" in it &&
                "derBoundary=$boundary" in it })
        }
    }

    @Test fun compatibilityRejectsUntrustedCertificateAndSilence() {
        for (signature in listOf(null, Iap2Csm.param(0, byteArrayOf(1)))) {
            val channel = Channel(signature = signature)
            val sender = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID9, nanoTime = { channel.time })
            assertThrows(IOException::class.java) { sender.run(10_000) }
            assertTrue(channel.sent.none { it.messageId == 0xaa05 || it.messageId == 0x4300 })
        }
    }

    @Test fun sessionDoesNotReportAnAdmittedResultAsWrittenToTheSocket() {
        val channel = Channel()
        val lines = mutableListOf<String>()
        Iap2SenderSession(channel, lines::add, onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertTrue(channel.sent.any { it.messageId == 0xaa05 })
        assertFalse(lines.any { "tx=0xaa05" in it })
    }

    @Test fun mbuxDeclaredStartSessionCanArriveAfterTheInitialWait() {
        val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
        val lines = mutableListOf<String>()
        Iap2SenderSession(channel, lines::add, onEndpoint = {},
            profile = HeadUnitProfiles.builtin.single { it.id == "mercedes_mbux" },
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(30_000)
        assertTrue(lines.any { "车机声明会发" in it && "窗口内未到" in it })
        assertFalse(lines.any { "也未声明 0x4301" in it })
        assertTrue(channel.isAlive)
    }

    @Test fun id9AvailabilityAddsStableGroupZeroAndKeepsWirelessBytes() {
        val mac = "02:13:24:35:46:57"
        fun availability() = Channel().let { channel ->
            Iap2SenderSession(channel, {}, bluetoothMac = mac, onEndpoint = {},
                profile = HeadUnitProfiles.BMW_ID9, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            channel.sent.single { it.messageId == 0x4300 }
        }
        val first = availability()
        val second = availability()
        assertArrayEquals(first.body, second.body)
        val wire = Iap2Csm.encode(first.messageId, first.body)
        assertEquals(75, wire.size)
        val groups = Iap2Csm.parseParams(first.body)
        assertEquals(listOf(0, 1), groups.map { it.id })
        val local = Iap2Csm.parseParams(groups[0].value)
        assertEquals(listOf(0, 1), local.map { it.id })
        assertArrayEquals(byteArrayOf(1), local[0].value)
        assertEquals(25, local[1].value.size)
        assertEquals(0.toByte(), local[1].value.last())
        val identifier = local[1].value.dropLast(1).toByteArray().toString(Charsets.US_ASCII)
        assertTrue(Regex("[0-9A-F]{24}").matches(identifier))
        assertArrayEquals(Iap2Messages.carPlayAvailability(mac),
            Iap2Csm.group(groups[1].id, groups[1].value))
    }

    @Test fun wirelessOnlyProfilesKeepTheOriginalAvailabilityBytes() {
        val mac = "02:13:24:35:46:57"
        val dualTransport = setOf(HeadUnitProfiles.BMW_ID9.id, HeadUnitProfiles.LINCOLN_ID)
        for (profile in HeadUnitProfiles.builtin.filterNot { it.id in dualTransport }) {
            val channel = Channel()
            Iap2SenderSession(channel, {}, bluetoothMac = mac, onEndpoint = {},
                profile = profile, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            val frames = channel.sent.filter { it.messageId == 0x4300 }
            if (profile.sendCarPlayAvailability) assertTrue(profile.id, frames.isNotEmpty())
            for (frame in frames) {
                assertEquals(profile.id, 37, Iap2Csm.encode(frame.messageId, frame.body).size)
                assertArrayEquals(profile.id, Iap2Messages.carPlayAvailability(mac), frame.body)
            }
        }
    }

    @Test fun id9LegacyAndNewWifiRetriesKeepTheIdenticalTwoGroups() {
        for (legacy in listOf(false, true)) {
            val channel = Channel(legacy = legacy, replyWithWifi = false, replyWithEndpoint = false)
            val session = Iap2SenderSession(channel, {}, bluetoothMac = "02:13:24:35:46:57",
                onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID9, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            session.run(10_000)
            channel.closeAtNanos = channel.time + 12_000_000_000L
            session.pumpIncomingForever()
            val frames = channel.sent.filter { it.messageId == 0x4300 }
            assertTrue("legacy=$legacy must exercise idle retries", frames.size > 1)
            for (frame in frames) {
                assertEquals(75, Iap2Csm.encode(frame.messageId, frame.body).size)
                assertArrayEquals(frames.first().body, frame.body)
            }
        }
    }

    @Before fun resetMfiState() {
        MfiCertificateCache.clearAll(null)
        MfiLengthMemory.clearAll(null)
    }
    private class Channel(
        val serial: ByteArray? = null,
        val certificate: ByteArray = MfiCacheFixture.certificate,
        val signature: ByteArray? = Iap2Csm.param(0,byteArrayOf(1)),
        val serialOverride: ByteArray? = null,
        val legacy: Boolean = false,
        val subscribeEarly: Boolean = false,
        val replyWithWifi: Boolean = true,
        val replyWithEndpoint: Boolean = true,
        val model: String = "IDC23-fixture",
        val manufacturer: String = "BMW Group",
        val cancelOnChallenge: Boolean = false,
        val extraReceiveIds: ByteArray = byteArrayOf(),
        val extraSendIds: ByteArray = byteArrayOf(),
        val boxLegacy: Boolean = false,
        val extraIdentity: ByteArray = byteArrayOf(),
    ) : Iap2LinkChannel {
        override var peerDataFrames = 0L
        override val idlePeerDataFrames get() = peerDataFrames.takeIf { queue.isEmpty() }
        var atFallback: () -> Unit = {}
        var releaseWritesAt = 0L
        var retriesQueued = 0
        private var retry: (() -> Unit)? = null
        override fun queueGuardedControl(
            bytes: ByteArray, canStart: () -> Boolean, hudMessageId: Int, ordered: Boolean,
            commitStart: (() -> Boolean)?, onDiscarded: (() -> Unit)?, stopMessageId: Int, onWritten: (() -> Unit)?,
        ): Boolean {
            if (Iap2Csm.Parser().offer(bytes).singleOrNull()?.messageId != 0x4300) {
                return super.queueGuardedControl(bytes, canStart, hudMessageId, ordered, commitStart,
                    onDiscarded, stopMessageId, onWritten)
            }
            assertTrue(ordered)
            assertNull(retry)
            retriesQueued++
            retry = {
                atFallback()
                if (canStart()) {
                    sendControl(bytes, false)
                    onWritten?.invoke()
                } else onDiscarded?.invoke()
            }
            return true
        }
        override fun flushGuardedControl(allowHudStart: Boolean, discardUnstartedHud: Boolean, isStatusStopPending: (Int) -> Boolean) {
            if (time >= releaseWritesAt) retry?.let { retry = null; it() }
        }
        override var isCancelled = false
            private set
        var stopping = false
        override val localStopRequested get() = stopping || isCancelled
        val sent = mutableListOf<Iap2Csm.Frame>()
        val availabilityAckPolicy = mutableListOf<Boolean>()
        val queue = ArrayDeque<ByteArray>()
        val orders = ArrayDeque<Long>()
        override var controlIngressOrder = 0L
        override var oobIdentificationBoundary = 0L
        var onIdle: () -> Unit = {}
        var onSend: (Iap2Csm.Frame) -> Unit = {}
        var onRead: (Iap2Csm.Frame) -> Unit = {}
        var time = 1_000_000L
        var closeAtNanos = Long.MAX_VALUE
        override var linkGeneration = 0L
        override var peerControlVersion: Int? = null
        override val isAlive get() = !isCancelled && time < closeAtNanos
        override fun awaitReady(timeoutMillis: Long) = true
        override fun peerMaxControlPayload() = 65525
        override fun close() {}
        override fun recvControl(timeoutMillis: Long): ByteArray? {
            if (queue.isNotEmpty()) return queue.removeFirst().also { bytes ->
                controlIngressOrder = orders.removeFirstOrNull() ?: 0L
                peerDataFrames++
                Iap2Csm.Parser().offer(bytes).forEach(onRead)
            }
            time += timeoutMillis * 1_000_000
            onIdle()
            return null
        }
        override fun sendControl(bytes: ByteArray, awaitAck: Boolean): Boolean {
            for (frame in Iap2Csm.Parser().offer(bytes)) {
                sent += frame
                if (frame.messageId == 0x4300) availabilityAckPolicy += awaitAck
                when (frame.messageId) {
                    0x1d00 -> queue += Iap2Csm.encode(0x1d01,
                        Iap2Csm.string(0,"BMW-fixture") + Iap2Csm.string(1,model) + Iap2Csm.string(2,manufacturer) +
                        Iap2Csm.param(6,byteArrayOf(0xaa.toByte(),1,0xaa.toByte(),3) +
                            (if(boxLegacy) byteArrayOf(0xea.toByte(),3) else byteArrayOf(0x43,1)) +
                            (if(serial!=null) byteArrayOf(0xaa.toByte(),6) else byteArrayOf()) +
                            (if(legacy) byteArrayOf(0x57,3) else byteArrayOf()) + extraSendIds) +
                        Iap2Csm.param(7,byteArrayOf(0xaa.toByte(),0,0xaa.toByte(),2) +
                            (if(boxLegacy) byteArrayOf(0xea.toByte(),0) else byteArrayOf(0x43,0)) + extraReceiveIds +
                            (if(legacy) byteArrayOf(0x57,2) else byteArrayOf())) +
                        extraIdentity + if(boxLegacy) Iap2Csm.group(10, Iap2Csm.u8(0, 8), Iap2Csm.string(1, "com.bmw.carplay")) else byteArrayOf())
                    0xaa00 -> queue += if(serial!=null && frame.body.isNotEmpty())
                        Iap2Csm.encode(0xaa06,serialOverride ?: Iap2Csm.param(0,serial))
                        else Iap2Csm.encode(0xaa01,certificate)
                    0xaa02 -> if (cancelOnChallenge) {
                        isCancelled = true
                        throw IOException("socket closed by local stop")
                    } else if(signature!=null) queue += Iap2Csm.encode(0xaa03,signature) +
                        (if(subscribeEarly) Iap2Csm.encode(0xae00,Iap2Csm.param(6,byteArrayOf())) else byteArrayOf())
                    0x5702 -> if (replyWithWifi) queue += Iap2Csm.encode(0x5703,Iap2Csm.string(1,"fixture-ap")+Iap2Csm.string(2,"fixture-pass"))
                    0x4300 -> if (replyWithEndpoint) queue += Iap2Csm.encode(0x4301,Iap2Csm.group(1,
                        Iap2Csm.string(0,"fixture-ap") + Iap2Csm.string(1,"fixture-pass") + Iap2Csm.u8(2,1)))
                }
                onSend(frame)
            }
            return true
        }
    }
    private val testMac = "A2:B3:C4:D5:E6:F7"
    private val wireless get() = Iap2Messages.carPlayAvailability(testMac)
    private val flat get() = Iap2Csm.u8(0, 1) + Iap2Csm.string(1, "00008110A2B3C4D5E6F70000")
    private val dual get() = Iap2Csm.group(0, flat) + Iap2Messages.carPlayAvailability(testMac.lowercase())
    private fun Channel.availability() = sent.filter { it.messageId == 0x4300 }.map { it.body }
    private fun availabilitySession(channel: Channel, profile: HeadUnitProfile, active: () -> Boolean = { false }) =
        Iap2SenderSession(channel, {}, bluetoothMac = testMac, profile = profile, nanoTime = { channel.time },
            activationObserved = active, verifyAccessory = ::fixtureProof)

    @Test fun bluetoothRouteKeepsOnlyMatchingLive5703RegardlessOfManufacturer() {
        checkLiveRoute("ZLink3", "zjinnova")
        checkLiveRoute("Generic receiver", "Other vendor")
    }

    private fun checkLiveRoute(model: String, manufacturer: String) {
        val channel = Channel(legacy = true, replyWithEndpoint = false, replyWithWifi = false,
            model = model, manufacturer = manufacturer)
        val endpoints = mutableListOf<CarPlayEndpoint>()
        fun route(password: String) = Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, password),
            Iap2Csm.string(3, "fe80::1"), Iap2Csm.u8(4, 2)) +
            Iap2Csm.u32(2, 7000) + Iap2Csm.string(3, "2:0:0:0:11:22"))
        channel.onSend = {
            if (it.messageId == 0x5702) channel.queue += Iap2Csm.encode(0x5703,
                Iap2Csm.string(1, "fixture-ap") + Iap2Csm.string(2, "fixture-pass") + Iap2Csm.u8(3, 2))
            if (it.messageId == 0x4300) channel.queue += route("fixture-pass")
        }
        val sender = Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, profile = HeadUnitProfiles.GENERIC,
            receiverAddress = "02:00:00:00:11:22", nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        val start = sender.run(30_000)
        assertTrue(start.matchesLive5703)
        assertEquals("2:0:0:0:11:22", start.deviceIdentifier)
        assertEquals(7000, start.airPlayPort)
        assertEquals(listOf("fe80::1"), start.ipAddresses)
        assertTrue(endpoints.first().legacyWifiConfiguration)
        assertTrue(endpoints.last().matchesLive5703)
        assertFalse(endpoints.last().legacyWifiConfiguration)
        channel.queue += route("replacement-password")
        channel.closeAtNanos = channel.time + 2_000_000_000L
        sender.pumpIncomingForever()
        assertEquals("replacement-password", endpoints.last().passphrase)
        assertFalse(endpoints.last().matchesLive5703)
    }

    @Test fun late5703ConfirmsOnlyTheMatchingEarlierRoute() {
        for (password in listOf("fixture-pass", "replacement-password")) {
            val channel = Channel(replyWithEndpoint = false, replyWithWifi = false)
            val reports = mutableListOf<CarPlayEndpoint>()
            val sender = Iap2SenderSession(channel, {}, onEndpoint = reports::add, profile = HeadUnitProfiles.GENERIC,
                receiverAddress = "02:00:00:00:11:22", nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
            sender.run(30_000)
            channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1,
                Iap2Csm.string(0, "fixture-ap") + Iap2Csm.string(1, "fixture-pass") +
                    Iap2Csm.string(3, "fe80::1") + Iap2Csm.u8(4, 2)) +
                Iap2Csm.u32(2, 7000) + Iap2Csm.string(3, "2:0:0:0:11:22"))
            channel.queue += Iap2Csm.encode(0x5703, Iap2Csm.string(1, "fixture-ap") +
                Iap2Csm.string(2, password) + Iap2Csm.u8(3, 2))
            channel.closeAtNanos = channel.time + 3_000_000_000L
            sender.pumpIncomingForever()
            assertFalse(reports[reports.lastIndex - 1].matchesLive5703)
            val current = reports.last()
            val same = password == "fixture-pass"
            assertTrue(current.legacyWifiConfiguration)
            assertEquals(same, current.matchesLive5703)
            assertEquals(if (same) 7000 else 0, current.airPlayPort)
            assertEquals(if (same) listOf("fe80::1") else emptyList<String>(), current.ipAddresses)
            assertEquals(if (same) "2:0:0:0:11:22" else null, current.deviceIdentifier)
        }
    }

    @Test fun portAloneKeepsOriginalAvailabilityUntilAnEndpointOrCtrlArrives() {
        for (profile in listOf(HeadUnitProfiles.VOLKSWAGEN, HeadUnitProfiles.AUDI_HCP3)) {
            for (ctrl in listOf(false, true)) {
                val channel = Channel(replyWithEndpoint = false)
                var activated = false
                val sender = availabilitySession(channel, profile) { activated }
                sender.run(30_000)
                channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.u32(2, 7000))
                channel.onSend = {
                    if (it.messageId == 0x4300 && channel.availability().size == 3) {
                        if (ctrl) activated = true else channel.queue += startSession()
                    }
                }
                channel.closeAtNanos = channel.time + 22_000_000_000L
                sender.pumpIncomingForever()
                assertEquals(profile.id, 3, channel.availability().size)
                assertTrue(channel.availability().all { it.contentEquals(wireless) })
            }
        }
    }

    @Test fun portOnlyRetryIsCancelledByEndpointOrCtrlAtFirstWrite() {
        for (ctrl in listOf(false, true)) {
            val channel = Channel(replyWithEndpoint = false)
            var activated = false
            val sender = availabilitySession(channel, HeadUnitProfiles.AUDI_HCP3) { activated }
            sender.run(30_000)
            channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.u32(2, 7000))
            channel.releaseWritesAt = channel.time + 8_000_000_000L
            channel.atFallback = {
                if (ctrl) activated = true else {
                    channel.peerDataFrames++
                    channel.queue += startSession()
                }
            }
            channel.closeAtNanos = channel.time + 20_000_000_000L
            sender.pumpIncomingForever()
            assertEquals(1, channel.retriesQueued)
            assertArrayEquals(wireless, channel.availability().single())
        }
    }

    @Test fun portOnlyDoesNotRetryWhileLateWifiConfigurationIsQueuedOrFragmented() {
        val channel = Channel(replyWithEndpoint = false)
        val sender = availabilitySession(channel, HeadUnitProfiles.VOLKSWAGEN)
        sender.run(30_000)
        channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.u32(2, 7000))
        val wifi = wifiConfiguration()
        val resume = channel.time + 10_000_000_000L
        channel.onIdle = {
            channel.queue += wifi.copyOf(6)
            channel.onIdle = {
                if (channel.time >= resume) {
                    channel.onIdle = {}
                    channel.queue += wifi.copyOfRange(6, wifi.size)
                }
            }
        }
        channel.closeAtNanos = resume + 8_000_000_000L
        sender.pumpIncomingForever()
        assertEquals(0, channel.retriesQueued)
        assertArrayEquals(wireless, channel.availability().single())
    }

    @Test fun newProtocolSilenceReplacesOnlyTwoScheduledProbesAndKeepsTheFirstPacket() {
        for (profile in listOf(HeadUnitProfiles.AUDI_HCP3, HeadUnitProfiles.VOLKSWAGEN)) {
            val channel = Channel(replyWithEndpoint = false)
            val times = mutableListOf<Long>()
            channel.onSend = { if (it.messageId == 0x4300) times += channel.time }
            val sender = availabilitySession(channel, profile)
            sender.run(30_000)
            channel.closeAtNanos = channel.time + 22_000_000_000L
            sender.pumpIncomingForever()
            val frames = channel.availability()
            assertTrue(profile.id, frames.size >= 4)
            assertArrayEquals(wireless, frames[0])
            assertArrayEquals(flat, frames[1])
            assertArrayEquals(dual, frames[2])
            assertTrue(frames.drop(3).all { it.contentEquals(wireless) })
            assertTrue(times[1] - times[0] >= 8_000_000_000L)
            assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 5_000_000_000L })
            assertEquals(1, channel.sent.count { it.messageId == 0xaa05 })
            assertFalse(channel.sent.any { it.messageId == 0x5702 })
        }
    }

    @Test fun hcp3ControlsDoNotOpenEaEvenDuringKeepalive() {
        for (trial in Hcp3Trial.entries) {
            val profile = HeadUnitProfiles.AUDI_HCP3.copy(hcp3Trial = trial, openEaSessions = true).connectionPolicy()
            val channel = Channel(replyWithEndpoint = false, model = "hcp3_e3_1_2", manufacturer = "Harman",
                extraSendIds = byteArrayOf(0xea.toByte(), 3), extraReceiveIds = byteArrayOf(0xea.toByte(), 0),
                extraIdentity = Iap2Csm.group(10, Iap2Csm.u8(0, 10), Iap2Csm.string(1, "technology.cariad.car2phone")))
            val sender = availabilitySession(channel, profile)
            sender.run(30_000)
            channel.closeAtNanos = channel.time + 15_000_000_000L
            sender.pumpIncomingForever()
            assertTrue(channel.sent.none { it.messageId == 0xea00 })
            assertEquals(trial != Hcp3Trial.NO_EA, profile.preserveAudioAfterRfcomm)
            assertEquals(trial == Hcp3Trial.AUTO, channel.availability().any { it.contentEquals(dual) })
        }
    }

    @Test fun activityAndLateEndpointsCancelFormatChangesIncludingAtTheWriteBoundary() {
        for (scenario in listOf("data", "endpoint", "wifi", "ctrl", "ctrl-write", "ctrl-dual", "boundary", "after-flat")) {
            val channel = Channel(replyWithEndpoint = false)
            var activated = scenario == "ctrl"
            val sender = availabilitySession(channel, HeadUnitProfiles.AUDI_HCP3) { activated }
            sender.run(30_000)
            when (scenario) {
                "data" -> channel.peerDataFrames++
                "endpoint" -> channel.queue += startSession()
                "wifi" -> channel.queue += wifiConfiguration()
                "boundary" -> channel.atFallback = { channel.peerDataFrames++; channel.queue += startSession() }
                "ctrl-write" -> channel.atFallback = { activated = true }
                "ctrl-dual" -> channel.atFallback = { activated = channel.retriesQueued == 2 }
                "after-flat" -> channel.onSend = { if (it.body.contentEquals(flat)) channel.queue += startSession() }
            }
            channel.closeAtNanos = channel.time + 16_000_000_000L
            sender.pumpIncomingForever()
            val frames = channel.availability()
            assertFalse(scenario, frames.any { it.contentEquals(dual) })
            val afterFlat = scenario in setOf("after-flat", "ctrl-dual")
            assertEquals(scenario, afterFlat, frames.any { it.contentEquals(flat) })
            if (scenario != "data") assertEquals(scenario, if (afterFlat) 2 else 1, frames.size)
        }
    }

    @Test fun fragmentedLateStartSessionPreventsOriginalAndAlternateRetries() {
        for (split in listOf(1, 5, 6, startSession().size - 1)) {
            val channel = Channel(replyWithEndpoint = false)
            val sender = availabilitySession(channel, HeadUnitProfiles.AUDI_HCP3)
            sender.run(30_000)
            val reply = startSession()
            channel.queue += reply.copyOf(split)
            val resume = channel.time + 6_000_000_000L
            channel.onIdle = {
                if (channel.time >= resume) {
                    channel.onIdle = {}
                    channel.queue += reply.copyOfRange(split, reply.size)
                }
            }
            channel.closeAtNanos = resume + 7_000_000_000L
            sender.pumpIncomingForever()
            assertEquals("split=$split", 0, channel.retriesQueued)
            assertArrayEquals(wireless, channel.availability().single())
        }
    }

    @Test fun blockedWriteDoesNotConsumeTheSecondFormatAndFailedInviteCanResume() {
        for (failedAck in listOf(false, true)) {
            val channel = Channel(replyWithEndpoint = false)
            val sender = availabilitySession(channel, HeadUnitProfiles.AUDI_HCP3) {
                failedAck && channel.retriesQueued == 1 && channel.time <= channel.releaseWritesAt
            }
            sender.run(30_000)
            val writes = mutableListOf<Long>()
            channel.onSend = { if (it.messageId == 0x4300) writes += channel.time }
            channel.releaseWritesAt = channel.time + 12_000_000_000L
            channel.closeAtNanos = channel.time + 26_000_000_000L
            sender.pumpIncomingForever()
            val frames = channel.availability()
            assertArrayEquals(flat, frames[1])
            assertArrayEquals(dual, frames[2])
            assertTrue(writes[1] - writes[0] >= 5_000_000_000L)
            assertEquals(writes.size + if (failedAck) 1 else 0, channel.retriesQueued)
        }
    }

    @Test fun resetAfterFlatRestartsWithWirelessAndFreshSilenceBudget() {
        val channel = Channel(replyWithEndpoint = false)
        val sender = availabilitySession(channel, HeadUnitProfiles.AUDI_HCP3)
        sender.run(30_000)
        channel.onSend = {
            if (it.body.contentEquals(flat) && channel.linkGeneration == 0L) channel.linkGeneration++
        }
        channel.closeAtNanos = channel.time + 26_000_000_000L
        sender.pumpIncomingForever()
        assertEquals(2, channel.sent.count { it.messageId == 0x1d00 })
        val frames = channel.availability()
        listOf(wireless, flat, wireless, flat, dual).forEachIndexed { i, bytes -> assertArrayEquals(bytes, frames[i]) }
    }

    @Test fun legacyAndNativeDualProfilesNeverRotateFormats() {
        for (profile in listOf(HeadUnitProfiles.AUDI_MIB3, HeadUnitProfiles.BMW_ID9, HeadUnitProfiles.LINCOLN)) {
            val legacy = profile == HeadUnitProfiles.AUDI_MIB3
            val channel = Channel(legacy = legacy, replyWithEndpoint = false, replyWithWifi = false)
            val sender = availabilitySession(channel, profile)
            sender.run(30_000)
            channel.closeAtNanos = channel.time + 16_000_000_000L
            sender.pumpIncomingForever()
            val frames = channel.availability()
            assertTrue(profile.id, frames.isNotEmpty())
            assertTrue(profile.id, frames.all { it.contentEquals(Iap2Messages.carPlayAvailability(testMac, !legacy)) })
        }
    }

    @Test fun id9SendsAvailabilityImmediatelyAfterAuthWithoutUnrequestedGreetings() {
        val channel = Channel()
        Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.BMW_ID9,nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
        val ids = channel.sent.map { it.messageId }
        assertEquals(0x4300,ids[ids.indexOf(0xaa05)+1])
        assertEquals(1,ids.count { it==0x4300 })
        assertEquals(listOf(true), channel.availabilityAckPolicy)
        assertTrue(ids.none { it in 0x4e09..0x4e0e || it==0xea00 || it==0x5702 })
    }

    @Test fun id9LegacyFallbackTracksAvailabilityButOtherProfilesKeepTheirSendPolicy() {
        val id9 = Channel(legacy = true)
        assertBluetoothHotspot(id9, HeadUnitProfiles.BMW_ID9)
        assertEquals(listOf(true), id9.availabilityAckPolicy)

        val id6 = Channel(legacy = true)
        assertBluetoothHotspot(id6, HeadUnitProfiles.BMW_ID6)
        assertEquals(listOf(false), id6.availabilityAckPolicy)
    }

    @Test fun diPlayHudSubscriptionSurvivesBluetoothBringUpOnEachSelectedProfile() {
        val cue = io.github.hypercar.navigation.NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000,
            sourceName = "CarWith", usesMatchedTrip = true)
        for (profile in listOf(HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.BMW_ID9, HeadUnitProfiles.WINPLAY)) {
            val channel = Channel(model = "DiPlay", manufacturer = "DiPlay",
                extraReceiveIds = byteArrayOf(0x52, 1, 0x52, 2))
            val subscribe = Iap2Csm.encode(0x5200, Iap2Csm.u16(0, 42))
            channel.onSend = { frame ->
                if (frame.messageId == 0xaa02) channel.queue.addLast(channel.queue.removeLast() + subscribe)
            }
            val session = Iap2SenderSession(channel, {}, profile = profile, nanoTime = { channel.time },
                navigationEnabled = { true }, navigationCue = { cue }, verifyAccessory = ::fixtureProof)
            session.run(10_000)
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()

            val ids = channel.sent.map { it.messageId }
            val hud = channel.sent.filter { it.messageId in 0x5201..0x5204 }.take(2)
            assertEquals(profile.id, listOf(0x5202, 0x5201), hud.map { it.messageId })
            assertTrue(profile.id, hud.all { Iap2Csm.parseParams(it.body).first().asU16List() == listOf(42) })
            assertTrue(profile.id, ids.indexOf(0xaa05) < ids.indexOf(0x5202))
            if (profile == HeadUnitProfiles.BMW_ID9) assertEquals(0x4300, ids[ids.indexOf(0xaa05) + 1])
        }
    }

    @Test fun audi5703IdentifiesTheHotspotForFirstConnection() {
        val channel = Channel(legacy = true, model = "MIB3", manufacturer = "Audi", replyWithEndpoint = false)
        assertBluetoothHotspot(channel, HeadUnitProfiles.AUDI_MIB3)
    }

    @Test fun id9WirelessGroupIdentifiesTheHotspotWithout5703() {
        val channel = Channel(replyWithWifi = false)
        assertBluetoothHotspot(channel, HeadUnitProfiles.BMW_ID9)
        assertFalse(channel.sent.any { it.messageId == 0x5702 })
    }

    @Test fun id6AcknowledgesARepeatedDeclarationBeforeReceivingLegacyWifi() {
        assertWifiAfterReidentification(HeadUnitProfiles.BMW_ID6, fromLegacy = true, toLegacy = true)
    }

    @Test fun id9AcknowledgesARepeatedDeclarationBeforeReceivingStartSession() {
        assertWifiAfterReidentification(HeadUnitProfiles.BMW_ID9, fromLegacy = false, toLegacy = false)
    }

    @Test fun bmwId6AndId9WaitForValidInitialIdentificationBeforeAccepting() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val legacy = profile == HeadUnitProfiles.BMW_ID6
            val channel = Channel(legacy = legacy)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x1d00 -> {
                        channel.queue.addFirst(Iap2Csm.encode(0x1d01, Iap2Csm.param(7, byteArrayOf(0x43))))
                        channel.queue.addFirst(Iap2Csm.encode(0x1d01))
                    }
                    0x1d02 -> assertTrue("accepted before reading the BMW capability lists", channel.queue.isEmpty())
                }
            }
            assertBluetoothHotspot(channel, profile)
            assertEquals(1, channel.sent.count { it.messageId == 0x1d02 })
            assertEquals(legacy, channel.sent.any { it.messageId == 0x5702 })
        }
    }

    @Test fun id6SwitchesToStartSessionWithoutWaitingForTheLegacyWifiTimeout() {
        assertWifiAfterReidentification(HeadUnitProfiles.BMW_ID6, fromLegacy = true, toLegacy = false)
    }

    @Test fun id9RequestsLegacyWifiIfTheUpdatedDeclarationRequiresIt() {
        assertWifiAfterReidentification(HeadUnitProfiles.BMW_ID9, fromLegacy = false, toLegacy = true)
    }

    @Test fun bmwKeepsNewDeclarationsAcrossCertificateAndChallengeWaits() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(replyWithEndpoint = false)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0xaa00, 0xaa02 -> channel.queue.addFirst(updatedIdentity(legacy = false))
                    0x4300 -> if (channel.sent.count { it.messageId == 0x1d02 } == 3) {
                        channel.queue += startSession()
                    }
                }
            }
            val session = bmwSession(channel, profile)
            assertEquals(profile.id, "fixture-ap", session.run(10_000).ssid)
            val authAndIdentification = channel.sent.map { it.messageId }.filter { it in setOf(0xaa05, 0x1d02) }
            assertEquals(profile.id, listOf(0x1d02, 0xaa05, 0x1d02, 0x1d02), authAndIdentification)
        }
    }

    @Test fun bmwUsesTheLatestAlreadyReadDeclarationBeforeChoosingWifiProtocol() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0xaa02 -> channel.queue.addFirst(channel.queue.removeFirst() +
                        Iap2Csm.encode(0xae00, Iap2Csm.param(6, byteArrayOf())) +
                        updatedIdentity(legacy = true) +
                        Iap2Csm.encode(0x5703, Iap2Csm.string(1, "legacy-ap") + Iap2Csm.string(2, "fixture-pass")) +
                        startSession())
                }
            }
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val session = bmwSession(channel, profile, endpoints::add)
            assertEquals(profile.id, "fixture-ap", session.run(10_000).ssid)
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()
            val ids = channel.sent.map { it.messageId }
            assertTrue(profile.id, ids.indexOf(0xaa05) < ids.lastIndexOf(0x1d02))
            assertTrue(profile.id, ids.lastIndexOf(0x1d02) < ids.indexOf(0x5702))
            assertTrue(profile.id, ids.indexOf(0x5702) < ids.indexOf(0x4300))
            assertTrue(profile.id, 0xae01 in ids)
            assertEquals(profile.id, listOf("legacy-ap", "fixture-ap"), endpoints.map { it.ssid })
        }
    }

    @Test fun bmwControlV1ReconnectUsesTheActualReplyToStartIdentification() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(replyWithWifi = false, replyWithEndpoint = false).apply {
                linkGeneration = 1L
                peerControlVersion = 1
            }
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0xaa02 -> channel.queue.addFirst(updatedIdentity(legacy = true) + channel.queue.removeFirst() +
                        Iap2Csm.encode(0xae00, Iap2Csm.param(6, byteArrayOf())) + updatedIdentity(legacy = true))
                    0x4300 -> channel.queue += startSession()
                }
            }
            assertEquals(profile.id, "fixture-ap", bmwSession(channel, profile).run(10_000).ssid)
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id, listOf(0xaa05, 0x1d02, 0x1d02, 0x1d00, 0x1d02, 0x4300),
                ids.filter { it in setOf(0xaa05, 0x1d00, 0x1d02, 0x5702, 0x4300) })
        }
    }

    @Test fun bmwAppliesAnAlreadyReadUpdateAfterLeavingOptionalHidWait() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x1d00 -> {
                        channel.queue.clear()
                        channel.queue += updatedIdentity(legacy = true, optionalHid = true)
                    }
                    0x4e09 -> channel.queue += Iap2Csm.encode(0x6800, Iap2Csm.u16(0, 7)) +
                        updatedIdentity(legacy = false) + startSession()
                }
            }
            assertEquals(profile.id, "fixture-ap", bmwSession(channel, profile).run(10_000).ssid)
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id, listOf(0x1d02, 0x1d02, 0x4300),
                ids.filter { it in setOf(0x1d02, 0x5702, 0x4300) })
        }
    }

    @Test fun bmwConfirmsLateDeclarationsAndOnlyReprobesWhenCapabilitiesChange() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
            val oldIdentity = updatedIdentity(legacy = true, start = false)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x1d00 -> {
                        channel.queue.clear()
                        channel.queue += oldIdentity
                    }
                    0x5702 -> channel.queue += wifiConfiguration() + updatedIdentity(legacy = false) + updatedIdentity(legacy = false)
                    0x4300 -> if (channel.sent.count { it.messageId == 0x4300 } == 2) channel.queue += startSession()
                }
            }
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val session = bmwSession(channel, profile, endpoints::add)
            session.run(10_000)
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()
            val exchanges = channel.sent.map { it.messageId }.filter { it in setOf(0x1d02, 0x5702, 0x4300) }
            assertEquals(profile.id, listOf(0x1d02, 0x5702, 0x4300, 0x1d02, 0x1d02, 0x4300), exchanges)
            assertTrue(profile.id, endpoints.any { it.ssid == "fixture-ap" })
        }
    }

    @Test fun bmwReprobesEachDialectAtMostOnceAfterSwitchingBackAndForth() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x4300 -> if (channel.sent.count { it.messageId == 0x4300 } == 1) {
                        channel.queue += updatedIdentity(legacy = true)
                    } else {
                        channel.queue += updatedIdentity(legacy = true) + updatedIdentity(legacy = false) + startSession()
                    }
                    0x5702 -> channel.queue += updatedIdentity(legacy = false)
                }
            }
            assertEquals(profile.id, "fixture-ap", bmwSession(channel, profile).run(10_000).ssid)
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id, 5, ids.count { it == 0x1d02 })
            assertEquals(profile.id, 2, ids.count { it == 0x4300 })
            assertEquals(profile.id, 1, ids.count { it == 0x5702 })
        }
    }

    @Test fun bmwKeepaliveConfirmsRepeatedDeclarationsWithoutImmediateRequests() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(replyWithEndpoint = false)
            val session = bmwSession(channel, profile)
            session.run(10_000)
            channel.queue += updatedIdentity(legacy = false) + updatedIdentity(legacy = false)
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id, 3, ids.count { it == 0x1d02 })
            assertEquals(profile.id, 1, ids.count { it == 0x4300 })
            assertFalse(profile.id, 0x5702 in ids)
        }
    }

    @Test fun bmwRecoversTheLatestDialectAfterImmediateRetriesWithAnOldHotspot() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9)) {
            val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
            val availabilityTimes = mutableListOf<Long>()
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x5702 -> channel.queue += if (channel.sent.count { it.messageId == 0x5702 } == 1)
                        wifiConfiguration() else updatedIdentity(legacy = false)
                    0x4300 -> {
                        availabilityTimes += channel.time
                        channel.queue += when (availabilityTimes.size) {
                            1 -> updatedIdentity(legacy = false)
                            2 -> updatedIdentity(legacy = true)
                            else -> startSession()
                        }
                    }
                }
            }
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val session = bmwSession(channel, profile, endpoints::add)
            assertEquals(profile.id, "legacy-ap", session.run(10_000).ssid)
            channel.closeAtNanos = channel.time + 15_000_000_000L
            session.pumpIncomingForever()
            assertEquals(profile.id, 3, availabilityTimes.size)
            assertTrue(profile.id, availabilityTimes.last() - availabilityTimes[1] >= 5_000_000_000L)
            assertEquals(profile.id, 2, channel.sent.count { it.messageId == 0x5702 })
            assertEquals(profile.id, "fixture-ap", endpoints.last().ssid)
        }
    }

    private fun bmwSession(channel: Channel, profile: HeadUnitProfile, onEndpoint: (CarPlayEndpoint) -> Unit = {}) =
        Iap2SenderSession(channel, {}, onEndpoint = onEndpoint, profile = profile, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)

    private fun updatedIdentity(legacy: Boolean, start: Boolean = true, optionalHid: Boolean = false,
        extraReceiveIds: ByteArray = byteArrayOf(), availability: Boolean = true): ByteArray {
        val sends = byteArrayOf(0xaa.toByte(), 1, 0xaa.toByte(), 3) +
            (if (start) byteArrayOf(0x43, 1) else byteArrayOf()) +
            (if (optionalHid) byteArrayOf(0x68, 0) else byteArrayOf()) +
            (if (legacy) byteArrayOf(0x57, 3) else byteArrayOf())
        val receives = byteArrayOf(0xaa.toByte(), 0, 0xaa.toByte(), 2) +
            (if (availability) byteArrayOf(0x43, 0) else byteArrayOf()) +
            (if (legacy) byteArrayOf(0x57, 2) else byteArrayOf()) + extraReceiveIds
        return Iap2Csm.encode(0x1d01, Iap2Csm.string(0, "BMW-fixture") + Iap2Csm.string(1, "IDC23-fixture") +
            Iap2Csm.string(2, "BMW Group") + Iap2Csm.param(6, sends) + Iap2Csm.param(7, receives))
    }

    private fun wifiConfiguration() =
        Iap2Csm.encode(0x5703, Iap2Csm.string(1, "legacy-ap") + Iap2Csm.string(2, "fixture-pass"))

    private fun startSession() = Iap2Csm.encode(0x4301, Iap2Csm.group(1,
        Iap2Csm.string(0, "fixture-ap") + Iap2Csm.string(1, "fixture-pass") + Iap2Csm.u8(2, 1)))

    private fun assertWifiAfterReidentification(profile: HeadUnitProfile, fromLegacy: Boolean, toLegacy: Boolean) {
        val channel = Channel(legacy = fromLegacy, replyWithWifi = false, replyWithEndpoint = false)
        val trigger = if (fromLegacy) 0x5702 else 0x4300
        val wifi = Iap2Csm.encode(0x5703, Iap2Csm.string(1, "fixture-ap") + Iap2Csm.string(2, "fixture-pass"))
        val start = Iap2Csm.encode(0x4301, Iap2Csm.group(1,
            Iap2Csm.string(0, "fixture-ap") + Iap2Csm.string(1, "fixture-pass") + Iap2Csm.u8(2, 1)))
        val sends = byteArrayOf(0xaa.toByte(), 1, 0xaa.toByte(), 3, 0x43, 1) +
            (if (toLegacy) byteArrayOf(0x57, 3) else byteArrayOf())
        val receives = byteArrayOf(0xaa.toByte(), 0, 0xaa.toByte(), 2, 0x43, 0) +
            (if (toLegacy) byteArrayOf(0x57, 2) else byteArrayOf())
        val identity = Iap2Csm.string(0, "BMW-fixture") + Iap2Csm.string(1, channel.model) +
            Iap2Csm.string(2, channel.manufacturer) + Iap2Csm.param(6, sends) + Iap2Csm.param(7, receives)
        var acceptedUpdate = false
        channel.onSend = { frame ->
            when {
                frame.messageId == trigger && channel.sent.count { it.messageId == trigger } == 1 ->
                    channel.queue += Iap2Csm.encode(0x1d01, identity + byteArrayOf(0)) + Iap2Csm.encode(0x1d01, identity)
                frame.messageId == 0x1d02 && channel.sent.count { it.messageId == 0x1d02 } == 2 -> {
                    acceptedUpdate = true
                    if (fromLegacy == toLegacy) channel.queue += if (toLegacy) wifi else start
                }
                acceptedUpdate && frame.messageId == 0x5702 && toLegacy -> channel.queue += wifi + start
                acceptedUpdate && frame.messageId == 0x4300 -> channel.queue += start
            }
        }
        val endpoints = mutableListOf<CarPlayEndpoint>()
        Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, profile = profile,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)

        val ids = channel.sent.map { it.messageId }
        assertEquals(2, ids.count { it == 0x1d02 })
        assertEquals(1, ids.count { it == 0xaa05 })
        assertEquals(1, ids.count { it == 0x4300 })
        assertEquals(if (fromLegacy || toLegacy) 1 else 0, ids.count { it == 0x5702 })
        if (fromLegacy != toLegacy) {
            assertTrue(ids.lastIndexOf(0x1d02) < ids.indexOf(if (toLegacy) 0x5702 else 0x4300))
        }
        assertTrue(endpoints.any { it.ssid == "fixture-ap" })
        assertTrue("Re-identification should finish before the first Wi-Fi rescue", channel.time < 1_500_000_000L)
    }

    private fun assertBluetoothHotspot(channel: Channel, profile: HeadUnitProfile) {
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val peer = "00:11:22:33:44:55"
        Iap2SenderSession(channel, {}, onEndpoint = endpoints::add, receiverAddress = peer,
            profile = profile, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        val ap = endpoints.first { it.ssid == "fixture-ap" }.bluetoothHotspot
        assertEquals(peer, ap?.peer)
        assertEquals("fixture-ap", ap?.ssid)
    }

    @Test fun id85PreservesEarlyAddressWhenLaterReportOnlyHasPort() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                val route = Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
                    Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200)
                val portOnly = Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7300)
                channel.queue += Iap2Csm.encode(0x4301, route) + Iap2Csm.encode(0x4301, portOnly) + wifiConfiguration()
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("legacy-ap", endpoint.ssid)
        assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
        assertEquals(7200, endpoint.airPlayPort)
    }

    @Test fun id85LatePortReportKeepsTheCurrentAddressUntilTheHotspotChanges() {
        for (password in listOf(null, "fixture-pass", "changed-pass")) {
            val channel = Channel(legacy = true, replyWithEndpoint = false)
            channel.onSend = { frame ->
                if (frame.messageId == 0x4300) {
                    channel.queue += Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
                        Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
                }
            }
            val reports = mutableListOf<CarPlayEndpoint>()
            val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
                nanoTime = { channel.time }, onEndpoint = reports::add, verifyAccessory = ::fixtureProof)
            assertEquals(listOf("192.168.5.2"), session.run(10_000).ipAddresses)

            val hotspot = if (password == null) byteArrayOf() else
                Iap2Csm.group(1, Iap2Csm.string(0, "fixture-ap"), Iap2Csm.string(1, password))
            channel.queue += Iap2Csm.encode(0x4301, hotspot + Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7300))
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()

            val endpoint = reports.last()
            if (password == "changed-pass") {
                assertEquals(password, endpoint.passphrase)
                assertTrue(endpoint.ipAddresses.isEmpty())
                assertEquals(7300, endpoint.airPlayPort)
            } else {
                assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
                assertEquals(7200, endpoint.airPlayPort)
            }
        }
    }

    @Test fun id85PreservesReportedAddressWhenPortOnlyReplayInheritsCachedAddress() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        val previous = Iap2Messages.WifiConfiguration("fixture-ap", "previous-pass", channel = 1, securityType = 2)
        history.remember(previous.copy(passphrase = "fixture-pass"))
        history.remember(previous)
        history.commitStart(Iap2WifiCredentialHistory.Receiver.Resolution(
            Iap2Messages.StartSession(7100, null, null, null, listOf("192.168.5.1"), null), previous))
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                val route = Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
                    Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200)
                val replay = Iap2Csm.group(1, Iap2Csm.string(0, previous.ssid),
                    Iap2Csm.string(1, "fixture-pass"), Iap2Csm.u8(2, 1), Iap2Csm.u8(4, 2)) +
                    Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7300)
                channel.queue += Iap2Csm.encode(0x4301, route) + Iap2Csm.encode(0x4301, replay) +
                    Iap2Csm.encode(0x5703, Iap2Csm.string(1, previous.ssid) + Iap2Csm.string(2, "refreshed-pass"))
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            wifiHistory = history, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("refreshed-pass", endpoint.passphrase)
        assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
        assertEquals(7200, endpoint.airPlayPort)
    }

    @Test fun id85KeepsWaitingAfterReplayedStartSessionCredentials() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        history.remember(Iap2Messages.WifiConfiguration("fixture-ap", "fixture-pass", channel = 1, securityType = 2))
        history.remember(Iap2Messages.WifiConfiguration("fixture-ap", "previous-pass", channel = 1, securityType = 2))
        val reports = mutableListOf<CarPlayEndpoint>()
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                channel.queue += if (channel.sent.count { it.messageId == 0x5702 } == 1) startSession()
                else Iap2Csm.encode(0x5703, Iap2Csm.string(1, "fixture-ap") + Iap2Csm.string(2, "refreshed-pass"))
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            wifiHistory = history, nanoTime = { channel.time }, onEndpoint = reports::add, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("refreshed-pass", endpoint.passphrase)
        assertEquals(2, channel.sent.count { it.messageId == 0x5702 })
        assertEquals(listOf("refreshed-pass"), reports.mapNotNull { it.passphrase }.distinct())
    }

    @Test fun id85KeepsWaitingForCredentialsAfterAddressOnlyStartSession() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                channel.queue += if (channel.sent.count { it.messageId == 0x5702 } == 1)
                    Iap2Csm.encode(0x4301, Iap2Csm.group(1, Iap2Csm.string(3, "192.168.5.2")) +
                        Iap2Csm.u32(Iap2Messages.START_SESSION_AIRPLAY_PORT, 7200))
                else wifiConfiguration()
            }
        }
        val reports = mutableListOf<CarPlayEndpoint>()
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, onEndpoint = reports::add, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("legacy-ap", endpoint.ssid)
        assertEquals(listOf("192.168.5.2"), endpoint.ipAddresses)
        assertEquals(7200, endpoint.airPlayPort)
        assertEquals(listOf("legacy-ap"), reports.mapNotNull { it.ssid }.distinct())
    }

    @Test fun id85KeepsWaitingAfterMalformedEarlyStartSession() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                channel.queue += if (channel.sent.count { it.messageId == 0x5702 } == 1)
                    Iap2Csm.encode(0x4301, byteArrayOf(0)) else wifiConfiguration()
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("legacy-ap", endpoint.ssid)
        assertEquals(2, channel.sent.count { it.messageId == 0x5702 })
    }

    @Test fun id6PublishesLegacyCredentialsBeforeSendingAvailabilityWhenStartSessionIsInvalid() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        val reports = mutableListOf<CarPlayEndpoint>()
        channel.onSend = { frame ->
            when (frame.messageId) {
                0x5702 -> channel.queue += Iap2Csm.encode(0x4301, byteArrayOf(0)) +
                    Iap2Csm.encode(0x4301) + wifiConfiguration()
                0x4300 -> assertEquals(listOf("legacy-ap"), reports.mapNotNull { it.ssid })
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID6,
            onEndpoint = reports::add, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("legacy-ap", endpoint.ssid)
        assertEquals(1, channel.sent.count { it.messageId == 0x5702 })
    }

    @Test fun id9WaitsForAUsableStartSessionAfterMalformedAndEmptyReplies() {
        val channel = Channel(replyWithEndpoint = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x4300) {
                channel.queue += Iap2Csm.encode(0x4301, byteArrayOf(0)) + Iap2Csm.encode(0x4301) + startSession()
            }
        }
        assertBluetoothHotspot(channel, HeadUnitProfiles.BMW_ID9)
    }

    @Test fun id85KeepsWaitingAfterRetiredCredential() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        val history = Iap2WifiCredentialHistory().forReceiver("00:11:22:33:44:55")
        history.retireRecoveryCredential("old-ap", "fixture-pass")
        val published = mutableListOf<CarPlayEndpoint>()
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) {
                channel.queue += if (channel.sent.count { it.messageId == 0x5702 } == 1)
                    Iap2Csm.encode(0x5703, Iap2Csm.string(1, "old-ap") + Iap2Csm.string(2, "fixture-pass"))
                else wifiConfiguration()
            }
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            wifiHistory = history, nanoTime = { channel.time }, onEndpoint = published::add, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("legacy-ap", endpoint.ssid)
        assertEquals(listOf("legacy-ap"), published.map { it.ssid })
    }

    @Test fun id85DoesNotDuplicateAvailabilityOnSameLinkDialectChange() {
        val channel = Channel(legacy = true, replyWithWifi = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) channel.queue += updatedIdentity(legacy = false)
        }
        val endpoint = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        assertEquals("fixture-ap", endpoint.ssid)
        val ids = channel.sent.map { it.messageId }
        assertEquals(listOf(0x1d02, 0x5702, 0x1d02, 0x4300), ids.filter { it in setOf(0x1d02, 0x5702, 0x4300) })
    }

    @Test fun boxLegacySwitchesImmediatelyAndRejectsTheOldReplyAfterNewIdentification() {
        for (staleReply in listOf(false, true)) {
            val channel = Channel(legacy = true, boxLegacy = true, replyWithWifi = false)
            var legacyRequestAt = 0L
            var availabilityAt = 0L
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x5702 -> {
                        legacyRequestAt = channel.time
                        val update = updatedIdentity(legacy = false, availability = false)
                        channel.queue += if (staleReply) update + wifiConfiguration() else update
                    }
                    0x4300 -> availabilityAt = channel.time
                }
            }
            val endpoints = mutableListOf<CarPlayEndpoint>()
            assertEquals("fixture-ap", bmwSession(channel, HeadUnitProfiles.BMW_ID85, endpoints::add).run(10_000).ssid)
            assertTrue(legacyRequestAt > 0)
            assertEquals(legacyRequestAt, availabilityAt)
            assertEquals(listOf("fixture-ap"), endpoints.map { it.ssid })
            assertEquals(listOf(0x1d02, 0x5702, 0x1d02, 0x4300),
                channel.sent.map { it.messageId }.filter { it in setOf(0x1d02, 0x5702, 0x4300) })
        }
    }

    @Test fun boxLegacyProbesTheNewProtocolEvenAfterPublishingUsableWifi() {
        val channel = Channel(legacy = true, boxLegacy = true, replyWithWifi = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) channel.queue += wifiConfiguration()
        }
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val session = bmwSession(channel, HeadUnitProfiles.BMW_ID85, endpoints::add)
        assertEquals("legacy-ap", session.run(10_000).ssid)
        assertTrue(channel.sent.none { it.messageId == 0x4300 })

        val update = updatedIdentity(legacy = false)
        val stale = Iap2Csm.encode(0x5703, Iap2Csm.string(1, "stale-ap") + Iap2Csm.string(2, "fixture-pass"))
        channel.queue += update + update + stale
        channel.closeAtNanos = channel.time + 500_000_000L
        session.pumpIncomingForever()
        assertEquals(1, channel.sent.count { it.messageId == 0x4300 })
        assertEquals(listOf("legacy-ap", "fixture-ap"), endpoints.map { it.ssid })
    }

    @Test fun boxLegacyDoesNotReopenOldEaOnANewProtocolRetry() {
        val channel = Channel(legacy = true, boxLegacy = true, replyWithWifi = false, replyWithEndpoint = false)
        val endpoints = mutableListOf<CarPlayEndpoint>()
        val availabilityTimes = mutableListOf<Long>()
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) channel.queue += wifiConfiguration()
            if (frame.messageId == 0x4300) {
                availabilityTimes += channel.time
                if (availabilityTimes.size == 2) channel.queue += startSession()
            }
        }
        val session = bmwSession(channel, HeadUnitProfiles.BMW_ID85, endpoints::add)
        assertEquals("legacy-ap", session.run(10_000).ssid)
        val update = updatedIdentity(legacy = false)
        channel.queue += update + update
        channel.closeAtNanos = channel.time + 7_500_000_000L
        session.pumpIncomingForever()
        assertEquals(2, availabilityTimes.size)
        assertTrue(availabilityTimes[1] - availabilityTimes[0] >= 5_000_000_000L)
        assertTrue(channel.sent.none { it.messageId == 0xea00 })
        assertEquals(listOf("legacy-ap", "fixture-ap"), endpoints.map { it.ssid })
    }

    @Test fun bmwRestoresLegacyWifiEvenWithAnExistingEndpointAndDiscardsTheRetiredStartReport() {
        checkBmwRestoresLegacyWifi(ByteArray(0))
    }

    @Test fun bmwKeepsWifiRecoveryAcrossAnIntermediateIdentityWithoutWifi() {
        checkBmwRestoresLegacyWifi(
            updatedIdentity(legacy = false, start = false, availability = false) + startSession(),
        )
    }

    private fun checkBmwRestoresLegacyWifi(intermediateIdentity: ByteArray) {
        for (declaresStart in listOf(false, true)) {
            val channel = Channel(legacy = true, boxLegacy = true, replyWithWifi = false, replyWithEndpoint = false)
            var legacyRequests = 0
            val fresh = Iap2Csm.encode(0x5703, Iap2Csm.string(1, "restored-ap") + Iap2Csm.string(2, "fixture-pass"))
            val freshStart = Iap2Csm.encode(0x4301, Iap2Csm.u32(2, 7000))
            channel.onSend = { frame ->
                if (frame.messageId == 0x5702) {
                    legacyRequests++
                    channel.queue += if (legacyRequests == 1) wifiConfiguration() else fresh + freshStart
                }
            }
            val endpoints = mutableListOf<CarPlayEndpoint>()
            val session = bmwSession(channel, HeadUnitProfiles.BMW_ID85, endpoints::add)
            assertEquals("legacy-ap", session.run(10_000).ssid)
            channel.queue += updatedIdentity(legacy = false) +
                intermediateIdentity +
                updatedIdentity(legacy = true, start = declaresStart, availability = false) + startSession()
            channel.closeAtNanos = channel.time + 2_500_000_000L
            session.pumpIncomingForever()
            assertEquals(1, channel.sent.count { it.messageId == 0x4300 })
            assertEquals(2, legacyRequests)
            assertEquals(listOf("legacy-ap", "restored-ap", "restored-ap"), endpoints.map { it.ssid })
            assertEquals(7000, endpoints.last().airPlayPort)
        }
    }

    @Test fun explicitBmwLegacyTimeoutContinuesLegacyProbesWhenStartReportsAreDeclared() {
        val channel = Channel(legacy = true, boxLegacy = true, extraSendIds = byteArrayOf(0x43, 1),
            replyWithWifi = false, replyWithEndpoint = false)
        val session = bmwSession(channel, HeadUnitProfiles.BMW_ID85)
        assertNull(session.run(10_000).ssid)
        val initialRequests = channel.sent.count { it.messageId == 0x5702 }
        assertTrue(initialRequests > 0)
        channel.closeAtNanos = channel.time + 6_500_000_000L
        session.pumpIncomingForever()
        assertTrue(channel.sent.count { it.messageId == 0x5702 } > initialRequests)
        assertTrue(channel.sent.none { it.messageId in setOf(0xea00, 0x4300) })
    }

    @Test fun id85StillReprobesAvailabilityAfterTheSessionWaitExpires() {
        val channel = Channel(legacy = true, replyWithWifi = false, replyWithEndpoint = false)
        channel.onSend = { frame ->
            if (frame.messageId == 0x5702) channel.queue += updatedIdentity(legacy = false)
        }
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        assertNull(session.run(10_000).ssid)
        assertEquals(1, channel.sent.count { it.messageId == 0x4300 })
        channel.closeAtNanos = channel.time + 2_500_000_000L
        session.pumpIncomingForever()
        assertEquals(2, channel.sent.count { it.messageId == 0x4300 })
    }

    @Test fun modernBluetoothGreetingsRespectThisReceiversListWithoutDroppingAvailability() {
        // GM/Cinemo lists the four device updates but neither wireless status nor a transport identifier.
        val gm = byteArrayOf(0x68, 1, 0x4c, 1, 0x4c, 4, 0x50, 1, 0x4e, 9, 0x4e, 10, 0x4e, 11, 0x4e, 12)
        for ((declared, expected) in listOf(
            gm to listOf(0xaa05, 0x4e0c, 0x4e0a, 0x4e0b, 0x4e09, 0x4300),
            byteArrayOf(0x4e, 13, 0x4e, 9, 0x4e, 14) to listOf(0xaa05, 0x4e0d, 0x4e09, 0x4300, 0x4e0e),
            byteArrayOf() to listOf(0xaa05, 0x4300),
        )) {
            val channel = Channel(extraReceiveIds = declared, model = "fixture", manufacturer = "Cinemo")
            assertEquals("fixture-ap", bmwSession(channel, HeadUnitProfiles.GENERIC).run(10_000).ssid)
            assertEquals(expected, channel.sent.map { it.messageId }.dropWhile { it != 0xaa05 })
        }
    }

    @Test fun modernBluetoothUsesTheLatestValidDeclarationDuringAuthenticationAndEndpointWait() {
        val channel = Channel(extraReceiveIds = byteArrayOf(0x4e, 9))
        channel.onSend = { frame ->
            if (frame.messageId == 0xaa02) {
                val update = updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0x4e, 12, 0x4e, 14))
                val malformed = updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0x4e, 9, 0))
                channel.queue.addFirst(update + malformed)
            }
            if (frame.messageId == 0x4300) channel.queue.addFirst(updatedIdentity(legacy = false))
        }
        bmwSession(channel, HeadUnitProfiles.GENERIC).run(10_000)
        assertEquals(listOf(0x4e0c, 0x4300), channel.sent.map { it.messageId }.filter { it in 0x4e09..0x4e0e || it == 0x4300 })
    }

    @Test fun incompleteOrMalformedModernIdentityKeepsBluetoothCompatibilityGreetings() {
        val modern = Iap2Csm.u16(6, 0x4301)
        val receives = Iap2Csm.u16(7, 0x4300)
        for (body in listOf(modern, modern + Iap2Csm.u16(7, 0x4e09), modern + Iap2Csm.param(7, byteArrayOf()),
            modern + receives + receives, modern + receives + byteArrayOf(0), modern + Iap2Csm.param(7, byteArrayOf(0x43, 0, 1)))) {
            val channel = Channel()
            channel.onSend = { frame ->
                if (frame.messageId == 0x1d00) {
                    channel.queue.clear()
                    channel.queue += Iap2Csm.encode(0x1d01, body)
                }
            }
            bmwSession(channel, HeadUnitProfiles.GENERIC).run(10_000)
            assertEquals(listOf(0xaa05, 0x4e0d, 0x4e0c, 0x4e0a, 0x4e0b, 0x4e09, 0x4300, 0x4e0e),
                channel.sent.map { it.messageId }.dropWhile { it != 0xaa05 })
        }
    }

    @Test fun id85NewWifiAlsoUsesTheBoxGreetingsBeforeAvailability() {
        val channel = Channel()
        Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.BMW_ID85,nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
        val ids = channel.sent.map { it.messageId }
        assertEquals(listOf(0x4e0c,0x4e0d,0x4e0a,0x4e09,0x4e0b),
            ids.drop(ids.indexOf(0xaa05)+1).take(5))
        assertTrue(ids.indexOf(0x4300)>ids.indexOf(0x4e09))
        assertEquals(1,ids.count { it==0x4e0d })
        assertFalse(0x5702 in ids)
    }

    @Test fun id85ReportsBothTransportIdentifiersOnlyWhenDeclared() {
        val mac = "02:13:24:35:46:57"
        for (declared in listOf(false, true)) {
            val channel = Channel(extraReceiveIds = if (declared) byteArrayOf(0x4e, 0x0e) else byteArrayOf())
            Iap2SenderSession(channel, {}, bluetoothMac = mac, profile = HeadUnitProfiles.BMW_ID85,
                nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            val reports = channel.sent.filter { it.messageId == 0x4e0e }
            if (declared) {
                assertArrayEquals(Iap2Csm.string(0, mac) + Iap2Csm.string(1, "84B958C48A71A5C6DDB03B11"),
                    reports.single().body)
                val ids = channel.sent.map { it.messageId }
                assertTrue(ids.indexOf(0x4e0e) in (ids.indexOf(0xaa05) + 1) until ids.indexOf(0x4300))
            } else assertTrue(reports.isEmpty())
        }
    }

    @Test fun lincolnPublishesLegacyWifiThenSendsBothTransportGroupsBeforeReadingTheEndpoint() {
        val mac = "02:13:24:35:46:57"
        val wired = "84B958C48A71A5C6DDB03B11"
        val profile = HeadUnitProfiles.builtin.single { it.id == "lincoln_generic" }
        for (declared in listOf(true, false)) {
            val channel = Channel(legacy = true, model = "Lincoln", manufacturer = "Yanfeng Visteon (Chongqing)",
                extraReceiveIds = if (declared) byteArrayOf(0x4e, 0x0e) else byteArrayOf())
            val sequence = mutableListOf<Int>()
            val receives = mutableListOf<List<Int>>()
            channel.onSend = { sequence += it.messageId }
            channel.onRead = {
                if (it.messageId == 0x4301) receives += channel.sent.map { frame -> frame.messageId }
            }
            Iap2SenderSession(channel, {}, bluetoothMac = mac, profile = profile,
                onEndpoint = { if (sequence.lastOrNull() != 0x4301) sequence += if (0x4300 in sequence) 0x4301 else 0x5703 },
                nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            assertEquals(listOf(0xaa05, 0x4e0c, 0x5702), sequence.drop(sequence.indexOf(0xaa05)).take(3))
            val challenge = channel.sent.single { it.messageId == 0xaa02 }
            assertEquals(32, Iap2Csm.parseParams(challenge.body).single().value.size)
            val availability = channel.sent.single { it.messageId == 0x4300 }
            assertArrayEquals(
                Iap2Csm.group(0, Iap2Csm.u8(0, 1) + Iap2Csm.string(1, wired)) +
                    Iap2Csm.group(1, Iap2Csm.u8(0, 1) + Iap2Csm.string(1, mac)),
                availability.body,
            )
            val reports = channel.sent.filter { it.messageId == 0x4e0e }
            assertEquals(1, receives.size)
            if (declared) {
                assertArrayEquals(Iap2Csm.string(0, mac) + Iap2Csm.string(1, wired), reports.single().body)
                assertEquals(listOf(0x4300, 0x4e0e, 0x4301), sequence.drop(sequence.indexOf(0x4300)).take(3))
                assertEquals(listOf(0x4300, 0x4e0e), receives.single().takeLast(2))
            } else {
                assertTrue(reports.isEmpty())
                assertEquals(0x4300, receives.single().last())
            }
            assertTrue(sequence.indexOf(0x5702) < sequence.indexOf(0x5703))
            assertTrue(sequence.indexOf(0x5703) in 0 until sequence.indexOf(0x4300))
            assertTrue(sequence.none { it == 0xea00 })
        }
    }

    @Test fun lincolnRequestsWifiBeforeWaitingForAdvertisedOptionalHid() {
        val channel = Channel(legacy = true, model = "Lincoln", manufacturer = "Yanfeng Visteon (Chongqing)",
            extraSendIds = byteArrayOf(0x68, 0))
        val bootstrap = mutableListOf<Pair<Int, Long>>()
        channel.onSend = {
            if (it.messageId in setOf(0xaa05, 0x4e0c, 0x5702)) bootstrap += it.messageId to channel.time
        }
        Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.LINCOLN, onEndpoint = {},
            nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)

        assertEquals(listOf(0xaa05, 0x4e0c, 0x5702), bootstrap.map { it.first })
        assertEquals(bootstrap.first().second, bootstrap.last().second)
    }

    @Test fun id85ReportsOnceWhenReidentificationAddsTransportIdentifier() {
        val channel = Channel()
        val session = Iap2SenderSession(channel, {}, profile = HeadUnitProfiles.BMW_ID85,
            bluetoothMac = "02:13:24:35:46:57", nanoTime = { channel.time }, verifyAccessory = ::fixtureProof)
        try {
            session.run(10_000)
            val requested = updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0x4e, 0x0e))
            channel.queue += requested
            channel.queue += requested
            channel.closeAtNanos = channel.time + 1_000_000_000L
            session.pumpIncomingForever()
            assertEquals(1, channel.sent.count { it.messageId == 0x4e0e })
        } finally {
            session.deviceUuidLink?.close()
        }
    }

    @Test fun id85SilentChallengeReportsFailureBeforeAnyCarplayStatus() {
        val channel = Channel(signature = null, model = "MGU-55-BMW")
        assertThrows(IOException::class.java) { run(channel, id9 = false) }
        assertEquals(0xaa04, channel.sent.last().messageId)
        assertFalse(channel.sent.any { it.messageId in setOf(0xaa05, 0x4e0d, 0x5702, 0x4300) })
    }
    // #344, without vehicle identifiers. Protocol numbers are local to the declaration.
    private fun eaIdentification(
        wirelessUpdate: Boolean = false,
        model: String = "Entry Evo",
        protocol: String = "com.bmw.carplay",
        legacyWifi: Boolean = false,
    ): ByteArray {
        fun ids(vararg values: Int) = values.flatMap { listOf((it ushr 8).toByte(), it.toByte()) }.toByteArray()
        val sends = ids(0x4c00, 0x4c02, 0x4c03, 0x4c05, 0x4c07, 0x4c08, 0x4c09,
            0x5000, 0x5002, 0x5003, 0x6800, 0x6802, 0x6803, 0xea02) + if (legacyWifi) ids(0x5703) else ids()
        val receives = ids(0x4c01, 0x4c04, 0x4e09, 0x4e0a, 0x4e0c, 0x5001, 0x6801, 0xea00, 0xea01) +
            (if (wirelessUpdate) ids(0x4e0d) else ids()) + if (legacyWifi) ids(0x5702) else ids()
        return Iap2Csm.encode(0x1d01, Iap2Csm.string(1, model) +
            Iap2Csm.string(2, if (model == "Entry Evo") "ALPINE Electronics,Inc." else "fixture") +
            Iap2Csm.param(6, sends) + Iap2Csm.param(7, receives) +
            Iap2Csm.group(10, Iap2Csm.u8(0, 17), Iap2Csm.string(1, protocol), Iap2Csm.u8(2, 1)))
    }

    @Test fun eaOnlyDoesNotImplyWirelessSupportEvenDuringWifiRescue() {
        val keys = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        for (paired in listOf(false, true)) {
            val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
            channel.peerControlVersion = 1
            channel.onSend = { frame ->
                when (frame.messageId) {
                    0x1d00 -> {
                        channel.queue.clear()
                        channel.queue += eaIdentification()
                    }
                    // Bonded v1 inbound verifies a signed challenge before requesting identification.
                    0xaa02 -> if (paired) {
                        val signature = java.security.Signature.getInstance("NONEwithECDSAinP1363Format").run {
                            initSign(keys.private)
                            update(Iap2Csm.parseParams(frame.body).single().value)
                            sign()
                        }
                        channel.queue.removeLast()
                        channel.queue += Iap2Csm.encode(0xaa03, Iap2Csm.param(0, signature))
                    }
                }
            }
            val logs = mutableListOf<String>()
            val sender = Iap2SenderSession(channel, { logs += it }, profile = HeadUnitProfiles.BMW_ID6, onEndpoint = {},
                pairedReceiver = paired, bondedBmwInbound = paired, nanoTime = { channel.time },
                verifyHardwareCertificate = { keys.public }, verifyAccessory = ::fixtureProof)
            sender.run(15_000)
            val ids = channel.sent.map { it.messageId }
            assertEquals(paired, ids.indexOf(0xaa05) < ids.indexOf(0x1d00))
            assertTrue(0xaa05 in ids && ids.count { it == 0x4e0c } == 2)
            assertTrue(ids.none { it == 0xea00 || it == 0x4e0d })
            assertTrue(0x5702 in ids && 0x4300 in ids)
            assertTrue(logs.any { "未确认无线 CarPlay 窗口" in it })
            channel.queue += eaIdentification(true) + eaIdentification(true)
            channel.closeAtNanos = channel.time + 1_000_000_000L
            sender.pumpIncomingForever()
            assertEquals(listOf(0x1d02, 0x4e0d, 0x1d02), channel.sent.drop(ids.size).map { it.messageId })
        }
    }

    @Test fun eaGrantWithWifiDuringAuthenticationOrRescueIsSentOnceBeforeKeepalive() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.GENERIC)) {
            for (stage in listOf(0xaa02, 0x5702, 0x4e0c)) {
                val label = "${profile.id} phase=${stage.toString(16)}"
                val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
                val grant = eaIdentification(wirelessUpdate = true, legacyWifi = true)
                val malformed = Iap2Csm.encode(0x1d01, Iap2Csm.param(7, byteArrayOf(0x4e, 0x0d, 0)))
                channel.onSend = { frame ->
                    if (frame.messageId == 0x1d00) {
                        channel.queue.clear()
                        channel.queue += eaIdentification()
                    }
                    // The second UUID is the first message of Wi-Fi rescue.
                    if (frame.messageId == stage && channel.sent.count { it.messageId == stage } ==
                        (if (stage == 0x4e0c) 2 else 1)) {
                        channel.queue.addFirst(malformed + grant + grant)
                    }
                }
                val sender = bmwSession(channel, profile)
                sender.run(15_000)
                val ids = channel.sent.map { it.messageId }
                assertEquals(label, 2, ids.count { it == 0x5702 })
                assertEquals(label, 1, ids.count { it == 0x4e0d })
                val update = ids.indexOf(0x4e0d)
                assertTrue(label, update > ids.indexOf(0xaa05) && update < ids.lastIndexOf(0x5702))
                if (stage == 0xaa02) assertEquals(label, ids.indexOf(0x4e0c) + 1, update)
                if (stage == 0x4e0c) assertTrue(label, update > ids.lastIndexOf(0x4e0c))
                channel.closeAtNanos = channel.time + 1_000_000_000L
                sender.pumpIncomingForever()
                assertEquals(label, 1, channel.sent.count { it.messageId == 0x4e0d })
            }
        }
    }

    @Test fun eaGrantDuringAuthenticationStillFollowsUuidWhenTheGrantAlsoAddsModernWifi() {
        val channel = Channel()
        channel.onSend = {
            when (it.messageId) {
                0x1d00 -> {
                    channel.queue.clear()
                    channel.queue += eaIdentification()
                }
                0xaa02 -> channel.queue.addFirst(updatedIdentity(legacy = false, extraReceiveIds = byteArrayOf(0x4e, 13)))
            }
        }
        bmwSession(channel, HeadUnitProfiles.GENERIC).run(15_000)
        val sent = channel.sent.map { it.messageId }
        assertEquals(listOf(0xaa05, 0x4e0c, 0x4e0d), sent.dropWhile { it != 0xaa05 }.take(3))
        assertEquals(1, sent.count { it == 0x4e0d })
    }

    @Test fun eaGrantDoesNotCarryAcrossLinkResetAndNewLinkCanReportAgain() {
        val channel = Channel(replyWithWifi = false, replyWithEndpoint = false)
        val grant = eaIdentification(true)
        channel.onSend = { frame ->
            when (frame.messageId) {
                0x1d00 -> {
                    channel.queue.clear()
                    channel.queue += eaIdentification()
                }
                0x5702 -> if (channel.linkGeneration == 0L) channel.queue += grant + grant
                0x4e0d -> if (channel.linkGeneration == 0L) channel.linkGeneration++
            }
        }
        val sender = bmwSession(channel, HeadUnitProfiles.BMW_ID6)
        sender.run(30_000)
        val ids = channel.sent.map { it.messageId }
        assertEquals(2, ids.count { it == 0x1d00 })
        assertEquals(1, ids.count { it == 0x4e0d })
        assertTrue(ids.indexOf(0x4e0d) < ids.lastIndexOf(0x1d00))
        channel.queue += grant + grant
        channel.closeAtNanos = channel.time + 1_000_000_000L
        sender.pumpIncomingForever()
        assertEquals(2, channel.sent.count { it.messageId == 0x4e0d })
    }

    @Test fun eaOnlyUsesCurrentDeclarationOnceRegardlessOfModelOrProtocolName() {
        for (late in listOf(false, true)) {
            val channel = Channel(replyWithWifi = false)
            val supported = eaIdentification(true, "Other", "example.accessory")
            channel.onSend = {
                when (it.messageId) {
                    0x1d00 -> {
                        channel.queue.clear()
                        channel.queue += if (late) eaIdentification(false, "Other", "example.accessory") else supported
                    }
                    0x5702 -> channel.queue += supported + supported
                }
            }
            bmwSession(channel, if (late) HeadUnitProfiles.BMW_ID6 else HeadUnitProfiles.GENERIC).run(15_000)
            val ids = channel.sent.map { it.messageId }
            val update = ids.indexOf(0x4e0d)
            assertArrayEquals(Iap2Csm.u8(0, 1), channel.sent.single { it.messageId == 0x4e0d }.body)
            if (late) {
                assertTrue(update > ids.indexOf(0x5702))
                assertEquals(0x1d02, ids[update - 1])
            } else {
                assertEquals(listOf(0xaa05, 0x4e0c, 0x4e0d), ids.subList(update - 2, update + 1))
                assertTrue(update < ids.indexOf(0x5702))
            }
        }
    }

    @Test fun nbtEvoWithLegacyWifiStillSendsWirelessUpdateAfterWifiRequest() {
        val channel = Channel()
        channel.onSend = {
            if (it.messageId == 0x1d00) {
                channel.queue.clear()
                channel.queue += eaIdentification(model = "NBT Evo", legacyWifi = true)
            }
        }
        assertBluetoothHotspot(channel, HeadUnitProfiles.BMW_ID6)
        val ids = channel.sent.map { it.messageId }
        assertEquals(0x4e0d, ids[ids.indexOf(0x5702) + 1])
        assertEquals(1, ids.count { it == 0x4e0d })
        assertFalse(0xea00 in ids)
    }

    @Test fun mguAndMotorcycleLegacyWifiUseTheSameBoxGreetings() {
        for (profile in listOf(HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.MOTORCYCLE)) {
            val channel = Channel(legacy = true)
            Iap2SenderSession(channel, {}, deviceName = "fixture-phone", onEndpoint = {},
                profile = profile, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id, listOf(0x4e0c, 0x4e0d, 0x4e0a, 0x4e09, 0x4e0b),
                ids.drop(ids.indexOf(0xaa05) + 1).take(5))
            assertTrue(ids.indexOf(0x5702) > ids.indexOf(0x4e0b))
            assertEquals(1, ids.count { it == 0x4e0d })
            assertArrayEquals(Iap2Csm.u8(0, 1), channel.sent.single { it.messageId == 0x4e0d }.body)
            assertArrayEquals(Iap2Csm.string(0, "fixture-phone"), channel.sent.single { it.messageId == 0x4e09 }.body)
        }
    }
    @Test fun otherProtocolsKeepWirelessUpdateAfterLegacyGreetings() {
        val dedicatedProfiles = setOf(HeadUnitProfiles.BMW_ID85.id, HeadUnitProfiles.MOTORCYCLE.id, HeadUnitProfiles.LINCOLN_ID)
        for (profile in HeadUnitProfiles.builtin.filter { it.id !in dedicatedProfiles }) {
            val channel = Channel(legacy = true)
            Iap2SenderSession(channel,{},onEndpoint={},profile=profile,nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
            val ids = channel.sent.map { it.messageId }
            assertEquals(profile.id,listOf(0x4e0c,0x4e0a,0x4e0b,0x4e09),
                ids.drop(ids.indexOf(0xaa05)+1).take(4))
            assertEquals(profile.id,0x4e0d,ids[ids.indexOf(0x5702)+1])
        }
    }
    @Test fun id85CanRepeatTheCompleteGreetingSequenceForTheExistingWifiRescue() {
        val channel = Channel(legacy = true, replyWithWifi = false)
        Iap2SenderSession(channel,{},onEndpoint={},profile=HeadUnitProfiles.BMW_ID85,nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
        val greetings = channel.sent.map { it.messageId }.filter { it in 0x4e09..0x4e0d }
        assertEquals(listOf(0x4e0c,0x4e0d,0x4e0a,0x4e09,0x4e0b,
            0x4e0c,0x4e0d,0x4e0a,0x4e09,0x4e0b),greetings)
    }
    private fun run(channel: Channel, peer: String? = "00:11:22:33:44:55", id9: Boolean = true) {
        Iap2SenderSession(channel,{},onEndpoint={},receiverAddress=peer,
            profile=if(id9) HeadUnitProfiles.BMW_ID9 else HeadUnitProfiles.BMW_ID85,nanoTime={channel.time}, verifyAccessory = ::fixtureProof).run(10_000)
    }

    @Test fun compatibilityChallengeUsesOnlyTheCertificateParameterLengthIncludingItsHeader() {
        val otherParameter = Iap2Csm.param(1, ByteArray(64))
        val atThreshold = Channel(certificate = otherParameter + Iap2Csm.param(0, ByteArray(640)))
        run(atThreshold)
        assertEquals(listOf(32), challengeLengths(atThreshold))

        val aboveThreshold = Channel(certificate = otherParameter + Iap2Csm.param(0, ByteArray(641)))
        run(aboveThreshold, peer = "00:11:22:33:44:66")
        assertEquals(listOf(20), challengeLengths(aboveThreshold))
    }

    @Test fun compatibilityChallengeRejectsSilenceAtTheCertifiedLength() {
        val channel = Channel(certificate = Iap2Csm.param(0, ByteArray(641)), signature = null)
        assertThrows(IOException::class.java) { run(channel) }
        assertEquals(listOf(20), challengeLengths(channel))
    }

    @Test fun rememberedSuccessCannotOverrideTheCertifiedChallengeLength() {
        run(Channel(certificate = Iap2Csm.param(0, ByteArray(640))))
        val channel = Channel(certificate = Iap2Csm.param(0, ByteArray(641)))
        run(channel)
        assertEquals(listOf(20), challengeLengths(channel))
    }

    @Test fun rememberedDisconnectCannotOverrideTheCertifiedChallengeLength() {
        val peer = "00:11:22:33:44:55"
        val key = MfiLengthMemory.receiverKey("BMW-fixture IDC23-fixture BMW Group", peer)
        MfiLengthMemory.recordDisconnected(null, key, 20)
        val channel = Channel(certificate = Iap2Csm.param(0, ByteArray(641)))
        run(channel, peer)
        assertEquals(listOf(20), challengeLengths(channel))
    }

    @Test fun malformedCertificateCannotSetTheChallengeLength() {
        val parameter = Iap2Csm.param(0, ByteArray(641))
        for (certificate in listOf(parameter + byteArrayOf(0), parameter + Iap2Csm.param(0, byteArrayOf(1)))) {
            val channel = Channel(certificate = certificate)
            assertThrows(IOException::class.java) { run(channel) }
            assertTrue(challengeLengths(channel).isEmpty())
        }
    }

    private fun challengeLengths(channel: Channel): List<Int> = channel.sent
        .filter { it.messageId == Iap2MessageIds.MFI_REQUEST_CHALLENGE }
        .map { Iap2Csm.parseParams(it.body).single().value.size }

    @Test fun firstConnectionFetchesCertificateAndNextUsesSerialCacheButStillChallenges() {
        val first=Channel(serial=MfiCacheFixture.serial);run(first)
        assertEquals(2,first.sent.count { it.messageId==0xaa00 })
        val next=Channel(serial=MfiCacheFixture.serial);run(next)
        assertEquals(1,next.sent.count { it.messageId==0xaa00 })
        assertEquals(listOf(0x1d00,0x1d02,0xaa00,0xaa02,0xaa05,0x4300),next.sent.map { it.messageId })
        val firstChallenge=Iap2Csm.parseParams(first.sent.single { it.messageId==0xaa02 }.body).single().value
        val nextChallenge=Iap2Csm.parseParams(next.sent.single { it.messageId==0xaa02 }.body).single().value
        assertEquals(32,nextChallenge.size)
        assertFalse(firstChallenge.contentEquals(nextChallenge))
    }
    @Test fun changedSerialOrOtherCarNeverUsesPreviousCertificate() {
        run(Channel(serial=MfiCacheFixture.serial))
        val other=Channel(serial=MfiCacheFixture.serial);run(other,"00:11:22:33:44:66")
        assertEquals(2,other.sent.count { it.messageId==0xaa00 })
        val changed=Channel(serial=byteArrayOf(42));run(changed)
        assertEquals(2,changed.sent.count { it.messageId==0xaa00 })
        assertNull(MfiCertificateCache.load(null,"00:11:22:33:44:55",byteArrayOf(42)))
    }
    @Test fun cachedChallengeFailureDropsCacheAndDoesNotAnnounceAvailability() {
        run(Channel(serial=MfiCacheFixture.serial))
        val failed=Channel(serial=MfiCacheFixture.serial,signature=Iap2Csm.param(0,byteArrayOf()))
        try { run(failed);fail("invalid signature payload") } catch(expected:java.io.IOException) {}
        assertTrue(failed.sent.none { it.messageId in listOf(0xaa05,0x4300) })
        val retry=Channel(serial=MfiCacheFixture.serial);run(retry)
        assertEquals(2,retry.sent.count { it.messageId==0xaa00 })
    }

    @Test fun locallyCancelledChallengePreservesId9Certificate() {
        run(Channel(serial = MfiCacheFixture.serial))
        val peer = "00:11:22:33:44:55"
        val key = MfiLengthMemory.receiverKey("BMW-fixture IDC23-fixture BMW Group", peer)
        val lengths = MfiLengthMemory.load(null, key)
        assertNotNull(lengths.succeeded)
        val cancelled = Channel(serial = MfiCacheFixture.serial, cancelOnChallenge = true)
        assertThrows(java.io.InterruptedIOException::class.java) { run(cancelled) }
        assertEquals(lengths, MfiLengthMemory.load(null, key))
        assertNotNull(MfiCertificateCache.load(null, peer, MfiCacheFixture.serial))
    }

    @Test fun stopAfterLastTimeoutKeepsCachedCertificate() {
        val peer = "00:11:22:33:44:55"
        run(Channel(serial = MfiCacheFixture.serial), peer)
        val channel = Channel(serial = MfiCacheFixture.serial, signature = null)
        assertThrows(java.io.InterruptedIOException::class.java) {
            Iap2SenderSession(channel, { if ("挑战全部无应答" in it) channel.stopping = true },
                onEndpoint = {}, receiverAddress = peer, profile = HeadUnitProfiles.BMW_ID9,
                nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        }
        assertNotNull(MfiCertificateCache.load(null, peer, MfiCacheFixture.serial))
        assertTrue(channel.sent.none { it.messageId == 0xaa05 })
    }

    @Test fun gracefulStopWhileWaitingForChallengeSkipsSilenceAndRetry() {
        val peer = "00:11:22:33:44:55"
        run(Channel(serial = MfiCacheFixture.serial), peer)
        val key = MfiLengthMemory.receiverKey("BMW-fixture IDC23-fixture BMW Group", peer)
        val before = MfiLengthMemory.load(null, key)
        val channel = Channel(serial = MfiCacheFixture.serial, signature = null)
        assertThrows(java.io.InterruptedIOException::class.java) {
            Iap2SenderSession(channel, { if ("tx=0xaa02 challenge=" in it) channel.stopping = true },
                onEndpoint = {}, receiverAddress = peer, profile = HeadUnitProfiles.BMW_ID9,
                nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        }
        assertEquals(1, challengeLengths(channel).size)
        assertEquals(before, MfiLengthMemory.load(null, key))
        assertNotNull(MfiCertificateCache.load(null, peer, MfiCacheFixture.serial))
        assertTrue(channel.sent.none { it.messageId == 0xaa05 })
    }

    @Test fun stopAfterResponseSkipsChallengeMemoryAndCertificateWrite() {
        val peer = "00:11:22:33:44:55"
        val channel = Channel(serial = MfiCacheFixture.serial)
        assertThrows(java.io.InterruptedIOException::class.java) {
            Iap2SenderSession(channel, { if ("rx=0xaa03 signature" in it) channel.stopping = true },
                onEndpoint = {}, receiverAddress = peer, profile = HeadUnitProfiles.BMW_ID9,
                nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        }
        val key = MfiLengthMemory.receiverKey("BMW-fixture IDC23-fixture BMW Group", peer)
        assertTrue(MfiLengthMemory.load(null, key).isEmpty)
        assertNull(MfiCertificateCache.load(null, peer, MfiCacheFixture.serial))
        assertTrue(channel.sent.none { it.messageId == 0xaa05 })
    }

    @Test fun stopAsAuthenticationResultIsBeingSentPreventsFrame() {
        val channel = Channel()
        assertThrows(java.io.InterruptedIOException::class.java) {
            Iap2SenderSession(channel, { if ("TX phase=" in it && "id=0xaa05 " in it) channel.stopping = true },
                onEndpoint = {}, profile = HeadUnitProfiles.BMW_ID85, nanoTime = { channel.time }, verifyAccessory = ::fixtureProof).run(10_000)
        }
        assertTrue(channel.sent.none { it.messageId == 0xaa05 })
    }
    @Test fun malformedSerialFailsBeforeChallengeAndUnknownPeerCannotCache() {
        for(body in listOf(byteArrayOf(),Iap2Csm.param(0,byteArrayOf()),Iap2Csm.param(0,byteArrayOf(1))+byteArrayOf(0),
            Iap2Csm.param(0,byteArrayOf(1))+Iap2Csm.param(0,byteArrayOf(1)))) {
            val channel=Channel(serial=MfiCacheFixture.serial,serialOverride=body)
            try { run(channel);fail("malformed serial") } catch(expected:java.io.IOException) {}
            assertTrue(channel.sent.none { it.messageId in listOf(0xaa02,0xaa05,0x4300) })
        }
        repeat(2) {
            val channel=Channel(serial=MfiCacheFixture.serial);run(channel,null)
            assertEquals(2,channel.sent.count { it.messageId==0xaa00 })
        }
    }
    @Test fun nonId9StillFetchesFullCertificateAndLegacyId9KeepsOldExchange() {
        run(Channel(serial=MfiCacheFixture.serial))
        val mgu=Channel(serial=MfiCacheFixture.serial);run(mgu,id9=false)
        assertEquals(2,mgu.sent.count { it.messageId==0xaa00 })
        assertTrue(mgu.sent.any { it.messageId==0x4e09 })
        val legacy=Channel(serial=MfiCacheFixture.serial,legacy=true);run(legacy)
        assertEquals(2,legacy.sent.count { it.messageId==0xaa00 })
        val ids=legacy.sent.map { it.messageId }
        assertTrue(ids.indexOf(0x4e09)<ids.indexOf(0x5702))
    }
    @Test fun earlyPowerSubscriptionCannotPreemptImmediateAvailability() {
        val channel=Channel(subscribeEarly=true);run(channel)
        val ids=channel.sent.map { it.messageId }
        assertEquals(0x4300,ids[ids.indexOf(0xaa05)+1])
        assertTrue(ids.indexOf(0xae01)>ids.indexOf(0x4300))
    }

    @Test fun opaqueCertificateAndTimeoutCompatibilityNeverBecomeCachedAuthentication() {
        repeat(2) {
            val channel=Channel(serial=MfiCacheFixture.serial,certificate=Iap2Csm.param(0,byteArrayOf(1)))
            run(channel)
            assertEquals(2,channel.sent.count { it.messageId==0xaa00 })
        }
        val timeout=Channel(serial=MfiCacheFixture.serial,signature=null)
        assertThrows(IOException::class.java) { run(timeout) }
        assertNull(MfiCertificateCache.load(null,"00:11:22:33:44:55",MfiCacheFixture.serial))
        val retry=Channel(serial=MfiCacheFixture.serial);run(retry)
        assertEquals(2,retry.sent.count { it.messageId==0xaa00 })
    }

}
