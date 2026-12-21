package io.github.hypercar.carui

import android.content.Context
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.IShortVideoKey
import io.github.hypercar.spike.ISpikeShell
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class VideoPanel(val pkg: String, val id: Int, val service: ISpikeShell?, val active: () -> Boolean) {
    val token = Any()
}

internal object ShortVideoKeys {
    private val visible = AtomicReference<VideoPanel?>()
    val panel get() = visible.get()
    fun attach(panel: VideoPanel): () -> Unit {
        visible.set(panel)
        return { visible.compareAndSet(panel, null) }
    }

    fun eligible(usage: Int, source: String?, enabled: Boolean, panelVisible: Boolean) =
        enabled && (usage == 0xB5 || usage == 0xB6) &&
            (source == "carwith" || source == "car_ui" && panelVisible)

    fun supportsSkip(next: Boolean, state: Int, actions: Long): Boolean {
        val action = if (next) PlaybackState.ACTION_SKIP_TO_NEXT else PlaybackState.ACTION_SKIP_TO_PREVIOUS
        return state == PlaybackState.STATE_PLAYING && actions and action != 0L
    }

    // Keep serialization and mirror history local to one projection. A slow Binder call
    // from a retired connection cannot delay the next car session.
    class Queue {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val lookups = Dispatchers.IO.limitedParallelism(2)
        val keys = Mutex()
        val edges = CarMediaKeys.SkipEdges<Target>()
    }
    class Target(val grant: Any, val panel: Any?, val proof: IBinder)

    internal fun musicOnly(hasGrant: Boolean, hasVideoPanel: Boolean, playingLocalMusic: Boolean) =
        !hasGrant && !hasVideoPanel && playingLocalMusic

    internal fun <T> samePlayer(expected: T, active: List<T>?, next: Boolean, state: Int, actions: Long) =
        active?.singleOrNull() == expected && supportsSkip(next, state, actions)

    // Both the media service and the window manager can block. Keep the original
    // observation through both lookups and never retry a prepared skip as a swipe.
    internal inline fun commitSkip(current: () -> Boolean, samePlayer: () -> Boolean,
                                   sameWindow: () -> Boolean, skip: () -> Unit): Boolean {
        if (!current() || !samePlayer() || !current() || !sameWindow() || !current()) return false
        skip()
        return true
    }

    // Start discovery at receipt, before the music handler or a previous swipe can delay it.
    // Only the commit is serialized. A delayed observation cannot retarget an old key.
    class Request(scope: CoroutineScope, private val queue: Queue, private val context: Context, private val host: String,
                  private val expected: VideoPanel?, private val next: Boolean, private val attempt: Long,
                  private val at: Long, private val connected: () -> Boolean) {
        private val initial = HyperCarRepo.snapshots.value
        val grant = ShizukuTools.currentGrant
        private val receiver = CarReceiverUi.state.value
        private val call = CarCallPopup.epoch()
        private val bound = if (grant != null) expected?.service ?: SpikeShell.shortVideoService() else null
        private val lookup = if (grant == null) null else scope.async(queue.lookups) {
            runCatching {
                if (!valid()) return@async null
                if (bound == null && expected == null)
                    SpikeShell.connect(context) { valid() && !SpikeShell.isConnected() }
                val service = bound ?: SpikeShell.shortVideoService() ?: return@async null
                if (!valid() || !owns(service) || SystemClock.elapsedRealtime() - at > 250) return@async null
                val proof = service.observeShortVideoKey(host, expected?.id ?: -1, expected?.pkg.orEmpty())
                    ?: return@async null
                service to proof
            }.getOrNull()
        }

        private fun owns(service: ISpikeShell) = service.asBinder() === SpikeShell.shortVideoService()?.asBinder()
        fun valid(): Boolean {
            val live = HyperCarRepo.snapshots.value
            return SystemClock.elapsedRealtime() - at in 0 until 1000 && connected() &&
                grant === ShizukuTools.currentGrant && receiver.session == CarReceiverUi.state.value.session &&
                call == CarCallPopup.epoch() && initial.pipeline.generation == live.pipeline.generation &&
                (expected == null || panel === expected && expected.active())
        }

        private fun allowed(): Boolean {
            val ui = CarReceiverUi.state.value
            return initial.hasProjectedVideo(attempt) && HyperCarRepo.snapshots.value.hasProjectedVideo(attempt) &&
                receiver.screenOwned != false && !receiver.limits.enabled &&
                ui.screenOwned != false && !ui.limits.enabled && CarCallPopup.current(context) == null
        }

        fun route(scope: CoroutineScope, receipt: CarMediaKeys.Receipt, source: String,
                  current: () -> Boolean, music: (Boolean, () -> Boolean) -> Unit) {
            scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                queue.keys.withLock {
                    withContext(Dispatchers.IO) {
                        val result = runCatching {
                            val (service, proof) = lookup?.await() ?: return@runCatching "unconfirmed"
                            if (!valid() || !current() || !owns(service)) return@runCatching "expired"
                            val target = Target(checkNotNull(grant), expected?.token, proof)
                            val mirrored = queue.edges.duplicate(if (next) 0xB5 else 0xB6, receipt, source, target) { a, b ->
                                a.grant === b.grant && a.panel === b.panel && service.sameShortVideoTarget(a.proof, b.proof)
                            }
                            if (mirrored) return@runCatching "mirrored"
                            commit(service, proof, current, music)
                        }.getOrElse { "failed" }
                        HyperCarRepo.log("VIDEO-KEY: host=${host.ifEmpty { "self" }} next=$next route=$result ageMs=${SystemClock.elapsedRealtime() - at}")
                    }
                }
            }
        }

        private fun commit(service: ISpikeShell, proof: IBinder, current: () -> Boolean,
                           music: (Boolean, () -> Boolean) -> Unit): String {
            val selected = AtomicReference<MediaController?>()
            val video = java.util.concurrent.atomic.AtomicBoolean()
            val guard = object : IShortVideoKey.Stub() {
                override fun isCurrent() = valid() && current() && owns(service) && (!video.get() || allowed())
                override fun prepareSkip(packageName: String, exclusive: Boolean): Boolean {
                    video.set(true)
                    if (!isCurrent() || !exclusive || !ShortVideoApps.isSupported(packageName) ||
                        expected != null && expected.pkg != packageName) return false
                    val player = MusicBridge.projectedSessions(context, packageName)?.singleOrNull() ?: return false
                    val state = player.playbackState ?: return false
                    return supportsSkip(next, state.state, state.actions) && selected.compareAndSet(null, player)
                }
            }
            val route = service.routeShortVideoKey(proof, next, guard)
            if (route == "session") {
                val player = selected.get() ?: return "expired"
                val sent = commitSkip(guard::isCurrent, samePlayer = {
                    val tokens = MusicBridge.projectedTokens(context, player.packageName)
                    val state = player.playbackState ?: return@commitSkip false
                    samePlayer(player.sessionToken, tokens, next, state.state, state.actions)
                }, sameWindow = {
                    val live = service.observeShortVideoKey(host, expected?.id ?: -1, expected?.pkg.orEmpty())
                    live != null && service.sameShortVideoTarget(proof, live)
                }) {
                    if (next) player.transportControls.skipToNext() else player.transportControls.skipToPrevious()
                }
                if (!sent) return "expired"
            } else if ((route == "music" || route == "selected-music") && expected == null && !video.get()) {
                music(route == "selected-music", guard::isCurrent)
            }
            return route
        }
    }
}
