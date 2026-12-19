package io.github.hypercar.yadea

import android.app.Notification
import android.os.Build
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import io.github.hypercar.R
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.session.CarWithEntryGate
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class YadeaSessionState(
    val link: LinkState = LinkState.Idle,
    val display: YadeaDisplay? = null,
    val requestedSize: Pair<Int, Int>? = null,
    val sourceSize: Pair<Int, Int>? = null,
    val route: YadeaRouteText = YadeaRouteText(R.string.status_wait_audio),
    val awaitingSystemCarLife: Boolean = false,
) {
    val active: Boolean get() = link is LinkState.Negotiating || link is LinkState.Connected || link is LinkState.Stopping
}

internal data class YadeaAudioOutput(val id: Int, val label: String)

internal fun yadeaAudioOutputs(context: Context): List<YadeaAudioOutput> = runCatching {
    val audio = context.getSystemService(AudioManager::class.java)
    audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { device ->
        val label = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> context.getString(R.string.status_speaker)
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> device.productName.toString().ifBlank { context.getString(R.string.status_bluetooth_audio) }
            else -> null
        }
        label?.let { YadeaAudioOutput(device.id, it) }
    }
}.getOrDefault(emptyList())

class YadeaProjectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var session: Session? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val running = session
            if (running == null) stopSelfResult(startId)
            else if (running.stopTicket.accepts(intent.data?.schemeSpecificPart)) running.requestStop()
            return START_NOT_STICKY
        }
        if (session != null || intent == null) return START_NOT_STICKY
        val host = intent.getStringExtra(EXTRA_HOST)
        val peer = intent.getStringExtra(EXTRA_PEER_ADDRESS)?.let { address ->
            YadeaP2pPeer(intent.getStringExtra(EXTRA_PEER_NAME).orEmpty(), address)
        }
        val apSsid = intent.getStringExtra(EXTRA_AP_SSID)
        val apPsk = intent.getStringExtra(EXTRA_AP_PSK)
        val apBssid = intent.getStringExtra(EXTRA_AP_BSSID)
        val bluetoothAddress = intent.getStringExtra(EXTRA_BLUETOOTH_ADDRESS)
        val source = YadeaSource.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_SOURCE) }
        val scanner = pendingP2p.getAndSet(null)
        if ((host == null && peer == null && apSsid == null) || source == null) {
            scanner?.close()
            stopSelf()
            return START_NOT_STICKY
        }
        val route = intent.getIntExtra(EXTRA_ROUTE, -1).takeIf { it >= 0 }
        val stopTicket = YadeaStopTicket()
        try {
            startForeground(NOTIFICATION_ID, notification(stopTicket), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (error: RuntimeException) {
            scanner?.close()
            state.value = failureState("无法启动雅迪前台服务：${error.localizedMessage}")
            stopSelf()
            return START_NOT_STICKY
        }
        val next = Session(host, peer, scanner, source, route, stopTicket, apSsid, apPsk, apBssid, bluetoothAddress)
        session = next
        current.set(next)
        if (state.value.link == LinkState.Stopping) next.requestStop()
        else next.update { YadeaSessionState(link = LinkState.Negotiating("正在连接雅迪仪表…")) }
        scope.launch {
            val outcome = next.run()
            withContext(Dispatchers.Main.immediate) {
                if (session === next) {
                    session = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                if (current.compareAndSet(next, null)) {
                    preview.value = null
                    state.value = outcome?.let(::failureState) ?: YadeaSessionState()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val running = session
        if (running == null) scope.cancel() else running.requestStop(immediate = true)
        super.onDestroy()
    }

    private var notificationLocales: android.os.LocaleList? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (notificationLocales == newConfig.locales) return
        val currentTicket = session?.stopTicket ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, notification(currentTicket))
    }

    private fun notification(stopTicket: YadeaStopTicket): Notification {
        notificationLocales = resources.configuration.locales
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_yadea), NotificationManager.IMPORTANCE_LOW)
        )
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_SHOW_PROJECTION)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), pendingFlags)
        val stop = PendingIntent.getService(this, NOTIFICATION_ID, Intent(this, javaClass)
            .setAction(ACTION_STOP)
            .setData(Uri.fromParts("hypercar-yadea-stop", stopTicket.id, null)), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.notification_yadea))
            .setContentText(getString(R.string.notification_yadea_preview))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_yadea_stop), stop).build())
            .build()
    }

    private inner class Session(
        private val manualHost: String?,
        private val peer: YadeaP2pPeer?,
        private val scannedLink: YadeaP2p?,
        private val source: YadeaSource,
        route: Int?,
        val stopTicket: YadeaStopTicket,
        private val apSsid: String?,
        private val apPsk: String?,
        private val apBssid: String?,
        private val bluetoothAddress: String?,
    ) {
        private val stopping = AtomicBoolean(false)
        private val connected = AtomicBoolean(false)
        @Volatile private var frameSink: MaxFpsFrameSink? = null
        private val lastFrame = AtomicLong()
        private val failure = AtomicReference<Throwable?>()
        private val transport = YadeaTransport()
        private val entry = CarWithEntryGate(RustCoreBridge::nativeStopCarWith)
        private val requestedRoute = AtomicReference(route)
        private val sourceSize = AtomicReference<Pair<Int, Int>?>()
        private val previewPages = YadeaPreviewPages()
        private val selfDrawAudioFormat = AtomicReference<Pair<Int, Int>?>(null)
        private val launchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val selfDrawLease = YadeaSelfDrawLease()
        @Volatile private var owner = 0L
        @Volatile private var audio: YadeaAudio? = null
        @Volatile private var video: YadeaVideo? = null
        private val p2pConnectJob = AtomicReference<kotlinx.coroutines.Job?>()
        private val apConnectJob = AtomicReference<kotlinx.coroutines.Job?>()
        @Volatile private var apNetwork: YadeaApNetwork? = null

        fun update(transform: (YadeaSessionState) -> YadeaSessionState) {
            state.update {
                if (current.get() !== this) it
                else if (stopping.get()) it.copy(link = LinkState.Stopping, awaitingSystemCarLife = false)
                else transform(it)
            }
        }

        fun requestStop(immediate: Boolean = false) {
            stopping.set(true)
            update { it.copy(link = LinkState.Stopping, awaitingSystemCarLife = false) }
            if (immediate || !connected.get()) {
                scannedLink?.close()
                p2pConnectJob.get()?.cancel()
                apConnectJob.get()?.cancel()
                apNetwork?.close()
                transport.close()
            } else transport.armStopDeadline()
        }

        fun setRoute(deviceId: Int?) {
            requestedRoute.set(deviceId)
            audio?.setPreferredDevice(deviceId)
        }

        private fun clearPublishedFrames() {
            previewPages.advance()
            frameSink?.clear()
            preview.value = null
        }

        fun touch(page: YadeaPreviewPage, action: Int, x: Float, y: Float): Boolean {
            fun pageCurrent() = !stopping.get() && previewPages.isCurrent(page)
            val (width, height) = sourceSize.get() ?: return false
            if (!pageCurrent()) return false
            if (source == YadeaSource.SelfDraw) {
                val pixelX = (x.coerceIn(0f, 1f) * width).toInt().coerceAtMost(width - 1)
                val pixelY = (y.coerceIn(0f, 1f) * height).toInt().coerceAtMost(height - 1)
                return CarUiCaster.dispatchYadeaTouch(action, pixelX, pixelY, ::pageCurrent)
            }
            val accepted = RustCoreBridge.nativeYadeaTouch(owner, action,
                (x.coerceIn(0f, 1f) * width).toInt().coerceAtMost(width - 1),
                (y.coerceIn(0f, 1f) * height).toInt().coerceAtMost(height - 1))
            if (accepted && action != MotionEvent.ACTION_MOVE) {
                video?.requestLatestFrame()
                android.util.Log.i("YadeaTouch", "owner=$owner ${MotionEvent.actionToString(action)} queued")
            }
            return accepted
        }

        suspend fun run(): String? {
            var wakeLock: PowerManager.WakeLock? = null
            val p2p = scannedLink
            var outcome: String? = null
            var manualPing: YadeaInstrumentNetwork.Ping? = null
            try {
                if (stopping.get()) return null
                val provider = if (source == YadeaSource.CarWith) {
                    StartupRequirements.carWithSourceProvider(this@YadeaProjectionService)
                        ?: error(getString(R.string.phone_carwith_unavailable))
                } else {
                    if (source == YadeaSource.SelfDraw && !io.github.hypercar.shizuku.ShizukuTools.verifyReady())
                        error(getString(R.string.phone_yadea_require_shizuku))
                    if (!source.installed(this@YadeaProjectionService)) error("本机未安装或未启用 ${source.title}")
                    null
                }
                val sourceTitle = provider?.label ?: source.title
                owner = HyperCarRepo.claimYadeaSource()
                if (owner == 0L) error("请先结束当前 CarPlay 会话")
                if (stopping.get()) return outcome
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HyperCar:YadeaProjection")
                    .apply { setReferenceCounted(false); acquire() }
                update { it.copy(link = LinkState.Negotiating("等待仪表协商尺寸和帧率…")) }
                val connectivity = getSystemService(ConnectivityManager::class.java)
                val host: String
                val network: Network?
                val localAddress: Inet4Address?
                if (peer != null) {
                    update { it.copy(link = LinkState.Negotiating("正在连接 ${peer.name.ifBlank { peer.address }} 的 Wi-Fi Direct…")) }
                    val link = p2p ?: error("扫描会话已结束，请重新扫描仪表")
                    host = coroutineScope {
                        val connection = async { link.connect(peer) }
                        p2pConnectJob.set(connection)
                        if (stopping.get()) connection.cancel()
                        try {
                            connection.await()
                        } finally {
                            p2pConnectJob.compareAndSet(connection, null)
                        }
                    }
                    network = null
                    val interfaceName = link.interfaceName ?: error("未获取到 Wi-Fi Direct 接口")
                    localAddress = awaitP2pAddress(link, interfaceName, host)
                    update { it.copy(link = LinkState.Negotiating("已连接 Wi-Fi Direct，正在协商仪表画面…")) }
                } else if (apSsid != null) {
                    update { it.copy(link = LinkState.Negotiating("正在连接仪表 AP $apSsid…")) }
                    val link = YadeaApNetwork(this@YadeaProjectionService)
                    apNetwork = link
                    network = coroutineScope {
                        val connection = async { link.connect(apSsid, apPsk ?: error("仪表 AP 密码为空"), apBssid) }
                        apConnectJob.set(connection)
                        if (stopping.get()) connection.cancel()
                        try {
                            connection.await()
                        } finally {
                            apConnectJob.compareAndSet(connection, null)
                        }
                    }
                    host = YadeaAp.TARGET_IP
                    localAddress = null
                    update { it.copy(link = LinkState.Negotiating("已连接仪表 AP，正在协商仪表画面…")) }
                } else {
                    host = checkNotNull(manualHost)
                    localAddress = null
                    val address = checkNotNull(YadeaInstrumentNetwork.parseAddress(host))
                    val route = YadeaInstrumentNetwork.findRoute(connectivity, address)
                        ?: error(YadeaInstrumentNetwork.Ping.NoRoute.message)
                    network = route.network
                    update { it.copy(link = LinkState.Negotiating("正在 Ping 仪表…")) }
                    manualPing = YadeaInstrumentNetwork.ping(route, address)
                    android.util.Log.i("YadeaNetwork", "手动 IP Ping 结果 ${manualPing.name}")
                    if (stopping.get()) return null
                    update { it.copy(link = LinkState.Negotiating("正在连接投屏端口 TCP ${YadeaInstrumentNetwork.CONTROL_PORT}…")) }
                }
                val display = transport.connect(host, network = network, localAddress = localAddress)
                connected.set(true)
                if (stopping.get()) return outcome
                // HyperCar's source canvas limit is independent of the instrument JPEG dimensions.
                val scale = minOf(1.0, 2560.0 / maxOf(display.width, display.height))
                val sourceWidth = ((display.width * scale).toInt() / 2 * 2).coerceAtLeast(2)
                val sourceHeight = ((display.height * scale).toInt() / 2 * 2).coerceAtLeast(2)
                val waiting = when (source) {
                    YadeaSource.SelfDraw -> "正在启动自绘界面…"
                    YadeaSource.SystemCarLife -> "请在手机车联中打开 CarLife+ 无线连接，然后返回此页。"
                    YadeaSource.CarWith -> "正在启动 $sourceTitle…"
                }
                update { it.copy(link = LinkState.Negotiating(waiting), display = display,
                    requestedSize = sourceWidth to sourceHeight) }
                HyperCarRepo.log("YADEA: instrument=${display.width}x${display.height}@${display.fps} " +
                    "confirmed=${display.negotiated} format=${display.imageFormat} capabilities=${display.capabilities} " +
                    "request=${sourceWidth}x${sourceHeight} source=$sourceTitle")
                val outgoing = MaxFpsFrameSink(display.fps)
                frameSink = outgoing
                val player = YadeaAudio(this@YadeaProjectionService) { route -> update { it.copy(route = route) } }
                audio = player
                player.setPreferredDevice(requestedRoute.get())
                val decoder = YadeaVideo(display.width, display.height, display.fps,
                    onPreview = { bitmap ->
                        if (!stopping.get()) {
                            if (preview.subscriptionCount.value > 0) {
                                preview.value = YadeaPreviewFrame(bitmap, previewPages.current)
                            } else bitmap.recycle()
                        } else bitmap.recycle()
                    },
                    onJpeg = { data -> if (!stopping.get()) frameSink?.offer(data) },
                    onError = { error -> failure.compareAndSet(null, error) },
                    requestKeyFrame = {
                        if (!stopping.get()) {
                            if (source == YadeaSource.SelfDraw) CarUiCaster.requestKeyFrame()
                            else RustCoreBridge.nativeYadeaRequestKeyFrame(owner)
                        }
                    },
                    previewWanted = { preview.subscriptionCount.value > 0 },
                )
                video = decoder
                if (source != YadeaSource.SelfDraw) entry.begin(owner, provider)
                val deviceId = SettingsStore.manualBtMac ?: SettingsStore.stableDeviceId
                val config = JSONObject()
                    .put("device_id", deviceId)
                    .put("car_ip", "127.0.0.1").put("airplay_port", 0).put("identity_path", "")
                    .put("width", sourceWidth).put("height", sourceHeight).put("fps", display.fps)
                    .put("carlife_source", source != YadeaSource.SelfDraw)
                    .put("system_carlife_source", source == YadeaSource.SystemCarLife ||
                        (source == YadeaSource.CarWith && provider?.systemEngine == true))
                    .put("hu_bt_address", deviceId).put("hu_bt_name", "HyperCar")
                    .put("hu_manufacturer", "HyperCar").put("hu_model", "HyperCar HU")
                    .put("carwith_cached_canvas", display.negotiated)
                    .put("carwith_cached_max_fps", display.fps)
                val listener = object : RustCoreBridge.YadeaSourceListener {
                    override fun onVideo(data: ByteArray, ptsUs: Long, codec: Int) {
                        if (!stopping.get()) decoder.offerVideo(data, ptsUs, codec)
                    }
                    override fun onSourceSize(width: Int, height: Int) {
                        if (stopping.get() || width < 2 || height < 2) return
                        val size = width to height
                        decoder.setSourceSize(width, height, ::clearPublishedFrames)
                        sourceSize.set(size)
                        update { it.copy(sourceSize = size) }
                        HyperCarRepo.log("YADEA: actual source=${width}x${height}")
                    }
                    override fun onSourceReset() {
                        sourceSize.set(null)
                        decoder.reset(::clearPublishedFrames)
                        player.stop(false)
                        player.stop(true)
                        update { it.copy(link = LinkState.Negotiating(waiting), sourceSize = null,
                            awaitingSystemCarLife = source == YadeaSource.SystemCarLife) }
                    }
                    override fun onVideoDisconnected() {
                        decoder.reset(::clearPublishedFrames)
                        sourceSize.get()?.let { (width, height) -> decoder.setSourceSize(width, height) }
                        update { it.copy(link = LinkState.Negotiating("导航画面已断开，正在等待恢复…"),
                            awaitingSystemCarLife = source == YadeaSource.SystemCarLife) }
                        if (!stopping.get()) RustCoreBridge.nativeYadeaRequestKeyFrame(owner)
                    }
                    override fun onAudioFormat(tts: Boolean, rate: Int, channels: Int) = player.configure(tts, rate, channels)
                    override fun onAudioStop(tts: Boolean) = player.stop(tts)
                    override fun onAudio(tts: Boolean, rate: Int, channels: Int, pcm: ByteArray) = player.offer(tts, rate, channels, pcm)
                    override fun onReopen(startup: Boolean) {
                        if (source == YadeaSource.CarWith &&
                            io.github.hypercar.session.CarLifeSourcePolicy.shouldReopen("carwith", startup, provider) &&
                            entry.claimReopen(owner, startup)) launchCarWith()
                    }
                    override fun onSourceClosed() {
                        if (!stopping.get()) failure.compareAndSet(null, IOException("导航来源已关闭"))
                    }
                }
                if (stopping.get()) return outcome
                if (source == YadeaSource.SelfDraw) {
                    val startedSource = selfDrawLease.start(owner) {
                        CarUiCaster.startForYadea(
                            this@YadeaProjectionService,
                            onVideo = { data, ptsUs, codec -> if (!stopping.get()) decoder.offerVideo(data, ptsUs, codec) },
                            onAudio = { pcm, rate, channels ->
                                if (!stopping.get()) {
                                    val format = rate to channels
                                    if (selfDrawAudioFormat.getAndSet(format) != format) player.configure(false, rate, channels)
                                    player.offer(false, rate, channels, pcm.toYadeaPcmBytes())
                                }
                            },
                            onPageChanged = { decoder.invalidatePage(::clearPublishedFrames) },
                        )
                    }
                    if (!CarUiCaster.running) error("无法启动自绘界面：" + startedSource)
                    val canvas = CarUiCaster.yadeaCanvasSize()
                    sourceSize.set(canvas)
                    decoder.setSourceSize(canvas.first, canvas.second)
                    update { it.copy(sourceSize = canvas) }
                } else if (!RustCoreBridge.nativeStartYadeaSource(config.toString(), owner, sourceWidth, sourceHeight,
                        display.fps, display.negotiated, listener)) error("无法启动 $sourceTitle 导航来源")
                if (source == YadeaSource.CarWith) launchCarWith()
                else if (source == YadeaSource.SystemCarLife) update { it.copy(awaitingSystemCarLife = true) }
                val started = SystemClock.elapsedRealtime()
                val timeoutMs = if (source == YadeaSource.SystemCarLife) 120_000L else 60_000L
                var nextNetworkCheck = 0L
                var statsStarted = SystemClock.elapsedRealtime()
                var statsFrames = 0
                var statsBytes = 0L
                var statsSendNanos = 0L
                while (!stopping.get()) {
                    failure.get()?.let { throw it }
                    transport.checkConnection()
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    if (nowNs >= nextNetworkCheck) {
                        val networkConnected = if (network != null) connectivity.getNetworkCapabilities(network) != null
                            else p2p?.connected?.value == true
                        check(networkConnected) { "仪表网络已断开" }
                        nextNetworkCheck = nowNs + 1_000_000_000L
                    }
                    outgoing.take()?.let { frame ->
                            val sendStarted = System.nanoTime()
                            val sent = transport.sendJpeg(frame.bytes, canSend = {
                                !stopping.get() && outgoing.isCurrent(frame)
                            })
                            statsSendNanos += System.nanoTime() - sendStarted
                            if (!sent) return@let
                            statsFrames++
                            statsBytes += frame.bytes.size
                            if (lastFrame.getAndSet(SystemClock.elapsedRealtime()) == 0L && !stopping.get()) {
                                rememberInstrument()
                            }
                            if (state.value.link is LinkState.Negotiating) update {
                                if (it.link is LinkState.Negotiating) {
                                    it.copy(link = LinkState.Connected("雅迪仪表", System.currentTimeMillis()),
                                        awaitingSystemCarLife = false)
                                } else it
                            }
                    }
                    val statsNow = SystemClock.elapsedRealtime()
                    if (statsNow - statsStarted >= 5_000L) {
                        val seconds = (statsNow - statsStarted) / 1_000.0
                        val fps = if (seconds > 0) statsFrames / seconds else 0.0
                        val averageBytes = if (statsFrames > 0) statsBytes / statsFrames else 0L
                        val averageSendMs = if (statsFrames > 0) statsSendNanos / statsFrames / 1_000_000.0 else 0.0
                        HyperCarRepo.log(
                            "YADEA-PERF: fps=${"%.1f".format(fps)} jpeg_avg=${averageBytes}B " +
                                "udp_send_avg=${"%.1f".format(averageSendMs)}ms",
                        )
                        statsStarted = statsNow
                        statsFrames = 0
                        statsBytes = 0
                        statsSendNanos = 0
                    }
                    val since = SystemClock.elapsedRealtime() - lastFrame.get().takeIf { it > 0 }.let { it ?: started }
                    if (since > timeoutMs) error("等待 $sourceTitle 画面超时，请检查手机车联后重试")
                    delay(10L)
                }
            } catch (error: Exception) {
                if (!stopping.get()) {
                    val reason = error.localizedMessage ?: error.javaClass.simpleName
                    val pingHint = manualPing?.takeIf { !connected.get() }?.message.orEmpty()
                    outcome = "投屏中断：$pingHint$reason"
                    HyperCarRepo.log("YADEA: $outcome")
                    android.util.Log.w("YadeaNetwork", outcome)
                }
            } finally {
                stopping.set(true)
                launchScope.cancel()
                if (owner > 0 && source != YadeaSource.SelfDraw) runCatching { entry.retire(owner) }
                withContext(NonCancellable) { runCatching { selfDrawLease.close(CarUiCaster::stopForYadea) } }
                runCatching { video?.close() }
                video = null
                runCatching { audio?.close() }
                runCatching { if (connected.get()) transport.finish() }
                runCatching { transport.close() }
                runCatching { apNetwork?.close() }
                withContext(NonCancellable) {
                    try {
                        if (p2p?.closeAndAwait() == false)
                            HyperCarRepo.log("YADEA: P2P 清理未在期限内确认，释放本轮投屏")
                    } finally {
                        runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                        if (owner > 0) HyperCarRepo.releaseYadeaSource(owner)
                    }
                }
            }
            return outcome
        }

        private fun rememberInstrument() {
            val address = bluetoothAddress ?: return
            when {
                peer != null -> SettingsStore.yadea.rememberTarget(
                    YadeaConnectionMode.P2p, address, YadeaRememberedTarget(peer.name, peer.address),
                )
                apSsid != null -> SettingsStore.yadea.rememberTarget(
                    YadeaConnectionMode.Ap, address, YadeaRememberedTarget(apSsid, apBssid),
                )
            }
        }

        private fun ShortArray.toYadeaPcmBytes(): ByteArray = ByteArray(size * 2).also { bytes ->
            for (index in indices) {
                val sample = this[index].toInt()
                bytes[index * 2] = sample.toByte()
                bytes[index * 2 + 1] = (sample shr 8).toByte()
            }
        }

        private fun launchCarWith() {
            launchScope.launch {
                if (stopping.get()) return@launch
                val detail = HyperCarRepo.launchCarWith(this@YadeaProjectionService, owner, entry)
                HyperCarRepo.log("YADEA: CarWith 启动 $detail")
            }
        }

        private suspend fun awaitP2pAddress(link: YadeaP2p, interfaceName: String, host: String): Inet4Address {
            val remote = InetAddresses.parseNumericAddress(host)
            return withTimeoutOrNull(5_000) {
                var local: Inet4Address? = null
                while (local == null && link.connected.value && !stopping.get()) {
                    // The P2P group can be reported before DHCP assigns a local address.
                    local = NetworkInterface.getByName(interfaceName)?.inetAddresses?.toList()
                        ?.filterIsInstance<Inet4Address>()
                        ?.firstOrNull { it != remote && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    if (local == null) delay(150)
                }
                local
            } ?: error("未获取到 Wi-Fi Direct 本机地址")
        }
    }

    companion object {
        internal const val CHANNEL = "yadea-projection"
        private const val NOTIFICATION_ID = 8888
        private const val EXTRA_HOST = "host"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_PEER_NAME = "peer_name"
        private const val EXTRA_PEER_ADDRESS = "peer_address"
        private const val EXTRA_AP_SSID = "ap_ssid"
        private const val EXTRA_AP_PSK = "ap_psk"
        private const val EXTRA_AP_BSSID = "ap_bssid"
        private const val EXTRA_BLUETOOTH_ADDRESS = "vehicle_bluetooth_address"
        private const val EXTRA_ROUTE = "route"
        private const val ACTION_STOP = "io.github.hypercar.yadea.STOP"
        private val current = AtomicReference<YadeaProjectionService.Session?>()
        private val pendingP2p = AtomicReference<YadeaP2p?>()
        private val state = MutableStateFlow(YadeaSessionState())
        private val preview = MutableStateFlow<YadeaPreviewFrame?>(null)
        private val selectedRoute = MutableStateFlow<Int?>(null)
        internal val sessionState = state.asStateFlow()
        internal val previewFrames = preview.asStateFlow()
        internal val audioRoute = selectedRoute.asStateFlow()

        internal fun isValidInstrumentIp(host: String): Boolean =
            YadeaInstrumentNetwork.parseAddress(host) != null

        private fun failureState(reason: String) = YadeaSessionState(link = LinkState.Failed(reason, recoverable = false))

        internal fun start(context: Context, source: YadeaSource, host: String) {
            begin(context, source, host, null, null)
        }

        internal fun startP2p(
            context: Context,
            source: YadeaSource,
            peer: YadeaP2pPeer,
            scanner: YadeaP2p,
            bluetoothAddress: String? = null,
        ) {
            begin(context, source, null, peer, scanner, bluetoothAddress = bluetoothAddress)
        }

        internal fun startAp(
            context: Context,
            source: YadeaSource,
            ssid: String,
            password: String,
            bssid: String?,
            bluetoothAddress: String? = null,
        ) {
            begin(context, source, null, null, null, ssid, password, bssid, bluetoothAddress)
        }

        private fun begin(
            context: Context,
            source: YadeaSource,
            host: String?,
            peer: YadeaP2pPeer?,
            scanner: YadeaP2p?,
            apSsid: String? = null,
            apPsk: String? = null,
            apBssid: String? = null,
            bluetoothAddress: String? = null,
        ) {
            val ip = host?.trim().orEmpty()
            if (state.value.active) {
                scanner?.close()
                return
            }
            if (SettingsStore.projectionTarget != ProjectionTarget.Yadea || scanner != null &&
                (scanner.closing || !SettingsStore.yadea.allowsWifiDirect(SettingsStore.projectionTarget))) {
                scanner?.close()
                return
            }
            if (peer == null && apSsid == null && !isValidInstrumentIp(ip)) {
                state.value = failureState("请输入有效的仪表 IP 地址")
                return
            }
            val route = selectedRoute.value?.takeIf { id -> yadeaAudioOutputs(context).any { it.id == id } }
            selectedRoute.value = route
            state.value = YadeaSessionState(link = LinkState.Negotiating("正在启动投屏…"))
            val intent = Intent(context, YadeaProjectionService::class.java)
                .putExtra(EXTRA_SOURCE, source.name).putExtra(EXTRA_ROUTE, route ?: -1)
            if (bluetoothAddress != null) intent.putExtra(EXTRA_BLUETOOTH_ADDRESS, bluetoothAddress)
            when {
                apSsid != null -> intent.putExtra(EXTRA_AP_SSID, apSsid).putExtra(EXTRA_AP_PSK, apPsk.orEmpty())
                    .also { if (apBssid != null) it.putExtra(EXTRA_AP_BSSID, apBssid) }
                peer == null -> intent.putExtra(EXTRA_HOST, ip)
                else -> intent.putExtra(EXTRA_PEER_NAME, peer.name).putExtra(EXTRA_PEER_ADDRESS, peer.address)
            }
            pendingP2p.getAndSet(scanner)?.close()
            runCatching { context.startForegroundService(intent) }.onFailure {
                pendingP2p.getAndSet(null)?.close()
                state.value = failureState("无法启动投屏：${it.localizedMessage}")
            }
        }

        internal fun stop() {
            current.get()?.let { it.requestStop(); return }
            state.update { if (it.active) it.copy(link = LinkState.Stopping) else it }
        }

        internal fun setRoute(route: Int?) {
            selectedRoute.value = route
            current.get()?.setRoute(route)
        }
        internal fun touch(page: YadeaPreviewPage, action: Int, x: Float, y: Float): Boolean = runCatching {
            current.get()?.touch(page, action, x, y) == true
        }.getOrDefault(false)
    }
}
