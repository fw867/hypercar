package io.github.hypercar.spike

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicReference

/** In-call music takes stereo PCM16 independently of the PSTN port rate. */
internal object TelephonyMusic {
    const val RATE = 48_000
    const val FRAME_BYTES = 4
    private const val PERIOD = RATE / 50
    private const val MAX_PRIME = PERIOD * 3

    fun supported(manufacturer: String?, model: String?, sdk: Int) =
        sdk == 36 && manufacturer.equals("OnePlus", ignoreCase = true) && model == "PKR110"

    fun primeFrames(threshold: Int, capacity: Int): Int {
        require(capacity > 0 && threshold in 1..minOf(capacity, MAX_PRIME))
        return maxOf(PERIOD, threshold).coerceAtMost(capacity)
    }

    fun open(context: Context): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        return AudioTrack.Builder().setContext(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, 2 * PERIOD * FRAME_BYTES)).build()
    }

    fun primeBytes(track: AudioTrack): Int {
        val capacity = track.bufferSizeInFrames
        if (track.startThresholdInFrames > PERIOD) {
            track.setStartThresholdInFrames(minOf(capacity, PERIOD))
        }
        return primeFrames(track.startThresholdInFrames, capacity) * FRAME_BYTES
    }

    // compileSdk 35. Cache the method, never the device list or an authorization.
    private val routedDevices by lazy {
        runCatching { AudioTrack::class.java.getMethod("getRoutedDevices") }.getOrNull()
    }

    enum class Route { PENDING, CONFIRMED, REJECTED }

    fun route(expected: Int, primary: Int?, primaryType: Int?, count: Int, only: Int?, onlyType: Int?): Route {
        if (primary == null && count == 0) return Route.PENDING
        if (primary != null && (primary != expected || !confirmedCallUplink(primaryType))) return Route.REJECTED
        if (count == 0) return Route.PENDING
        if (count != 1 || only != expected || !confirmedCallUplink(onlyType)) return Route.REJECTED
        return if (primary == null) Route.PENDING else Route.CONFIRMED
    }

    fun outputs(track: AudioTrack): List<*>? = routedDevices?.invoke(track) as? List<*>

    fun route(track: AudioTrack, expected: Int): Route = route(track.routedDevice, outputs(track), expected)

    fun route(primary: AudioDeviceInfo?, all: List<*>?, expected: Int): Route {
        if (all == null) return Route.REJECTED
        val only = all.singleOrNull() as? AudioDeviceInfo
        return route(expected, primary?.id, primary?.type, all.size, only?.id, only?.type)
    }
}

/** The Telecom retry key survives lease renewal and changes on a new call. Never log the key. */
internal class CallMusicAttempts {
    @Volatile private var monoOnly: String? = null
    fun candidate(key: String?) = key?.takeUnless { it == monoOnly }
    fun failed(key: String) { monoOnly = key }

    // Called while the endpoint still owns its Telecom lease. A replacement offer must
    // start on mono and cannot repeat the Samsung recovery sequence for this call.
    @Synchronized fun claimRecovery(key: String): Boolean {
        if (candidate(key) == null) return false
        monoOnly = key
        return true
    }

    // The old track must be gone before opening mono. Binder work can outlive the offer,
    // so let the endpoint serialize final installation with retirement, not track creation.
    fun <T : Any> replaceBeforeReady(key: String, endpoint: ShellCallEndpoint, slot: AtomicReference<T?>,
                                     release: (T) -> Unit, ready: () -> Boolean, create: () -> T?): Boolean {
        if (endpoint.runAudioWhileAuthorized {
                if (candidate(key) == null) return@runAudioWhileAuthorized false
                val old = slot.getAndSet(null) ?: return@runAudioWhileAuthorized false
                failed(key)
                release(old)
                true
            } != true) return false
        return installBeforeReady(endpoint, slot, release, ready, create)
    }

    fun <T : Any> installBeforeReady(endpoint: ShellCallEndpoint, slot: AtomicReference<T?>,
                                     release: (T) -> Unit, ready: () -> Boolean, create: () -> T?): Boolean {
        if (slot.get() != null || !ready() || endpoint.runWhileAuthorized { slot.get() == null } != true) return false
        val track = create() ?: return false
        var installed = false
        try {
            if (!ready()) return false
            installed = endpoint.runAudioWhileAuthorized { slot.compareAndSet(null, track) } == true
            return installed
        } finally {
            if (!installed) release(track)
        }
    }
}

/**
 * One worker owns the mode/emergency IPC for this offer. Concurrent requests may share
 * a read only if both arrived before that read began. Never reuse a cached yes for PCM.
 */
internal class CallEligibility(private val now: () -> Long, private val live: () -> Boolean) {
    private val lock = Object()
    private var requested = 0L
    private var completed = 0L
    @Volatile private var stopped = false
    @Volatile private var deadline = now() + TIMEOUT_MS
    fun current() = !stopped && live() && now() < deadline

    fun verify(): Boolean = synchronized(lock) {
        if (!current()) return false
        val ticket = ++requested
        val until = now() + TIMEOUT_MS
        lock.notifyAll()
        while (completed < ticket && current()) {
            val left = minOf(deadline, until) - now()
            if (left <= 0) return false
            lock.wait(left)
        }
        completed >= ticket && now() < until && current()
    }

    fun poll(check: () -> Boolean): Boolean {
        val ticket = synchronized(lock) { requested }
        val started = now()
        if (!current() || !check()) {
            stop()
            return false
        }
        return synchronized(lock) {
            if (!current()) return false
            deadline = started + TIMEOUT_MS
            completed = ticket
            lock.notifyAll()
            current()
        }
    }

    fun awaitNext() = synchronized(lock) {
        if (completed == requested && current()) lock.wait(POLL_MS)
    }

    fun stop() = synchronized(lock) {
        stopped = true
        lock.notifyAll()
    }

    companion object {
        const val POLL_MS = 100L
        const val TIMEOUT_MS = 350L
    }
}

/** Per-offer PCM16 LE conversion. No sample or fractional phase crosses a microphone mute. */
internal class CallMusicPcm(private val rate: Int) {
    init { require(rate == 16_000 || rate == 24_000 || rate == 44_100 || rate == TelephonyMusic.RATE) }

    private var phase = 0
    private var previous = 0
    private var initialized = false

    fun reset() {
        initialized = false
        previous = 0
        phase = 0
    }

    fun capacity(bytes: Int): Int {
        require(bytes in 0..0x7ffe && bytes % 2 == 0)
        return ((bytes / 2 * TelephonyMusic.RATE + rate - 1) / rate) * TelephonyMusic.FRAME_BYTES
    }

    fun convert(input: ByteArray, bytes: Int, output: ByteArray, muted: Boolean): Int {
        if (muted) {
            reset()
            return 0
        }
        require(bytes <= input.size && output.size >= capacity(bytes))
        var pos = 0
        for (i in 0 until bytes step 2) {
            val sample = (input[i].toInt() and 255) or (input[i + 1].toInt() shl 8)
            if (!initialized || rate == TelephonyMusic.RATE) {
                previous = sample
                initialized = true
            }
            while (phase < TelephonyMusic.RATE) {
                val value = previous + ((sample - previous).toLong() * phase / TelephonyMusic.RATE).toInt()
                output[pos] = value.toByte()
                output[pos + 1] = (value shr 8).toByte()
                output[pos + 2] = output[pos]
                output[pos + 3] = output[pos + 1]
                pos += TelephonyMusic.FRAME_BYTES
                phase += rate
            }
            phase -= TelephonyMusic.RATE
            previous = sample
        }
        return pos
    }
}
