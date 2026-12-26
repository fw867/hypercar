package io.github.hypercar.net

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.github.hypercar.R
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.delay

/**
 * Surfaces the system Wi-Fi approval dialog on ColorOS, which suppresses it
 * for background requesters (observed on ColorOS / Android 17, OPPO PLG120):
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
    private const val FOREGROUND_POLL_MS = 50L

    /**
     * The suppressed-dialog behaviour is only confirmed on the OPPO family
     * (ColorOS / OxygenOS / realme UI). Other ROMs keep the previous
     * behaviour instead of being pulled to the foreground unasked.
     */
    fun isColorOsLike(): Boolean =
        listOf(Build.MANUFACTURER, Build.BRAND).any { it?.lowercase()?.let { brand -> brand in COLOR_OS_BRANDS } == true }

    private val COLOR_OS_BRANDS = setOf("oppo", "oneplus", "realme")

    /**
     * Post the fallback notification, start [MainActivity], then wait briefly
     * for it to actually resume. `startActivity` is asynchronous: submitting
     * `requestNetwork` immediately can still look like a background request.
     * The wait is capped by [timeoutMs] so it cannot eat the join budget.
     *
     * Returns a log-safe summary of what was surfaced.
     */
    suspend fun surfaceAndAwaitForeground(context: Context, ssid: String, timeoutMs: Long, tag: String): String {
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
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(app.getString(R.string.notification_wifi_approval_title))
                .setContentText(app.getString(R.string.notification_wifi_approval_text, ssid))
                .setContentIntent(pending)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .build()
            notified = runCatching { manager.notify(tag, NOTIFICATION_ID, notification) }.isSuccess
        }
        // SYSTEM_ALERT_WINDOW (already required for auto-wake) exempts this
        // start from background-activity-launch restrictions on most ROMs.
        val started = runCatching { app.startActivity(open) }.isSuccess
        val waitStarted = SystemClock.uptimeMillis()
        val deadline = waitStarted + timeoutMs.coerceAtLeast(0)
        while (!MainActivity.isResumed && SystemClock.uptimeMillis() < deadline) {
            delay(minOf(FOREGROUND_POLL_MS, deadline - SystemClock.uptimeMillis()).coerceAtLeast(1))
        }
        val waited = SystemClock.uptimeMillis() - waitStarted
        return "activity_started=$started notification_posted=$notified " +
            "foreground_ready=${MainActivity.isResumed} foreground_wait_ms=$waited"
    }

    fun dismiss(context: Context, tag: String) {
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)
                ?.cancel(tag, NOTIFICATION_ID)
        }
    }
}
