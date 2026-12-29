package io.github.hypercar.autowake

import android.app.Notification
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import io.github.hypercar.session.AsyncLogcat as Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.hypercar.HyperCarApp
import io.github.hypercar.R
import io.github.hypercar.bluetooth.ReconnectDiscoverability
import io.github.hypercar.session.AutomaticConnectionPolicy.Standby
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.ProjectionTargetEpoch
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自动待机与当前会话的前台保活。待机只保持监听，不持 CPU / WiFi 锁；
 * 当前会话（含自动模式关闭时的手动连接）独立持锁。
 * ACTION_START 用于 ACL 唤醒，ACTION_LISTEN 只更新待机通知，ACTION_SESSION 保活当前会话。
 * 停止不回灌 ACL 事件，避免服务和会话层相互触发。
 */
class HyperCarService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var listeningOnly = false
    private var identityOnly = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val projectionAllowed = MutableStateFlow(false)
    @Volatile private var keeperGeneration: ProjectionHeartbeat.Session? = null
    private var foregroundTypes = 0
    private var projectionWatcher: Job? = null
    private var discoveryNotificationWatcher: Job? = null

    private fun observeProjection() {
        if (projectionWatcher != null) return
        projectionWatcher = serviceScope.launch {
            var keeper: Job? = null
            combine(projectionAllowed, HyperCarRepo.projectionOwner) { allowed, owner -> owner.takeIf { allowed } }
                .distinctUntilChanged().collect { owner ->
                val generation = owner?.let {
                    ProjectionHeartbeat.Session(it, HyperCarRepo::diagnosticLogEpoch, HyperCarRepo::logDiagnostic,
                        onObserved = { session, scheduler, at, epoch -> session.diagnostics.request(scheduler, at, epoch) })
                }
                val previous = keeperGeneration
                keeperGeneration = generation
                previous?.finish()
                keeper?.cancel()
                if (projectionAllowed.value && hasPlaybackForeground()) startForegroundSafe()
                keeper = if (owner != null && generation != null) serviceScope.launch {
                    coroutineScope {
                        launch { generation.main.watch { projectionCurrent(owner, generation) } }
                        launch(Dispatchers.Default) { generation.worker.watch { projectionCurrent(owner, generation) } }
                        launch(Dispatchers.IO) { collectProjectionState(generation) }
                        launch {
                            HyperCarRepo.phoneUiVisibility.drop(1).collect { visible ->
                                generation.requestState(if (visible) "foreground" else "background")
                            }
                        }
                        ProjectionPlayback.withTrackSlot { holdProjectionPlayback(owner, generation) }
                    }
                } else null
            }
        }
    }

    private fun ProjectionHeartbeat.Session.requestState(reason: String) =
        diagnostics.request(reason, SystemClock.elapsedRealtime(), HyperCarRepo.diagnosticLogEpoch())

    private suspend fun collectProjectionState(session: ProjectionHeartbeat.Session) {
        session.diagnostics.collect(
            current = { projectionCurrent(session.engine, session) && HyperCarRepo.diagnosticLogEpoch() == it },
            read = { event ->
                val now = SystemClock.elapsedRealtime()
                val keeper = session.diagnostics.keeperState(event.epoch, now)
                val pump = HyperCarRepo.projectionPumpState(session.engine, event.epoch)
                // Ask Android for the active types, not the mask passed to startForeground().
                val types = runCatching { foregroundServiceType }.getOrNull()
                val playback = types?.let { it and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK != 0 }
                val power = io.github.hypercar.session.AudioScheduling.backgroundState(this@HyperCarService)
                "FREEZE-STATE: engine=${session.engine} scheduler=${event.reason} elapsed_ms=${event.at} " +
                    "sample_delay_ms=${now - event.at} fgsTypes=${types?.let { "0x${it.toString(16)}" } ?: "NA"} " +
                    "fgsPlayback=${playback ?: "NA"} $keeper $pump $power"
            },
            emit = HyperCarRepo::logDiagnostic,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Acknowledge Android's foreground start before settings, association validation or session locks.
        if (!ProjectionForegroundPolicy.acknowledgeStart(foregroundTypes != 0, intent?.action == ACTION_STOP) {
                publishForeground(buildNotification(starting = true), it, "startup")
            }) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (SettingsStore.projectionTarget != ProjectionTarget.CarPlay) {
            projectionAllowed.value = false
            isRunning = false
            leaveForeground()
            releaseLocks()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val automatic = intent?.action != ACTION_SESSION
        val device = intent?.takeIf { it.action == ACTION_START }?.let(::deviceOf)
        val serviceStart = intent?.serviceStart(device)
        if (serviceStart?.source is ProjectionTargetEpoch.Wake.Companion) {
            return HyperCarRepo.withCurrentCompanionServiceStart(serviceStart) {
                startCurrentCommand(intent, startId, automatic, device, serviceStart)
            } ?: ignoreServiceStart(startId)
        }
        if (intent != null && (!HyperCarRepo.isCarPlayServiceStartCurrent(serviceStart, automatic) ||
            !automatic && !HyperCarRepo.isCarPlayServiceSessionCurrent(intent.getLongExtra(EXTRA_SERVICE_SESSION, -1)))) {
            return ignoreServiceStart(startId)
        }
        return startCurrentCommand(intent, startId, automatic, device, serviceStart)
    }

    private fun startCurrentCommand(intent: Intent?, startId: Int, automatic: Boolean, device: BluetoothDevice?,
                                    serviceStart: ProjectionTargetEpoch.ServiceStart?): Int {
        val autoEnabled = SettingsStore.autoConnect
        if (intent?.action == ACTION_STANDBY) {
            val shown = Standby.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_STANDBY) }
            if (serviceStart != null && shown != null && listeningOnly && isRunning)
                HyperCarRepo.standbyNotificationAction(applicationContext, serviceStart, shown)
            return ignoreServiceStart(startId)
        }
        if (intent?.action == ACTION_COMPANION && !CompanionWakePolicy.accepts(
                autoEnabled, SettingsStore.targetCarMac, intent.getStringExtra(EXTRA_ADDRESS),
            )) {
            return ignoreServiceStart(startId)
        }
        val paused = autoEnabled && io.github.hypercar.session.HyperCarRepo.automaticPauseRemaining > 0
        val suspended = autoEnabled && automatic && SettingsStore.standbyPaused
        val requestedIdentity = intent?.action == ACTION_IDENTITY || (intent == null && paused)
        if (automatic && io.github.hypercar.session.HyperCarRepo.hasCurrentSession &&
            (requestedIdentity || intent == null || intent.action == ACTION_LISTEN)) {
            return if (isRunning) START_STICKY else ignoreServiceStart(startId)
        }
        if (suspended && intent?.action != ACTION_STOP) {
            if (HyperCarRepo.hasCurrentSession) return ignoreServiceStart(startId)
            // Keep the notification only. Do not forward ACL wakes, acquire locks or keep SDP.
            projectionAllowed.value = false
            listeningOnly = true
            identityOnly = false
            releaseLocks()
            startForegroundSafe()
            isRunning = true
            return START_STICKY
        }
        if (automatic && paused) {
            if (io.github.hypercar.session.HyperCarRepo.hasCurrentSession) {
                stopUnusedStart(startId)
                return START_NOT_STICKY
            }
            if (!requestedIdentity) {
                io.github.hypercar.session.HyperCarRepo.startAutomaticListening(this)
                leaveForeground()
                releaseLocks()
                isRunning = false
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        identityOnly = requestedIdentity && paused
        if (automatic && autoEnabled && !identityOnly && !io.github.hypercar.session.HyperCarRepo.hasCurrentSession) {
            val readiness = io.github.hypercar.session.StartupRequirements.read(this)
            val pendingWake = readiness.waitingOnlyForShizuku && serviceStart?.source != null
            val keepListener = readiness.waitingForStandbyGrant && HyperCarRepo.hasStandbyListener &&
                (intent == null || intent.action == ACTION_LISTEN)
            if (!pendingWake && !keepListener && readiness.automaticStandbyIssues.isNotEmpty()) {
                // A sticky restart may restore standby, but it has no original request to authorize a preference write.
                if (serviceStart != null && !HyperCarRepo.isCarPlayServiceStartCurrent(serviceStart, automatic)) {
                    return ignoreServiceStart(startId)
                }
                if (readiness.bluetoothEnabled && !readiness.waitingForStandbyGrant && serviceStart != null) {
                    HyperCarRepo.disableAutoConnectAfterServiceCheck(this, serviceStart)
                }
                leaveForeground()
                releaseLocks()
                isRunning = false
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        if (intent?.action == ACTION_STOP ||
            (automatic && !autoEnabled && !io.github.hypercar.session.HyperCarRepo.hasCurrentSession)) {
            isRunning = false
            leaveForeground()
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }
        if (automatic && !autoEnabled) return ignoreServiceStart(startId)
        listeningOnly = requestedIdentity || intent == null || intent.action == ACTION_LISTEN
        startForegroundSafe(playback = !listeningOnly && hasPlaybackForeground())
        projectionAllowed.value = !listeningOnly && foregroundTypes != 0
        if (listeningOnly) releaseLocks() else acquireLocks()
        isRunning = true
        observeProjection()
        if (discoveryNotificationWatcher == null) discoveryNotificationWatcher = serviceScope.launch {
            ReconnectDiscoverability.bmwInvitationOffer.collect {
                if (isRunning && foregroundTypes != 0) refreshNotification()
            }
        }
        if (device != null && serviceStart?.source is ProjectionTargetEpoch.Wake.Acl) {
            runCatching {
                AutoStart.handler?.invoke(applicationContext, device, true, serviceStart.source.observedAt, serviceStart)
            }
                .onFailure { Log.e(TAG, "触发会话失败", it) }
        } else if (serviceStart?.source is ProjectionTargetEpoch.Wake.Companion) {
            HyperCarRepo.connectFromCompanion(applicationContext, serviceStart, serviceStart.source.address)
        } else if (autoEnabled && (intent == null || (requestedIdentity && !paused))) {
            // 系统回收后只恢复自动待机，不能凭空重建一轮手动会话。
            io.github.hypercar.session.HyperCarRepo.startAutomaticListening(applicationContext)
        }
        return if (autoEnabled) START_STICKY else START_NOT_STICKY
    }

    private fun ignoreServiceStart(startId: Int): Int {
        stopUnusedStart(startId)
        return if (isRunning && SettingsStore.autoConnect) START_STICKY else START_NOT_STICKY
    }

    private fun stopUnusedStart(startId: Int) {
        if (!isRunning && stopSelfResult(startId)) leaveForeground()
    }

    private fun leaveForeground() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundTypes = 0
    }

    override fun onDestroy() {
        isRunning = false
        projectionAllowed.value = false
        keeperGeneration?.finish()
        keeperGeneration = null
        serviceScope.cancel()
        leaveForeground()
        releaseLocks()
        Log.i(TAG, "前台保活已停止，通知与唤醒锁已释放")
        super.onDestroy()
    }

    /**
     * 在基础前台服务上按当前会话更新通知和所需类型。
     *
     * **必须带上 microphone 类型**（权限已授权时）：语音助手要手机供麦（AudioRecord），
     * 而 Android 14+ 禁止「只有 connectedDevice 类型的 FGS」在后台录音——表现为
     * AudioRecord 静默返回 0 或直接 SecurityException（2026-10-25 定谳）。
     * 类型与 manifest 的 `connectedDevice|microphone` 对应；失败时退回纯 connectedDevice，
     * 至少保证会话能进前台（麦克风随后会在 AudioRecord 处再报一次原因）。
     */
    private fun startForegroundSafe(playback: Boolean = false) {
        val micGranted = !listeningOnly &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val notification = buildNotification()
        for (types in ProjectionForegroundPolicy.types(micGranted, playback)) {
            if (publishForeground(notification, types, "session")) return
        }
    }

    private fun publishForeground(notification: Notification, types: Int, phase: String): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
        foregroundTypes = types
        true
    } catch (error: RuntimeException) {
        Log.w(TAG, "startForeground phase=$phase types=0x${types.toString(16)} failed", error)
        false
    }

    private fun hasPlaybackForeground() = foregroundTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK != 0

    private fun projectionCurrent(owner: Long, generation: ProjectionHeartbeat.Session) = keeperGeneration === generation &&
        projectionAllowed.value && HyperCarRepo.projectionOwner.value == owner

    private suspend fun holdProjectionPlayback(owner: Long, generation: ProjectionHeartbeat.Session) = withContext(Dispatchers.IO) {
        if (!projectionCurrent(owner, generation)) return@withContext
        val track = runCatching { ProjectionPlayback.start { projectionCurrent(owner, generation) } }.getOrElse {
            HyperCarRepo.log("KEEPER: 静音音轨启动失败 ${it.javaClass.simpleName}: ${it.message}")
            generation.requestState("keeper_failed")
            return@withContext
        } ?: return@withContext
        try {
            val promoted = withContext(Dispatchers.Main.immediate) {
                if (!projectionCurrent(owner, generation)) false
                else {
                    startForegroundSafe(playback = true)
                    hasPlaybackForeground()
                }
            }
            if (promoted) {
                generation.diagnostics.track = track
                generation.requestState("keeper_started")
                HyperCarRepo.log("KEEPER: 投屏静音音轨已开始")
                awaitCancellation()
            } else {
                generation.requestState("keeper_denied")
                HyperCarRepo.log("KEEPER: 投屏静音音轨未获前台播放类型")
            }
        } finally {
            generation.diagnostics.track = null
            ProjectionPlayback.releaseAfterForeground(
                restoreForeground = {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (projectionCurrent(owner, generation) && hasPlaybackForeground()) startForegroundSafe()
                    }
                },
                releaseTrack = {
                    runCatching { track.release() }
                        .onSuccess { HyperCarRepo.log("KEEPER: 投屏静音音轨已释放") }
                        .onFailure { HyperCarRepo.log("KEEPER: 投屏静音音轨释放失败 ${it.javaClass.simpleName}") }
                },
            )
        }
    }

    /** 息屏/WiFi 保活锁：CPU 唤醒锁维持会话线程与心跳；WiFi 低延迟锁避免激进省电断流。 */
    private fun acquireLocks() {
        if (wakeLock?.isHeld == true && wifiLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HyperCar:session").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "HyperCar:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
        diagnosticLocks = wakeLock to wifiLock
    }

    private fun releaseLocks() {
        projectionAllowed.value = false
        if (diagnosticLocks?.first === wakeLock) diagnosticLocks = null
        runCatching { wakeLock?.release() }
        wakeLock = null
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    /** 渠道已在 HyperCarApp 创建（CHANNEL_LINK + R.string.notification_channel_link）。 */
    private var notificationLocales: android.os.LocaleList? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (notificationLocales == newConfig.locales) return
        if (foregroundTypes == 0) return
        refreshNotification()
    }

    private fun refreshNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(starting: Boolean = false): Notification {
        notificationLocales = resources.configuration.locales
        val standby = if (!starting && listeningOnly && SettingsStore.autoConnect && !HyperCarRepo.hasCurrentSession)
            HyperCarRepo.standbyMode else null
        val aclDiscovery = !starting && standby != Standby.MANUAL_PAUSE &&
            ReconnectDiscoverability.bmwInvitationOffer.value?.urgent == true
        // **点通知回 App 首页**（2026-10-31）：之前这条例行通知点了没反应。
        // 用 MainActivity 的 launcher intent，FLAG_ACTIVITY_SINGLE_TOP+RESET_TASK_IF_NEEDED
        // 保证不叠任务栈、回到已存在的实例（不会重建界面丢状态）。
        val open = Intent(this, io.github.hypercar.ui.MainActivity::class.java).apply {
            if (aclDiscovery) action = io.github.hypercar.ui.MainActivity.ACTION_SHOW_PROJECTION
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
            )
        }
        val pending = android.app.PendingIntent.getActivity(
            this,
            0,
            open,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val status = when {
            starting -> getString(R.string.notification_start)
            aclDiscovery -> getString(R.string.notification_allow_discoverability)
            standby == Standby.MANUAL_PAUSE -> getString(R.string.notification_standby_paused)
            identityOnly -> getString(R.string.notification_identity)
            listeningOnly -> getString(R.string.notification_listen)
            else -> getString(R.string.notification_connected)
        }
        return NotificationCompat.Builder(this, HyperCarApp.CHANNEL_LINK)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.notification_link_title))
            .setContentText(status)
            .setContentIntent(pending)
            .apply {
                if (standby != null && !aclDiscovery) {
                    val pause = standby == Standby.LISTENING
                    val command = serviceIntent(this@HyperCarService, ACTION_STANDBY)
                        .putExtra(EXTRA_STANDBY, standby.name)
                    val action = android.app.PendingIntent.getForegroundService(this@HyperCarService, 810 + standby.ordinal,
                        command, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                    val label = getString(if (pause) R.string.notification_pause else R.string.notification_resume)
                    // Some system shades hide action rows. Expose the same command when collapsed.
                    setCustomContentView(android.widget.RemoteViews(packageName, R.layout.notification_standby).apply {
                        setTextViewText(R.id.standby_status, status)
                        setTextViewText(R.id.standby_action, label)
                        setOnClickPendingIntent(R.id.standby_action, action)
                    })
                    setStyle(NotificationCompat.BigTextStyle().bigText(status))
                    addAction(if (pause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, label, action)
                }
            }
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun deviceOf(intent: Intent?): BluetoothDevice? {
        val i = intent ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            i.getParcelableExtra(EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            i.getParcelableExtra(EXTRA_DEVICE)
        }
    }

    companion object {
        private const val TAG = "HyperCarService"
        private const val NOTIFICATION_ID = 1

        // isHeld reports local ownership only. In particular it does not prove that
        // Android applies low latency Wi-Fi while the phone is asleep.
        @Volatile private var diagnosticLocks: Pair<PowerManager.WakeLock?, WifiManager.WifiLock?>? = null
        internal fun sessionLockState(): String {
            val locks = diagnosticLocks
            return "cpu_lock_held=${locks?.first?.isHeld == true} wifi_low_latency_lock_held=${locks?.second?.isHeld == true}"
        }

        /** 上车：车机 ACL 连上时（经 AutoStart.handler）拉起本服务。 */
        const val ACTION_START = "io.github.hypercar.action.AUTO_START"
        private const val ACTION_IDENTITY = "io.github.hypercar.action.IDENTITY_ONLY"
        private const val ACTION_STANDBY = "io.github.hypercar.action.STANDBY"
        private const val EXTRA_STANDBY = "io.github.hypercar.extra.STANDBY"
        private const val ACTION_LISTEN = "io.github.hypercar.action.LISTEN"
        private const val ACTION_SESSION = "io.github.hypercar.action.SESSION"
        private const val ACTION_COMPANION = "io.github.hypercar.action.COMPANION"
        private const val EXTRA_ADDRESS = "io.github.hypercar.extra.COMPANION_ADDRESS"
        private const val EXTRA_ASSOCIATION_ID = "io.github.hypercar.extra.COMPANION_ASSOCIATION"
        private const val EXTRA_PRESENCE_GENERATION = "io.github.hypercar.extra.COMPANION_PRESENCE"
        private const val EXTRA_SERVICE_ORIGIN = "io.github.hypercar.extra.SERVICE_ORIGIN"
        private const val EXTRA_SERVICE_PROJECTION = "io.github.hypercar.extra.SERVICE_PROJECTION"
        private const val EXTRA_SERVICE_AUTOMATIC = "io.github.hypercar.extra.SERVICE_AUTOMATIC"
        private const val EXTRA_SERVICE_CAR = "io.github.hypercar.extra.SERVICE_CAR"
        private const val EXTRA_WAKE_ATTEMPT = "io.github.hypercar.extra.WAKE_ATTEMPT"
        private const val EXTRA_SERVICE_SESSION = "io.github.hypercar.extra.SERVICE_SESSION"

        /** 下车：ACL 断开时（经 startService）收摊。 */
        const val ACTION_STOP = "io.github.hypercar.action.AUTO_STOP"

        /** 随 intent 传递的目标车机（BluetoothDevice），供 service 转交 handler 用。 */
        const val EXTRA_DEVICE = "io.github.hypercar.extra.DEVICE"

        /** 服务是否在前台运行（handler 据此区分「拉起服务」与「触发会话」，防循环）。 */
        @Volatile
        var isRunning: Boolean = false
            private set

        fun listenIntent(context: Context): Intent =
            serviceIntent(context, ACTION_LISTEN)

        fun identityIntent(context: Context): Intent =
            serviceIntent(context, ACTION_IDENTITY)

        fun sessionIntent(context: Context, attempt: Long): Intent =
            serviceIntent(context, ACTION_SESSION).putExtra(EXTRA_SERVICE_SESSION, attempt)

        internal fun companionIntent(context: Context, presence: ProjectionTargetEpoch.Wake.Companion): Intent =
            serviceIntent(context, ACTION_COMPANION, presence)
                .putExtra(EXTRA_ADDRESS, presence.address)
                .putExtra(EXTRA_ASSOCIATION_ID, presence.associationId)
                .putExtra(EXTRA_PRESENCE_GENERATION, presence.presenceGeneration)

        private const val EXTRA_ACL_OBSERVED_AT = "io.github.hypercar.extra.ACL_OBSERVED_AT"
        private const val EXTRA_ACL_SEQUENCE = "io.github.hypercar.extra.ACL_SEQUENCE"

        internal fun startIntent(context: Context, device: BluetoothDevice, edge: ProjectionTargetEpoch.Wake.Acl): Intent =
            serviceIntent(context, ACTION_START, edge)
                .putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_ACL_OBSERVED_AT, edge.observedAt)
                .putExtra(EXTRA_ACL_SEQUENCE, edge.sequence)

        fun stopIntent(context: Context, device: BluetoothDevice?): Intent =
            serviceIntent(context, ACTION_STOP)
                .let { if (device != null) it.putExtra(EXTRA_DEVICE, device) else it }

        private fun serviceIntent(context: Context, action: String, source: ProjectionTargetEpoch.Wake? = null): Intent =
            Intent(context, HyperCarService::class.java).setAction(action).apply {
                HyperCarRepo.captureCarPlayServiceStart(source)?.let { start ->
                    putExtra(EXTRA_SERVICE_ORIGIN, start.origin)
                    putExtra(EXTRA_SERVICE_PROJECTION, start.projection)
                    putExtra(EXTRA_SERVICE_AUTOMATIC, start.automaticRequest)
                    putExtra(EXTRA_SERVICE_CAR, start.carSelection)
                    start.wakeAttempt?.let { putExtra(EXTRA_WAKE_ATTEMPT, it) }
                }
            }

        private fun Intent.serviceStart(device: BluetoothDevice?): ProjectionTargetEpoch.ServiceStart? {
            val origin = getStringExtra(EXTRA_SERVICE_ORIGIN) ?: return null
            val source = when (action) {
                ACTION_START -> {
                    val peer = runCatching { device?.address }.getOrNull() ?: return null
                    ProjectionTargetEpoch.Wake.Acl(peer, getLongExtra(EXTRA_ACL_OBSERVED_AT, -1),
                        getLongExtra(EXTRA_ACL_SEQUENCE, -1))
                }
                ACTION_COMPANION -> ProjectionTargetEpoch.Wake.Companion(getStringExtra(EXTRA_ADDRESS) ?: return null,
                    getIntExtra(EXTRA_ASSOCIATION_ID, -1), getLongExtra(EXTRA_PRESENCE_GENERATION, -1L))
                else -> null
            }
            return ProjectionTargetEpoch.ServiceStart(origin, getLongExtra(EXTRA_SERVICE_PROJECTION, -1),
                getLongExtra(EXTRA_SERVICE_AUTOMATIC, -1), getLongExtra(EXTRA_SERVICE_CAR, -1), source,
                getLongExtra(EXTRA_WAKE_ATTEMPT, -1L).takeIf { it >= 0L })
        }
    }
}
