package io.github.hypercar.navigation

import android.app.Notification
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.hypercar.carui.InstrumentMapSource
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.core.CarWithInstrumentMap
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

/** Self-drawn Baidu owns a route. On CarWith it may only supplement a live protocol turn. */
internal object BaiduNavigation {
    private val carWith = CarWithBaiduTrip()
    val carWithGuiding get() = carWith.guiding
    @Volatile private var carWithDiagnostic: String? = null
    fun clearCarWith() {
        carWith.update(null, 0L, 0L)
        carWithDiagnostic = null
    }

    fun carWithTurn(cue: NavigationCue?, now: Long) {
        // A turn can precede discovery, but a confirmed AMap turn must never
        // seed the next Baidu window when switching apps.
        val live = cue?.takeIf { CarWithInstrumentMap.current()?.ticket?.source?.xiaomiBaidu != false }
        carWith.update(live, now, System.currentTimeMillis())
    }

    fun carWithDisplay() = if (HyperCarRepo.xiaomiInstrumentMapSelected && HyperCarRepo.carWithInstrumentMapAllowed)
        CarWithInstrumentMap.current()?.takeIf { it.ticket.source.xiaomiBaidu } else null

    fun carWithSnapshot(binding: CarWithInstrumentMap.Binding, cue: NavigationCue, now: Long) =
        carWith.enrich(binding, cue, now).takeIf { CarWithInstrumentMap.isCurrent(binding) }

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
        val projected = carWithDisplay()
        if (projected != null) {
            val cue = parse(item)
            return HudSourceWrites.publish {
                if (CarWithInstrumentMap.isCurrent(projected))
                    carWith.post(projected, item.key, item.postTime, cue, SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(), projected.boundAtMillis)
            }
        }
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
        HudSourceWrites.publish { carWith.remove(item.key, item.postTime) }
        val session = active ?: return
        HudSourceWrites.publish {
            if (active === session) session.route.remove(item.key, item.postTime)
        }
    }

    fun clear() = HudSourceWrites.publish {
        active = null
        carWith.dropNotices()
    }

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

    private fun fields(message: String?): Map<String, String>? {
        val json = JSONObject(message ?: return null)
        return json.keys().asSequence().associateWith { json.getString(it) }
    }

    private fun requestCarWithTrip(generation: Long) {
        val binding = carWithDisplay() ?: return
        if (!reading.compareAndSet(false, true)) return
        val read = carWith.claim(binding, generation, SystemClock.elapsedRealtime())
        if (read == null) {
            reading.set(false)
            return
        }
        worker.launch {
            try {
                val ticket = binding.ticket
                fun current() = carWith.current(read) && CarWithInstrumentMap.isCurrent(binding)
                fun allowed() = current() && HyperCarRepo.verifyInstrumentMapAccess() === ticket.access && current()
                if (!allowed()) return@launch
                val result = runCatching {
                    if (read.notice != null) {
                        read.notice.takeIf { SpikeShell.matchesCarWithMapWindow(ticket.service, ticket.source) }
                    } else {
                        val panel = fields(SpikeShell.readCarWithBaiduGuidance(ticket.service, ticket.source))
                            ?: return@runCatching null
                        BaiduGuidance.enrich(read.cue, panel, System.currentTimeMillis() / 1000, requireRoad = true)
                    }
                }.getOrNull()
                if (!allowed()) return@launch
                val accepted = HudSourceWrites.publish {
                    if (!current()) return@publish null
                    carWith.finish(read, result, SystemClock.elapsedRealtime())
                } ?: return@launch
                val status = when {
                    !accepted -> "waiting_matched_trip"
                    read.notice != null -> "notice_trip"
                    else -> "window_trip"
                }
                if (status != carWithDiagnostic && CarWithInstrumentMap.isCurrent(binding)) {
                    carWithDiagnostic = status
                    HyperCarRepo.log("BAIDU-HUD: source=carwith display=${ticket.source.id} status=$status")
                }
            } finally {
                reading.set(false)
            }
        }
    }

    /** Only a subscribed HUD or an encoding cluster that displays ETA needs window metadata. */
    fun requestTrip(cue: NavigationCue?, hud: Boolean = false) {
        val generation = cue?.routeGeneration ?: return
        if (hud && carWith.active && cue.sourceName == "CarWith" && cue.state == 1 && cue.maneuver != null &&
            (cue.distanceMeters ?: 0) > 0 && !reading.get() && HyperCarRepo.xiaomiInstrumentMapSelected)
            return requestCarWithTrip(generation)
        val session = active ?: return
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
                    fields(SpikeShell.readBaiduGuidance(session.binding.displayId, ::current))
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
