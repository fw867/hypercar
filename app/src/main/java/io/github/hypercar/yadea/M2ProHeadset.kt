package io.github.hypercar.yadea

import android.media.AudioAttributes as Attr
import android.media.AudioDeviceInfo as Device
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.ReceiverCompatibility

/** Both sides classify the same players. No player identifiers leave the shell process. */
internal object HeadsetPlayback {
    // Return the corresponding CarWith tts flag. Ignore the silent projection keeper and our
    // own replay tracks, otherwise starting replay would immediately turn it off again.
    fun nativeLane(usage: Int, content: Int, capture: Int): Boolean? = when (usage) {
        Attr.USAGE_MEDIA -> if (content == Attr.CONTENT_TYPE_UNKNOWN && capture == Attr.ALLOW_CAPTURE_BY_NONE) null else false
        Attr.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> true
        else -> null
    }

    private val player = android.media.AudioPlaybackConfiguration::class.java
    private val active by lazy { player.getMethod("isActive") }
    private val uid by lazy { player.getMethod("getClientUid") }
    private val outputs by lazy { player.methods.firstOrNull { it.name == "getAudioDeviceInfos" && it.parameterCount == 0 } }

    private fun onlySubmix(config: android.media.AudioPlaybackConfiguration): Boolean {
        val getter = outputs ?: return config.audioDeviceInfo?.type == Device.TYPE_REMOTE_SUBMIX
        val devices = when (val result = getter.invoke(config)) {
            is List<*> -> result
            is Array<*> -> result.asList()
            else -> return false
        }
        return devices.isNotEmpty() && devices.all { (it as? Device)?.type == Device.TYPE_REMOTE_SUBMIX }
    }

    fun divertedCounts(manager: AudioManager, appUid: Int): IntArray {
        val counts = IntArray(2)
        for (config in manager.activePlaybackConfigurations) {
            if (active.invoke(config) != true) continue
            val attr = config.audioAttributes
            val speech = nativeLane(attr.usage, attr.contentType, attr.allowedCapturePolicy) ?: continue
            val owner = uid.invoke(config) as Int
            if (owner == appUid) continue
            val lane = if (speech) 1 else 0
            if (owner < 0 || !onlySubmix(config)) counts[lane] = -1
            else if (counts[lane] >= 0) counts[lane]++
        }
        return counts
    }

    fun confirmed(counts: IntArray?, speech: Boolean, players: Int): Boolean =
        players > 0 && counts?.size == 2 && counts[if (speech) 1 else 0] == players
}

/** Playback-looper state. A timeout revokes permission to replay, but a synchronous
 * Binder call still owns its slot until it returns, even across route changes. */
internal class HeadsetProof {
    companion object {
        const val REFRESH_MS = 500L
        const val TIMEOUT_MS = 200L
    }

    class Request(val revision: Int, val started: Long) {
        var retired = false
    }
    class Sample(val counts: IntArray?, val deadline: Long = Long.MAX_VALUE) {
        val pending get() = counts == null && deadline != Long.MAX_VALUE
    }

    private var running: Request? = null
    private var completed: Request? = null
    private var result: IntArray? = null

    fun invalidate() {
        running?.retired = true
        completed = null
        result = null
    }

    fun sample(revision: Int, now: Long, submit: (Request) -> Unit): Sample {
        val previous = completed?.takeIf { it.revision == revision }
        if (previous != null && now - previous.started < REFRESH_MS) return Sample(result)
        val request = running ?: Request(revision, now).also {
            running = it
            submit(it)
        }
        val deadline = request.started + TIMEOUT_MS
        if (now >= deadline) return Sample(null)
        // During a periodic refresh keep only a recent proof for this very revision.
        val validUntil = previous?.let { it.started + REFRESH_MS + TIMEOUT_MS }
        if (validUntil != null && now < validUntil) return Sample(result, minOf(deadline, validUntil))
        return Sample(null, deadline)
    }

    fun complete(request: Request, revision: Int, now: Long, counts: IntArray?): Boolean {
        if (running !== request) return false
        running = null
        if (request.retired || request.revision != revision || now - request.started >= TIMEOUT_MS) return false
        completed = request
        result = counts
        return true
    }
}

/** An attached headset alone doesn't tell us whether CarWith diverted playback. */
internal class M2ProHeadset(private val receiver: String?, private val log: (String) -> Unit = {}) {
    data class Routes(val media: Int? = null, val tts: Int? = null,
                      val nativeMedia: Boolean = false, val nativeTts: Boolean = false,
                      val holdMedia: Boolean = false, val holdTts: Boolean = false)

