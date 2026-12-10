package io.github.hypercar.core

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface
import io.github.hypercar.settings.HardwareVideoSupport
import io.github.hypercar.settings.VideoHardwareCapabilities
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Semaphore

internal fun <T> rankTranscodeComponents(candidates: Sequence<T>, supportFor: (T) -> HardwareVideoSupport): List<T> =
    candidates.map { it to supportFor(it) }
        .filter { (_, support) -> support != HardwareVideoSupport.UNSUPPORTED }
        .sortedByDescending { (_, support) -> support }
        .map { (component, _) -> component }
        .toList()

internal class TranscodeHardwareUnavailable(detail: String, cause: Throwable? = null) : IllegalStateException(detail, cause)

internal fun <T> startTranscodeComponents(
    encoders: List<T>, decoders: List<T>, isOpen: () -> Boolean,
    startEncoder: (T) -> Unit, startDecoder: (T) -> Unit,
    resetEncoder: () -> Unit, resetDecoder: () -> Unit,
): Pair<T, T>? {
    if (!isOpen()) return null
    if (encoders.isEmpty() || decoders.isEmpty()) throw TranscodeHardwareUnavailable("No compatible hardware transcode pair")
    var unavailable: TranscodeHardwareUnavailable? = null
    var otherFailure: Exception? = null

    fun start(open: () -> Unit, reset: () -> Unit): Boolean {
        return try {
            open()
            true
        } catch (error: Exception) {
            reset()
            when (error) {
                is InterruptedException -> throw error
                is TranscodeHardwareUnavailable -> unavailable = error
                else -> otherFailure = error
            }
            false
        }
    }

    for (encoder in encoders) {
        if (!isOpen()) return null
        if (!start({ startEncoder(encoder) }, resetEncoder)) continue
        for (decoder in decoders) {
            if (!isOpen()) {
                resetEncoder()
                return null
            }
            if (start({ startDecoder(decoder) }, resetDecoder)) return encoder to decoder
        }
        resetEncoder()
    }
    if (!isOpen()) return null
    throw checkNotNull(otherFailure ?: unavailable)
}

internal data class TranscodeRect(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun fit(sourceWidth: Int, sourceHeight: Int): TranscodeRect {
        val wide = width.toLong() * sourceHeight > height.toLong() * sourceWidth
        val w = if (wide) (height.toLong() * sourceWidth / sourceHeight).toInt().coerceAtLeast(1) else width
        val h = if (wide) height else (width.toLong() * sourceHeight / sourceWidth).toInt().coerceAtLeast(1)
        return TranscodeRect(x + (width - w) / 2, y + (height - h) / 2, w, h)
    }

    fun forSource(decoded: TranscodeRect, fill: Boolean): TranscodeRect =
        if (fill) this else fit(decoded.width, decoded.height)

    companion object {
        fun decoderCrop(width: Int, height: Int, left: Int?, top: Int?, right: Int?, bottom: Int?): TranscodeRect? {
            if (width !in 1..16384 || height !in 1..16384) return null
            if (left == null && top == null && right == null && bottom == null) return TranscodeRect(0, 0, width, height)
            if (left == null || top == null || right == null || bottom == null ||
                right !in 0 until width || bottom !in 0 until height || left !in 0..right || top !in 0..bottom) return null
            return TranscodeRect(left, top, right - left + 1, bottom - top + 1)
        }
    }
}

private inline fun <T> startMediaCodec(name: String, action: () -> T): T = try {
    action()
} catch (error: MediaCodec.CodecException) {
    // An occupied or reclaimed hardware instance says nothing about the phone's capabilities.
    if (error.isTransient || error.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
        error.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED) throw error
    throw TranscodeHardwareUnavailable("Codec $name rejected the stream", error)
} catch (error: IllegalArgumentException) {
    throw TranscodeHardwareUnavailable("Codec $name rejected the format", error)
} catch (error: IllegalStateException) {
    throw TranscodeHardwareUnavailable("Codec $name could not start", error)
} catch (error: IOException) {
    throw TranscodeHardwareUnavailable("Could not open codec $name", error)
}

