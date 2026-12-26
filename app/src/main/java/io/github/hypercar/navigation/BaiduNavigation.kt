package io.github.hypercar.navigation

import android.app.Notification
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.hypercar.carui.InstrumentMapSource
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Only the Baidu HiCar task on the current self-drawn map display owns this source. */
internal object BaiduNavigation {
    private class Session(val binding: InstrumentMapSource.Binding, previous: Session?) {
        private val owner = HyperCarRepo.projectionOwner.value
        private val launch = MapApps.launchSession
        private val map = MapPreview.diagnosticDisplay()
        private val grant = ShizukuTools.currentGrant
        private val shell = SpikeShell.userServiceBinder
        val route: BaiduRoute = previous?.takeIf { it.sameTask() }?.route?.also { it.rebind() }
            ?: BaiduRoute(binding.baidu!!.boundAtMillis)
        @Volatile var diagnostic: String? = null

        fun sameTask() = owner != null && owner == HyperCarRepo.projectionOwner.value && launch === MapApps.launchSession &&
            map != null && map === MapPreview.diagnosticDisplay() && grant === ShizukuTools.currentGrant &&
            shell === SpikeShell.userServiceBinder
        fun current() = active === this && binding === display()
    }

    @Volatile private var active: Session? = null
    internal fun display() = if (HyperCarRepo.baiduHudNavigationAllowed)
        MapPreview.currentInstrumentMap()?.takeIf { it.provider == MapProvider.BAIDU && it.gpuAllowed }
    else null

    private fun eligible(item: StatusBarNotification) =
        item.packageName == MapProvider.BAIDU.packageName && item.user == Process.myUserHandle()

    private fun driving(item: StatusBarNotification): Boolean {
        val n = item.notification
        return n.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
            BaiduGuidance.driving(n.channelId, n.extras.getString("channel_id"),
                item.isOngoing && n.category == Notification.CATEGORY_NAVIGATION)
    }

    // All notification deliveries, including the snapshot IPC, run on the listener's main looper.
    // Capture the binding before IPC. Even an empty result must not clear a replacement display.
    fun activeSnapshot(binding: InstrumentMapSource.Binding, items: Array<StatusBarNotification>) {
        if (binding !== display()) return
        val notices = items.filter { eligible(it) && driving(it) }
        val latest = notices.maxByOrNull { it.postTime }
        val keys = notices.mapTo(mutableSetOf()) { it.key }
        update(binding, latest, keys)
    }

    fun posted(item: StatusBarNotification) {
        if (!eligible(item)) return
        if (!driving(item)) return removed(item)
        val binding = display()
        if (binding != null) return update(binding, item)
        // Replanning can begin and end between two confirmed layouts. Track the
        // notice order for that same task, but admit neither pixels nor HUD writes.
        val session = active?.takeIf { it.sameTask() && HyperCarRepo.baiduHudNavigationAllowed } ?: return
        val age = System.currentTimeMillis() - item.postTime
        if (age !in 0..BaiduRoute.MAX_AGE_MS) return
        val cue = parse(item)
        HudSourceWrites.publish {
            if (active === session && session.sameTask()) {
                session.route.post(item.key, item.postTime, cue, SystemClock.elapsedRealtime() - age)
            }
        }
    }

    private fun parse(item: StatusBarNotification): NavigationCue? {
        val extras = item.notification.extras
        val texts = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT, Notification.EXTRA_SUMMARY_TEXT)
            .mapNotNull { extras.getCharSequence(it)?.toString() } +
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().take(8).map { it.toString() }
        return BaiduGuidance.parse(texts, item.postTime / 1000)
    }

    private fun update(binding: InstrumentMapSource.Binding, item: StatusBarNotification?, keys: Set<String>? = null) {
        val previous = active
        val now = SystemClock.elapsedRealtime()
        val age = item?.let { System.currentTimeMillis() - it.postTime }
        val fresh = item?.takeIf { age in 0..BaiduRoute.MAX_AGE_MS }
        val cue = fresh?.let(::parse)
        val session = HudSourceWrites.publish {
            if (previous !== active || binding !== display()) return@publish null
            val session = previous?.takeIf { it.binding === binding } ?: Session(binding, previous).also { active = it }
            if (keys != null) session.route.reconcile(keys)
            if (fresh != null) session.route.post(fresh.key, fresh.postTime, cue, now - checkNotNull(age))
            session
        } ?: return
        val live = session.route.snapshot(now)
        if (live == null) diagnose(session, "waiting_turn")
        else if (live.state != 1) diagnose(session, "state_${live.state}")
        else if (live.remainingDistanceMeters == null) diagnose(session, "waiting_trip")
        else if (cue?.remainingDistanceMeters != null) diagnose(session, "notice_trip")
    }

    fun removed(item: StatusBarNotification) {
        if (!eligible(item)) return
        val session = active ?: return
        HudSourceWrites.publish {
            if (active === session) session.route.remove(item.key, item.postTime)
        }
    }

    fun clear() = HudSourceWrites.publish { active = null }

    fun snapshot(now: Long = SystemClock.elapsedRealtime()): NavigationCue? {
        val session = active ?: return null
        return session.route.snapshot(now)?.takeIf { session.current() }
    }

    fun frameFloorNs(binding: InstrumentMapSource.Binding): Long =
        active?.takeIf { it.binding === binding }?.route?.frameFloorNs ?: Long.MIN_VALUE

    // Keep audio ownership through a layout-only handoff, without authorizing a HUD or pixel write.
    fun ownedRouteGeneration(now: Long): Long? {
        val session = active ?: return null
        return session.route.snapshot(now)?.takeIf { (it.state == 1 || it.state == 5) &&
            active === session && session.sameTask() }?.routeGeneration
    }

    private val reading = AtomicBoolean()
    private val worker by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    /** Only a subscribed HUD or an encoding cluster that displays ETA needs window metadata. */
    fun requestTrip(cue: NavigationCue?) {
        val session = active ?: return
        val generation = cue?.routeGeneration ?: return
        if (cue.state != 1 || reading.get() || !session.route.needsTrip) return
        if (!reading.compareAndSet(false, true)) return
        val ticket = session.route.claim(generation, SystemClock.elapsedRealtime())
        if (ticket == null) {
            reading.set(false)
            return
        }
        worker.launch {
            try {
                fun current() = session.current() && session.route.pending(SystemClock.elapsedRealtime()) === ticket
                if (!current()) return@launch
                val fields = runCatching {
                    val json = JSONObject(SpikeShell.readBaiduGuidance(session.binding.displayId, ::current) ?: return@runCatching null)
                    json.keys().asSequence().associateWith { json.getString(it) }
                }.getOrNull()
                val result = fields?.let { BaiduGuidance.enrich(ticket.cue, it, System.currentTimeMillis() / 1000) }
                val accepted = HudSourceWrites.publish {
                    session.current() && session.route.complete(ticket, result, SystemClock.elapsedRealtime())
                }
                if (accepted) diagnose(session, when {
                    result != null -> "matched_trip"
                    fields == null -> "window_unavailable"
                    else -> "waiting_matched_trip"
                })
                delay(2_000L)
            } finally {
                reading.set(false)
            }
        }
    }

    private fun diagnose(session: Session, status: String) {
        if (session.diagnostic == status || !session.current()) return
        session.diagnostic = status
        HyperCarRepo.log("BAIDU-HUD: display=${session.binding.displayId} status=$status")
    }
}
