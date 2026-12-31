package io.github.hypercar.session

import io.github.hypercar.core.AudioStats
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.VideoStats
import io.github.hypercar.iap2.Iap2Csm
import io.github.hypercar.iap2.Iap2NowPlaying
import io.github.hypercar.iap2.Iap2NowPlayingSession
import io.github.hypercar.iap2.asStringOrNull
import io.github.hypercar.net.PendingInvitation
import org.junit.Assert.*
import org.junit.Test

class EngineEventListenerTest {
    @Test fun queuedTrackAndSamsungFallbackCannotFollowAReplacementRegistrationOrEngine() {
        val gate = EngineCallbackGate()
        val owner = gate.begin()
        var registration = 1
        var pending: java.util.function.BooleanSupplier? = null
        var launches = 0
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onNightMode(night: Boolean) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun prepareSamsungTrack(usage: Int, receivedNs: Long, ticket: Long,
                                             registration: java.util.function.BooleanSupplier?) =
                Runnable { pending = registration; launches++ }
        }
        val listener = EngineEventListener(gate, owner, target)
        val first = gate.trackRegistration { registration == 1 }
        val queued = requireNotNull(listener.prepareSamsungTrack(0xb5, 1, 1, first))
        registration++
        queued.run()
        assertEquals(0, launches)
        val second = gate.trackRegistration { registration == 2 }
        requireNotNull(listener.prepareSamsungTrack(0xb6, 2, 2, second)).run()
        assertEquals(1, launches)
        assertTrue(requireNotNull(pending).asBoolean)
        registration++
        assertFalse(requireNotNull(pending).asBoolean)
        val racing = gate.trackRegistration { gate.begin(); true }
        assertFalse(racing.asBoolean)
        val replacement = gate.trackRegistration { true }
        assertTrue(replacement.asBoolean)
        gate.retire()
        assertFalse(replacement.asBoolean)
    }

    @Test fun lateSourceRetryStillFinishesButCannotBorrowTheNewEnginesHintOwner() {
        val gate = EngineCallbackGate()
        val queued = mutableListOf<() -> Unit>()
        val retries = mutableListOf<Long>()
        val ready = PipelineDiagnostics(active = true, recordAccepted = true, videoChannelReady = true)
        var home = SessionSnapshot(connectionAttemptId = 6, link = LinkState.Connected("BMW", 0), pipeline = ready)
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onNightMode(night: Boolean) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {
                home = home.withMediaStats(VideoStats(frames = frames), AudioStats())
            }
            override fun onCarWithReopenForEngine(attempt: Long, startup: Boolean, ticket: Long, hintOwner: Long) {
                queued += {
                    retries += ticket
                    gate.deliver(hintOwner) { home = home.withCarLifeRefusal(attempt, "system_carlife") }
                }
            }
        }
        val first = EngineEventListener(gate, gate.begin(), target)
        first.onCarWithReopen(6, true, 1)
        val second = EngineEventListener(gate, gate.begin(), target)
        first.onCarWithReopen(6, true, 2)
        queued.removeAt(0)()
        queued.removeAt(0)()
        assertEquals(listOf(1L, 2L), retries)
        assertFalse(home.showCarLifeHelp)
        second.onCarWithReopen(6, true, 3)
        queued.removeAt(0)()
        assertTrue(home.showCarLifeHelp)
        second.onStats(1, 1, 10, false, false)
        assertFalse(home.showCarLifeHelp)

        val third = EngineEventListener(gate, gate.begin(), target)
        home = home.copy(connectionAttemptId = 7).withPipeline(ready.copy(generation = 2))
        second.onCarWithReopen(6, true, 4)
        queued.removeAt(0)()
        assertFalse(home.showCarLifeHelp)
        third.onCarWithReopen(7, true, 5)
        queued.removeAt(0)()
        second.onStats(1, 2, 10, false, false)
        assertTrue(home.showCarLifeHelp)
        third.onStats(1, 1, 10, false, false)
        assertFalse(home.showCarLifeHelp)
    }

    @Test fun retiredCarLifeMetadataAndResetCannotReachANewEngine() {
        val gate = EngineCallbackGate()
        val updates = mutableListOf<String>()
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onCarLifeMedia(json: String, artwork: ByteArray?) { updates.add(json) }
            override fun onCarLifeStatus(status: Int) { updates.add("status=$status") }
        }
        val old = EngineEventListener(gate, gate.begin(), target)
        val current = EngineEventListener(gate, gate.begin(), target)
        current.onCarLifeMedia("current")
        old.onCarLifeMedia("late", byteArrayOf(1))
        old.onCarLifeStatus(1)
        old.onCarLifeMedia("")
        gate.retire()
        current.onCarLifeMedia("retired")
        assertEquals(listOf("current"), updates)
    }

    @Test fun m2ProOldAudioAndStopCannotReachANewProjection() {
        val gate = EngineCallbackGate()
        val packets = mutableListOf<Int>()
        var closes = 0
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onM2ProAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) {
                packets.add(pcm.size)
            }
        }
        val first = gate.begin()
        val old = EngineEventListener(gate, first, target)
        old.onM2ProAudio(false, 48000, 2, ByteArray(4))
        gate.setProjection(first, true)
        assertTrue(gate.bindHeadset(first) { closes++ })
        old.onM2ProAudio(false, 48000, 2, ByteArray(4))
        val second = gate.begin()
        assertEquals(1, closes)
        gate.setProjection(second, true)
        assertFalse(gate.bindHeadset(first) { fail() })
        assertTrue(gate.bindHeadset(second) { closes++ })
        val current = EngineEventListener(gate, second, target)
        old.onM2ProAudio(false, 0, 0, byteArrayOf())
        old.onM2ProAudio(false, 48000, 2, ByteArray(4))
        old.onState("ended", "")
        current.onM2ProAudio(true, 16000, 1, ByteArray(2))
        gate.endConnection { true }
        current.onM2ProAudio(true, 16000, 1, ByteArray(2))
        gate.retire()
        assertEquals(listOf(4, 2), packets)
        assertEquals(2, closes)
    }

    @Test fun nativeReceiptCanPrepareWithoutWaitingForAnEarlierCallback() {
        val gate = EngineCallbackGate()
        val owner = gate.begin()
        var revision = 1
        var executions = 0
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun prepareMediaKey(usage: Int): () -> Unit {
                val expected = revision
                return { if (revision == expected) executions++ }
            }
        }
        try {
            val blocker = workers.submit { gate.deliver(owner) { entered.countDown(); release.await() } }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val listener = EngineEventListener(gate, owner, target)
            val receipt = workers.submit<Runnable> { listener.prepareMediaKeyInput(0xb0026) }
                .get(2, java.util.concurrent.TimeUnit.SECONDS)
            revision++
            release.countDown()
            blocker.get(2, java.util.concurrent.TimeUnit.SECONDS)
            receipt.run()
            assertEquals(0, executions)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun queuedNativePhoneAndScanInputCannotCaptureANewerCallOrTrack() {
        val gate = EngineCallbackGate()
        val owner = gate.begin()
        var revision = 1
        var now = 0L
        val received = mutableListOf<Int>()
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun prepareMediaKey(usage: Int): () -> Unit {
                val expected = revision
                val deadline = now + 1_000
                return { if (expected == revision && now < deadline) received += usage }
            }
        }
        val listener = EngineEventListener(gate, owner, target)
        val oldCall = listener.prepareMediaKeyInput(0xb0026)
        val oldTrack = listener.prepareMediaKeyInput(0xb3)
        revision++ // Same number or track may return, but its revision has changed.
        oldCall.run(); oldTrack.run()
        assertTrue(received.isEmpty())
        val expired = listener.prepareMediaKeyInput(0xb0020)
        now = 1_000
        expired.run()
        assertTrue(received.isEmpty())
        listener.prepareMediaKeyInput(0xb0020).run()
        assertEquals(listOf(0xb0020), received)
        val retired = listener.prepareMediaKeyInput(0xb0026)
        gate.begin()
        retired.run()
        assertEquals(listOf(0xb0020), received)
    }

    @Test fun mediaInputCapturesItsTargetBeforeWaitingForTheCallbackGate() {
        val gate = EngineCallbackGate()
        val owner = gate.begin()
        var call = "first"
        val delivered = mutableListOf<String>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val prepared = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun prepareMediaKey(usage: Int): () -> Unit {
                val expected = call
                prepared.countDown()
                return { if (expected == call) delivered += expected }
            }
        }
        try {
            val blocker = workers.submit {
                gate.deliver(owner) { entered.countDown(); release.await() }
            }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val listener = EngineEventListener(gate, owner, target)
            val key = workers.submit { listener.onMediaKey(0xb0026) }
            assertTrue(prepared.await(2, java.util.concurrent.TimeUnit.SECONDS))
            call = "second"
            release.countDown()
            blocker.get(2, java.util.concurrent.TimeUnit.SECONDS)
            key.get(2, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(delivered.isEmpty())
            listener.onMediaKey(0xb0020)
            assertEquals(listOf("second"), delivered)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }
    @Test fun screenSetupAndReacquisitionPreserveConnectedProjectionUntilSessionExit() {
        val gate = EngineCallbackGate()
        for (exit in listOf("negotiating", "failed", "ended", "error", "stopping")) {
            val owner = gate.begin()
            val target = object : RustCoreBridge.EventListener {
                override fun onState(state: String, detail: String) {
                    if (state == "connected") gate.setProjection(owner, true)
                }
                override fun onLog(line: String) {}
                override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
                override fun onNightMode(night: Boolean) {}
            }
            val listener = EngineEventListener(gate, owner, target)
            listener.onState("activation", "RECORD")
            assertNull(gate.projectionOwner.value)
            listener.onState("connected", "control ready")
            assertEquals(owner, gate.projectionOwner.value)
            repeat(2) {
                for (stage in listOf("SCREEN_SETUP", "VIDEO_CHANNEL_READY")) {
                    listener.onState("activation", stage)
                    assertEquals(stage, owner, gate.projectionOwner.value)
                }
            }
            listener.onState(exit, "")
            assertNull(exit, gate.projectionOwner.value)
        }
    }

    @Test fun retiredEngineCanReportItsCallAudioShutdownWithoutRearmingAudio() {
        val gate = EngineCallbackGate()
        val received = mutableListOf<Pair<String, String>>()
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) { received += state to detail }
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
        }
        val old = EngineEventListener(gate, gate.begin(), target)
        gate.retire()
        old.onState("call_audio_armed", "7 16000")
        old.onState("call_audio_stopping", "7 offer=3")
        assertEquals(listOf("call_audio_stopping" to "7 offer=3"), received)
    }

    @Test fun lateScreenSnapshotsCannotRestoreBufferedBadgeAfterFallbackOrSamePeerReinvite() {
        val gate = EngineCallbackGate()
        var shown = io.github.hypercar.core.PipelineDiagnostics()
        var deliveries = 0
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onPipeline(json: String) {
                deliveries++
                val next = io.github.hypercar.core.PipelineDiagnostics.parse(json)!!
                if (next.canReplace(shown)) shown = next
            }
        }
        fun snapshot(generation: Int, sequence: Int, type: Int?) =
            """{"generation":$generation,"snapshot_sequence":$sequence,"audio_ready":true,"main_audio_stream_type":$type}"""
        val old = EngineEventListener(gate, gate.begin(), target)
        old.onPipeline(snapshot(1, 4, 103))
        assertTrue(shown.audioChannelLabel.contains("mainBuffered"))
        old.onPipeline(snapshot(1, 6, 102))
        old.onPipeline(snapshot(1, 5, 103))
        assertEquals(102L, shown.mainAudioStreamType)
        gate.retire()
        val current = EngineEventListener(gate, gate.begin(), target)
        current.onPipeline(snapshot(2, 1, null))
        old.onPipeline(snapshot(1, 7, 103))
        assertEquals(4, deliveries)
        assertNull(shown.mainAudioStreamType)
        current.onPipeline(snapshot(2, 2, 103))
        assertTrue(shown.audioChannelLabel.contains("mainBuffered"))
    }

    @Test fun oldSamePeerCallbacksCannotConsumeOrResetNewFirstMediaDefaults() {
        val gate = EngineCallbackGate()
        var linkId = 0L
        var linkProfile = ""
        var observingTracks = false
        var state = Iap2NowPlaying(title="real")
        var session: Iap2NowPlayingSession? = null
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean) {
                linkId = id
                linkProfile = profileId
                observingTracks = bmwTracks
                session = Iap2NowPlayingSession({ state }).also { it.authenticated() }
            }
            // Model the bridge's ID gates. The protocol tests separately exercise actual link framing.
            override fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
                receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean, replyGeneration: Long): Boolean {
                if (id != linkId) return false
                Iap2Csm.Parser().offer(bytes).forEach { session?.handle(it) }
                return true
            }
            override fun onIap2Stop(id: Long) { if (id == linkId) session = null }
        }
        val start = Iap2Csm.encode(0x5000,Iap2Csm.group(0,
            Iap2Csm.param(0,byteArrayOf()),Iap2Csm.param(1,byteArrayOf())))
        fun updates(now: Long) = session!!.poll(now, 2048, fileTransferVersion = null)
            .filterIsInstance<Iap2NowPlayingSession.Output.Control>()
        fun fields(now: Long) = Iap2Csm.parseParams(Iap2Csm.parseParams(updates(now).single().body).single().value)
            .associateBy { it.id }
        val old = EngineEventListener(gate,gate.begin(),target)
        old.onIap2Start(11,"same-peer","phone", "audi_mib3"); old.onIap2Ingress(11, 1, start)
        assertTrue(fields(0).containsKey(0))
        val current = EngineEventListener(gate,gate.begin(),target)
        current.onIap2Start(12,"same-peer","phone", "bmw_id85", bmwTracks = true)
        old.onIap2Ingress(11, 1, start); old.onIap2Ingress(12, 1, start)
        current.onIap2Ingress(11, 1, start)
        old.onIap2Stop(11)
        assertTrue(updates(1).isEmpty()) // Old subscriptions cannot consume new initialization.
        current.onIap2Ingress(12, 1, start)
        assertTrue(fields(2).containsKey(0))
        old.onIap2Start(11,"same-peer","phone", "audi_mib3")
        assertEquals("bmw_id85", linkProfile)
        assertTrue(observingTracks)
        old.onIap2Ingress(12, 1, Iap2Csm.encode(0x5002)); old.onIap2Stop(11)
        state = state.copy(title="latest")
        val changed = fields(102)
        assertFalse(changed.containsKey(0)) // Old start/stop cannot reset initialization or stop updates.
        assertEquals("latest",changed.getValue(1).asStringOrNull())
        current.onIap2Ingress(12, 1, start)
        assertFalse(fields(103).containsKey(0))
    }

    @Test fun oldArtworkCallbacksCannotCompleteNewLinkEvenWhenTransferIdIsReused() {
        val gate=EngineCallbackGate()
        var linkId=0L
        var session: io.github.hypercar.iap2.Iap2NowPlayingSession? = null
        val target=object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean) {
                linkId=id
                session=io.github.hypercar.iap2.Iap2NowPlayingSession(initializeArtworkWithEmptyFile=true).also {
                    it.authenticated();it.handle(io.github.hypercar.iap2.Iap2Csm.Frame(0x5000,byteArrayOf()))
                }
            }
            // Model the bridge's ID gate; transport framing is tested in WifiIap2ProtocolTest.
            override fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
                receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean, replyGeneration: Long): Boolean {
                if (id != linkId) return false
                session?.fileResponse(bytes, receivedAtMillis)
                return true
            }
            override fun onIap2Stop(id: Long) { if(id==linkId) session=null }
        }
        fun files(now: Long)=session!!.poll(now, 2048, fileTransferVersion = 2)
            .filterIsInstance<io.github.hypercar.iap2.Iap2NowPlayingSession.Output.File>().map { it.bytes }
        val old=EngineEventListener(gate,gate.begin(),target)
        old.onIap2Start(11,"same-device","phone", "audi_mib3")
        assertEquals(0x80.toByte(),files(0).single()[0])
        val current=EngineEventListener(gate,gate.begin(),target)
        current.onIap2Start(12,"same-device","phone", "audi_mib3")
        assertEquals(0x80.toByte(),files(0).single()[0])
        for(command in listOf(1,5)) {
            val reply=byteArrayOf(0x80.toByte(),command.toByte())
            old.onIap2Ingress(11, 1, reply)
            old.onIap2Ingress(12, 1, reply)
            current.onIap2Ingress(11, 1, reply)
        }
        old.onIap2Stop(11)
        assertTrue(session!!.hasFileWork)
        assertTrue(files(11).isEmpty())
        current.onIap2Ingress(12, 1, byteArrayOf(0x80.toByte(),1), receivedAtMillis = 10)
        assertArrayEquals(byteArrayOf(0x80.toByte(),0xc0.toByte()),files(12).single())
        current.onIap2Ingress(12, 1, byteArrayOf(0x80.toByte(),5), receivedAtMillis = 10)
        assertFalse(session!!.hasFileWork)
    }

    @Test fun samePeerReinviteStartsNewActivationWhileOldListenerKeepsItsOwner() {
        val gate = EngineCallbackGate()
        var activation = ProactiveActivation()
        var wifiId = 0L
        var starts = 0
        val received = mutableListOf<Long>()
        val ingressKinds = mutableListOf<Triple<Boolean, Boolean, Long>>()
        val screenSetupAccepted = mutableListOf<Long>()
        var stopped = false
        val audioTakes = mutableListOf<Boolean>()
        val receiverUi = mutableListOf<String>()
        var activeViewTargets = emptyList<Int>()
        var pending: (() -> Unit)? = null
        val target = object : RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {
                if (state == "failed" || state == "ended") {
                    if (!activation.interceptTerminal(detail)) {
                        val owner = gate.current()
                        pending = { if (gate.isCurrent(owner)) stopped = true }
                    }
                }
                if (state == "stopping") stopped = true
            }
            override fun onReceiverAudioTake(taken: Boolean) { audioTakes += taken }
            override fun onReceiverUi(kind: String, payload: String) { receiverUi += kind }
            override fun onViewAreaChoices(revision: Long, uuid: String, targets: IntArray) {
                activeViewTargets = targets.toList()
            }
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun onIap2Start(id: Long, deviceId: String, deviceName: String, profileId: String, bmwTracks: Boolean) { wifiId = id; starts++ }
            override fun onIap2Ingress(id: Long, ticket: Long, bytes: ByteArray, writtenSynAck: Long,
                receivedAtMillis: Long, eventChannel: Boolean, standalone: Boolean, replyGeneration: Long): Boolean {
                if (wifiId != id) return false
                received += id
                ingressKinds += Triple(eventChannel, standalone, replyGeneration)
                return true
            }
            override fun onIap2ScreenSetupAccepted(id: Long) { if (wifiId == id) screenSetupAccepted += id }
            override fun onIap2Stop(id: Long) { if (wifiId == id) wifiId = 0 }
        }
        class Invite(val host: String)
        val invites = PendingInvitation<Invite>()
        val firstInvite = Invite("172.16.222.97")
        invites.set(firstInvite)
        val old = EngineEventListener(gate, gate.begin(), target)
        old.onIap2Start(11, "phone", "phone", "audi_mib3")
        old.onState("failed", "SETUP 400")
        assertTrue(activation.rejected)
        val nextInvite = Invite(firstInvite.host)
        invites.set(nextInvite) // Arrives while the failed engine is still cleaning up.
        gate.retire()
        assertFalse(invites.discard(firstInvite))
        assertSame(nextInvite, invites.get())
        old.onState("ended", "late EOF during wait")
        old.onIap2Stop(11)
        assertEquals(0L, wifiId)
        activation = ProactiveActivation()
        val current = EngineEventListener(gate, gate.begin(), target)
        current.onIap2Start(12, "phone", "phone", "audi_mib3")
        old.onReceiverAudioTake(true)
        old.onReceiverUi("requestUI", """{"url":"maps:"}""")
        current.onReceiverUi("setLimitedUI", """{"limitedUI":true}""")
        old.onReceiverUi("screenOwned", """{"owned":false}""")
        assertEquals(listOf("setLimitedUI"), receiverUi)
        current.onViewAreaChoices(7L, "Main", intArrayOf(1, 3))
        old.onViewAreaChoices(6L, "Main", intArrayOf())
        assertEquals(listOf(1, 3), activeViewTargets)
        current.onReceiverAudioTake(true)
        old.onReceiverAudioTake(false)
        assertEquals(listOf(true), audioTakes)
        current.onReceiverAudioTake(false)
        assertEquals(listOf(true, false), audioTakes)
        old.onState("failed", "late panic watcher")
        old.onState("ended", "late EOF after reinvite")
        old.onState("stopping", "late cleanup")
        old.onIap2Start(11, "phone", "phone", "audi_mib3")
        old.onIap2Stop(11)
        val lateConfiguration = io.github.hypercar.iap2.Iap2Csm.encode(0x5703)
        assertFalse(old.onIap2Ingress(11, 1, lateConfiguration))
        assertFalse(old.onIap2Ingress(12, 2, lateConfiguration)) // Even a matching link ID cannot bypass the engine owner.
        assertTrue(received.isEmpty())
        assertFalse(current.onIap2Ingress(11, 3, lateConfiguration))
        assertTrue(received.isEmpty())
        assertTrue(current.onIap2Ingress(12, 4, lateConfiguration))
        assertEquals(listOf(12L), received)
        assertFalse(old.onIap2Ingress(12, 5, lateConfiguration, eventChannel = false, standalone = true))
        assertTrue(current.onIap2Ingress(12, 6, lateConfiguration, eventChannel = false, standalone = true, replyGeneration = 3))
        assertEquals(listOf(Triple(true, false, -1L), Triple(false, true, 3L)), ingressKinds)
        old.onIap2ScreenSetupAccepted(11)
        old.onIap2ScreenSetupAccepted(12)
        current.onIap2ScreenSetupAccepted(11)
        assertTrue(screenSetupAccepted.isEmpty())
        current.onIap2ScreenSetupAccepted(12)
        assertEquals(listOf(12L), screenSetupAccepted)
        assertFalse(activation.rejected)
        assertFalse(stopped)
        assertEquals(12L, wifiId)
        assertEquals(2, starts)
        activation.videoReady()
        current.onState("ended", "current EOF")
        assertNotNull(pending) // Current events must still work.
        gate.retire()
        gate.begin()
        pending!!() // A queued cleanup rechecks ownership after another start.
        assertFalse(stopped)
    }
}
