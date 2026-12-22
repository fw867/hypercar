package io.github.hypercar.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDiagnosticLogTest {
    private fun logQueue(
        capacity: Int,
        eventClock: () -> Long = System::currentTimeMillis,
        write: suspend (String, Long?) -> Unit,
    ) = AsyncLogQueue(diagnosticCapacity = capacity, clock = eventClock, onFailure = { throw it }) { batch ->
        batch.forEach { write(it.text, it.eventWallMs) }
    }

    @Test fun realtimeAndReconnectDiagnosticsUseTheBackgroundWriter() {
        for (line in listOf("AUDIO-PACING: RTSP#1 reason=retired", "AV-CLOCK: RTSP#1", "WIFI-RESUME: 恢复监听",
            "CAR-WIFI-RESUME: ctrl_submitted=true", "BMW-RESUME: stage=ctrl_publish_retry",
            "SPIKE: [CARUI-MAP] fps=30", "SPIKE: [HyperCar-CarUI] first frame")) {
            assertTrue(line, MediaDiagnosticLog.queuesInputLine(line))
        }
    }

    @Test fun clockAndAacSelfcheckDiagnosticsKeepScopeAndEventTimeWithoutWaitingForDisk() = runTest {
        val lines = listOf("AUDIO-CLOCK: RTSP#7 stream=42 generation=1",
            "AAC-SELFCHECK: RTSP#7 stream=42 generation=1 probe=3",
            "AUDIO-CLOCK: RTSP#8 stream=50 generation=0")
        lines.forEach { assertTrue(it, MediaDiagnosticLog.queuesNativeLine(it)) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var now = 1000L
        val written = mutableListOf<Pair<String, Long?>>()
        val sink = logQueue(capacity = 1, eventClock = { now }) { text, at ->
            entered.complete(Unit)
            release.await()
            written += text to at
        }
        val log = MediaDiagnosticLog(sink)
        assertTrue(log.tryOffer(lines[0]))
        backgroundScope.launch { sink.run() }
        entered.await()
        now = 2000L
        assertTrue(log.tryOffer(lines[1]))
        assertFalse(log.tryOffer(lines[2]))
        assertTrue(written.isEmpty())
        now = 9000L
        release.complete(Unit)
        sink.flush()
        assertEquals(listOf(lines[0] to 1000L, lines[1] to 2000L), written.filter { it.first in lines })
    }

    @Test fun audioLevelsUseABoundedQueueAndPreserveEventTimeWhileDiskWritingIsBlocked() = runTest {
        val messages = listOf("AUDIO-LEVEL: RTSP#1 stream=Some(2)", "AAC-LEVEL: RTSP#1 generation=3",
            "CARWITH-CHANNEL: MEDIA windowRmsDbfs=-20.0",
            "CARLINK-AUDIO: RTSP#3 streamConnectionID=4 gapMaxUs=90000 zeroFillFrames=52",
            "AUDIO-RTP-LEVEL: RTSP#1 stream=Some(2) type=100 rate=48000 packets=20")
        messages.forEach {
            assertTrue(it, MediaDiagnosticLog.queuesNativeLine(it))
            assertTrue(it, MediaDiagnosticLog.queuesInputLine(it))
        }
        var clock = 1_000L
        val writerStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<Pair<String, Long?>>()
        val sink = logQueue(capacity = 2, eventClock = { clock }) { line, at ->
            writerStarted.complete(Unit)
            release.await()
            written += line to at
        }
        val queue = MediaDiagnosticLog(sink)
        assertTrue(queue.tryOffer(messages[0]))
        backgroundScope.launch { sink.run() }
        writerStarted.await()
        clock = 1_010L
        assertTrue(queue.tryOffer(messages[1]))
        assertTrue(queue.tryOffer(messages[3], eventWallMs = 1_004L))
        assertFalse(queue.tryOffer(messages[0]))
        assertTrue(written.isEmpty())
        clock = 2_000L
        release.complete(Unit)
        sink.flush()
        assertEquals(listOf(messages[0] to 1_000L, messages[1] to 1_010L, messages[3] to 1_004L),
            written.filter { it.first in messages })
    }

    @Test fun aStalledWriterDoesNotBlockProducersAndExportWaitsForAcceptedLines() = runTest {
        val enteredWriter = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lines = mutableListOf<String>()
        val sink = logQueue(capacity = 2) { line, _ ->
            enteredWriter.complete(Unit)
            release.await()
            lines.add(line)
        }
        val log = MediaDiagnosticLog(sink)
        val first = "PHONE-HID: first"
        val second = "HID-INPUT: second"
        val third = "PHONE-KEY: dropped source=system-carlife"
        assertTrue(MediaDiagnosticLog.queuesNativeLine(first))
        assertTrue(MediaDiagnosticLog.queuesNativeLine(second))
        assertTrue(MediaDiagnosticLog.queuesNativeLine(third))
        assertFalse(MediaDiagnosticLog.queuesNativeLine("ID9-150: RTSP#7 CSeq=3 feedback cancelled mono_ms=110 elapsed_ms=8"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("EVENT: 车机命令 type=hidSendReport（首次）source=event"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("TOUCH: 车机(123,456)"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("IAP2-MEDIA: StartHID"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("HS#5 +100ms attempt=2 IAP2-MEDIA: StartHID"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("WIFI-IAP#2: RX phase=READY id=0x6802 body=6B"))
        assertFalse(MediaDiagnosticLog.queuesInputLine("WIFI-IAP#2: RX phase=READY id=0x1d01 body=6B"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("MEDIA-KEY-GATE: result=voice-forward"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("CARUI: console input BACK display=2 failed"))
        assertFalse(MediaDiagnosticLog.queuesNativeLine("EVENT: 车机命令 type=forceKeyFrame（首次）source=event"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("M2PRO: control=RTSP#1 event=RTSP#2 opened"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("M2PRO: control=RTSP#1 event=RTSP#2 closed cause=peer_eof"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("M2PRO: control=RTSP#1 screen update"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("BMW-AUDIO-ROUTE: control=RTSP#1 changeModes ack=written"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("NAV-RECOVERY: RTSP#1 type=101 feedbackPoll=1"))
        assertTrue(MediaDiagnosticLog.queuesInputLine("MAIN-FIRST-FRAME: trace=3 stage=encoder_key"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("MAIN-FIRST-FRAME: trace=3 stage=tcp_written"))
        assertTrue(MediaDiagnosticLog.queuesNativeLine("CALL-STATE: RTSP#1 phase=phone_clear ack=accepted"))
        log.offer(first)
        backgroundScope.launch { sink.run() }
        enteredWriter.await()
        log.offer(second)
        log.offer(third)
        log.offer("PHONE-HID: overflow")
        assertEquals(emptyList<String>(), lines)
        release.complete(Unit)
        sink.flush()
        assertEquals(listOf(first, second, third), lines.filterNot { it.startsWith("VIDEO-LOG:") })
        assertEquals(1, lines.count { it == "VIDEO-LOG: 队列已满，丢弃 1 条诊断" })
    }

    @Test fun authenticationLogsKeepTheirEventTimeWhenTheWriterStalls() = runTest {
        val writerStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<Pair<String, Long?>>()
        var wallTime = 1_000L
        val sink = logQueue(capacity = 1, eventClock = { wallTime }) { line, at ->
            writerStarted.complete(Unit)
            release.await()
            written += line to at
        }
        val queue = MediaDiagnosticLog(sink, AsyncLogQueue.Source.AUTH)
        val first = "HS#4 +20ms attempt=7 MGU-AUTH: AA03 signature=verified"
        val second = "WIFI-IAP#2: AUTH AA02 write confirmed"
        assertTrue(queue.tryOffer(first))
        backgroundScope.launch { sink.run() }
        writerStarted.await()
        wallTime = 1_021L
        assertTrue(queue.tryOffer(second))
        assertFalse(queue.tryOffer("AUTH-SETUP: overflow"))
        assertTrue(written.isEmpty())
        wallTime = 2_000L
        release.complete(Unit)
        sink.flush()
        assertEquals(listOf(first to 1_000L, second to 1_021L), written.filterNot { it.first.startsWith("AUTH-LOG:") })
        assertEquals(1, written.count { it.first.startsWith("AUTH-LOG:") })
    }

    @Test fun pairingAndChallengeTracesUseTheAuthenticationQueue() {
        for (message in listOf(
            "PAIR: receiver key RTSP#2 stage=before_pairing", "PAIR-EVIDENCE: 本车凭证=true",
            "AIRPLAY: saved receiver signature verified", "AUTH-SETUP: stage=certificate_chain result=verified",
            "HS#4 +20ms attempt=7 MGU-AUTH: AA03 signature=verified",
            "HS#4 +20ms attempt=7 iap2 rx=0xaa03 signature=verified",
            "HS#4 +20ms attempt=7 TX phase=MFI_EXCHANGE id=0xaa05",
            "HS#4 +20ms attempt=7 MFi RFCOMM written id=0xaa05 seq=12",
            "WIFI-IAP#2: AUTH AA02 write confirmed", "WIFI-IAP#2: AUTH AA03 deferred reason=await_aa02_write",
            "WIFI-IAP#2: QUEUED phase=CHALLENGE id=0xaa05",
            "WIFI-IAP#2: control POST written CSeq=18 seq=12 csm=0xaa05 frameBytes=16",
        )) assertTrue(message, MediaDiagnosticLog.queuesAuthenticationLine(message))
        for (message in listOf("PAIR-RESET: cleared", "HS#4 +20ms attempt=7 RX phase=READY id=0x6802",
            "WIFI-IAP#2: control POST written CSeq=18 seq=12 csm=0x5702 frameBytes=16")) {
            assertFalse(message, MediaDiagnosticLog.queuesAuthenticationLine(message))
        }
    }
}
