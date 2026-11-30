package io.github.hypercar.carui

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.net.Uri
import android.os.Process
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import io.github.hypercar.iap2.Iap2CallState

internal data class DialerCallNotification(
    val popup: CarCallPopup, val answer: PendingIntent?, val end: PendingIntent, val postedAt: Long,
) {
    fun intent(action: CarCallAction) = when (action) {
        CarCallAction.ANSWER -> answer
        CarCallAction.END -> end
    }

    companion object {
        private val phoneNumber = Regex("""\+?\d[\d ()-]{1,38}""")

        fun select(context: Context, notifications: Array<out StatusBarNotification>): DialerCallNotification? {
            val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage ?: return null
            return notifications.asSequence().filter { it.packageName == dialer && it.user == Process.myUserHandle() }
                .mapNotNull { runCatching { fromNotification(it, dialer) }.getOrNull() }
                .sortedWith(compareByDescending<DialerCallNotification> { it.answer != null }.thenByDescending { it.postedAt })
                .firstOrNull()
        }

        @Suppress("DEPRECATION") // API 31 lacks getParcelable(key, Class).
        private fun fromNotification(sbn: StatusBarNotification, dialer: String): DialerCallNotification? {
            val notification = sbn.notification
            val extras = notification.extras
            if (notification.category != Notification.CATEGORY_CALL ||
                notification.visibility == Notification.VISIBILITY_SECRET ||
                extras.getString(Notification.EXTRA_TEMPLATE) != Notification.CallStyle::class.java.name) return null
            fun intent(key: String): PendingIntent? =
                extras.getParcelable<PendingIntent>(key)?.takeIf {
                    it.creatorPackage == dialer && it.creatorUserHandle == sbn.user
                }
            val state: Iap2CallState
            val answer: PendingIntent?
            val end: PendingIntent
            when (extras.getInt(Notification.EXTRA_CALL_TYPE)) {
                Notification.CallStyle.CALL_TYPE_INCOMING -> {
                    state = Iap2CallState.RINGING
                    answer = intent(Notification.EXTRA_ANSWER_INTENT) ?: return null
                    end = intent(Notification.EXTRA_DECLINE_INTENT) ?: return null
                }
                Notification.CallStyle.CALL_TYPE_ONGOING -> {
                    state = Iap2CallState.ACTIVE
                    answer = null
                    end = intent(Notification.EXTRA_HANG_UP_INTENT) ?: return null
                }
                else -> return null
            }
            val person = extras.getParcelable<Person>(Notification.EXTRA_CALL_PERSON)
            val uri = person?.uri?.let(Uri::parse)
            val number = (uri?.takeIf { it.scheme == "tel" }?.schemeSpecificPart ?: person?.name?.toString())
                ?.trim()?.takeIf(phoneNumber::matches)
            return DialerCallNotification(CarCallPopup(sbn.key, state, number, notificationTime = sbn.postTime),
                answer, end, sbn.postTime)
        }
    }
}
