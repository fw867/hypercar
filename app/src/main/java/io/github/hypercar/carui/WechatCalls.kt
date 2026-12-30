package io.github.hypercar.carui

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.media.AudioManager
import android.os.Process
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.WechatCallOffers
import io.github.hypercar.session.WechatRoute
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.IWechatClickGuard
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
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

/** Keep the UI bound to one posting even when WeChat reuses the same notification key. */
internal class WechatNotice(val raw: DialerCallNotification, val keyLifetime: KeyLifetime = KeyLifetime(),
                            val observedAt: Long = System.nanoTime() / 1_000_000L) {
    class KeyLifetime {
        @Volatile var ended = false
            private set
        fun end() { ended = true }
    }

    val popup = raw.popup.copy(wechatInvite = Any())

    fun matches(shown: CarCallPopup) = popup == shown.copy(wechatWindowReady = false)

    private val claimed = java.util.concurrent.atomic.AtomicBoolean()
    fun dispatchOnce(send: () -> Boolean): Boolean {
        if (!claimed.compareAndSet(false, true)) return false
        val sent = runCatching(send).getOrDefault(false)
        if (!sent) claimed.set(false)
        return sent
    }

    companion object {
        fun next(old: WechatNotice?, raw: DialerCallNotification?,
                 ringingAgain: (KeyLifetime) -> Boolean = { false }): WechatNotice? = when {
            raw == null -> null
            old?.raw == raw -> old
            // A repost can change the visible details while preserving the same
            // invitation. Only debounce keys across it, never transfer click authority.
            old != null && raw.popup.state == Iap2CallState.RINGING &&
                old.popup.state == Iap2CallState.RINGING && old.popup.id == raw.popup.id &&
                old.popup.wechatCaller == raw.popup.wechatCaller &&
                old.raw.answer == raw.answer && old.raw.end == raw.end -> {
                // The new ringtone can precede the previous recorder's ended callback.
                val fresh = raw.postedAt > old.raw.postedAt &&
                    (ringingAgain(old.keyLifetime) || old.keyLifetime.ended)
                if (fresh) WechatNotice(raw) else WechatNotice(raw, old.keyLifetime)
            }
            else -> WechatNotice(raw)
        }
    }
}

/** 150 ms ticks. Wake and unlock may happen separately; probe at most twice for each. */
internal class WechatWindowScan {
    private var wasInteractive = true
    private var wakeTick = -1

    private var wasLocked = false
    private var unlockTick = -1

    fun due(tick: Int, interactive: Boolean, locked: Boolean = false): Boolean {
        if (wasLocked && !locked && tick >= 10 && unlockTick < 0) unlockTick = tick
        wasLocked = locked
        if (interactive && !wasInteractive && tick >= 10 && wakeTick < 0) wakeTick = tick
        wasInteractive = interactive
        return tick == 3 || tick == 10 || tick == 26 ||
            (unlockTick >= 0 && (tick == unlockTick || tick == unlockTick + 7)) ||
            (wakeTick >= 0 && (tick == wakeTick || tick == wakeTick + 7))
    }
}

// A previous call can leave MODE_IN_COMMUNICATION set after its route is gone.
// collectLatest cancels this wait on notification removal or a new connected route.
internal suspend fun awaitWechatRingWindow(deadline: Long, mode: () -> Int, current: () -> Boolean,
                                          now: () -> Long = android.os.SystemClock::elapsedRealtime): Boolean {
    while (now() < deadline && current()) {
        when (mode()) {
            AudioManager.MODE_IN_COMMUNICATION -> delay(150)
            AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE -> return true
            else -> return false
        }
    }
    return false
}

internal fun confirmedWechatRingtone(mode: Int?, phone: () -> Int?): Boolean =
    mode == AudioManager.MODE_RINGTONE && phone() == TelephonyManager.CALL_STATE_IDLE

