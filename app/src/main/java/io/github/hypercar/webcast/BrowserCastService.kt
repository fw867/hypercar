package io.github.hypercar.webcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo

/**
 * 浏览器投屏的前台服务：把进程钉在前台，避免车机/手机熄屏后被 freezer 冻结。
 *
 * 为什么需要：自绘 UI、编码器、HTTP/WebSocket 服务都活在本进程里。退到后台后 Android 的
 * cached app freezer 会冻结进程，WebSocket 断掉、画面停住（实测熄屏后 `/health` 不可达）。
 *
 * 生命周期约定：
 *  - 由 [BrowserCastController.startWithService] 在内置服务成功监听**之后**启动；
 *  - 通知栏「停止」走 [ACTION_STOP]：停控制器 + 撤通知 + stopSelf，端口立即关闭；
 *  - `START_NOT_STICKY`：被系统杀掉后不自动重建，避免留下僵尸常驻通知；
 *  - 通知 id 用独立值（不占 CarPlay 待机服务的 1、也不占雅迪的 8888）；`id != 0`（0 等价 stopForeground）；
 *  - Android 14+ 必须带 `foregroundServiceType`，类型与 manifest 的 `connectedDevice` 一致；
 *  - 端口绑定失败等异常已在 Controller 消化；这里 `startForeground` 失败也会回滚停掉投屏服务；
 *  - **FGS 合规**：`startForegroundService()` 后必须 5s 内 `startForeground()`。因此在 `onCreate()` 里
 *    就发布前台通知（不再等 onStartCommand 分支判断），随后 `onStartCommand` 再决定继续运行还是
 *    立即收尾（过期启动 / ACTION_STOP / 启动后立刻停止都不会触发
 *    `ForegroundServiceDidNotStartInTimeException`）。
 */
class BrowserCastService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var lastText: String? = null
    @Volatile private var foregroundPublished = false

    private val refresh = object : Runnable {
        override fun run() {
            if (!BrowserCastController.serving) {
                stopCleanly()
                return
            }
            updateNotification()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        // startForegroundService() 之后必须 5s 内进入前台：在 onCreate 就发布（即使紧接着被
        // 停止/过期收尾，也满足 FGS 合同）。发布失败时不能留下空服务/投屏服务。
        if (!publishForeground(notificationText())) {
            BrowserCastController.stop()
            stopCleanly()
        }
    }

    /** 进入前台并发布通知；失败只记日志并返回 false（由调用方回滚）。 */
    private fun publishForeground(text: String): Boolean {
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), types)
            foregroundPublished = true
            lastText = text
            true
        } catch (error: RuntimeException) {
            HyperCarRepo.log("WEBCAST: 前台服务启动失败：${error.javaClass.simpleName} ${error.message ?: ""}")
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 通知栏「停止」：停控制器 + 撤通知 + 释放 WakeLock + stopSelf（onDestroy 再兜底一次）。
            BrowserCastController.stop()
            releaseWakeLock()
            stopCleanly()
            return START_NOT_STICKY
        }
        if (!BrowserCastController.serving) {
            // 过期/被系统拉起的 startForegroundService：投屏服务并未运行，不留下空通知。
            stopCleanly()
            return START_NOT_STICKY
        }
        if (!foregroundPublished && !publishForeground(notificationText())) {
            // onCreate 发布失败（极少见）重试仍失败：回滚停掉投屏服务。
            BrowserCastController.stop()
            stopCleanly()
            return START_NOT_STICKY
        }
        lastText = notificationText()
        acquireWakeLock()
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, REFRESH_INTERVAL_MS)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 切换系统/应用语言后重建通知文案（频道名也同步）。
        ensureChannel()
        lastText = null
        updateNotification()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        releaseWakeLock()
        foregroundPublished = false
        // 服务被外部 stopService/系统回收时也要确保内置服务一起停，避免端口常驻而 UI 显示未启动。
        if (BrowserCastController.serving) BrowserCastController.stop()
        super.onDestroy()
    }

    private fun stopCleanly() {
        handler.removeCallbacks(refresh)
        stopForegroundCompat()
        foregroundPublished = false
        lastText = null
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
    }

    private fun notificationText(): String {
        val viewers = BrowserCastController.viewers
        return if (viewers > 0) {
            getString(R.string.webcast_notification_connected, viewers)
        } else {
            getString(R.string.webcast_notification_waiting)
        }
    }

    private fun updateNotification() {
        val text = notificationText()
        if (text == lastText) return
        lastText = text
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // 每次创建都会按当前语言更新频道名/描述（语言切换后不残留旧文案）。
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.webcast_title), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.webcast_channel_desc)
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, io.github.hypercar.ui.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, BrowserCastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.webcast_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.webcast_notification_stop), stop).build())
            .build()
    }

    companion object {
        /** 通知 id：不能为 0；避开 CarPlay 待机（1）与雅迪（8888）。 */
        private const val NOTIFICATION_ID = 8889
        private const val CHANNEL_ID = "webcast"
        private const val WAKE_LOCK_TAG = "HyperCar:webcast"
        private const val REFRESH_INTERVAL_MS = 1_000L
        const val ACTION_STOP = "io.github.hypercar.webcast.STOP"

        fun start(context: Context) {
            val intent = Intent(context, BrowserCastService::class.java)
            runCatching { context.startForegroundService(intent) }
        }

        /**
         * 停止前台服务：直接 `stopService`。
         *
         * 不走 `startService(ACTION_STOP)`：调用方（`stopWithService`）通常已先把 `serving` 置回 false
         * 或服务本来就没跑，`startService` 会瞬间新建一次 Service 实例再立刻销毁，后台还可能抛
         * `BackgroundServiceStartNotAllowedException`。`onDestroy` 已完整释放 WakeLock/refresh 并兜底
         * 停控制器；通知栏按钮的 PendingIntent 仍然走 ACTION_STOP 分支。
         */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, BrowserCastService::class.java)) }
        }
    }
}
