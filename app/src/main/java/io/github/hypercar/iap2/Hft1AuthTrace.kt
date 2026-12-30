package io.github.hypercar.iap2

/** One Wi-Fi challenge. Keep only counts and timing, never the proof or its payload. */
internal class Hft1AuthTrace(
    private val start: Long,
    private val deadline: Long,
    private val session: Int?,
    private val log: (String) -> Unit,
) {
    private var event = 0
    private var control = 0
    private var replies = 0
    private var lastRx: Long? = null
    private var maxQueueMs = 0L
    private var ackMs: Long? = null
    private var lateCount = 0
    private var lateHeader = false

    fun received(isEvent: Boolean, reply: Boolean, arrival: Long, now: Long) {
        if (isEvent) event++ else control++
        if (reply) replies++
        lastRx = arrival - start
        maxQueueMs = maxOf(maxQueueMs, now - arrival)
    }

    fun acknowledged(now: Long) { ackMs = now - start }

    fun finish(outcome: String, now: Long, challenge: String, partial: Boolean) {
        log("HFT1 AUTH result=$outcome elapsed_ms=${now - start} ack_ms=${ackMs ?: "none"} " +
            "event=$event control=$control rtsp_replies=$replies last_rx_ms=${lastRx ?: "none"} " +
            "max_queue_ms=$maxQueueMs partial=$partial $challenge")
    }

    // After expiry no protocol engine is running. A header is only a diagnostic hint.
    // Do not feed a second parser, consume a ticket, send ACKs or reopen the handshake.
    @Synchronized fun afterTimeout(bytes: ByteArray, arrival: Long, isEvent: Boolean) {
        val delay = arrival - deadline
        if (delay !in 1L..10_000L || lateHeader || lateCount >= 32) return
        lateCount++
        fun u8(i: Int) = bytes[i].toInt() and 255
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        val header = bytes.size >= 15 && u16(0) == 0xff5a && u16(2) >= 16 &&
            u8(4) == 0x40 && u8(7) == session && (0..8).sumOf { u8(it) } % 256 == 0 &&
            u16(9) == 0x4040 && u16(11) >= Iap2Csm.HEADER_BYTES && u16(13) == 0xaa03
        if (lateCount > 3 && !header) return
        lateHeader = header
        val source = if (isEvent) "event" else "control"
        log("HFT1 AUTH after_timeout source=$source late_ms=$delay bytes=${bytes.size} aa03_header=$header")
    }
}