// A re-post during duplex audio is ambiguous until the ringtone actually starts.
// The old recorder may end before that transition. A rebind alone is not an end.
internal class WechatRingRecheck(private val notice: WechatNotice, private val route: WechatRoute,
                                private val ownerCurrent: () -> Boolean = { true }) {
    var job: kotlinx.coroutines.Job? = null

    fun valid(posting: WechatNotice?, connected: WechatRoute?, now: Long): Boolean =
        posting != null && posting.keyLifetime === notice.keyLifetime &&
            posting.raw.postedAt == notice.raw.postedAt && route.invitation === notice.keyLifetime &&
            now - notice.observedAt in 0L until 1_000L &&
            (connected === route || connected == null && notice.keyLifetime.ended) && ownerCurrent()

    // The old recorder may end after the last repost, without a ringtone transition.
    fun confirmed(ringing: Boolean) = ringing || notice.keyLifetime.ended

    // Keep the first timestamp jump as the deadline anchor, but only the latest
    // notification can supply the action intents for a confirmed new invitation.
    fun resolve(posting: WechatNotice, connected: WechatRoute?, now: Long, ringing: Boolean = false): WechatNotice? {
        if (!valid(posting, connected, now)) return null
        return if (confirmed(ringing)) WechatNotice(posting.raw) else posting
    }
}

internal object WechatCalls {
    const val PACKAGE = "com.tencent.mm"
    private val current = MutableStateFlow<WechatNotice?>(null)
    val notice = current.asStateFlow()
    private val visible = MutableStateFlow<CarCallPopup?>(null)
    val popup = visible.asStateFlow()
    @Volatile var epoch: Any = Any()
        private set

    @Volatile private var carPlusObserver: Any? = null
    private var ringCheck: WechatRingRecheck? = null

    private fun ringing(context: Context, audio: AudioManager?) = confirmedWechatRingtone(
        runCatching { audio?.mode }.getOrNull()
    ) { CarCellularCall.readPhoneState(context) }

    fun publish(value: DialerCallNotification?, context: Context? = null) {
        val old = current.value
        val route = WechatCallOffers.connected.value
        val updated = WechatNotice.next(old, value) { key ->
            // Only a confirmed Car+ call has an invitation. A routine notification
            // refresh during duplex playback must keep the original debounce key.
            context != null && route?.invitation === key &&
                ringing(context, context.getSystemService(AudioManager::class.java))
        }
        if (updated === old) return
        val refresh = updated?.let {
            ringCheck?.resolve(it, WechatCallOffers.connected.value, System.nanoTime() / 1_000_000L)
        }
        val next = refresh ?: updated
        epoch = Any()
        current.value = next
        if (refresh != null && refresh === updated) return
        ringCheck?.job?.cancel()
        ringCheck = null
        val observer = carPlusObserver ?: return
        if (context == null || old == null || next == null || route == null ||
            next.keyLifetime !== old.keyLifetime || route.invitation !== next.keyLifetime ||
            next.raw.postedAt <= old.raw.postedAt) return
        val grant = ShizukuTools.currentGrant ?: return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val check = WechatRingRecheck(next, route) {
            carPlusObserver === observer && ShizukuTools.currentGrant === grant
        }
        ringCheck = check
        fun valid() = check.valid(current.value, WechatCallOffers.connected.value, System.nanoTime() / 1_000_000L)
        // Serialize with the notification listener. Never transfer a pending
        // click or its receipt timestamp to the newly confirmed invitation.
        check.job = windowScope.launch {
            while (valid()) {
                delay(100)
                if (!valid()) break
                val ringingNow = ringing(context, audio)
                if (!check.confirmed(ringingNow)) continue
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    if (ringCheck !== check) return@withContext
                    val latest = current.value ?: return@withContext
                    val fresh = check.resolve(latest, WechatCallOffers.connected.value,
                        System.nanoTime() / 1_000_000L, ringing = ringingNow) ?: return@withContext
                    ringCheck = null
                    epoch = Any()
                    current.compareAndSet(latest, fresh)
                }
                break
            }
        }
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