/** One source round. Called serially by the native video pump, never from the UI thread. */
class CarWithHevcTranscoder private constructor(private val inputHevc: Boolean) : AutoCloseable {
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var surface: Surface? = null
    private var bridge: CodecSurfaceBridge? = null
    private val pending = ArrayDeque<Pair<ByteArray, Long>>()
    private var pendingBytes = 0
    private var configuration = byteArrayOf()
    @Volatile private var closed = false
    private var decodeThread: Thread? = null
    private var encodeThread: Thread? = null
    private val failure = AtomicReference<Throwable?>(null)
    private val output = ArrayDeque<ByteArray>()
    private val outputLock = Object()
    // Keep the geometry of the submitted picture through asynchronous encoder output.
    private val renderedContent = LinkedHashMap<Long, TranscodeRect>()
    private var outputBytes = 0
    private val info = MediaCodec.BufferInfo()
    private var initThread: Thread? = null
    private val lease = AtomicBoolean(false)
    @Volatile private var workersStarted = false
    private var framePeriodUs = 33_333L
    private var queued = 0L
    private var skipped = 0L
    @Volatile private var decoded = 0L
    @Volatile private var rendered = 0L
    private var encoded = 0L
    private var lastMetrics = System.nanoTime()
    private var awaitingIdr = false
    private val keyframeNeeded = AtomicBoolean(false)
    private val outputSyncNeeded = AtomicBoolean(false)
    private var inputIndex = -1 // decoder worker owns a dequeued slot across a concurrent queue retirement

