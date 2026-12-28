package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2StatusSubscriptionsTest {
    @Test fun bmwPowerStopOnlyRetiresTheCurrentSubscriptionAndNeverTheAuthenticatedLink() {
        var now = 100L
        val events = mutableListOf<String>()
        val session = Iap2StatusSubscriptions(log = { events.add(it) }, clock = { now }, traceBmwHandoff = true)
        val start = Iap2Csm.Frame(0xae00, byteArrayOf())
        val stop = Iap2Csm.Frame(0xae02, byteArrayOf())
        session.authenticated()
        session.handle(start)
        now += 25_541L
        session.handle(Iap2Csm.Frame(0xae02, byteArrayOf(1)))
        session.handle(stop)
        session.handle(stop)
        assertTrue(session.isAuthenticated)
        assertTrue(session.drain().isEmpty())
        session.handle(start)
        session.reset()
        session.authenticated()
        session.handle(stop)
        assertTrue(events.filter { it.startsWith("BMW-HANDOFF:") }.single().contains("since_ae00_ms=25541 "))
        session.handle(start)
        assertEquals(0xae01, session.drain().single().messageId)
    }

    @Test fun callDeclarationWithdrawsPendingReportsAndResetsAcrossLinks() {
        val session = Iap2StatusSubscriptions(callState = { Iap2CallSample.Known(Iap2CallState.ACTIVE) })
        val start = Iap2Csm.Frame(0x4154, byteArrayOf())
        session.authenticated()
        session.handle(start)
        session.declareCallStateUpdateSupport(setOf(0x5201))
        assertTrue(session.drain().isEmpty())
        session.handle(start)
        assertTrue(session.drain().isEmpty())
        session.declareCallStateUpdateSupport(setOf(0x4155))
        session.handle(start)
        assertEquals(0x4155, session.drain().single().messageId)
        session.declareCallStateUpdateSupport(emptySet())
        session.restartLink()
        session.handle(start)
        assertEquals(0x4155, session.drain().single().messageId)
    }

    @Test fun mguCommunicationsSendsOnlyChangesUntilStopOrLinkRestart() {
        var reads = 0
        var sample = Iap2Communications(signal = 3, registration = 4, airplane = false, carrier = "Carrier")
        val session = Iap2StatusSubscriptions(communications = { reads++; sample })
        session.identify("MGU-55-BMW", "BMW Group")
        val request = Iap2Csm.Frame(0x4157, hex("00040000000400010004000200040011"))
        session.handle(request)
        assertTrue(session.drain(0).isEmpty())
        assertEquals(0, reads)
        session.authenticated()
        fun writeReply(now: Long): ByteArray {
            val frame = session.drain(now).single()
            val reply = session.guardCommunicationsReply(frame)!!
            assertTrue(reply.canStart())
            reply.onWritten?.invoke()
            return frame.body
        }
        assertArrayEquals(hex("0005000003000500010400050002000005001100"), writeReply(0))

        sample = Iap2Communications()
        assertTrue(session.drain(1_999).isEmpty())
        assertEquals(1, reads)
        assertTrue(session.drain(2_000).isEmpty())
        sample = Iap2Communications(signal = 3, registration = 5)
        assertArrayEquals(Iap2Csm.u8(1, 5), writeReply(4_000))
        session.handle(Iap2Csm.Frame(0x4159, hex("00040000")))
        sample = Iap2Communications(signal = 0, registration = 1)
        assertArrayEquals(Iap2Csm.u8(0, 0) + Iap2Csm.u8(1, 1), writeReply(6_000))
        session.handle(frame(0x4159))
        assertTrue(session.drain(8_000).isEmpty())
        assertEquals(4, reads)

        session.handle(Iap2Csm.Frame(0x4157, hex("00040002")))
        sample = Iap2Communications(signal = 2, registration = 4, airplane = true)
        assertArrayEquals(Iap2Csm.u8(2, 1), writeReply(8_000))
        session.restartLink()
        assertTrue(session.drain(10_000).isEmpty())
        assertEquals(5, reads)
    }

    @Test fun mguCommunicationsKeepsItsImmediateReplyWhileTheFirstSampleIsPending() {
        val jobs = ArrayDeque<Runnable>()
        var now = 0L
        val session = Iap2StatusSubscriptions(communicationsSampler = Iap2CommunicationsSampler(
            read = { Iap2Communications(signal = 3) }, submit = jobs::addLast,
            clock = { now }, simRevision = { 0L },
        ))
        session.identify("MGU-55-BMW", "BMW Group")
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x4157, hex("000400000004000500040011")))
        val first = session.drain(now).single()
        assertArrayEquals(Iap2Csm.u8(17, 0), first.body)
        session.guardCommunicationsReply(first)!!.onWritten?.invoke()
        jobs.removeFirst().run()
        now = 100L
        assertArrayEquals(Iap2Csm.u8(0, 3), session.drain(now).single().body)
    }

    @Test fun mguAppDiscoveryReportsUnsupportedAndValidatesTheRequest() {
        val session = Iap2StatusSubscriptions()
        val request = Iap2Csm.Frame(0xad00, hex("0008000000040002000600010003"))
        session.handle(request)
        session.identify("MGU-55-BMW", "BMW Group")
        assertTrue(session.drain(0).isEmpty())
        session.authenticated()
        val reply = session.drain(0).single()
        assertEquals(0xad01, reply.messageId)
        assertArrayEquals(Iap2Csm.u8(0, 0), reply.body)

        for (badBody in listOf("00070000000500", "0005000100", "00")) {
            session.handle(Iap2Csm.Frame(0xad00, hex(badBody)))
            assertTrue(session.drain(0).isEmpty())
        }
        session.handle(request)
        session.handle(frame(0xad02))
        assertTrue(session.drain(0).isEmpty())
        session.reset()
        session.authenticated()
        session.handle(request)
        assertArrayEquals(Iap2Csm.u8(0, 1), session.drain(0).single().body)
    }

    @Test fun mguCallFirstSampleFailureAndTimeoutDoNotReportDisconnected() {
        var sample: Iap2CallSample = Iap2CallSample.Unavailable
        val session = Iap2StatusSubscriptions(callState = { sample })
        session.identify("MGU-55-BMW", "BMW Group")
        session.handle(frame(0x4154))
        assertTrue(session.drain(0).isEmpty())
        session.authenticated()
        session.handle(frame(0x4170))
        assertEquals(0x4171, session.drain(10_000).single().messageId)
        assertTrue(session.drain(13_000).isEmpty())

        sample = Iap2CallSample.Known(Iap2CallState.ACTIVE)
        assertArrayEquals(Iap2Csm.u8(2, 4), session.drain(14_000).single().body)
        sample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED)
        assertArrayEquals(Iap2Csm.u8(2, 0), session.drain(15_000).single().body)

        sample = Iap2CallSample.Unavailable
        for (cancel in listOf({ session.handle(frame(0x4156)); Unit }, session::restartLink)) {
            session.handle(frame(0x4154))
            assertTrue(session.drain(16_000).isEmpty())
            cancel()
            sample = Iap2CallSample.Known(Iap2CallState.ACTIVE)
            assertTrue(session.drain(17_000).isEmpty())
            sample = Iap2CallSample.Unavailable
        }
    }

    @Test fun mguSamplesRequestedCommunicationsFieldsWhenSendingTheAuthenticatedReply() {
        var sample = Iap2Communications(signal = 1, registration = 4, carrier = "Old")
        val session = Iap2StatusSubscriptions(communications = { sample })
        session.identify("MGU-55-BMW", "BMW Group")
        val request = Iap2Csm.Frame(0x4157, hex("000400000004000100040002000400040004000a"))
        session.handle(request)
        assertTrue(session.drain().isEmpty())
        sample = Iap2Communications(signal = 3, airplane = false)
        session.authenticated()
        assertArrayEquals(Iap2Csm.u8(0, 3) + Iap2Csm.u8(2, 0), session.drain().single().body)
        session.handle(request)
        sample = Iap2Communications(registration = 5, carrier = "Carrier")
        assertArrayEquals(Iap2Csm.u8(1, 5) + Iap2Csm.string(4, "Carrier"), session.drain().single().body)
    }

    private fun frame(id:Int)=Iap2Csm.Frame(id,byteArrayOf())
    @Test fun toyotaLibraryWorkaroundRequiresTheCurrentWifiIdentityAndPreservesInfo() {
        val manufacturer = "Shenzhen Hangsheng Electronics Co., Ltd"
        val request = Iap2Csm.Frame(0x4c03, Iap2Csm.string(0, Iap2MediaLibrary.identifier) +
            hex("000400040004000600040005"))
        val logs = mutableListOf<String>()
        val session = Iap2StatusSubscriptions(wifi = true, toyotaWildlander = true, log = { logs.add(it) })
        val genericToyota = Iap2Csm.string(0, "TOYOTA") + Iap2Csm.string(1, "CAR MULTIMEDIA") +
            Iap2Csm.string(2, manufacturer)
        val wildlander = Iap2Csm.string(0, "WILDLANDER") + Iap2Csm.string(1, "CAR MULTIMEDIA") +
            Iap2Csm.string(2, manufacturer)
        session.authenticated()
        session.identifyLibraryPeer(Iap2Messages.parseIdentification(genericToyota))
        session.handle(request)
        val old = session.guardWifiReply(session.drain().first())!!
        assertTrue(old.liveSourceAllowsFirstWrite!!.invoke())
        session.identifyLibraryPeer(Iap2Messages.parseIdentification(wildlander))
        assertFalse(old.liveSourceAllowsFirstWrite!!.invoke())
        session.identifyLibraryPeer(Iap2Messages.parseIdentification(Iap2Csm.param(7, byteArrayOf())))
        session.identifyLibraryPeer(Iap2Messages.parseIdentification(wildlander + Iap2Csm.string(0, "OTHER")))
        session.handle(frame(0x4c00))
        session.handle(request)
        assertEquals(listOf(0x4c01), session.drain().map { it.messageId })
        assertTrue(logs.any { "0x4c04" in it && "suppressed" in it })

        session.reset()
        session.authenticated()
        session.identifyLibraryPeer(Iap2Messages.parseIdentification(wildlander + Iap2Csm.string(0, "OTHER")))
        session.handle(request)
        assertEquals(List(3) { 0x4c04 }, session.drain().map { it.messageId })

        for (other in listOf(Iap2StatusSubscriptions(wifi = true),
            Iap2StatusSubscriptions(toyotaWildlander = true))) {
            other.identifyLibraryPeer(Iap2Messages.parseIdentification(wildlander))
            other.authenticated()
            other.handle(request)
            assertEquals(List(3) { 0x4c04 }, other.drain().map { it.messageId })
        }
    }

    @Test fun libraryInfoAndUpdatesMatchTheAdvertisedLibraryAndBoxOrder() {
        val session = Iap2StatusSubscriptions()
        assertTrue(session.handle(frame(0x4c00)))
        assertTrue(session.drain().isEmpty())
        session.authenticated()
        val info = session.drain().single()
        assertEquals(0x4c01, info.messageId)
        val fields = Iap2Csm.parseParams(Iap2Csm.parseParams(info.body).single().value)
        assertEquals(listOf(0, 1, 2), fields.map { it.id })
        assertArrayEquals(byteArrayOf(0), fields.last().value)
        val identifier = Iap2Csm.param(0, fields[1].value)
        val flags = hex("000400040004000600040005")
        fun request(body: ByteArray) = session.handle(Iap2Csm.Frame(0x4c03, body))
        request(identifier + flags)
        val replies = session.drain()
        assertEquals(listOf(0x4c04, 0x4c04, 0x4c04), replies.map { it.messageId })
        listOf("0005000800", "0005000900", "000400060006000131000005000764")
            .zip(replies).forEach { (tail, reply) -> assertArrayEquals(identifier + hex(tail), reply.body) }
        request(Iap2Csm.string(0, "another-library") + flags)
        request(identifier + flags + byteArrayOf(0))
        assertTrue(session.drain().isEmpty())
        request(identifier + hex("00040006"))
        assertArrayEquals(identifier + hex("0005000900"), session.drain().single().body)
        request(identifier + flags)
        session.handle(Iap2Csm.Frame(0x4c05, identifier))
        assertTrue(session.drain().isEmpty())
    }
    @Test fun earlyRequestsWaitForAuthAndStopCancelsEveryPendingFamily() {
        for((start,stop) in listOf(0x4154 to 0x4156,0x4157 to 0x4159,0x4170 to 0x4172,0xae00 to 0xae02,0xad00 to 0xad02)) {
            val s=Iap2StatusSubscriptions();assertTrue(s.handle(frame(start)))
            assertTrue(s.drain().isEmpty())
            assertTrue(s.handle(frame(stop)));s.authenticated()
            assertTrue(s.drain().isEmpty())
        }
    }

    @Test fun malformedCallSelectorsCannotActivateAStatusSubscription() {
        val session = Iap2StatusSubscriptions()
        session.authenticated()
        assertTrue(session.handle(Iap2Csm.Frame(0x4154, hex("0004000200"))))
        assertTrue(session.drain().isEmpty())
        assertTrue(session.handle(Iap2Csm.Frame(0x4154, hex("00040002"))))
        assertArrayEquals(hex("0005000200"), session.drain().single().body)
    }

    @Test fun bluetoothWithoutCallStatusSelectorNeverInventsADisconnect() {
        var reads = 0
        val session = Iap2StatusSubscriptions(callState = { reads++; Iap2CallSample.Known(Iap2CallState.ACTIVE) })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x4154, hex("000400000004000100040004")))
        assertTrue(session.drain().isEmpty())
        assertEquals(0, reads)
        session.handle(frame(0x4154))
        assertArrayEquals(hex("0005000204"), session.drain().single().body)
        session.handle(Iap2Csm.Frame(0x4154, hex("00040004")))
        assertTrue(session.drain().isEmpty())
        session.handle(Iap2Csm.Frame(0x4154, hex("00040002")))
        assertArrayEquals(hex("0005000204"), session.drain().single().body)
    }

    @Test fun callStatusFollowsOnlyActualChangesAfterStartAndBeforeStop() {
        var call: Iap2CallState? = Iap2CallState.RINGING
        val observation = mutableListOf<Boolean>()
        val session = Iap2StatusSubscriptions(
            callState = { call?.let { Iap2CallSample.Known(it) } ?: Iap2CallSample.Unavailable },
            observeCalls = { observation.add(it) },
        )
        val start = Iap2Csm.Frame(0x4154, hex("0004000200040004"))
        session.handle(start)
        assertTrue(session.drain().isEmpty())
        assertFalse(observation.last())
        session.authenticated()
        assertTrue(observation.last())
        assertArrayEquals(hex("0005000202"), session.drain().single().body)
        assertTrue(session.drain().isEmpty())
        call = Iap2CallState.ACTIVE
        assertArrayEquals(hex("0005000204"), session.drain().single().body)
        call = null // A failed read cannot imply that an observed active call ended.
        assertTrue(session.drain().isEmpty())
        call = Iap2CallState.DISCONNECTED
        assertArrayEquals(hex("0005000200"), session.drain().single().body)
        session.handle(frame(0x4156))
        assertFalse(observation.last())
        call = Iap2CallState.RINGING
        assertTrue(session.drain().isEmpty())
        session.handle(start)
        session.reset()
        session.authenticated()
        assertFalse(observation.last())
        assertTrue(session.drain().isEmpty())
    }

    @Test fun firstCallReplyWaitsForTheSampleWithoutBlockingOtherStatuses() {
        var sample: Iap2CallSample = Iap2CallSample.Pending
        val session = Iap2StatusSubscriptions(callState = { sample })
        session.authenticated()
        session.handle(frame(0x4154))
        session.handle(frame(0x4170))
        assertEquals(listOf(0x4171), session.drain().map { it.messageId })
        assertTrue(session.drain().isEmpty())
        sample = Iap2CallSample.Known(Iap2CallState.ACTIVE)
        assertArrayEquals(hex("0005000204"), session.drain().single().body)
        assertTrue(session.drain().isEmpty())

        sample = Iap2CallSample.Pending
        session.handle(frame(0x4154))
        assertTrue(session.drain().isEmpty())
        session.handle(frame(0x4156))
        sample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED)
        assertTrue(session.drain().isEmpty())
    }

    @Test fun wifiFirstCallReplyUsesOnlyVerifiedRequestedStateAcrossFailedSamples() {
        var sample: Iap2CallSample = Iap2CallSample.Unavailable
        var clock = 10L
        val session = Iap2StatusSubscriptions(callState = { sample }, wifi = true, clock = { clock })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x4154, hex("0004000000040002")))
        assertTrue(session.drain(10).isEmpty())
        sample = Iap2CallSample.Known(Iap2CallState.ACTIVE, 9)
        assertTrue(session.drain(11).isEmpty())
        sample = Iap2CallSample.Known(Iap2CallState.ACTIVE, 10)
        val first = session.drain(11).single()
        assertArrayEquals(hex("0005000204"), first.body)
        session.guardWifiReply(first)?.onWritten?.invoke()
        sample = Iap2CallSample.Unavailable
        assertTrue(session.drain(2_700).isEmpty())
        session.handle(Iap2Csm.Frame(0x4154, hex("00040000")))
        clock = 2_701
        sample = Iap2CallSample.Known(Iap2CallState.DISCONNECTED, clock)
        assertTrue(session.drain(2_701).isEmpty())
        session.handle(Iap2Csm.Frame(0x4154, hex("00040002")))
        assertArrayEquals(hex("0005000200"), session.drain(2_702).single().body)
    }

    @Test fun malformedRegistryStatesCannotConfirmDisconnected() {
        assertNull(Iap2CallState.fromTelephonyRegistry("mCallState=0\nmCallState=bad"))
        assertNull(Iap2CallState.fromTelephonyRegistry("mCallState=0\nmPreciseCallState=truncated"))
        assertNull(Iap2CallState.fromTelephonyRegistry("mCallState=0\nmCallState=-1"))
        assertEquals(Iap2CallState.DISCONNECTED, Iap2CallState.fromTelephonyRegistry("mCallState=0"))
    }

    @Test fun androidOffhookAloneCannotImpersonateAPreciseCallState() {
        fun sample(coarse: Int, ringing: Int = 0, foreground: Int = 0, background: Int = 0) =
            Iap2CallState.fromTelephonyRegistry("""
                mCallState=$coarse
                mPreciseCallState=PreciseCallState { Ringing call state: $ringing, Foreground call state: $foreground, Background call state: $background, Disconnect cause: -1, Precise disconnect cause: -1}
            """.trimIndent())
        assertNull(sample(2))
        assertEquals(Iap2CallState.DISCONNECTED, sample(0))
        assertEquals(Iap2CallState.RINGING, sample(1, ringing = 6, foreground = 1))
        assertEquals(Iap2CallState.SENDING, sample(2, foreground = 3))
        assertEquals(Iap2CallState.ACTIVE, sample(2, foreground = 1, background = 2))
        assertEquals(Iap2CallState.HELD, sample(2, background = 2))
        assertEquals(Iap2CallState.DISCONNECTING, sample(2, foreground = 8))
        assertNull(Iap2CallState.fromTelephonyRegistry("Permission Denial"))
    }

    @Test fun callDumpPastTheOutputLimitCannotConfirmDisconnect() {
        val states = List(16) { "mCallState=0" } + "mCallState=1"
        assertNull(Iap2CallState.fromTelephonyRegistry(states.joinToString("\n")))
    }
    @Test fun repeatedRequestsCoalesceAndEveryStatusBodyIsWholeTlv() {
        val s=Iap2StatusSubscriptions()
        repeat(100) { for(id in listOf(0x4154,0x4157,0x4170,0xae00,0xad00)) s.handle(frame(id)) }
        s.authenticated()
        val replies=s.drain()
        assertEquals(listOf(0x4155,0x4158,0x4171,0xae01,0xad01),replies.map{it.messageId})
        replies.forEach { assertEquals(it.body.size,Iap2Csm.parseParams(it.body).sumOf{p->p.value.size+4}) }
        assertTrue(s.drain().isEmpty())
        val communications=Iap2Csm.parseParams(replies.first{it.messageId==0x4158}.body)
        assertTrue(communications.all{it.value.contentEquals(byteArrayOf(0))})
    }
    @Test fun resyncDropsPendingRepliesAndWifiResetRequiresAuthenticationAgain() {
        val s=Iap2StatusSubscriptions();s.authenticated();s.handle(frame(0x4154));s.restartLink()
        assertTrue(s.drain().isEmpty());assertTrue(s.isAuthenticated)
        s.reset();s.handle(frame(0x4154));assertTrue(s.drain().isEmpty())
        s.authenticated();assertEquals(0x4155,s.drain().single().messageId)
        assertFalse(s.handle(frame(0xea02))) // No speculative application launch.
    }
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun bmwMguCommunicationsReplyMatchesRequestedFirmwareFields() {
        val session = Iap2StatusSubscriptions(communications = {
            Iap2Communications(signal = 3, registration = 4, airplane = false, carrier = "Carrier")
        })
        session.identify("MGU-55-BMW", "BMW Group")
        session.authenticated()
        fun reply(vararg ids: Int): ByteArray {
            val body = ids.fold(byteArrayOf()) { bytes, id -> bytes + Iap2Csm.param(id, byteArrayOf()) }
            session.handle(Iap2Csm.Frame(0x4157, body))
            val response = session.drain().single()
            assertEquals(0x4158, response.messageId)
            return response.body
        }
        assertArrayEquals(hex("000500000300050001040005001100"), reply(0, 1, 9, 17))
        assertArrayEquals(hex("0005000104"), reply(1, 3, 1, 0xffff))
        assertArrayEquals(byteArrayOf(), reply(3, 18))
        assertArrayEquals(hex("0005000200000c0004436172726965720000050007000005000800" +
            "0005000c000005000d000005000e000005000f000005001000"),
            reply(16, 15, 14, 13, 12, 11, 10, 8, 7, 6, 5, 4, 2))
        session.reset()
        session.authenticated()
        assertArrayEquals(hex("0005001100"), reply(0, 1, 9, 17))
        for ((model, manufacturer) in listOf("MGU-55-BMW" to "Other", "NBT" to "BMW Group")) {
            session.identify(model, manufacturer)
            assertArrayEquals(hex("0005001100"), reply(0, 1, 9, 17))
        }
    }

    @Test fun communicationsMuteFieldReportsOnlyRequestedKnownMicrophoneState() {
        var mute: Boolean? = null
        val session = Iap2StatusSubscriptions(communications = { Iap2Communications(microphoneMuted = mute) })
        session.identify("MGU-55-BMW", "BMW Group")
        session.authenticated()
        fun reply(vararg ids: Int): ByteArray {
            val selectors = ids.fold(byteArrayOf()) { body, id -> body + Iap2Csm.param(id, byteArrayOf()) }
            session.handle(Iap2Csm.Frame(0x4157, selectors))
            return session.drain().single().body
        }
        assertArrayEquals(byteArrayOf(), reply(9))
        mute = true
        assertArrayEquals(Iap2Csm.u8(9, 1), reply(9))
        assertArrayEquals(Iap2Csm.u8(17, 0), reply(17))
        mute = false
        assertArrayEquals(Iap2Csm.u8(9, 0), reply(9))
    }

    @Test fun wifiCommunicationsReportsAvailableRequestedStateAndChanges() {
        val jobs = ArrayDeque<Runnable>()
        var now = 0L
        var sample = Iap2Communications(airplane = false, cellularSupported = true, microphoneMuted = false)
        val session = Iap2StatusSubscriptions(wifi = true,
            communicationsSampler = Iap2CommunicationsSampler(
                read = { fields ->
                    assertEquals(setOf(0, 1, 2, 4, 5, 9), fields)
                    sample
                },
                submit = { jobs.addLast(it) }, clock = { now }, simRevision = { 0L },
            ))
        val request = Iap2Csm.Frame(0x4157, hex("000400000004000100040002000400040004000500040009"))
        session.handle(request)
        assertTrue(session.drain(now).isEmpty())
        assertTrue(jobs.isEmpty())
        session.authenticated()
        assertTrue(session.drain(now).isEmpty())
        jobs.removeFirst().run()
        now = 100L
        val initial = session.drain(now).single()
        assertEquals(0x4158, initial.messageId)
        assertArrayEquals(Iap2Csm.u8(2, 0) + Iap2Csm.u8(5, 1) + Iap2Csm.u8(9, 0), initial.body)
        val queuedInitial = session.guardWifiReply(initial)!!
        assertTrue(queuedInitial.canStart())
        queuedInitial.onWritten?.invoke()

        sample = sample.copy(signal = 3, registration = 4, carrier = "Carrier", microphoneMuted = true)
        now = 2_000L
        assertTrue(session.drain(now).isEmpty())
        jobs.removeFirst().run()
        now = 2_100L
        val update = session.drain(now).single()
        assertArrayEquals(Iap2Csm.u8(0, 3) + Iap2Csm.u8(1, 4) + Iap2Csm.string(4, "Carrier") + Iap2Csm.u8(9, 1), update.body)
        val old = session.guardWifiReply(update)!!
        session.handle(frame(0x4159))
        assertFalse(old.canStart())
        old.onDiscarded?.invoke()
        now = 5_000L
        assertTrue(session.drain(now).isEmpty())
        assertTrue(jobs.isEmpty())

    }

    @Test fun wifiCommunicationsRepliesAfterDeadlineAndIgnoresSampleFromOldLink() {
        val jobs = ArrayDeque<Runnable>()
        var now = 0L
        val session = Iap2StatusSubscriptions(wifi = true,
            communicationsSampler = Iap2CommunicationsSampler(
                read = { Iap2Communications(airplane = true) },
                submit = { jobs.addLast(it) }, clock = { now }, simRevision = { 0L },
            ))
        val request = Iap2Csm.Frame(0x4157, Iap2Csm.param(2, byteArrayOf()))
        session.authenticated()
        session.handle(request)
        assertTrue(session.drain(now).isEmpty())
        now = 399L
        assertTrue(session.drain(now).isEmpty())
        now = 400L
        val timedOut = session.drain(now).single()
        assertEquals(0x4158, timedOut.messageId)
        assertEquals(0, timedOut.body.size)
        val queued = session.guardWifiReply(timedOut)!!
        session.restartLink()
        assertFalse(queued.canStart())
        session.handle(request)
        assertTrue(session.drain(now).isEmpty())
        jobs.removeFirst().run()
        now = 500L
        assertTrue(session.drain(now).isEmpty())
        jobs.removeFirst().run()
        now = 600L
        val fresh = session.drain(now).single()
        assertArrayEquals(Iap2Csm.u8(2, 1), fresh.body)
        session.guardWifiReply(fresh)?.onWritten?.invoke()
        assertTrue(session.drain(700L).isEmpty())
    }

    @Test fun communicationsSignalUsesRadioAndAirplaneStatusWithoutSendingUnrequestedFields() {
        var sample = Iap2Communications(signal = 4, airplane = true, cellularSupported = false)
        val session = Iap2StatusSubscriptions(wifi = true,
            communicationsSampler = Iap2CommunicationsSampler(
                read = { fields ->
                    assertEquals(setOf(0, 2, 5), fields)
                    sample
                },
                submit = Runnable::run, clock = { 0L }, simRevision = { 0L },
            ))
        val request = Iap2Csm.Frame(0x4157, Iap2Csm.param(0, byteArrayOf()))
        session.authenticated()
        session.handle(request)
        val withoutRadio = session.drain(0L).single()
        assertTrue(withoutRadio.body.isEmpty())
        session.guardWifiReply(withoutRadio)?.onWritten?.invoke()

        sample = sample.copy(cellularSupported = true)
        session.handle(request)
        val airplaneMode = session.drain(0L).single()
        assertArrayEquals(Iap2Csm.u8(0, 0), airplaneMode.body)
    }

    @Test fun rfcommCommunicationsTracksWrittenChangesAndDiscardsOldRepliesOnResubscribeAndStop() {
        var muted = false
        val session = Iap2StatusSubscriptions(communications = { Iap2Communications(microphoneMuted = muted) })
        val request = Iap2Csm.Frame(0x4157, Iap2Csm.param(9, byteArrayOf()))
        session.authenticated()
        session.handle(request)
        val initial = session.drain(0).single()
        assertArrayEquals(Iap2Csm.u8(9, 0), initial.body)
        session.guardCommunicationsReply(initial)!!.onWritten?.invoke()
        assertTrue(session.drain(2_000).isEmpty())

        muted = true
        val update = session.drain(4_000).single()
        assertArrayEquals(Iap2Csm.u8(9, 1), update.body)
        val retired = session.guardCommunicationsReply(update)!!
        session.handle(request)
        muted = false
        val fresh = session.drain(4_000).single()
        val queued = session.guardCommunicationsReply(fresh)!!
        assertFalse(retired.canStart())
        retired.onWritten?.invoke()
        retired.onDiscarded?.invoke()
        assertTrue(queued.canStart())
        assertArrayEquals(Iap2Csm.u8(9, 0), fresh.body)

        session.handle(frame(0x4159))
        assertFalse(queued.canStart())
        queued.onDiscarded?.invoke()
        assertTrue(session.drain(6_000).isEmpty())
    }

    @Test fun communicationsSamplerNeverReadsInlineOrPublishesARetiredOrExpiredSample() {
        val jobs = ArrayDeque<Runnable>()
        var now = 100L
        var reads = 0
        val sampler = Iap2CommunicationsSampler(
            read = { fields ->
                reads++
                if (9 in fields) Iap2Communications(microphoneMuted = true) else Iap2Communications(signal = 3)
            },
            submit = jobs::addLast, clock = { now },
        )
        assertEquals(Iap2Communications(), sampler.snapshot(setOf(0)))
        assertEquals(0, reads)
        assertEquals(Iap2Communications(), sampler.snapshot(setOf(9)))
        assertEquals(2, jobs.size)
        jobs.removeFirst().run()
        assertEquals(0, reads)
        assertEquals(Iap2Communications(), sampler.snapshot(setOf(9)))
        assertEquals(1, jobs.size)
        jobs.removeFirst().run()
        assertEquals(Iap2Communications(microphoneMuted = true), sampler.snapshot(setOf(9)))
        now += 4_000
        assertEquals(Iap2Communications(), sampler.snapshot(setOf(9)))
        sampler.reset()
        jobs.removeFirst().run()
        assertEquals(Iap2Communications(), sampler.snapshot(setOf(9)))
    }

    @Test fun newCommunicationsSampleCanFinishWhileThePreviousGenerationIsStillReading() {
        val jobs = ArrayDeque<Runnable>()
        lateinit var sampler: Iap2CommunicationsSampler
        var reads = 0
        sampler = Iap2CommunicationsSampler(read = {
            if (++reads == 1) {
                sampler.reset()
                assertNull(sampler.snapshotForReply(setOf(9)))
                jobs.removeFirst().run()
                assertEquals(true, sampler.snapshotForReply(setOf(9))?.values?.microphoneMuted)
                Iap2Communications(microphoneMuted = false)
            } else Iap2Communications(microphoneMuted = true)
        }, submit = jobs::addLast, clock = { 100L })
        assertNull(sampler.snapshotForReply(setOf(9)))
        jobs.removeFirst().run()
        assertEquals(2, reads)
        assertEquals(true, sampler.snapshotForReply(setOf(9))?.values?.microphoneMuted)
        assertTrue(jobs.isEmpty())
    }

    @Test fun communicationsSimChangeInvalidatesTheCacheAndAReplyAlreadyStagedForFirstWrite() {
        val jobs = ArrayDeque<Runnable>()
        var sim = 1L
        val sampler = Iap2CommunicationsSampler(read = { Iap2Communications(signal = sim.toInt()) },
            submit = jobs::addLast, clock = { 100L }, simRevision = { sim })
        assertNull(sampler.snapshotForReply(setOf(0)))
        jobs.removeFirst().run()
        val old = checkNotNull(sampler.snapshotForReply(setOf(0)))
        assertTrue(sampler.isCurrent(old))
        sim = 2
        assertFalse(sampler.isCurrent(old))
        assertNull(sampler.snapshotForReply(setOf(0)))
        jobs.removeFirst().run()
        assertEquals(2, sampler.snapshotForReply(setOf(0))?.values?.signal)
    }

    @Test fun communicationsReplyContainsOnlyRequestedKnownFlagsInBoxOrder() {
        val s = Iap2StatusSubscriptions(communications = { Iap2Communications(cellularSupported = true) }); s.authenticated()
        // Presence tests follow the firmware, including duplicate and out-of-order fields.
        val request = hex("000400110004000c000400080004000500040005000400040004ffff")
        s.handle(Iap2Csm.Frame(0x4157, request))
        val reply = s.drain().single()
        assertEquals(0x4158, reply.messageId)
        assertArrayEquals(hex("000500050100050008000005000c000005001100"), reply.body)
        assertEquals(20, reply.body.size) // Four u8 TLVs, not the old unconditional 50 bytes.
    }

    @Test fun communicationsEmptyOrUnavailableFieldsDoNotInventTelephonyState() {
        val s = Iap2StatusSubscriptions(communications = { Iap2Communications() }); s.authenticated()
        for (request in listOf("", "000400000004000100040002000400040004ffff")) {
            s.handle(Iap2Csm.Frame(0x4157, hex(request)))
            val reply = s.drain().single()
            assertEquals(0x4158, reply.messageId)
            assertTrue(reply.body.isEmpty())
        }
        val requested = listOf(5,6,7,8,12,13,14,15,16,17)
        s.handle(Iap2Csm.Frame(0x4157, requested.fold(byteArrayOf()) { b, id -> b + Iap2Csm.param(id, byteArrayOf()) }))
        val fields = Iap2Csm.parseParams(s.drain().single().body)
        assertEquals(listOf(7, 8, 12, 13, 14, 15, 16, 17), fields.map { it.id })
        fields.forEach { assertArrayEquals(byteArrayOf(0), it.value) }
    }

    @Test fun communicationsEarlyRequestsCoalesceAndStopCancelsUntilAuthenticated() {
        val s = Iap2StatusSubscriptions()
        s.handle(Iap2Csm.Frame(0x4157, hex("00040005")))
        s.handle(Iap2Csm.Frame(0x4157, hex("00040011")))
        assertTrue(s.drain().isEmpty())
        s.authenticated()
        assertArrayEquals(hex("0005001100"), s.drain().single().body)
        s.handle(Iap2Csm.Frame(0x4157, hex("00040005")))
        s.handle(frame(0x4159))
        assertTrue(s.drain().isEmpty())
    }

    @Test fun malformedCommunicationsRequestsAreRejectedAndLogsNeverEchoValues() {
        val logs = mutableListOf<String>()
        val s = Iap2StatusSubscriptions(log = logs::add, communications = { Iap2Communications(cellularSupported = true) }); s.authenticated()
        for (request in listOf("00", "00030005", "00050005", "0004000500")) {
            s.handle(Iap2Csm.Frame(0x4157, hex(request)))
            assertTrue(s.drain().isEmpty())
        }
        s.handle(Iap2Csm.Frame(0x4157, Iap2Csm.string(4,"private-operator") + hex("00040005")))
        assertArrayEquals(hex("0005000501"), s.drain().single().body)
        assertTrue(logs.any { "0x4158 fields=[5] body_bytes=5" in it })
        assertFalse(logs.any { "private-operator" in it })
    }

    @Test fun listReplyMatchesBoxPresenceMappingAndByteWidths() {
        // Firmware 0x61824..0x61868: getPara(1)->addPara<u8>(0,0), getPara(6)->(5,0).
        val requests = listOf(
            "00040001" to "0005000000",
            "00040006" to "0005000500",
            "0004000600040001" to "00050000000005000500",
            "0005000000" to "", // selector/other fields do not request the two flags
            "" to "",
            "0004000100040001" to "0005000000", // presence, not duplicate replies
        )
        for ((request, expected) in requests) {
            val s = Iap2StatusSubscriptions(); s.authenticated()
            assertTrue(s.handle(Iap2Csm.Frame(0x4170, hex(request))))
            val reply = s.drain().single()
            assertEquals(0x4171, reply.messageId)
            assertArrayEquals("request=$request", hex(expected), reply.body)
            assertTrue(Iap2Csm.parseParams(reply.body).none { it.id == 2 || it.id == 7 })
        }
    }

    @Test fun listLimitsAndCombineAloneRequestOnlyUnavailableFlagsEvenWithPermission() {
        for (wifi in listOf(false, true)) {
            val reads = mutableListOf<Set<Int>>()
            val lists = Iap2PhoneListSubscription(read = {
                reads.add(it)
                Iap2PhoneLists(emptyList(), emptyList())
            }, submit = Runnable::run)
            val session = Iap2StatusSubscriptions(wifi = wifi, phoneLists = lists)
            session.authenticated()
            fun checkReply(request: String, expected: String) {
                assertTrue(session.handle(Iap2Csm.Frame(0x4170, hex(request))))
                val reply = session.drain(0).single()
                assertEquals(0x4171, reply.messageId)
                assertArrayEquals("request=$request", hex(expected), reply.body)
                val guard = checkNotNull(session.guardPhoneListReply(reply))
                assertTrue(guard.canStart())
                guard.onWritten?.invoke()
                assertTrue(session.drain(500).isEmpty())
            }
            checkReply("00060003000a", "0005000000")
            checkReply("0005000400", "0005000000")
            checkReply("000600080000", "0005000500")
            checkReply("0006000800010005000401000600030000", "00050000000005000500")
            checkReply("0005000301000400040005000801", "") // malformed control widths
            assertTrue(reads.isEmpty())
            // Only the explicit properties group may cause a read, even with both grants.
            checkReply("00040001000600080001", "00050000010006000200000005000500")
            checkReply("000500040100040006", "00050000000005000501000600070000")
            assertEquals(listOf(setOf(1), setOf(6)), reads)
        }
    }

    @Test fun listSubscriptionKeepsLatestRequestAndStopCancelsDeferredReply() {
        val s = Iap2StatusSubscriptions()
        s.handle(Iap2Csm.Frame(0x4170, hex("00040001")))
        s.handle(Iap2Csm.Frame(0x4170, hex("00040006")))
        assertTrue(s.drain().isEmpty())
        s.authenticated()
        assertArrayEquals(hex("0005000500"), s.drain().single().body)
        s.handle(Iap2Csm.Frame(0x4170, hex("00040001")))
        s.handle(frame(0x4172))
        assertTrue(s.drain().isEmpty())
    }

    @Test fun malformedListRequestCannotGenerateInventedReplyAndDiagnosticsOmitValues() {
        val logs = mutableListOf<String>()
        val s = Iap2StatusSubscriptions(log = logs::add); s.authenticated()
        for (request in listOf("00", "00030001", "00050001", "0004000100")) {
            assertTrue(s.handle(Iap2Csm.Frame(0x4170, hex(request))))
            assertTrue(s.drain().isEmpty())
        }
        s.handle(Iap2Csm.Frame(0x4170, Iap2Csm.string(1,"private-contact")))
        assertArrayEquals(hex("0005000000"), s.drain().single().body)
        assertTrue(logs.any { "0x4171 fields=[0] body_bytes=5" in it })
        assertFalse(logs.any { "private-contact" in it })
    }

    @Test fun authParametersRejectEmptyDuplicateAndTruncatedData() {
        val good=Iap2Csm.param(0,byteArrayOf(1,2))
        assertTrue(Iap2Csm.hasNonEmptyParameter(good,0))
        for(bad in listOf(byteArrayOf(),Iap2Csm.param(0,byteArrayOf()),good+good,good+byteArrayOf(0),good.copyOf(good.size-1)))
            assertFalse(Iap2Csm.hasNonEmptyParameter(bad,0))
    }
}
