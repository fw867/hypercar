package io.github.hypercar.webcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.SystemClock
import io.github.hypercar.R
import io.github.hypercar.carui.CarConsoleKey
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.carui.MusicBridge
import io.github.hypercar.carui.MusicNotificationListener
import io.github.hypercar.core.LinkState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.UUID

internal data class BrowserState(
    val run: String? = null,
    val link: LinkState = LinkState.Idle,
    val address: String = "",
    val pin: String = "",
    val fingerprint: String = "",
    val error: Int? = null,
)

class BrowserProjectionService : Service() {
    private var worker: Job? = null
    private var ticket: String? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (ticket != null && ticket == intent.getStringExtra("ticket")) stop()
            if (worker == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        val host = intent?.getStringExtra("host")
        val id = UUID.randomUUID().toString()
        if (host == null || state.value.run != null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ticket = id
        try {
            startForeground(NOTIFICATION, notification(id), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: Exception) {
            mutable.value = BrowserState(error = R.string.browser_failed)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        mutable.value = BrowserState(id, LinkState.Negotiating(getString(R.string.browser_starting)))
        worker = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.UNDISPATCHED) {
            var failure: Int? = null
            try {
                withContext(Dispatchers.IO) {
                    BrowserSession(applicationContext, host) { link, access, fingerprint ->
                        mutable.update { old ->
                            if (old.run != id || old.link == LinkState.Stopping) old
                            else old.copy(link = link, address = "https://" + access.authority,
                                pin = access.pin, fingerprint = fingerprint)
                        }
                    }.run()
                }
            } catch (_: CancellationException) {
                // Explicit stop or service destruction.
            } catch (e: Exception) {
                failure = if (!ShizukuTools.isReady) R.string.browser_permission else R.string.browser_failed
                HyperCarRepo.log("WEBCAST: stopped (${e.javaClass.simpleName})")
            } finally {
                mutable.update { if (it.run == id) BrowserState(error = failure) else it }
                worker = null
                ticket = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun stop() {
        mutable.update { if (it.run == ticket && ticket != null) it.copy(link = LinkState.Stopping) else it }
        worker?.cancel()
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private fun notification(id: String): Notification {
        val title = getString(R.string.browser_title)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, NOTIFICATION, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, NOTIFICATION,
            Intent(this, BrowserProjectionService::class.java).setAction(STOP).setIdentifier(id)
                .putExtra("ticket", id), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome).setContentTitle(title)
            .setContentText(getString(R.string.browser_notification)).setOngoing(true)
            .setContentIntent(open).addAction(Notification.Action.Builder(null, getString(R.string.browser_stop), stop).build())
            .build()
    }

    companion object {
        private const val NOTIFICATION = 3810
        private const val CHANNEL = "hypercar.browser"
        private const val STOP = "io.github.hypercar.webcast.STOP"
        private val mutable = MutableStateFlow(BrowserState())
        internal val state = mutable.asStateFlow()

        internal fun start(context: Context, host: String) {
            if (state.value.run != null) return
            runCatching {
                context.startForegroundService(Intent(context, BrowserProjectionService::class.java).putExtra("host", host))
            }.onFailure { mutable.update { if (it.run != null) it else BrowserState(error = R.string.browser_failed) } }
        }

        internal fun stop(context: Context, ticket: String) {
            context.startService(Intent(context, BrowserProjectionService::class.java)
                .setAction(STOP).putExtra("ticket", ticket))
        }
    }
}

/** One lease from the first bind through final cleanup. Refreshes only change the input owner. */
private class BrowserSession(
    private val app: Context,
    private val host: String,
    private val publish: (LinkState, BrowserAccess, String) -> Unit,
) : WebCastServer.Listener {
    private val hub = WebCastHub()
    private val clients = MutableStateFlow<BrowserCastInput?>(null)
    @Volatile private var serving = false
    @Volatile private var ready = false
    private var lastIdr = 0L

    suspend fun run() {
        val grant = checkNotNull(ShizukuTools.verifyGrant())
        check(host in BrowserAccess.addresses())
        check(HyperCarRepo.claimBrowserSource(this))
        try {
            val access = BrowserAccess(host, 8443)
            val tls = BrowserTls.create(host)
            currentCoroutineContext().ensureActive()
            check(host in BrowserAccess.addresses() && ShizukuTools.currentGrant === grant)
            serving = true
            hub.onNeedsKeyframe = ::requestFrame
            hub.setAudioMode(BrowserAudioEncoder.AudioMode.OPUS_96)
            hub.start(access.port, ::asset, this, access = access, tls = tls)
            HyperCarRepo.log("WEBCAST: HTTPS ready")
            coroutineScope {
                launch {
                    ShizukuTools.status.first { it != ShizukuState.Ready }
                    error("Shizuku disconnected")
                }
                launch {
                    while (isActive) {
                        delay(3000)
                        check(host in BrowserAccess.addresses() && ShizukuTools.currentGrant === grant)
                    }
                }
                try {
                    val waiting = LinkState.Negotiating(app.getString(R.string.browser_waiting))
                    publish(waiting, access, tls.fingerprint)
                    if (withTimeoutOrNull(300_000) { clients.first { it != null } } == null) return@coroutineScope
                    val job = currentCoroutineContext().job
                    withContext(Dispatchers.Main.immediate) { MusicBridge.beginBrowser(this@BrowserSession) }
                    CarUiCaster.startBrowser(this@BrowserSession, app, hub::onFrame, hub::onAudio,
                        { if (serving) hub.awaitKeyframe("page") }) { serving && job.isActive }
                    MusicNotificationListener.sync(app)
                    ready = true
                    val connected = LinkState.Connected(app.getString(R.string.browser_title), System.currentTimeMillis())
                    while (isActive) {
                        requestFrame()
                        publish(connected, access, tls.fingerprint)
                        clients.first { it == null }
                        publish(waiting, access, tls.fingerprint)
                        if (withTimeoutOrNull(30_000) { clients.first { it != null } } == null) break
                    }
                } finally {
                    serving = false
                    coroutineContext.cancelChildren()
                }
            }
        } finally {
            serving = false
            ready = false
            withContext(NonCancellable) {
                try {
                    clients.value?.release()
                    CarUiCaster.stopBrowser(this@BrowserSession)
                } finally {
                    try {
                        try {
                            withContext(Dispatchers.Main.immediate) { MusicBridge.endBrowser(this@BrowserSession) }
                        } finally {
                            hub.stop()
                        }
                    } finally {
                        HyperCarRepo.releaseBrowserSource(this@BrowserSession)
                    }
                    HyperCarRepo.log("WEBCAST: closed")
                }
            }
        }
    }

    private fun requestFrame() {
        if (ready && serving) CarUiCaster.requestKeyFrame { serving && ready }
    }

    private fun asset(path: String): ByteArray? {
        val name = when (path) {
            "/", "/index.html" -> "index.html"
            "/app.js", "/style.css" -> path.drop(1)
            else -> return null
        }
        return app.assets.open("webcast/$name").use { it.readBytes() }
    }

    override fun onFirstClient() {
        if (!serving) return
        clients.value?.release()
        lateinit var input: BrowserCastInput
        fun current() = serving && ready && clients.value === input
        input = BrowserCastInput(
            videoSize = { CarUiCaster.plan.run { width to height } },
            inject = { action, points, _ ->
                val frame = BrowserCastInput.frameOf(action, points)
                frame != null && CarUiCaster.dispatchIndependentTouch(frame, ::current)
            },
            onKey = { name ->
                val key = when (name) {
                    "back", "home" -> CarConsoleKey.BACK
                    "select" -> CarConsoleKey.SELECT
                    "left" -> CarConsoleKey.LEFT
                    "right" -> CarConsoleKey.RIGHT
                    "up" -> CarConsoleKey.UP
                    "down" -> CarConsoleKey.DOWN
                    else -> null
                }
                if (key != null && current()) CarUiCaster.onConsoleKey(key)
                key != null
            },
        )
        clients.value = input
        if (serving && ready) CarUiCaster.cancelRetiredHomeTouches()
    }

    override fun onClientJoined(continued: Boolean) = onFirstClient()

    override fun onLastClient() {
        clients.value?.release()
        clients.value = null
        if (serving && ready) CarUiCaster.cancelRetiredHomeTouches()
    }

    override fun onText(json: String) {
        if (!serving) return
        val msg = BrowserCastProtocol.parse(json) ?: return
        when (BrowserCastProtocol.kind(msg)) {
            BrowserCastProtocol.Kind.KEY, BrowserCastProtocol.Kind.TOUCH -> if (ready) clients.value?.handleText(msg)
            BrowserCastProtocol.Kind.MUTE -> hub.setAudioSuspended(msg.optBoolean("on"), msg.optInt("resume"))
            BrowserCastProtocol.Kind.AUDIO_FAIL -> hub.onAudioDecodeFailed(msg.optInt("codec", -1), msg.optInt("resume"))
            BrowserCastProtocol.Kind.KEYFRAME -> {
                val now = SystemClock.elapsedRealtime()
                if (ready && BrowserCastProtocol.allowKeyframe(now, lastIdr)) {
                    lastIdr = now
                    requestFrame()
                }
            }
            else -> Unit // Browser resize never recreates the virtual display.
        }
    }
}
