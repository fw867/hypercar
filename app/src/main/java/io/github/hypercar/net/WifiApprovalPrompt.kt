package io.github.hypercar.net

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.hypercar.R
import io.github.hypercar.ui.MainActivity

/**
 * Surfaces the system Wi-Fi approval dialog on ROMs that suppress it for
 * background requesters (observed on ColorOS / Android 17, OPPO PLG120):
 * a [android.net.wifi.WifiNetworkSpecifier] request submitted from the
 * foreground service never shows the confirmation dialog, so the request
 * silently times out and the car hotspot join fails without Shizuku.
 *
 * Bringing [MainActivity] to the foreground before submitting the request
 * lets SystemUI present the dialog; the high-importance notification is the
 * fallback when the background activity start is blocked. The hotspot
 * password is never included.
 */
internal object WifiApprovalPrompt {
    private const val CHANNEL = "hypercar_wifi_approval"
    private const val NOTIFICATION_ID = 0x4843

    /** Returns a log-safe summary of what was surfaced. */
    fun surface(context: Context, ssid: String): String {
        val app = context.applicationContext
        val open = Intent(app, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
        )
        val pending = PendingIntent.getActivity(
            app,
            NOTIFICATION_ID,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val manager = app.getSystemService(NotificationManager::class.java)
        var notified = false
        if (manager != null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    app.getString(R.string.notification_wifi_approval_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { setShowBadge(false) },
            )
            val notification = NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(app.getString(R.string.notification_wifi_approval_title))
                .setContentText(app.getString(R.string.notification_wifi_approval_text, ssid))
                .setContentIntent(pending)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .build()
            notified = runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
        }
        // SYSTEM_ALERT_WINDOW (already required for auto-wake) exempts this
        // start from background-activity-launch restrictions on most ROMs.
        val started = runCatching { app.startActivity(open) }.isSuccess
        return "activity_started=$started notification_posted=$notified"
    }

    fun dismiss(context: Context) {
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID)
        }
    }
}
