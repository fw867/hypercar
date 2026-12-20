package io.github.hypercar.session

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Serial, bounded handoff from native callbacks to the existing log writer. */
internal class MediaDiagnosticLog(
    capacity: Int = 128,
    private val overflowLabel: String = "VIDEO-LOG",
    private val eventClock: (() -> Long)? = null,
    private val write: suspend (String, Long?) -> Unit,
) {
    private sealed interface Entry {
        data class Line(val text: String, val eventWallMs: Long?) : Entry
        data class Barrier(val done: CompletableDeferred<Unit>) : Entry
    }

    private val entries = Channel<Entry>(capacity)
    private val dropped = AtomicInteger()

    fun offer(line: String) {
        tryOffer(line)
    }

    fun tryOffer(line: String): Boolean {
        return tryOffer(line, eventClock?.invoke())
    }

    fun tryOffer(line: String, eventWallMs: Long?): Boolean {
        if (entries.trySend(Entry.Line(line, eventWallMs)).isSuccess) return true
        dropped.incrementAndGet()
        return false
    }

    suspend fun run() {
        for (entry in entries) {
            val overflow = dropped.getAndSet(0)
            if (overflow > 0) write("$overflowLabel: 队列已满，丢弃 $overflow 条诊断", null)
            when (entry) {
                is Entry.Line -> write(entry.text, entry.eventWallMs)
                is Entry.Barrier -> entry.done.complete(Unit)
            }
        }
    }

    suspend fun flush() {
        withTimeoutOrNull(2_000) {
            val done = CompletableDeferred<Unit>()
            entries.send(Entry.Barrier(done))
            done.await()
        }
    }

    companion object {
        fun queuesAuthenticationLine(line: String): Boolean {
            if (line.startsWith("PAIR: ") || line.startsWith("PAIR-EVIDENCE: ") || line.startsWith("AUTH-SETUP: ") ||
                line.startsWith("AIRPLAY: saved receiver signature verified") ||
                line.startsWith("AIRPLAY: ✓ pair-verify 完成")) return true
            if (line.startsWith("HS#")) {
                val message = line.substringAfter(" attempt=", "").substringAfter(' ', "")
                return message.startsWith("MGU-AUTH: ") || message.startsWith("MFi RFCOMM ") ||
                    message.startsWith("iap2 rx=0xaa") || message.startsWith("iap2 tx=0xaa") ||
                    message.startsWith("iap2 MFi 挑战") ||
                    message.substringBefore(' ') in bluetoothAuthEvents && " phase=MFI_EXCHANGE " in message
            }
            if (line.startsWith("WIFI-IAP#")) {
                val message = line.substringAfter(": ", "")
                return message.startsWith("AUTH ") || message.startsWith("FAILED MFi ") ||
                    message.startsWith("READY MFi challenge") || " csm=0xaa0" in message ||
                    message.substringBefore(' ') in wifiAuthEvents &&
                    (" phase=CERTIFICATE " in message || " phase=CHALLENGE " in message)
            }
            return false
        }

        private val bluetoothAuthEvents = setOf("TX", "RX", "WAIT", "MATCH")
        private val wifiAuthEvents = setOf("RX", "QUEUED", "WAIT")

        fun queuesInputLine(line: String): Boolean =
            line.startsWith("AUDIO-LEVEL: ") || line.startsWith("AUDIO-RTP-LEVEL: ") || line.startsWith("AAC-LEVEL: ") ||
                line.startsWith("AUDIO-CLOCK: ") || line.startsWith("AAC-SELFCHECK: ") ||
                line.startsWith("AUDIO-PACING: ") || line.startsWith("AV-CLOCK: ") ||
                line.startsWith("AUDIO: 发包 ") ||
                line.startsWith("CARUI-AUDIO: samples=") ||
                line.startsWith("CARWITH-MEDIA: ") || line.startsWith("CARLIFE-VOICE: ") ||
                line.startsWith("CARWITH-CHANNEL: ") || line.startsWith("CARLINK-AUDIO: ") ||
                line.startsWith("MAIN-FIRST-FRAME: ") ||
                line.startsWith("CARUI-MAP-PERF: ") ||
                line.startsWith("WIFI-RESUME: ") || line.startsWith("CAR-WIFI-RESUME: ") ||
                line.startsWith("BMW-RESUME: ") ||
                line.startsWith("SPIKE: [HyperCar-CarUI] ") || line.startsWith("SPIKE: [CARUI-MAP] ") ||
                line.startsWith("PHONE-HID: ") || line.startsWith("HID-INPUT: ") ||
                line.startsWith("HID-KEY: ") || line.startsWith("HID-LAYOUT: ") ||
                line.startsWith("PHONE-KEY: ") || line.startsWith("VOICE-KEY: ") ||
                line.startsWith("CARWITH-KEY: ") || line.startsWith("CARWITH-TOUCH: ") ||
                line.startsWith("EVENT: HID 报告 ") || line.startsWith("TOUCH: 车机(") ||
                line.startsWith("EVENT: 车机命令 type=hidSendReport（") ||
                line.startsWith("EVENT: 车机命令 type=requestSiri（") ||
                line.startsWith("MEDIA-KEY: ") || line.startsWith("MEDIA-KEY-GATE: ") ||
                line.startsWith("CARUI: console input ") ||
                line.startsWith("CLUSTER: command=") ||
                line.startsWith("IAP2-MEDIA: ") || line.startsWith("iap2 rx=0x6800 non-media/undeclared HID ") ||
                isScopedHidLine(line) ||
                line.startsWith("WIFI-IAP#") && " IAP2-LIBRARY: " in line

        private val iap2HidFrame = Regex("""\b(?:RX|ACK-only) .*\bid=0x680[0-3](?: |$)""")

        private fun isScopedHidLine(line: String): Boolean =
            (line.startsWith("HS#") || line.startsWith("WIFI-IAP#")) &&
                (" IAP2-MEDIA: " in line || " AirPlay HID END " in line ||
                    " iap2 rx=0x6800 non-media/undeclared HID " in line || iap2HidFrame.containsMatchIn(line))

        fun queuesNativeLine(line: String): Boolean = queuesInputLine(line) ||
            line.startsWith("NAV-RECOVERY: ") || line.startsWith("CALL-STATE: ") ||
            line.startsWith("BMW-AUDIO-ROUTE: ") || line.startsWith("AUDIO-QOS: ") ||
            line.startsWith("M2PRO: ") ||
            line.startsWith("VIDEO-FEEDBACK: ") || line.startsWith("VIDEO-QUEUE: ") ||
            line.startsWith("VIDEO-QOS: ") || line.startsWith("VIDEO: reset source ") ||
            line.startsWith("VIDEO: keepAlive written ") || line.startsWith("CLUSTER: keepAlive written ")

        fun queuesM2ProSessionLine(line: String): Boolean =
            line.startsWith("MODES: ") || line.startsWith("SCREEN-LIFECYCLE: ") ||
                (line.startsWith("RTSP#") && ("对端 EOF" in line || "读取失败" in line ||
                    "type=changeModes" in line || "type=requestUI" in line))
    }
}
