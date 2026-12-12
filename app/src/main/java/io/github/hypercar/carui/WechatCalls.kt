package io.github.hypercar.carui

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.media.AudioManager
import android.os.Process
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.WechatCallOffers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

internal fun wechatNotificationState(channel: String?, call: Boolean, ongoing: Boolean, insistent: Boolean,
    style: Int): Iap2CallState? = when {
    style == Notification.CallStyle.CALL_TYPE_INCOMING -> Iap2CallState.RINGING
    style == Notification.CallStyle.CALL_TYPE_ONGOING -> Iap2CallState.ACTIVE
    call && ongoing && insistent && channel?.substringAfterLast('#')?.startsWith("voip_ringtone_channel") == true ->
        Iap2CallState.RINGING
    else -> null
}

internal fun wechatAction(label: CharSequence?, incoming: Boolean): CarCallAction? =
    when (label?.toString()?.trim()?.lowercase()) {
        "接听", "接通", "接聽", "语音接听", "answer", "accept" -> CarCallAction.ANSWER.takeIf { incoming }
        "拒绝", "拒絕", "拒接", "decline", "reject" -> CarCallAction.END.takeIf { incoming }
        "挂断", "掛斷", "hang up", "end call" -> CarCallAction.END
        else -> null
    }

private val invitation = Regex(
    """^(.*?)(?:正在呼叫你|邀请你(?:加入|进行)?(?:微信)?(?:语音|视频)(?:通话|聊天)|is calling you|invites you to (?:a |join a )?(?:voice|video) call)[.…。]*$""",
    RegexOption.IGNORE_CASE,
)
private val genericCallLabel = Regex(
    """(?:微信|WeChat|来电|未知|对方|有人|你的好友|新消息|通知|微信通话|(?:微信)?(?:语音|视频)(?:来电|通话|聊天)(?:中)?|(?:incoming )?(?:wechat |voice |video )?call|unknown|[0-9:]+)[.…。]*""",
    RegexOption.IGNORE_CASE,
)