    fun report(routes: Routes) {
        fun lane(id: Int?, native: Boolean) = if (native) "native" else if (id != null) "candidate" else "none"
        log("M2PRO: headset media=${lane(routes.media, routes.nativeMedia)} tts=${lane(routes.tts, routes.nativeTts)}")
    }

    fun reportTrack(tts: Boolean, confirmed: Boolean) {
        log("M2PRO: headset AudioTrack tts=$tts routedToHeadset=$confirmed")
    }

    class SystemAudio(val volume: Int?, val max: Int?, val muted: Boolean?, val active: Boolean?, val mode: Int?)

    fun reportSystem(source: Binding, ageMs: Long, state: SystemAudio) {
        if (source !== binding || !watching(source.watch) || ageMs !in 0L..1_000L) return
        // isMusicActive is system-wide. It cannot tell us who holds audio focus.
        log("M2PRO: headset system volume=${state.volume ?: "unknown"}/${state.max ?: "unknown"} " +
            "muted=${state.muted ?: "unknown"} musicActive=${state.active ?: "unknown"} " +
            "mode=${state.mode ?: "unknown"} focus=unknown")
    }

    data class Playback(val head: Long, val submitted: Long, val buffer: Int, val capacity: Int, val underruns: Int)

    fun reportLevels(tts: Boolean, route: Int?, playState: Int?, window: M2ProHeadsetLevels.Window,
                     playback: Playback? = null) {
        val device = when (route) {
            Device.TYPE_BLUETOOTH_A2DP -> "A2DP"
            Device.TYPE_BLE_HEADSET -> "BLE_HEADSET"
            Device.TYPE_HEARING_AID -> "HEARING_AID"
            else -> "unknown"
        }
        val track = when (playState) {
            AudioTrack.PLAYSTATE_PLAYING -> "playing"
            AudioTrack.PLAYSTATE_PAUSED -> "paused"
            AudioTrack.PLAYSTATE_STOPPED -> "stopped"
            else -> "unknown"
        }
        fun describe(key: String, level: M2ProHeadsetLevels.Level): String {
            val rms = level.rmsDbfs?.let { kotlin.math.round(it * 10.0) / 10.0 }
                ?: if (level.samples == 0L) "none" else "-inf"
            return "${key}Samples=${level.samples} ${key}Peak=${level.peak} ${key}RmsDbfs=$rms " +
                "${key}MatchedBlocks=${level.matchedBlocks}/${level.activeBlocks} " +
                "${key}RepeatMs=${level.longestRun * 20} ${key}LagMs=${level.lagBlocks * 20}"
        }
        log("M2PRO: headset lane=${if (tts) "TTS" else "MEDIA"} route=$device track=$track " +
            "windowMs=${window.windowMs} inputStage=dequeued " +
            "${describe("input", window.input)} ${describe("written", window.written)}" +
            (playback?.run {
                " headFrames=$head submittedFrames=$submitted pendingFrames=${(submitted - head).coerceAtLeast(0)}" +
                    " bufferFrames=$buffer capacityFrames=$capacity underruns=$underruns"
            } ?: " headFrames=unknown"))
    }

    private fun headsetType(type: Int?) =
        type == Device.TYPE_BLUETOOTH_A2DP || type == Device.TYPE_BLE_HEADSET || type == Device.TYPE_HEARING_AID

    fun eligible(type: Int, address: String, name: String): Boolean =
        headsetType(type) &&
            (receiver.isNullOrBlank() || !receiver.equals(address, ignoreCase = true)) &&
            !ReceiverCompatibility.useM2ProHandoff(HeadUnitProfiles.MOTORCYCLE_ID, name)

    fun fallback(ids: Set<Int>, preferred: Int?, native: Set<Int?>): Int? {
        if (native.any { it == null || it in ids }) return null
        return preferred?.takeIf { it in ids } ?: ids.singleOrNull()
    }

    // Only used on the playback looper. A noisy broadcast can precede both
    // getDevices() and the routing callback. Do not reopen on that stale snapshot.
    private var connected = emptySet<Int>()
    private val retiring = mutableSetOf<Int>()
    private val reconnected = mutableSetOf<Int>()

    // Android can reuse the port id before we observe an empty device list.
    // Object identity distinguishes both reconnects and native -> replay transitions.
    class Output(val id: Int)
    class DeviceWatch
    private var watch = DeviceWatch()
    fun watching(source: DeviceWatch) = source === watch
    class Binding(val media: Output?, val tts: Output?, val watch: DeviceWatch) {
        fun lane(speech: Boolean) = if (speech) tts else media
    }
    var binding: Binding? = null
        private set

    // Removal is a hint to check the current track. Never carry it across callbacks.
    fun removed(id: Int, source: DeviceWatch = watch): Boolean = watching(source) && id in connected

