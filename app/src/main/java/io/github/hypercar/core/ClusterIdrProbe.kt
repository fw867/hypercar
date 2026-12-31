package io.github.hypercar.core

import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.session.HyperCarRepo
import java.nio.ByteBuffer

/** Local check of a requested Car+ IDR before transport. Never feeds back into the sender. */
internal object ClusterIdrProbe {
    // Private Sample::Next bit, never taken from a receiver URL.
    const val DIAGNOSE = 0x80
    private const val MAX_BYTES = 1024 * 1024
    private const val BUDGET_MS = 800L
    private val budget = Budget()

    // Shared across encoders so a slow device cannot accumulate decoders on rapid showUI.
    internal class Budget {
        private var busy = false
        private var nextAt = 0L

        @Synchronized fun begin(now: Long): Boolean {
            if (busy || now < nextAt) return false
            busy = true
            return true
        }

        @Synchronized fun end(now: Long, attempted: Boolean) {
            if (attempted) nextAt = now + 10_000L
            busy = false
        }
    }

    // SpikeCaster owns a fresh immutable array per AU. No copying, scanning, codec
    // enumeration, or wait for the decoder on the sampling thread.
    fun offer(bytes: ByteArray, width: Int, height: Int, safe: DisplayRect, card: Long,
              guidance: Long, current: () -> Boolean) {
        if (bytes.size !in 1..MAX_BYTES || width !in 1..2048 || height !in 1..1088) return
        val epoch = HyperCarRepo.diagnosticLogEpoch() ?: return
        val at = SystemClock.elapsedRealtime()
        if (!budget.begin(at)) return
        try {
            Thread({
                var attempted = false
                try {
                    fun live() = HyperCarRepo.instrumentPixelDiagnostics &&
                        HyperCarRepo.diagnosticLogEpoch() == epoch && current()
                    if (!live() || SystemClock.elapsedRealtime() - at >= BUDGET_MS) return@Thread
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                    // Some codecs acknowledge a sync request on a subsequent frame.
                    val idr = parse(bytes) ?: return@Thread
                    attempted = true
                    val report = runCatching { decode(bytes, idr, width, height, safe, at + BUDGET_MS) }
                        .getOrElse { "result=decoder_error type=${it.javaClass.simpleName}" }
                    if (live()) HyperCarRepo.logDiagnostic(
                        "CLUSTER-IDR: local_prewrite carplus card=$card guidance=$guidance bytes=${bytes.size} " +
                            "safe=(${safe.x},${safe.y},${safe.width},${safe.height}) $report " +
                            "elapsed_ms=${SystemClock.elapsedRealtime() - at} receiver_display=unknown", epoch)
                } catch (_: Throwable) {
                    // A retiring session or unavailable diagnostic sink must not end projection.
                } finally {
                    budget.end(SystemClock.elapsedRealtime(), attempted)
                }
            }, "cluster-idr-check").apply {
                isDaemon = true
                start()
            }
        } catch (_: Throwable) {
            budget.end(at, attempted = true)
        }
    }

    internal class Idr(val sps: ByteBuffer, val pps: ByteBuffer, val picture: Int)

    // SpikeCaster may prepend CSD to an Annex-B IDR which already includes SPS/PPS.
    // Match ScreenSender's first parameter pair and preserve all the IDR slices.
    internal fun parse(bytes: ByteArray): Idr? {
        if (bytes.size !in 1..MAX_BYTES) return null
        fun startsAt(i: Int) = i + 2 < bytes.size && bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 &&
            (bytes[i + 2].toInt() == 1 || (bytes[i + 2].toInt() == 0 &&
                i + 3 < bytes.size && bytes[i + 3].toInt() == 1))
        fun prefix(from: Int): Int {
            for (i in from until bytes.size - 2) if (startsAt(i)) return i
            return bytes.size
        }
        var sps: ByteBuffer? = null
        var pps: ByteBuffer? = null
        var start = 0
        if (!startsAt(0)) return null
        while (start < bytes.size) {
            val header = start + if (bytes[start + 2].toInt() == 1) 3 else 4
            if (header + 1 >= bytes.size) return null
            val kind = bytes[header].toInt() and 31
            if (kind == 5) {
                if (startsAt(header + 1)) return null
                return Idr(sps ?: return null, pps ?: return null, start)
            }
            if (kind in 1..4) return null
            val end = prefix(header)
            if ((kind == 7 && sps == null) || (kind == 8 && pps == null)) {
                if (end - header !in 2..8192) return null
                val csd = ByteBuffer.allocate(4 + end - header).apply {
                    putInt(1)
                    put(bytes, header, end - header)
                    flip()
                }
                if (kind == 7) sps = csd else pps = csd
            }
            start = end
        }
        return null
    }

