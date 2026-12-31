package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2MediaSessionTest {
    @Test fun trackEvidenceRequiresAuthenticationAndValidRegistrationAndDoesNotChangeEdges() {
        val keys = mutableListOf<Int>()
        val session = Iap2MediaSession({}, keys::add)
        session.observeTrackKeys()
        session.identify(listOf(Iap2Messages.HidComponent(1, 1)))
        session.handle(report(1), 90)
        session.handle(start())
        session.handle(report(1), 99)
        assertEquals(Iap2TrackKeys(declared = 1), session.trackKeys)
        session.authenticated()
        assertEquals(Iap2TrackKeys(1, 1, "both", nextAt = 99), session.trackKeys)
        session.handle(report(1), 101)
        assertEquals("none", session.trackKeys!!.observedSince(100))
        session.handle(report(0))
        session.handle(report(2), 102)
        assertEquals("previous", session.trackKeys!!.observedSince(100))
        assertEquals(listOf(0xb5, 0xb6), keys)
        session.handle(frame(0x6803))
        assertEquals(Iap2TrackKeys(declared = 1), session.trackKeys)
        session.restartLink()
        assertEquals(Iap2TrackKeys(declared = 1), session.trackKeys)
        session.handle(start())
        session.handle(start(descriptor = bytes(0)))
        assertEquals(Iap2TrackKeys(declared = 1), session.trackKeys)
        session.reset()
        assertEquals(Iap2TrackKeys(), session.trackKeys)
    }

    @Test fun replacingOneDeviceKeepsOnlyEdgesFromStillRegisteredDevices() {
        val keys = mutableListOf<Int>()
        val session = Iap2MediaSession({}, keys::add)
        session.observeTrackKeys()
        session.identify(listOf(Iap2Messages.HidComponent(1, 1), Iap2Messages.HidComponent(2, 1)))
        session.authenticated()
        session.handle(start(1))
        session.handle(start(2))
        session.handle(report(1, 1), 101)
        session.handle(report(2, 2), 102)
        session.handle(start(1))
        assertEquals("both", session.trackKeys!!.observedSince(100))
        session.handle(start(1, bitmap))
        assertEquals(Iap2TrackKeys(2, 2, "both", previousAt = 102), session.trackKeys)
        session.handle(frame(0x6803, 2))
        session.handle(start(2))
        assertEquals(Iap2TrackKeys(2, 2, "both"), session.trackKeys)
        assertEquals(listOf(0xb5, 0xb6), keys)
    }

    @Test fun deferredBluetoothReportKeepsItsFirstIngressAcrossWifiReconnect() {
        var boundary = 0L
        val keys = mutableListOf<Int>()
        val session = Iap2MediaSession({}, keys::add)
        session.observeTrackKeys { boundary }
        session.identify(listOf(Iap2Messages.HidComponent(1, 1)))
        session.handle(start())
        session.handle(report(1).apply { trackIngressOrder = 12L }, 101)
        boundary = 12L
        session.authenticated()
        assertEquals(Iap2TrackKeys(1, 1, "both"), session.trackKeys)
        session.handle(report(1).apply { trackIngressOrder = 13L }, 102)
        assertEquals(Iap2TrackKeys(1, 1, "both", nextAt = 102), session.trackKeys)
        assertEquals(listOf(0xb5), keys)
    }

    @Test fun bluetoothBoundaryPrecedesChannelPublicationAndRevokesOnlyQueuedTrackKeys() {
        val socket = RfcommTransport(java.io.Closeable {})
        val events = mutableListOf<Pair<Int, () -> Boolean>>()
        val session = Iap2MediaSession({}, { usage, _, current -> events += usage to current })
        session.observeTrackKeys { socket.trackIngressBoundary }
        session.identify(listOf(Iap2Messages.HidComponent(1, 1)))
        session.authenticated()
        session.handle(start(1, bitmap))
        socket.noteRead(11)
        session.handle(report(5).apply { trackIngressOrder = 1 })
        assertEquals(listOf(0xb0, 0xb5), events.map { it.first })
        assertTrue(events.all { it.second() })
        socket.markTrackBoundary()
        assertTrue(events.first().second())
        assertFalse(events.last().second())
        socket.noteRead(5)
        session.handle(report(0).apply { trackIngressOrder = 11 })
        session.handle(report(9).apply { trackIngressOrder = 11 })
        session.handle(report(8).apply { trackIngressOrder = 12 })
        assertEquals(listOf(0xb0, 0xb5, 0xb0, 0xb6), events.map { it.first })
        assertTrue(events.last().second())
    }

    @Test fun playAndPauseOnlyDeviceDoesNotEstablishTrackKeys() {
        val keys = mutableListOf<Int>()
        val session = Iap2MediaSession({}, keys::add)
        session.observeTrackKeys()
        session.identify(listOf(Iap2Messages.HidComponent(1, 1)))
        session.authenticated()
        session.handle(start(descriptor = bytes(5, 12, 9, 0xcd, 0x75, 1, 0x95, 1, 0x81, 2)))
        session.handle(report(1))
        assertEquals(listOf(0xcd), keys)
        assertEquals(Iap2TrackKeys(1, 1), session.trackKeys)
        assertNull(identified(mutableListOf()).trackKeys)
    }

    @Test fun bluetoothObserverCannotOutliveItsPeerAttemptOrSocket() {
        val transport = RfcommTransport(java.io.Closeable {})
        val snapshot = Iap2TrackKeys(1, 1, "both")
        transport.trackObserver = { peer -> snapshot.takeIf { peer == "target" } }
        transport.sessionSteps(null, RfcommStamp(7, 0), { true }) { _, _ -> }
        assertSame(snapshot, transport.trackKeys("target", 7))
        assertNull(transport.trackKeys("other", 7))
        assertNull(transport.trackKeys("target", 8))
        transport.trackObserver = { transport.restartEndpointSource(); snapshot }
        assertNull(transport.trackKeys("target", 7))
        transport.trackObserver = { snapshot }
        assertSame(snapshot, transport.trackKeys("target", 7))
        transport.markLocalStop()
        assertNull(transport.trackKeys("target", 7))
    }

    @Test fun scanHoldSurvivesAnotherComponentReleaseAndEndsOnReset() {
        val events = mutableListOf<Pair<Int, () -> Boolean>>()
        val session = Iap2MediaSession({}, { usage, _, current -> events += usage to current })
        session.identify(listOf(Iap2Messages.HidComponent(1, 1), Iap2Messages.HidComponent(2, 1)))
        session.authenticated()
        val descriptor = byteArrayOf(5, 12, 9, 1, 0xa1.toByte(), 1, 9, 0xb3.toByte(), 9, 0xb4.toByte(),
            0x15, 0, 0x25, 1, 0x75, 1, 0x95.toByte(), 2, 0x81.toByte(), 2, 0x75, 6, 0x95.toByte(), 1,
            0x81.toByte(), 1, 0xc0.toByte())
        fun start(id: Int) = session.handle(Iap2Csm.Frame(0x6800, Iap2Csm.u16(0, id) + Iap2Csm.param(4, descriptor)))
        fun report(id: Int, value: Int) = session.handle(Iap2Csm.Frame(0x6802,
            Iap2Csm.u16(0, id) + Iap2Csm.param(1, byteArrayOf(value.toByte()))))
        start(1); start(2)
        report(1, 1); report(1, 1); report(2, 1)
        assertEquals(listOf(0xb3), events.map { it.first })
        session.handle(Iap2Csm.Frame(0x6803, Iap2Csm.u16(0, 1)))
        assertTrue(events.single().second())
        report(2, 0)
        assertEquals(listOf(0xb3, 0x100b3), events.map { it.first })
        assertFalse(events.first().second())
        report(2, 2)
        session.restartLink()
        assertEquals(listOf(0xb3, 0x100b3, 0xb4, 0x100b4), events.map { it.first })
        assertFalse(events[2].second())
    }
    private fun bytes(vararg values: Int) = values.map(Int::toByte).toByteArray()
    private val array = bytes(0x05,0x0c,0x09,1,0xa1,1,0x15,0,0x25,3,0x09,0,0x09,0xb5,0x09,0xb6,0x09,0xcd,0x75,8,0x95,1,0x81,0,0xc0)
    private val bitmap = bytes(0x05,0x0c,0x09,1,0xa1,1,0x15,0,0x25,1,0x75,1,0x95,4,0x09,0xb0,0x09,0xb1,0x09,0xb5,0x09,0xb6,0x81,2,0x75,4,0x95,1,0x81,3,0xc0)
    private fun frame(id: Int, component: Int = 1, vararg body: ByteArray) =
        Iap2Csm.Frame(id, Iap2Csm.u16(0, component) + body.fold(byteArrayOf()) { a,b -> a+b })
    private fun start(component: Int = 1, descriptor: ByteArray = array) = frame(0x6800, component,
        Iap2Csm.u16(1, 0x1234), Iap2Csm.u16(2, 7), Iap2Csm.param(4, descriptor))
    private fun report(value: Int, component: Int = 1) = frame(0x6802, component, Iap2Csm.param(1, bytes(value)))
    private fun identified(keys: MutableList<Int>, ready: Boolean = true): Iap2MediaSession =
        Iap2MediaSession({}, keys::add).also { it.identify(listOf(Iap2Messages.HidComponent(1,1), Iap2Messages.HidComponent(2,1))); if (ready) it.authenticated() }

    @Test fun undeclaredHidIsDiagnosedWithoutInterpretingItAsMedia() {
        val keys = mutableListOf<Int>(); val logs = mutableListOf<String>()
        val session = Iap2MediaSession(logs::add, keys::add)
        session.identify(listOf(Iap2Messages.HidComponent(1, 1))); session.authenticated()
        assertFalse(session.handle(report(1, 7)))
        assertTrue(keys.isEmpty())
        assertTrue(logs.any { "component=7" in it && "undeclared-component" in it })
    }

    // Catches the former permanent 96-line silence and counts replay separately from ingress.
    @Test fun diagnosticsRemainBoundedAndRecoverWithCumulativeCountsAfterIdle() {
        var now = 0L
        val logs = mutableListOf<String>(); val keys = mutableListOf<Int>()
        val session = Iap2MediaSession(logs::add, keys::add, { now })
        session.identify(listOf(Iap2Messages.HidComponent(1, 1)))
        session.handle(start()); session.authenticated()
        repeat(1000) { session.handle(report(1)) }
        assertEquals(listOf(0xb5), keys)
        assertTrue(logs.size < 30)
        now = 10_000; session.diagnosticsTick()
        val summary = logs.last()
        assertTrue(summary.contains("reports=1000"))
        assertTrue(summary.contains("starts=1"))
        assertTrue(summary.contains("registered=1"))
        val count = logs.size
        repeat(1000) { session.diagnosticsTick() }
        assertEquals(count, logs.size)
        now = 20_000; session.diagnosticsTick()
        assertEquals(count + 1, logs.size)
    }

    @Test fun malformedReportsExplainRejectionWithoutChangingHeldEdges() {
        val logs = mutableListOf<String>(); val keys = mutableListOf<Int>()
        val session = Iap2MediaSession(logs::add, keys::add)
        session.identify(listOf(Iap2Messages.HidComponent(1, 1))); session.authenticated()
        session.handle(start()); session.handle(frame(0x6802, 1, Iap2Csm.param(1, byteArrayOf())))
        session.handle(report(1))
        assertEquals(listOf(0xb5), keys)
        assertTrue(logs.any { "short-report" in it && "bytes=0" in it })
    }

    private val voice = bytes(0x05,0x0c,0x09,1,0xa1,1,0x15,0,0x25,1,0x75,1,0x95,1,0x09,0xcf,0x81,2,0xc0)
    @Test fun voiceEdgesAreAuthenticatedDeduplicatedAndReleasedOnStopOrResync() {
        val keys=mutableListOf<Int>();val s=identified(keys,false)
        s.handle(start(descriptor=voice));s.handle(report(1));assertTrue(keys.isEmpty())
        s.authenticated();s.handle(report(1));s.handle(report(0));s.handle(report(0));s.handle(report(1))
        s.handle(frame(0x6803));s.handle(report(1))
        assertEquals(listOf(0xcf,0x100cf,0xcf,0x100cf),keys)
        s.handle(start(descriptor=voice));s.handle(report(1));s.restartLink();s.handle(report(1))
        assertEquals(listOf(0xcf,0x100cf),keys.takeLast(2))
    }
    @Test fun voiceComponentsAndReportIdsDoNotReleaseEachOthersHeldPress() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start(1,voice));s.handle(start(2,voice));s.handle(report(1,1));s.handle(report(1,2))
        s.handle(report(0,1));assertEquals(listOf(0xcf),keys)
        s.handle(frame(0x6803,2));assertEquals(listOf(0xcf,0x100cf),keys)
        val id1=voice.copyOfRange(0,6)+bytes(0x85,1)+voice.copyOfRange(6,voice.size)
        val id2=bytes(0x85,2,0x09,0xcf,0x81,2)
        val decoder=ConsumerReport.parse(id1.dropLast(1).toByteArray()+id2+bytes(0xc0))!!
        assertEquals(listOf(0xcf),decoder.report(bytes(1,1)))
        decoder.report(bytes(2,1));assertTrue(decoder.report(bytes(1,0)).isEmpty())
        assertEquals(listOf(0x100cf),decoder.report(bytes(2,0)))
    }
    @Test fun malformedOrUndeclaredVoiceReportsCannotWakeOrRelease() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start(descriptor=voice));s.handle(report(1))
        s.handle(frame(0x6802,1,Iap2Csm.param(1,byteArrayOf())))
        s.handle(report(0,3));assertEquals(listOf(0xcf),keys)
        s.handle(start(descriptor=bitmap));assertEquals(listOf(0xcf,0x100cf),keys)
        s.handle(report(4));assertEquals(0xb5,keys.last())
    }

    @Test fun actualBmwComponentIsParsedSeparatelyFromAirplayUuid() {
        val body=Iap2Csm.group(0x12,Iap2Csm.u16(0,1),Iap2Csm.string(1,"CinemoHIDComponent"),Iap2Csm.u8(2,1))
        assertEquals(listOf(Iap2Messages.HidComponent(1,1)),Iap2Messages.parseIdentification(body).hidComponents)
        assertTrue(Iap2Messages.parseIdentification(body+body).hidComponents.isEmpty()) // Duplicate identities are ambiguous.
        assertTrue(Iap2Messages.parseIdentification(Iap2Csm.group(0x12,Iap2Csm.u8(0,1),Iap2Csm.u8(2,1))).hidComponents.isEmpty())
    }
    @Test fun parameterOneIsReportAndComponentOneIsNeverTreatedAsTheKey() {
        val keys=mutableListOf<Int>(); val s=identified(keys)
        assertTrue(s.handle(start()))
        s.handle(report(1));s.handle(report(1));s.handle(report(0));s.handle(report(2))
        assertEquals(listOf(0xb5,0xb6),keys)
    }
    @Test fun deferredSkipsKeepTheOriginalReceiptAndRestartDropsQueuedReports() {
        val keys = mutableListOf<Pair<Int, Long>>()
        val session = Iap2MediaSession({}, { usage, received, current ->
            if (current()) keys += usage to received
        })
        session.identify(listOf(Iap2Messages.HidComponent(1,1)))
        session.handle(start())
        session.handle(report(2), 10L)
        session.restartLink()
        session.handle(start())
        session.handle(report(1), 20L)
        session.handle(report(0), 30L)
        session.handle(report(1), 40L)
        session.authenticated()
        session.handle(report(0), 50L)
        session.handle(report(2), 60L)
        assertEquals(listOf(0xb5 to 20L, 0xb5 to 40L, 0xb6 to 60L), keys)
    }

    @Test fun registrationAndKeysAreDeferredUntilAuthenticationFinishes() {
        val keys=mutableListOf<Int>(); val s=identified(keys,false)
        s.handle(start());s.handle(report(1));assertTrue(keys.isEmpty());assertEquals(0,s.registeredCount)
        s.authenticated();assertEquals(listOf(0xb5),keys);assertEquals(1,s.registeredCount)
    }
    @Test fun preIdentificationHidCannotEscapeOrInventMediaCapability() {
        val keys=mutableListOf<Int>();val s=Iap2MediaSession({},keys::add)
        s.handle(start());s.handle(report(1));s.identify(emptyList());s.authenticated()
        assertTrue(keys.isEmpty());assertEquals(0,s.registeredCount)
    }
    @Test fun keyboardOrUndeclaredComponentIsNotReinterpretedAsMedia() {
        val keys=mutableListOf<Int>();val s=Iap2MediaSession({},keys::add)
        s.identify(listOf(Iap2Messages.HidComponent(1,0)));s.authenticated()
        assertFalse(s.handle(start()));assertFalse(s.handle(report(1)));assertTrue(keys.isEmpty())
    }
    @Test fun componentsHaveIndependentPressedStateAndStopRequiresNewRegistration() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start(1));s.handle(start(2));s.handle(report(1,1));s.handle(report(1,2))
        s.handle(frame(0x6803,1));s.handle(report(0,1));s.handle(report(1,1));s.handle(report(1,2))
        assertEquals(listOf(0xb5,0xb5),keys)
        s.handle(start(1));s.handle(report(1,1));assertEquals(3,keys.size)
    }
    @Test fun duplicateRegistrationRetainsEdgesButChangedDescriptorResetsThem() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start());s.handle(report(1));s.handle(start());s.handle(report(1))
        assertEquals(listOf(0xb5),keys)
        s.handle(start(descriptor=bitmap));s.handle(report(4));assertEquals(listOf(0xb5,0xb5),keys)
    }
    @Test fun resyncAndReidentificationClearOldRegistrations() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start());s.handle(report(1));s.restartLink();s.handle(report(1));assertEquals(1,keys.size)
        s.handle(start());s.handle(report(1));assertEquals(2,keys.size)
        s.identify(emptyList());assertFalse(s.handle(report(2)));assertEquals(2,keys.size)
        s.reset();s.handle(start());s.handle(report(1));s.authenticated();assertEquals(2,keys.size)
    }
    @Test fun identicalLateIdentityDoesNotDiscardRegistrationOrDuplicateHeldKey() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start());s.handle(report(1))
        s.identify(listOf(Iap2Messages.HidComponent(1,1),Iap2Messages.HidComponent(2,1)))
        s.handle(report(1));s.handle(report(0));s.handle(report(2))
        assertEquals(listOf(0xb5,0xb6),keys)
    }

    @Test fun malformedStartReportAndDescriptorNeverGuessNextTrack() {
        val keys=mutableListOf<Int>();val s=identified(keys)
        s.handle(start());s.handle(frame(0x6802,1,Iap2Csm.param(9,bytes(1))))
        s.handle(frame(0x6802,1,Iap2Csm.param(1,bytes(1)),Iap2Csm.param(1,bytes(2))))
        s.handle(report(4));assertTrue(keys.isEmpty())
        s.handle(start(descriptor=bytes(0xff)));assertEquals(0,s.registeredCount)
        s.handle(Iap2Csm.Frame(0x6802,Iap2Csm.u16(0,1)+bytes(0,1,0,1)))
        assertTrue(keys.isEmpty())
    }
    @Test fun reportIdsPaddingAndLogicalMinimumAreNotKeyValues() {
        val d=bytes(0x05,0x0c,0x09,1,0xa1,1,0x85,7,0x75,8,0x95,1,0x81,3,0x15,1,0x25,2,
            0x19,0xb5,0x29,0xb6,0x75,8,0x95,1,0x81,0,0xc0)
        val p=ConsumerReport.parse(d)!!
        assertTrue(p.report(bytes(6,1,1)).isEmpty());assertTrue(p.report(bytes(7,1)).isEmpty())
        assertEquals(listOf(0xb5),p.report(bytes(7,255,1)))
        assertTrue(p.report(bytes(7,0,1)).isEmpty())
        assertTrue(p.report(bytes(7,0,0)).isEmpty())
        assertEquals(listOf(0xb6),p.report(bytes(7,0,2)))
    }
    @Test fun allDescriptorPrefixesAndMalformedSizesAreBounded() {
        for (size in array.indices) ConsumerReport.parse(array.copyOf(size))
        assertNull(ConsumerReport.parse(bytes(0x75,255,0x95,255,0x81,2)))
        assertNull(ConsumerReport.parse(ByteArray(4097)))
        assertNull(ConsumerReport.parse(bytes(0xfe,255)))
    }
    @Test fun authenticationQueueIsBoundedAndDoesNotDispatchUntilRegistered() {
        val keys=mutableListOf<Int>();val logs=mutableListOf<String>();val s=Iap2MediaSession(logs::add,keys::add)
        s.identify(listOf(Iap2Messages.HidComponent(1,1)))
        repeat(1000){s.handle(report(1))};s.handle(start());s.authenticated()
        assertTrue(keys.isEmpty());assertEquals(0,s.registeredCount);assertTrue(logs.size<=96)
        s.handle(start());s.handle(report(1));assertEquals(listOf(0xb5),keys)
    }
    @Test fun globalPushPopAndUnsupportedAcBackNeverBecomeTrackKeys() {
        val d=bytes(0x05,0x0c,0x09,1,0xa1,1,0x75,1,0x95,1,0xa4,0x05,1,0x09,1,0x81,3,0xb4,
            0x0a,0x24,2,0x81,2,0x09,0xb5,0x81,2,0xc0)
        val p=ConsumerReport.parse(d)!!
        assertTrue(p.report(bytes(2)).isEmpty()) // AC Back only.
        assertEquals(listOf(0xb5),p.report(bytes(6)))
    }

    @Test fun bmwId85CinemoHidDescriptorSupportsMuteAndKeepsDiscretePause() {
        // Exact 58-byte MediaPlaybackRemote descriptor from BMW ID8.5 libNmeIAP.so (CinemoHIDComponent).
        val bmwId85 = bytes(
            0x05, 0x0c, 0x09, 0x01, 0xa1, 0x01, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x08, 0x09, 0xcd, 0x09, 0xb0, 0x09, 0xb1, 0x09, 0xb5, 0x09, 0xb6, 0x09, 0xbe, 0x09, 0xca, 0x09, 0xcb, 0x81, 0x02,
            0x75, 0x01, 0x95, 0x08, 0x09, 0xe2, 0x09, 0xe9, 0x09, 0xea, 0x09, 0xb9, 0x09, 0xbc, 0x0a, 0x5b, 0x02, 0x0a, 0x5c, 0x02, 0x0a, 0x62, 0x02, 0x81, 0x02,
            0xc0,
        )
        val keys = mutableListOf<Int>()
        val s = identified(keys)
        assertTrue(s.handle(start(descriptor = bmwId85)))
        // Byte 1 bit 0 = Consumer Mute (0xE2) sent on BMW volume/mute knob press.
        s.handle(frame(0x6802, 1, Iap2Csm.param(1, bytes(0x00, 0x01))))
        s.handle(frame(0x6802, 1, Iap2Csm.param(1, bytes(0x00, 0x00))))
        // Byte 0 bit 0 = 0xCD, bit 2 = 0xB1 (stays discrete because 0xCD is declared), bit 3 = 0xB5.
        s.handle(frame(0x6802, 1, Iap2Csm.param(1, bytes(0x01, 0x00))))
        s.handle(frame(0x6802, 1, Iap2Csm.param(1, bytes(0x04, 0x00))))
        s.handle(frame(0x6802, 1, Iap2Csm.param(1, bytes(0x08, 0x00))))
        assertEquals(listOf(0xe2, 0xcd, 0xb1, 0xb5), keys)
    }

    @Test fun iap2PauseWithoutToggleMarksFallbackOnlyWhenNoComponentDeclaresCd() {
        val keys = mutableListOf<Int>()
        val s = identified(keys)
        // bitmap declares 0xB0, 0xB1, 0xB5, 0xB6 and omits 0xCD.
        assertTrue(s.handle(start(descriptor = bitmap)))
        s.handle(report(2))
        assertEquals(listOf(io.github.hypercar.carui.CarMediaKeys.PAUSE_NO_TOGGLE), keys)
    }
}