    companion object {
        private val lifecycle = Semaphore(1, true)
        @JvmStatic fun open(inputHevc: Boolean, outputHevc: Boolean, width: Int, height: Int, targetWidth: Int, targetHeight: Int, fps: Int, csd: ByteArray, content: IntArray): CarWithHevcTranscoder {
            require(width in 16..8192 && height in 16..8192 && targetWidth in 16..8192 && targetHeight in 16..8192 && fps in 1..120)
            val pair = CarWithHevcTranscoder(inputHevc)
            val sourceMime = if (inputHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val outputMime = if (outputHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            pair.framePeriodUs = 1_000_000L / fps
            pair.initThread = Thread({
              try {
                lifecycle.acquire()
                pair.lease.set(true)
                if (pair.closed) return@Thread
                val format = MediaFormat.createVideoFormat(outputMime, targetWidth, targetHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, if (outputHevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                        else MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_BIT_RATE, (targetWidth.toLong() * targetHeight * fps / 12).coerceIn(4_000_000, 24_000_000).toInt())
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }
                val decoderFormat = MediaFormat.createVideoFormat(sourceMime, width, height).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                fun hardware(mime: String, encode: Boolean, f: MediaFormat): List<MediaCodecInfo> {
                    val codecWidth = f.getInteger(MediaFormat.KEY_WIDTH)
                    val codecHeight = f.getInteger(MediaFormat.KEY_HEIGHT)
                    val candidates = infos.asSequence().filter { item ->
                        item.isEncoder == encode && item.isHardwareAccelerated && !item.isSoftwareOnly &&
                            item.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                    }
                    return rankTranscodeComponents(candidates) { item ->
                        runCatching {
                            val caps = item.getCapabilitiesForType(mime)
                            if ((encode && MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) ||
                                !caps.isFormatSupported(f)) HardwareVideoSupport.UNSUPPORTED
                            else VideoHardwareCapabilities.realtimeSupport(caps.videoCapabilities, codecWidth, codecHeight, fps)
                        }.getOrDefault(HardwareVideoSupport.UNSUPPORTED)
                    }.also {
                        if (it.isEmpty()) throw TranscodeHardwareUnavailable(
                            "No hardware $mime ${if (encode) "encoder" else "decoder"} for ${codecWidth}x$codecHeight@$fps")
                    }
                }
                val viewport = content.takeIf { it.size == 5 }?.let { (x, y, w, h) -> TranscodeRect(x, y, w, h) }
                val fill = content.getOrNull(4) == 1
                val (enc, dec) = startTranscodeComponents(hardware(outputMime, true, format), hardware(sourceMime, false, decoderFormat),
                    isOpen = { !pair.closed },
                    startEncoder = { component ->
                        val encoder = startMediaCodec(component.name) {
                            val codec = MediaCodec.createByCodecName(component.name)
                            pair.encoder = codec
                            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            pair.surface = codec.createInputSurface()
                            codec
                        }
                        pair.bridge = CodecSurfaceBridge(checkNotNull(pair.surface), width, height, targetWidth, targetHeight)
                        startMediaCodec(component.name) { encoder.start() }
                    },
                    startDecoder = { component ->
                        val input = checkNotNull(pair.bridge).input
                        startMediaCodec(component.name) {
                            val decoder = MediaCodec.createByCodecName(component.name)
                            pair.decoder = decoder
                            decoder.configure(decoderFormat, input, null, 0)
                            decoder.start()
                        }
                    },
                    resetEncoder = pair::cleanupEncoder,
                    resetDecoder = pair::cleanupDecoder,
                ) ?: return@Thread
                android.util.Log.i("HyperCar-Transcode", "hardware ${dec.name} ${width}x$height -> GPU full-screen stretch/sharpen -> ${enc.name} ${targetWidth}x$targetHeight@$fps")
                if (!pair.closed) pair.startWorkers(width, height, viewport, fill)
              } catch (error: Throwable) {
                if (!pair.closed) pair.failure.compareAndSet(null, error)
                pair.closed = true
              } finally {
                if (!pair.workersStarted) { pair.cleanupUnstarted(); pair.releaseLease() }
              }
            }, "CarWithCodecInit").apply { isDaemon = true; start() }
            return pair
        }
    }

    fun queue(data: ByteArray, pts: Long) {
        checkFailure()
        require(data.size <= 4 * 1024 * 1024)
        synchronized(pending) {
            // CarWith can deliver a read burst much faster than its average frame rate.
            val maxPackets = 32
            val maxBytes = if (workersStarted) 8 * 1024 * 1024 else 16 * 1024 * 1024
            if (awaitingIdr) {
                if (!hasIdr(data)) { skipped++; return }
                awaitingIdr = false
            }
            if (pending.size >= maxPackets || pendingBytes + data.size > maxBytes) {
                // Only a fresh IDR can retire unsubmitted reference pictures without corrupting the decoder chain.
                skipped += pending.size; pending.clear(); pendingBytes = 0
                if (!hasIdr(data)) {
                    awaitingIdr = true; keyframeNeeded.set(true); skipped++
                    android.util.Log.w("HyperCar-Transcode", "input burst exceeded bound; retire pending references and request fresh source IDR")
                    return
                }
            }
            pending.addLast(data to pts); pendingBytes += data.size
            queued++
        }
    }
    fun needsKeyFrame(): Boolean = keyframeNeeded.getAndSet(false)
    fun requestOutputSync() { outputSyncNeeded.set(true) }
    fun lacksHardwareCodec(): Boolean = failure.get() is TranscodeHardwareUnavailable
    private fun hasIdr(data: ByteArray): Boolean {
        for (i in 0 until data.size - 4) {
            if (data[i] == 0.toByte() && data[i+1] == 0.toByte()) {
                val n = if (data[i+2] == 1.toByte()) i+3 else if(data[i+2] == 0.toByte() && data[i+3] == 1.toByte()) i+4 else continue
                if (n < data.size) {
                    val header = data[n].toInt() and 255
                    if (if (inputHevc) (header ushr 1 and 63) in 16..21 else (header and 31) == 5) return true
                }
            }
        }
        return false
    }
    private fun checkFailure() {
        failure.get()?.let { throw IllegalStateException("Hardware transcode worker failed", it) }
        check(!closed) { "Hardware transcode closed" }
    }
    /** Native calls never wait on hardware, EGL, or codec teardown. */
    fun drain(): ByteArray? {
        checkFailure()
        return synchronized(outputLock) {
            output.pollFirst()?.also {
                outputBytes -= it.size
                outputLock.notifyAll()
            }
        }
    }

    /** Let the pump absorb a codec startup burst without blocking the pump or dropping a reference frame. */
    private fun publishEncoded(packet: ByteArray) {
        val maxBytes = 16 * 1024 * 1024
        check(packet.size <= maxBytes) { "Encoded picture exceeds output budget" }
        val deadline = System.nanoTime() + 250_000_000L
        synchronized(outputLock) {
            while (!closed && (output.size >= 8 || packet.size > maxBytes - outputBytes)) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Encoded output backlog" }
                outputLock.wait((remaining / 1_000_000L).coerceAtLeast(1L))
            }
            if (!closed) {
                output.addLast(packet)
                outputBytes += packet.size
            }
        }
    }
    private fun startWorkers(width: Int, height: Int, viewport: TranscodeRect?, fill: Boolean) {
        decodeThread = Thread({
            try {
                val dec = checkNotNull(decoder)
                val decoded = MediaCodec.BufferInfo()
                var nextRender = 0L
                val assumed = TranscodeRect(0, 0, width, height)
                var visible = assumed
                var content = viewport?.forSource(visible, fill)
                while (!closed) {
                    feed()
                    val index = dec.dequeueOutputBuffer(decoded, 1_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && viewport != null) {
                        val format = dec.outputFormat
                        fun value(key: String): Int? = runCatching { format.getInteger(key) }.getOrNull()
                        visible = TranscodeRect.decoderCrop(
                            value(MediaFormat.KEY_WIDTH) ?: width, value(MediaFormat.KEY_HEIGHT) ?: height,
                            value(MediaFormat.KEY_CROP_LEFT), value(MediaFormat.KEY_CROP_TOP),
                            value(MediaFormat.KEY_CROP_RIGHT), value(MediaFormat.KEY_CROP_BOTTOM),
                        ) ?: assumed
                        content = viewport.forSource(visible, fill)
                        android.util.Log.i("HyperCar-Transcode", "decoder visible=$visible content=$content fill=$fill")
                    }
                    if (index >= 0) {
                        check(decoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) { "Unexpected decoder EOS" }
                        this.decoded++
                        val pts = decoded.presentationTimeUs
                        val render = pts >= nextRender
                        dec.releaseOutputBuffer(index, render)
                        if (render) {
                            nextRender = maxOf(nextRender + framePeriodUs, pts + framePeriodUs / 4)
                            content?.let {
                                synchronized(renderedContent) {
                                    if (renderedContent.size == 256) renderedContent.remove(renderedContent.keys.first())
                                    renderedContent[pts] = it
                                }
                            }
                            // SurfaceTexture applies the crop via its UV transform. Apply its size
                            // to the destination geometry without cropping those coordinates twice.
                            checkNotNull(bridge).render(pts, content, visible.width, visible.height)
                            rendered++
                        }
                    }
                }
            } catch (error: Throwable) { if (!closed) failure.compareAndSet(null,error); closed = true }
            finally {
                decoder?.let { runCatching { it.stop() }; runCatching { it.release() } }; decoder = null
                runCatching { bridge?.close() }; bridge = null
            }
        }, "CarWithDecode").apply { isDaemon = true }
        encodeThread = Thread({
            try {
                // Keep draining during close until the decoder releases the Surface producer.
                var closingAt = 0L
                while (!closed || decodeThread?.isAlive == true) {
                    if (closed) {
                        if (closingAt == 0L) closingAt = System.nanoTime()
                        if (System.nanoTime() - closingAt > 2_000_000_000L) break
                    }
                    if (!closed && outputSyncNeeded.getAndSet(false)) {
                        runCatching {
                            encoder?.setParameters(android.os.Bundle().apply {
                                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                            })
                        }
                    }
                    val packet = readEncoded()
                    if (packet != null && !closed) {
                        encoded++
                        publishEncoded(packet)
                    } else if (packet == null) Thread.sleep(1)
                    if (System.nanoTime() - lastMetrics > 2_000_000_000L) {
                        lastMetrics = System.nanoTime()
                        synchronized(pending) {
                            android.util.Log.i("HyperCar-Transcode", "units in=$queued decoded=$decoded rendered=$rendered encoded=$encoded retiredBeforeIdr=$skipped pending=${pending.size}/$pendingBytes")
                        }
                    }
                }
            } catch (error: Throwable) { if (!closed) failure.compareAndSet(null,error); closed = true }
            finally {
                // Stop the encoder to unblock a Surface producer on an encoder failure.
                encoder?.let { runCatching { it.stop() } }
                // A stuck driver keeps the lifecycle permit; later sources time out to AVC,
                // rather than racing another hardware allocation against live old GL resources.
                runCatching { decodeThread?.join() }
                encoder?.let { runCatching { it.release() } }; encoder = null
                surface?.release(); surface = null
                releaseLease()
            }
        }, "CarWithEncode").apply { isDaemon = true }
        workersStarted = true
        decodeThread!!.start(); encodeThread!!.start()
    }

    private fun feed() {
        val codec = checkNotNull(decoder)
        while (!closed) {
            synchronized(pending) { if (pending.isEmpty()) return }
            if (inputIndex < 0) inputIndex = codec.dequeueInputBuffer(0)
            if (inputIndex < 0) break
            val packet = synchronized(pending) { pending.pollFirst()?.also { pendingBytes -= it.first.size } } ?: return
            val (data, pts) = packet
            val index = inputIndex; inputIndex = -1
            val input = checkNotNull(codec.getInputBuffer(index))
            check(input.capacity() >= data.size) { "Source frame exceeds codec buffer" }
            input.clear(); input.put(data)
            codec.queueInputBuffer(index, 0, data.size, pts, 0)
        }
    }

    private fun readEncoded(): ByteArray? {
        val enc = checkNotNull(encoder)
        repeat(16) {
            val index = enc.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = enc.outputFormat
                    val headers = java.io.ByteArrayOutputStream()
                    for (key in listOf("csd-0", "csd-1")) {
                        val buffer = format.getByteBuffer(key)?.duplicate() ?: continue
                        headers.write(ByteArray(buffer.remaining()).also { buffer.get(it) })
                    }
                    if (headers.size() > 0) configuration = headers.toByteArray()
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return null
                index >= 0 -> {
                    try {
                        check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) { "Unexpected encoder EOS" }
                        if (info.size > 0) {
                            val buffer = checkNotNull(enc.getOutputBuffer(index)).duplicate()
                            require(info.offset >= 0 && info.size <= 8 * 1024 * 1024 && info.offset.toLong() + info.size <= buffer.capacity())
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            val data = ByteArray(info.size).also { buffer.get(it) }
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) configuration = data
                            else {
                                val config = if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) configuration else byteArrayOf()
                                val rect = synchronized(renderedContent) { renderedContent.remove(info.presentationTimeUs) }
                                return ByteBuffer.allocate(24 + config.size + data.size).order(ByteOrder.LITTLE_ENDIAN)
                                    .putLong(info.presentationTimeUs)
                                    .putInt(rect?.x ?: 0).putInt(rect?.y ?: 0)
                                    .putInt(rect?.width ?: 0).putInt(rect?.height ?: 0)
                                    .put(config).put(data).array()
                            }
                        }
                    } finally { enc.releaseOutputBuffer(index, false) }
                }
            }
        }
        return null
    }

    private fun releaseLease() { if (lease.compareAndSet(true,false)) lifecycle.release() }
    private fun cleanupDecoder() {
        decoder?.let { runCatching { it.stop() }; runCatching { it.release() } }; decoder = null
    }
    private fun cleanupEncoder() {
        runCatching { bridge?.close() }; bridge = null
        encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }; encoder = null
        runCatching { surface?.release() }; surface = null
    }
    private fun cleanupUnstarted() {
        cleanupDecoder()
        cleanupEncoder()
    }
    override fun close() {
        closed = true
        synchronized(pending) { pending.clear(); pendingBytes = 0 }
        synchronized(outputLock) {
            output.clear()
            outputBytes = 0
            outputLock.notifyAll()
        }
        // Interrupt semaphore waits. Hardware initialization and cleanup never run on the video pump.
        initThread?.interrupt()
        // Init/worker finally blocks own resources and the process-wide hardware lifecycle permit.
    }
}