private fun callerName(value: CharSequence?): String? {
    val text = value?.toString()?.trim() ?: return null
    if (text.length !in 1..128 || text.any { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) return null
    if (genericCallLabel.matches(text) || wechatAction(text, true) != null ||
        text.contains("通话") || text.contains("邀请你") || text.contains("消息") || text.contains("呼叫")) return null
    return text
}

// Only called for a verified WeChat call. Never use arbitrary notification body text as a name.
internal fun wechatCallerName(person: CharSequence?, title: CharSequence?, body: CharSequence?,
    views: List<String> = emptyList()): String? {
    callerName(person)?.let { return it }
    val lines = (listOfNotNull(title?.toString(), body?.toString()) + views).map { it.trim() }.distinct()
    val invites = lines.mapNotNull { invitation.matchEntire(it) }
    val names = invites.mapNotNull { callerName(it.groupValues[1]) }.distinct()
    if (names.isNotEmpty()) return names.singleOrNull()
    callerName(title)?.let { return it }
    // Legacy RemoteViews can put the nickname and the invitation in separate labels.
    if (invites.isEmpty()) return null
    return views.filterNot { invitation.matches(it) }.mapNotNull(::callerName).distinct().singleOrNull()
}

internal object WechatCalls {
    const val PACKAGE = "com.tencent.mm"
    private val current = MutableStateFlow<DialerCallNotification?>(null)
    val notice = current.asStateFlow()
    private val visible = MutableStateFlow<CarCallPopup?>(null)
    val popup = visible.asStateFlow()
    @Volatile var epoch: Any = Any()
        private set

    fun publish(value: DialerCallNotification?) {
        if (value != current.value) epoch = Any()
        current.value = value
    }

    fun select(context: Context, entries: Array<out StatusBarNotification>): DialerCallNotification? =
        entries.asSequence().filter { it.packageName == PACKAGE && it.user == Process.myUserHandle() }
            .sortedByDescending { it.postTime }.firstNotNullOfOrNull { entry ->
                runCatching { read(context, entry) }.getOrNull()
            }

    @Suppress("DEPRECATION", "InlinedApi") // EXTRA_CALL_TYPE is a string key. Missing extras return 0.
    private fun read(context: Context, entry: StatusBarNotification): DialerCallNotification? {
        val n = entry.notification
        if (n.visibility == Notification.VISIBILITY_SECRET || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val style = if (DialerCallNotification.isCallStyle(n)) n.extras.getInt(Notification.EXTRA_CALL_TYPE) else 0
        val state = wechatNotificationState(n.channelId, n.category == Notification.CATEGORY_CALL,
            entry.isOngoing, n.flags and Notification.FLAG_INSISTENT != 0, style) ?: return null
        if (context.packageManager.getApplicationInfo(PACKAGE, 0).uid != entry.uid) return null
        val incoming = state == Iap2CallState.RINGING
        val person = if (style != 0) n.extras.getParcelable<android.app.Person>(Notification.EXTRA_CALL_PERSON)?.name else null
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)
        val body = n.extras.getCharSequence(Notification.EXTRA_TEXT)
        var caller = wechatCallerName(person, title, body)
        val candidates = mutableMapOf<CarCallAction, MutableSet<PendingIntent>>()
        fun add(action: CarCallAction?, intent: PendingIntent?) {
            if (action != null && intent != null && intent.creatorPackage == PACKAGE &&
                intent.creatorUid == entry.uid && intent.creatorUserHandle == entry.user) {
                candidates.getOrPut(action) { mutableSetOf() }.add(intent)
            }
        }
        if (style != 0) {
            if (incoming) add(CarCallAction.ANSWER, n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT))
            add(CarCallAction.END, n.extras.getParcelable(
                if (incoming) Notification.EXTRA_DECLINE_INTENT else Notification.EXTRA_HANG_UP_INTENT))
        } else {
            n.actions.orEmpty().forEach { add(wechatAction(it.title, incoming), it.actionIntent) }
            // Inspect legacy RemoteViews for caller labels only. Controls require explicit notification actions.
            if (caller == null) {
                val labels = mutableListOf<String>()
                fun inspect(view: View) {
                    if (view.visibility != View.VISIBLE) return
                    val text = (view as? TextView)?.text
                    val action = wechatAction(view.contentDescription, incoming) ?: wechatAction(text, incoming)
                    if (action == null && !text.isNullOrBlank()) {
                        labels.add(text.toString().trim())
                    }
                    if (view is ViewGroup) for (i in 0 until view.childCount) inspect(view.getChildAt(i))
                }
                listOfNotNull(n.headsUpContentView, n.contentView, n.bigContentView).distinct()
                    .filter { it.`package` == PACKAGE }.forEach { runCatching { inspect(it.apply(context, FrameLayout(context))) } }
                caller = wechatCallerName(null, null, body, labels)
            }
        }
        val answer = candidates[CarCallAction.ANSWER]?.singleOrNull()
        val end = candidates[CarCallAction.END]?.singleOrNull()
        val actions = buildList {
            if (answer != null && answer != end) add(CarCallAction.ANSWER)
            if (end != null && end != answer) add(CarCallAction.END)
        }
        val call = CarCallPopup(entry.key, state, null, entry.postTime, notificationActions = actions,
            wechat = true, wechatCaller = caller)
        return DialerCallNotification(call, answer, end, entry.postTime)
    }

    private fun show(call: CarCallPopup?) {
        if (visible.value == call) return
        epoch = Any()
        visible.value = call
        HyperCarRepo.log("CARUI-CALL: wechat=${call?.state ?: "none"} actions=${call?.actions.orEmpty()} named=${call?.wechatCaller != null}")
    }

    suspend fun observe(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        var answered: String? = null
        try {
            combine(notice, WechatCallOffers.connected) { n, route -> n?.popup to route }
                .collectLatest { (call, route) ->
                    if (call?.id != answered) answered = null
                    if (route != null) {
                        answered = call?.id
                        show(call?.takeIf { it.state == Iap2CallState.ACTIVE }
                            ?: CarCallPopup(null, Iap2CallState.ACTIVE, null, controlsAvailable = false,
                                wechat = true, wechatCaller = call?.wechatCaller))
                        while (audio.mode == AudioManager.MODE_IN_COMMUNICATION) delay(250)
                        show(null)
                    } else if (call?.state == Iap2CallState.RINGING) {
                        if (answered != null) return@collectLatest show(null)
                        val deadline = android.os.SystemClock.elapsedRealtime() + 90_000
                        while (android.os.SystemClock.elapsedRealtime() < deadline &&
                            audio.mode in listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE)) {
                            show(call)
                            delay(150)
                        }
                        answered = call.id
                        show(null)
                    } else show(call)
                }
        } finally { show(null) }
    }
}
