package io.github.hypercar.carui

import android.Manifest
import android.app.LocaleConfig
import android.app.LocaleManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.LocaleList
import android.os.Process
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import io.github.hypercar.iap2.Iap2CallState
import java.util.Locale

private const val XIAOMI_IN_CALL_UI = "com.android.incallui"

internal data class XiaomiCallActions(val state: Iap2CallState, val answer: Int?, val end: Int?)

internal data class XiaomiCallActionLabels(val answer: String?, val decline: String?, val hangUp: String?)

internal fun xiaomiCallLabels(locales: Collection<Locale>, read: (Locale) -> XiaomiCallActionLabels): List<XiaomiCallActionLabels> {
    // Some Xiaomi builds ship both of these translations without declaring a localeConfig.
    return (locales + Locale.ENGLISH + Locale.SIMPLIFIED_CHINESE).distinct().map(read).distinct()
}

internal fun List<XiaomiCallActionLabels>.matchCallActions(titles: List<String>): XiaomiCallActions? {
    fun matches(label: (XiaomiCallActionLabels) -> String?) =
        titles.indices.filter { index -> titles[index].isNotBlank() && any { label(it) == titles[index] } }
    val answers = matches { it.answer }
    val declines = matches { it.decline }
    val hangUps = matches { it.hangUp }
    if (answers.isEmpty() && declines.isEmpty()) {
        return hangUps.singleOrNull()?.let { XiaomiCallActions(Iap2CallState.ACTIVE, null, it) }
    }
    val answer = answers.singleOrNull() ?: return null
    val decline = declines.singleOrNull() ?: return null
    if (answer == decline || hangUps.isNotEmpty()) return null
    // A ringing notification must describe both roles in one of the dialer's languages.
    if (none { it.answer == titles[answer] && it.decline == titles[decline] }) return null
    return XiaomiCallActions(Iap2CallState.RINGING, answer, decline)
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

        private fun fromXiaomiLegacy(context: Context, sbn: StatusBarNotification): DialerCallNotification? {
            val notification = sbn.notification
            if (sbn.tag != "incall" || sbn.id != 1 || notification.category != Notification.CATEGORY_CALL) return null
            val actions = notification.actions.orEmpty().filter { action -> action.actionIntent?.let { sbn.owns(it) } == true }
            if (actions.isEmpty()) return null
            val match = xiaomiActionLabels(context, sbn.packageName).matchCallActions(actions.map { it.title.toString() })
                ?: return null
            val number = notification.peopleNumber() ?: notification.xiaomiNumber()
            return build(sbn, match.state, number, match.answer?.let { actions[it].actionIntent },
                match.end?.let { actions[it].actionIntent }, legacy = true)
        }

        @Suppress("DiscouragedApi") // The resource names belong to the installed, signature-checked dialer.
        private fun xiaomiActionLabels(context: Context, packageName: String): List<XiaomiCallActionLabels> {
            val dialer = context.createPackageContext(packageName, 0)
            fun id(name: String) = dialer.resources.getIdentifier(name, "string", packageName)
            val answer = id("description_target_answer")
            val decline = id("notification_action_dismiss")
            val hangUp = id("notification_action_end_call")
            fun labels(resources: Resources): XiaomiCallActionLabels {
                fun text(id: Int) = if (id == 0) null else resources.getString(id)
                return XiaomiCallActionLabels(text(answer), text(decline), text(hangUp))
            }
            // Package resources obtained in this process may use HyperCar's app locale. Resolve
            // the dialer's system and advertised per-app languages explicitly. Reading another
            // app's selected locale requires privileges a notification listener doesn't have.
            val locales = mutableSetOf<Locale>()
            fun add(list: LocaleList?) {
                if (list != null) for (index in 0 until list.size()) locales.add(list[index])
            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(context.getSystemService(LocaleManager::class.java).systemLocales)
                val advertised = try {
                    LocaleConfig(dialer).supportedLocales
                } catch (_: RuntimeException) {
                    null
                }
                add(advertised)
            } else {
                add(Resources.getSystem().configuration.locales)
            }
            return xiaomiCallLabels(locales) { locale ->
                val localized = dialer.createConfigurationContext(Configuration().apply { setLocale(locale) })
                labels(localized.resources)
            }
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
