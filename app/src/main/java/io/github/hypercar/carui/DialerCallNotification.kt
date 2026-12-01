package io.github.hypercar.carui

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import io.github.hypercar.iap2.Iap2CallState

private const val XIAOMI_IN_CALL_UI = "com.android.incallui"

internal data class XiaomiCallActions(val state: Iap2CallState, val answer: Int?, val end: Int?)

internal data class XiaomiCallActionLabels(val answer: String?, val decline: String?, val hangUp: String?) {
    fun match(titles: List<String>): XiaomiCallActions? {
        fun matches(label: String?) = titles.indices.filter { label != null && titles[it] == label }
        val answers = matches(answer)
        val declines = matches(decline)
        val hangUps = matches(hangUp)
        return when {
            answers.size == 1 && declines.size == 1 && answers != declines && hangUps.isEmpty() ->
                XiaomiCallActions(Iap2CallState.RINGING, answers.single(), declines.single())
            hangUps.size == 1 && answers.isEmpty() && declines.isEmpty() ->
                XiaomiCallActions(Iap2CallState.ACTIVE, null, hangUps.single())
            else -> null
        }
    }
}

internal data class DialerCallNotification(
    val popup: CarCallPopup, val answer: PendingIntent?, val end: PendingIntent?, val postedAt: Long,
    val legacy: Boolean = false,
) {
    fun intent(context: Context, action: CarCallAction): PendingIntent? {
        if (action !in popup.actions) return null
        if (legacy) {
            val expected = if (popup.state == Iap2CallState.RINGING) TelephonyManager.CALL_STATE_RINGING
                else TelephonyManager.CALL_STATE_OFFHOOK
            if (CarCellularCall.readPhoneState(context) != expected) return null
        }
        return when (action) {
            CarCallAction.ANSWER -> answer
            CarCallAction.END -> end
        }
    }

    companion object {
        private val phoneNumber = Regex("""\+?\d[\d ()-]{1,38}""")

        fun select(context: Context, notifications: Array<out StatusBarNotification>): DialerCallNotification? {
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
            val systemDialer = telecom.systemDialerPackage
            val dialers = setOfNotNull(telecom.defaultDialerPackage, systemDialer)
            val xiaomi = notifications.any { it.packageName == XIAOMI_IN_CALL_UI } &&
                isTrustedXiaomiInCallUi(context.packageManager, systemDialer)
            return notifications.asSequence().filter { it.user == Process.myUserHandle() &&
                (it.packageName in dialers || xiaomi && it.packageName == XIAOMI_IN_CALL_UI) }
                .mapNotNull { runCatching { fromNotification(context, it, xiaomi) }.getOrNull() }
                .sortedWith(compareByDescending<DialerCallNotification> { it.popup.state == Iap2CallState.RINGING }
                    .thenByDescending { it.postedAt })
                .firstOrNull()
        }

        fun isCallStyle(notification: Notification): Boolean =
            notification.extras.getString(Notification.EXTRA_TEMPLATE) == Notification.CallStyle::class.java.name

        @Suppress("DEPRECATION") // API 31 lacks getParcelable(key, Class).
        private fun fromNotification(context: Context, sbn: StatusBarNotification, xiaomi: Boolean): DialerCallNotification? {
            val notification = sbn.notification
            if (notification.visibility == Notification.VISIBILITY_SECRET) return null
            if (!isCallStyle(notification)) {
                return if (xiaomi && sbn.packageName == XIAOMI_IN_CALL_UI) fromXiaomiLegacy(context, sbn) else null
            }
            val extras = notification.extras
            fun intent(key: String): PendingIntent? =
                extras.getParcelable<PendingIntent>(key)?.takeIf { sbn.owns(it) }
            val state: Iap2CallState
            val answer: PendingIntent?
            val end: PendingIntent?
            when (extras.getInt(Notification.EXTRA_CALL_TYPE)) {
                Notification.CallStyle.CALL_TYPE_INCOMING -> {
                    state = Iap2CallState.RINGING
                    answer = intent(Notification.EXTRA_ANSWER_INTENT)
                    end = intent(Notification.EXTRA_DECLINE_INTENT)
                }
                Notification.CallStyle.CALL_TYPE_ONGOING -> {
                    state = Iap2CallState.ACTIVE
                    answer = null
                    end = intent(Notification.EXTRA_HANG_UP_INTENT)
                }
                else -> return null
            }
            val person = extras.getParcelable<Person>(Notification.EXTRA_CALL_PERSON)
            val number = person?.uri.telNumber() ?: notification.peopleNumber() ?: person?.name.asPhoneNumber()
                ?: notification.xiaomiNumber().takeIf { xiaomi && sbn.packageName == XIAOMI_IN_CALL_UI }
            return build(sbn, state, number, answer, end)
        }

        @Suppress("DiscouragedApi") // Lookup the installed dialer's own localized labels.
        private fun fromXiaomiLegacy(context: Context, sbn: StatusBarNotification): DialerCallNotification? {
            val notification = sbn.notification
            if (sbn.tag != "incall" || sbn.id != 1 || notification.category != Notification.CATEGORY_CALL) return null
            val resources = context.packageManager.getResourcesForApplication(sbn.packageName)
            fun label(name: String) = resources.getIdentifier(name, "string", sbn.packageName).takeIf { it != 0 }
                ?.let(resources::getString)
            val actions = notification.actions.orEmpty().filter { action -> action.actionIntent?.let { sbn.owns(it) } == true }
            val match = XiaomiCallActionLabels(label("description_target_answer"), label("notification_action_dismiss"),
                label("notification_action_end_call")).match(actions.map { it.title.toString() }) ?: return null
            val number = notification.peopleNumber() ?: notification.xiaomiNumber()
            return build(sbn, match.state, number, match.answer?.let { actions[it].actionIntent },
                match.end?.let { actions[it].actionIntent }, legacy = true)
        }

        @Suppress("DEPRECATION") // Xiaomi's legacy notifier publishes references via Builder.addPerson(String).
        private fun Notification.peopleNumber(): String? = extras.getStringArray(Notification.EXTRA_PEOPLE).orEmpty()
            .mapNotNull { it.telNumber() }.distinct().singleOrNull()

        // Xiaomi displays the number before optional caller ID and location, separated by two spaces.
        private fun Notification.xiaomiNumber(): String? = extras.getCharSequence(Notification.EXTRA_TITLE).asPhoneNumber()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.substringBefore("  ").asPhoneNumber()

        private fun String?.telNumber(): String? = this?.let(Uri::parse)?.takeIf { it.scheme == "tel" }
            ?.schemeSpecificPart.asPhoneNumber()

        private fun CharSequence?.asPhoneNumber(): String? = this?.toString()?.trim()?.takeIf(phoneNumber::matches)

        private fun StatusBarNotification.owns(intent: PendingIntent): Boolean =
            intent.creatorPackage == packageName && intent.creatorUserHandle == user && intent.creatorUid == uid

        @Suppress("DEPRECATION") // ResolveInfoFlags requires API 33.
        private fun isTrustedXiaomiInCallUi(packages: PackageManager, systemDialer: String?): Boolean {
            if (systemDialer == null || !android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
                packages.checkSignatures(systemDialer, XIAOMI_IN_CALL_UI) != PackageManager.SIGNATURE_MATCH) return false
            return packages.queryIntentServices(Intent("android.telecom.InCallService").setPackage(XIAOMI_IN_CALL_UI),
                PackageManager.MATCH_SYSTEM_ONLY or PackageManager.GET_META_DATA)
                .any { service -> service.serviceInfo?.let {
                    it.exported && it.permission == Manifest.permission.BIND_INCALL_SERVICE &&
                        it.metaData?.getBoolean("android.telecom.IN_CALL_SERVICE_UI") == true
                } == true }
        }

        private fun build(sbn: StatusBarNotification, state: Iap2CallState, number: String?,
            answer: PendingIntent?, end: PendingIntent?, legacy: Boolean = false): DialerCallNotification {
            val actions = buildList {
                if (answer != null && answer != end) add(CarCallAction.ANSWER)
                if (end != null && end != answer) add(CarCallAction.END)
            }
            return DialerCallNotification(CarCallPopup(sbn.key, state, number, notificationTime = sbn.postTime,
                notificationActions = actions), answer, end, sbn.postTime, legacy)
        }
    }
}