    private fun decode(bytes: ByteArray, idr: Idr, width: Int, height: Int,
                       safe: DisplayRect, deadline: Long): String {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val yuv = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        // Do not contend for hardware codec slots with the main video or either map.
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { item ->
            !item.isEncoder && item.isSoftwareOnly && !item.isHardwareAccelerated &&
                mime in item.supportedTypes && runCatching {
                    val caps = item.getCapabilitiesForType(mime)
                    yuv in caps.colorFormats && caps.videoCapabilities?.isSizeSupported(width, height) == true
                }.getOrDefault(false)
        }?.name ?: return "result=no_software_decoder"
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, yuv)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bytes.size)
            setByteBuffer("csd-0", idr.sps)
            setByteBuffer("csd-1", idr.pps)
        }
        fun remainingUs() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) * 1000L
        if (remainingUs() == 0L) return "result=timeout"
        val decoder = MediaCodec.createByCodecName(name)
        try {
            if (remainingUs() == 0L) return "result=timeout"
            decoder.configure(format, null, null, 0)
            if (remainingUs() == 0L) return "result=timeout"
            decoder.start()
            val input = decoder.dequeueInputBuffer(remainingUs())
            if (input < 0 || remainingUs() == 0L) return "result=input_timeout"
            val size = bytes.size - idr.picture
            checkNotNull(decoder.getInputBuffer(input)).put(bytes, idr.picture, size)
            decoder.queueInputBuffer(input, 0, size, 0L,
                MediaCodec.BUFFER_FLAG_KEY_FRAME or MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val info = MediaCodec.BufferInfo()
            while (remainingUs() > 0) {
                val index = decoder.dequeueOutputBuffer(info, remainingUs())
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return "result=timeout"
                if (index < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val image = decoder.getOutputImage(index) ?: return "result=no_image"
                        image.use {
                            val crop = it.cropRect
                            if (it.format != ImageFormat.YUV_420_888 ||
                                crop.width() != width || crop.height() != height) return "result=unexpected_layout"
                            val y = it.planes[0]
                            val rect = safe.copy(x = safe.x + crop.left, y = safe.y + crop.top)
                            val levels = measure(y.buffer, y.rowStride, y.pixelStride, it.width, it.height, rect)
                                ?: return "result=invalid_region"
                            return "result=decoded safe_center=[$levels]"
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return "result=no_picture"
                } finally {
                    decoder.releaseOutputBuffer(index, false)
                }
            }
            return "result=timeout"
        } finally {
            decoder.release()
        }
    }

    // Raw Y is normally limited range. Report levels only, never classify a dark
    // map as black. Stay in the middle half to exclude the banner and compass.
    internal fun measure(y: ByteBuffer, row: Int, pixel: Int, w: Int, h: Int, safe: DisplayRect): String? {
        if (row <= 0 || pixel <= 0 || w !in 1..4096 || h !in 1..4096 ||
            safe.width !in 1..w || safe.height !in 1..h ||
            safe.x !in 0..w - safe.width || safe.y !in 0..h - safe.height ||
            (w - 1L) * pixel >= row) return null
        val columns = minOf(32, maxOf(1, safe.width / 2))
        val rows = minOf(16, maxOf(1, safe.height / 2))
        var sum = 0
        var low = 255
        var peak = 0
        for (r in 0 until rows) {
            val v = safe.y + (rows + 2 * r + 1) * safe.height / (4 * rows)
            val base = y.position() + v.toLong() * row
            for (c in 0 until columns) {
                val u = safe.x + (columns + 2 * c + 1) * safe.width / (4 * columns)
                val offset = base + u.toLong() * pixel
                if (offset >= y.limit()) return null
                val value = y.get(offset.toInt()).toInt() and 255
                low = minOf(low, value)
                peak = maxOf(peak, value)
                sum += value
            }
        }
        return "meanY=${sum / (columns * rows)},min=$low,peak=$peak,n=${columns * rows}"
    }
}
