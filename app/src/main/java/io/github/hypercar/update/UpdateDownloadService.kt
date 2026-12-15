package io.github.hypercar.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.hypercar.R
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UpdateDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var transfer: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = UpdateInstaller.state.value as? InstallState.Downloading
        val action = intent?.action
        if (action != null) {
            if (action == request?.cancelAction) {
                transfer?.cancel()
                finish(null)
            } else if (transfer == null && request == null) {
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (transfer != null) return START_NOT_STICKY
        if (request == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val info = request.info
        try {
            notifications.createNotificationChannel(NotificationChannel(
                CHANNEL, getString(R.string.phone_updates), NotificationManager.IMPORTANCE_LOW))
            startForeground(PROGRESS, progress(request))
        } catch (_: RuntimeException) {
            finish(InstallState.Failed(info, false))
            return START_NOT_STICKY
        }
        transfer = scope.launch {
            var last = SystemClock.elapsedRealtime()
            var wasWaiting = false
            val result = UpdateInstaller.transfer(applicationContext, info) { percent, waiting ->
                val now = SystemClock.elapsedRealtime()
                if (waiting != wasWaiting || now - last >= 500 || percent == 100) {
                    wasWaiting = waiting
                    last = now
                    withContext(Dispatchers.Main.immediate) {
                        val next = request.copy(percent = percent, waiting = waiting)
                        UpdateInstaller.publish(next)
                        runCatching { notifications.notify(PROGRESS, progress(next)) }
                    }
                }
            }
            finish(result)
        }
        return START_NOT_STICKY
    }

    private fun base(info: ReleaseInfo) = Notification.Builder(this, CHANNEL)
        .setContentTitle("HyperCar ${info.version}")
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, RESULT, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE))

    private fun progress(request: InstallState.Downloading): Notification {
        val (info, percent, cancelAction) = request
        val cancel = PendingIntent.getService(this, PROGRESS,
            Intent(this, UpdateDownloadService::class.java).setAction(cancelAction), PendingIntent.FLAG_IMMUTABLE)
        return base(info).setSmallIcon(android.R.drawable.stat_sys_download)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentText(getString(if (request.waiting) R.string.phone_update_waiting else R.string.phone_update_progress, percent))
            .setProgress(100, percent, false).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.phone_cancel), cancel).build())
            .build()
    }

    private fun finish(result: InstallState?) {
        transfer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        UpdateInstaller.publish(result)
        if (result != null) {
            val message = when (result) {
                is InstallState.Ready -> R.string.phone_update_ready
                is InstallState.Failed -> if (result.verification) R.string.phone_update_invalid else R.string.phone_update_download_failed
                else -> error("Expected final download state")
            }
            UpdateInstaller.saveResult(this, result)
            runCatching {
                notifications.notify(RESULT, base(result.info).setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentText(getString(message)).setAutoCancel(true).build())
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (transfer != null) UpdateInstaller.publish(null)
        super.onDestroy()
    }

    companion object {
        internal fun cancel(context: Context, request: InstallState.Downloading) {
            context.startService(Intent(context, UpdateDownloadService::class.java).setAction(request.cancelAction))
        }

        private const val CHANNEL = "app_updates"
        private const val PROGRESS = 35901
        private const val RESULT = 35902

        internal fun clearResult(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(RESULT)
        }
    }
}