    fun added(id: Int, source: DeviceWatch = watch, initial: Boolean = false) {
        if (!watching(source) || initial) return
        // A real addition can precede BOTH the old removal and noisy callbacks.
        if (id in connected) {
            retiring.remove(id)
            reconnected.add(id)
            // Invalidate queued callbacks now. The playback coroutine may not
            // install the replacement binding until after a queued noisy intent.
            watch = DeviceWatch()
        }
    }

    fun bind(routes: Routes): Binding {
        fun output(id: Int?, old: Output?): Output? = when {
            id == null -> null
            id == old?.id && id !in reconnected -> old
            else -> Output(id)
        }
        val old = binding
        val media = output(routes.media, old?.media)
        val tts = output(routes.tts, old?.tts)
        reconnected.clear()
        if (old != null && old.watch === watch) {
            if (old.media === media && old.tts === tts) return old
            // A newly admitted fallback must not inherit a pending removal.
            if ((media != null && media !== old.media) || (tts != null && tts !== old.tts)) watch = DeviceWatch()
        }
        return Binding(media, tts, watch).also { binding = it }
    }

    fun disconnecting(expected: Binding? = binding): Boolean {
        if (binding !== expected || expected != null && !watching(expected.watch)) return false
        retiring.addAll(connected)
        return true
    }

    fun select(ids: Set<Int>, preferred: Int?, media: Set<Int?>, tts: Set<Int?>): Routes {
        if (connected != ids) watch = DeviceWatch()
        connected = ids
        retiring.retainAll(ids)
        val available = ids - retiring
        fun candidate(native: Set<Int?>) = if (native.any { it in retiring }) null
            else fallback(available, preferred, native)
        return Routes(candidate(media), candidate(tts),
            media.any { it in ids }, tts.any { it in ids })
    }

    fun awaitingRoute(accepted: Boolean, routed: Int?, hasAudio: Boolean, elapsedMs: Long): Boolean =
        accepted && routed == null && !hasAudio && elapsedMs < 150

    fun canWrite(target: Int, accepted: Boolean, routed: Int?, type: Int?): Boolean =
        accepted && routed == target && headsetType(type)

    fun routes(manager: AudioManager, devices: Array<Device>, diverted: () -> HeadsetProof.Sample): Routes {
        val ids = devices.filter { eligible(it.type, it.address, it.productName.toString()) }.map { it.id }.toSet()
        if (ids.isEmpty()) return select(ids, null, emptySet(), emptySet())
        val preferred = if (ids.size > 1 && Build.VERSION.SDK_INT >= 33) {
            val attrs = Attr.Builder().setUsage(Attr.USAGE_MEDIA).build()
            manager.getAudioDevicesForAttributes(attrs).map { it.id }.singleOrNull { it in ids }
        } else null
        val media = mutableSetOf<Int?>()
        val tts = mutableSetOf<Int?>()
        val players = IntArray(2)
        val physical = BooleanArray(2)
        // Android normally redacts the output in unprivileged playback snapshots.
        // A failed query is handled by the caller as no safe fallback on either lane.
        for (player in manager.activePlaybackConfigurations) {
            val attr = player.audioAttributes
            val speech = HeadsetPlayback.nativeLane(attr.usage, attr.contentType, attr.allowedCapturePolicy) ?: continue
            val lane = if (speech) 1 else 0
            players[lane]++
            val device = player.audioDeviceInfo
            // A physical output outside the latest headset snapshot can still be
            // playing during handoff. Only a virtual submix proves diversion.
            if (device?.type == Device.TYPE_REMOTE_SUBMIX) continue
            if (device != null) physical[lane] = true
            (if (speech) tts else media).add(device?.id?.takeIf { it in ids })
        }
        return resolve(ids, preferred, media, tts, players, physical, diverted)
    }

    fun resolve(ids: Set<Int>, preferred: Int?, media: MutableSet<Int?>, tts: MutableSet<Int?>,
                players: IntArray, physical: BooleanArray, diverted: () -> HeadsetProof.Sample): Routes {
        val verifyMedia = !physical[0] && null in media
        val verifyTts = !physical[1] && null in tts
        if (!verifyMedia && !verifyTts) return select(ids, preferred, media, tts)
        val proof = diverted()
        // Keep the bounded input queue while waiting, but never write an unverified lane.
        if (verifyMedia && (proof.pending || HeadsetPlayback.confirmed(proof.counts, false, players[0]))) media.remove(null)
        if (verifyTts && (proof.pending || HeadsetPlayback.confirmed(proof.counts, true, players[1]))) tts.remove(null)
        return select(ids, preferred, media, tts).copy(
            holdMedia = verifyMedia && proof.pending, holdTts = verifyTts && proof.pending)
    }
}