    private val windowScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    private fun available(context: Context): Boolean = HyperCarRepo.wechatEnabled() &&
        CarCellularCall.readPhoneState(context) == android.telephony.TelephonyManager.CALL_STATE_IDLE &&
        context.getSystemService(AudioManager::class.java)?.mode in listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE) &&
        ShizukuTools.isReady && SpikeShell.isConnected()

    fun click(context: Context, popup: CarCallPopup, action: CarCallAction, current: () -> Boolean) {
        if (!popup.wechatWindowReady) return
        val caller = popup.wechatCaller ?: return
        if (!popup.canFindWechatButtons || action !in popup.actions) return
        val invitation = notice.value?.takeIf { it.matches(popup) } ?: return
        windowScope.launch {
            val ok = invitation.dispatchOnce {
                val guard = object : IWechatClickGuard.Stub() {
                    override fun isCurrent(): Boolean {
                        if (android.os.Binder.getCallingUid() != 2000) return false
                        // View ownership and notification selection are checked on the app main thread.
                        val check = java.util.concurrent.FutureTask { available(context) && current() }
                        if (!android.os.Handler(android.os.Looper.getMainLooper()).post(check)) return false
                        return try { check.get(350, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        catch (_: Exception) { check.cancel(false); false }
                    }
                }
                notice.value === invitation && available(context) &&
                    SpikeShell.clickWechatVoiceButton(caller, action == CarCallAction.ANSWER, guard)
            }
            HyperCarRepo.log("CARUI-CALL: WeChat window action=$action dispatched=$ok")
        }
    }

    suspend fun observe(context: Context, carPlus: Boolean = false) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        var answered: Any? = null
        var currentRoute: WechatRoute? = null
        val observation = Any()
        if (carPlus) carPlusObserver = observation
        try {
            combine(notice, WechatCallOffers.connected) { n, route -> n to route }
                .collectLatest { (posting, route) ->
                    val call = posting?.popup
                    val invitation = if (carPlus) posting?.keyLifetime else call?.wechatInvite
                    if (route != null && route != currentRoute) {
                        answered = if (carPlus) route.invitation else invitation
                    }
                    currentRoute = route
                    if (route != null) {
                        val active = call?.takeIf { it.state == Iap2CallState.ACTIVE }
                        show(active ?: CarCallPopup(null, Iap2CallState.ACTIVE, null, controlsAvailable = false,
                            wechat = true, wechatCaller = call?.takeIf { invitation === answered }?.wechatCaller))
                        while (audio.mode == AudioManager.MODE_IN_COMMUNICATION) delay(250)
                        show(null)
                    } else if (call?.state == Iap2CallState.RINGING) {
                        if (invitation === answered || (carPlus && posting?.keyLifetime?.ended == true))
                            return@collectLatest show(null)
                        val deadline = android.os.SystemClock.elapsedRealtime() + 90_000
                        if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) show(null)
                        fun currentInvite() = notice.value?.popup == call && WechatCallOffers.connected.value == null
                        if (!awaitWechatRingWindow(deadline, { audio.mode }, ::currentInvite))
                            return@collectLatest show(null)
                        val schedule = WechatWindowScan()
                        var tick = 0
                        var displayed: CarCallPopup = call
                        var scan: kotlinx.coroutines.Deferred<Boolean>? = null
                        while (android.os.SystemClock.elapsedRealtime() < deadline && currentInvite() &&
                            audio.mode in listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE)) {
                            // Never block notification removal or ringtone shutdown on a shell Binder call.
                            if (scan?.isCompleted == true) {
                                val matched = scan.await()
                                scan = null
                                if (matched && notice.value?.popup == call && CarCallPopup.current(context) == call) {
                                    displayed = call.copy(wechatWindowReady = true)
                                }
                            }
                            show(displayed)
                            if (!displayed.wechatWindowReady && call.canFindWechatButtons && call.wechatCaller != null &&
                                scan == null && schedule.due(tick, power?.isInteractive == true, keyguard?.isKeyguardLocked == true)) {
                                scan = windowScope.async {
                                    runCatching {
                                        notice.value?.popup == call && available(context) && CarCallPopup.current(context) == call &&
                                            SpikeShell.findWechatVoiceWindow(call.wechatCaller)
                                    }.getOrDefault(false)
                                }
                            }
                            tick++
                            delay(150)
                        }
                        if (tick > 0 && audio.mode == AudioManager.MODE_IN_COMMUNICATION) answered = invitation
                        show(null)
                    } else show(call)
                }
        } finally {
            if (carPlusObserver === observation) carPlusObserver = null
            show(null)
        }
    }
}
