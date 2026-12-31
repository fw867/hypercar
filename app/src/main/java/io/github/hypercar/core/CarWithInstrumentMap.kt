package io.github.hypercar.core

import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.carui.CarDisplayLayout
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.navigation.CarWithNavigation
import io.github.hypercar.navigation.HudSourceWrites
import io.github.hypercar.settings.InstrumentCrop
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.CarPlusFrameMemory
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Samples CarWith, Car+ or system CarLife+ native map displays without launching navigation. */
internal object CarWithInstrumentMap {
    class Binding internal constructor(internal val ticket: CarWithMapBindingState.Binding<IBinder>,
                                       internal val hudProof: CarWithHudMapDemand.Proof?) {
        val generation get() = ticket.generation
        val hudGeneration get() = hudProof?.takeIf {
            hudDemand.verified(it.sampledAt, SystemClock.elapsedRealtime())
        }?.generation
        val cropRegion get() = ticket.source.let { source ->
            val view = CarDisplayLayout.state.value?.view
            if (source.carPlusSplitHost != null) InstrumentCrop.Card
            else if (source.boundXiaomiWindow) InstrumentCrop.select(source.xiaomiParent)
            else InstrumentCrop.projected(source.width, source.height,
                view?.width ?: 0, view?.height ?: 0)
        }
        // StatusBarNotification.postTime uses wall time. A delivery queued before
        // this window was verified cannot prove that it belongs to the window.
        val boundAtMillis = System.currentTimeMillis()
    }
    private val state = CarWithMapBindingState<IBinder>()
    private val foreground = CarWithForegroundEntry()
    @Volatile private var foregroundAccess: Any? = null
    val foregroundEntry: Long get() {
        val access = HyperCarRepo.instrumentMapAccess ?: return 0
        return if (foregroundAccess === access) foreground.current else 0
    }
    private val lifecycle = Any()
    private val revisions = AtomicLong()
    private val probes = CarWithMapProbes()
    private val hudDemand = CarWithHudMapDemand()
    private val splitHandoff = CarPlusHudHandoff()
    val hudWindowRequested get() = active && hudDemand.active(SystemClock.elapsedRealtime())
    private val clock = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carwith-map-observer-clock").apply { isDaemon = true }
    }
    private val worker = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "carwith-map-observer").apply { isDaemon = true }
    }
    @Volatile private var active = false
    @Volatile private var published: Binding? = null
    private class SplitHud(val pair: CarPlusHudPair, val service: IBinder, val access: Any,
        val proof: CarWithHudMapDemand.Proof)
    @Volatile private var splitHud: SplitHud? = null
    @Volatile private var nextProbe = 0L
    private var nextMapDiagnostic = 0L
    private var missingSince: Long? = null

    init { clock.scheduleWithFixedDelay({ runCatching { probe() } }, 0, 100, TimeUnit.MILLISECONDS) }

    /** Safe on UI threads: schedules discovery and reads immutable state only. */
    fun current(): Binding? {
        refresh()
        return published?.takeIf(::isCurrent)
    }

    // HUD and video share discovery, never the permission to record a frame.
    // No synchronous shell query from the iAP2 callback or its write guard.
    fun currentForHud(): Binding? {
        if (!HyperCarRepo.carWithInstrumentMapAllowed) {
            if (!HyperCarRepo.carWithHudMapAllowed) return null
            hudDemand.request(SystemClock.elapsedRealtime())
        }
        active = true
        return published?.takeIf(::isCurrentForHud)
    }

    // The weaker, HUD-only observation never authorizes a capture. A new
    // Binder, grant, window token or expired proof requires a fresh Link turn.
    fun splitHudGeneration(): Long? {
        val split = splitHud ?: return null
        val now = SystemClock.elapsedRealtime()
        return split.proof.generation.takeIf {
            active && published == null && HyperCarRepo.carPlusLinkTripAllowed && observationWanted(now) &&
                SpikeShell.mapServiceBinder === split.service && HyperCarRepo.mapObservationAccess === split.access &&
                hudDemand.verified(split.proof.sampledAt, now) && splitHud === split
        }
    }

    fun isCurrentForHud(binding: Binding): Boolean {
        val amap = binding.ticket.source.boundLinkAmap
        val permitted = if (HyperCarRepo.carWithInstrumentMapAllowed) isCurrent(binding)
            else amap && hudDemand.active(SystemClock.elapsedRealtime()) && currentWindow(binding) &&
                binding.ticket.access === HyperCarRepo.mapObservationAccess
        return permitted && (!amap || binding.hudGeneration != null) && published === binding
    }

    fun forEncoder(expected: Binding): Binding? = synchronized(lifecycle) {
        if (!isCurrent(expected)) return null
        val current = published ?: return null
        val ticket = state.forEncoder(expected.ticket) ?: return null
        probes.retire()
        revisions.incrementAndGet()
        nextProbe = 0L
        Binding(ticket, current.hudProof).also { published = it }
    }

    fun refresh() {
        if (HyperCarRepo.carWithInstrumentMapAllowed) active = true
    }

    fun serviceReady(access: Any) {
        synchronized(lifecycle) {
            if (active && access === HyperCarRepo.mapObservationAccess && published == null) nextProbe = 0L
        }
    }

    fun invalidate() = resetObserver(stop = true)

    private fun resetObserver(stop: Boolean) {
        synchronized(lifecycle) {
            if (stop) {
                active = false
                hudDemand.clear()
            }
            probes.retire()
            revisions.incrementAndGet()
            published = null
            splitHud = null
            splitHandoff.clear()
            foregroundAccess = null
            // A source reset can occur without the projected page actually changing.
            foreground.observe(null, null)
            state.clear()
            nextProbe = 0L
            nextMapDiagnostic = 0L
            missingSince = null
        }
    }

    // A HUD proof can expire independently of the video capture. Video owners
    // still need the same exact ticket, which forEncoder replaces on stop/show.
    private fun currentWindow(binding: Binding) = active && published?.ticket === binding.ticket &&
        state.isCurrent(binding.ticket) && SpikeShell.mapServiceBinder === binding.ticket.service

    fun isCurrent(binding: Binding): Boolean = currentWindow(binding) &&
        binding.ticket.access === HyperCarRepo.instrumentMapAccess

    fun verifyWrite(binding: Binding): Boolean {
        val ticket = binding.ticket
        if (!isCurrent(binding) || HyperCarRepo.verifyInstrumentMapAccess() !== ticket.access || !isCurrent(binding)) return false
        // Native timeouts cannot cancel a Binder call. A late verifier may veto
        // its frame, but must never retire a binding that discovery has renewed.
        if (!state.verifyWindow(ticket) { SpikeShell.matchesCarWithMapWindow(ticket.service, it) }) return false
        if (ticket.source.requiresWindowProof && HyperCarRepo.verifyInstrumentMapAccess() !== ticket.access) return false
        return isCurrent(binding)
    }

    private fun retireIfCurrent(binding: Binding, captureRevision: Long) = synchronized(lifecycle) {
        if (published?.ticket === binding.ticket && state.clearAfterCapture(binding.ticket, captureRevision, revisions.get())) {
            if (binding.ticket.source.requiresWindowProof) probes.retire()
            revisions.incrementAndGet()
            splitHandoff.retire(binding.ticket, published?.hudProof)
            published = null
            foreground.observe(null, null)
            nextProbe = 0L
        }
    }

    // Called under the native main-screen locks. Only check local generations here.
    fun acquireWrite(binding: Binding): Long {
        if (!isCurrent(binding)) return 0L
        val stamp = state.acquireWrite(binding.ticket)
        if (stamp == 0L || isCurrent(binding)) return stamp
        state.releaseWrite(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) = state.releaseWrite(stamp)

    fun snapshot(binding: Binding, plan: InstrumentMapCapture, memory: CarPlusFrameMemory? = null,
                 onWindowLost: (() -> Unit)? = null): Bitmap? {
        val ticket = binding.ticket
        if (!isCurrent(binding) || HyperCarRepo.verifyInstrumentMapAccess() !== ticket.access) return null
        val captureRevision = revisions.get()
        val frame = SpikeShell.captureCarWithMap(ticket.service, ticket.source, plan, memory) {
            onWindowLost?.invoke()
            retireIfCurrent(binding, captureRevision)
        } ?: return null
        if (isCurrent(binding) && HyperCarRepo.verifyInstrumentMapAccess() === ticket.access && isCurrent(binding)) return frame
        frame.recycle()
        return null
    }

    private fun observationWanted(now: Long) = HyperCarRepo.carWithInstrumentMapAllowed ||
        hudDemand.active(now) && HyperCarRepo.carWithHudMapAllowed

    private fun probe() {
        val revision = revisions.get()
        val now = SystemClock.elapsedRealtime()
        if (!active || now < nextProbe) return
        if (!observationWanted(now)) {
            synchronized(lifecycle) {
                if (revision == revisions.get() && !observationWanted(SystemClock.elapsedRealtime())) invalidate()
            }
            return
        }
        if (!probes.available()) return
        val access = HyperCarRepo.verifyMapObservationAccess()
        val binder = SpikeShell.mapServiceBinder
        if (access == null || binder == null) {
            if (access != null && binder == null) HyperCarRepo.restoreMapService(access)
            synchronized(lifecycle) {
                if (revision != revisions.get() || !active) return
                // A slower check may have been superseded by a successful reauthorization.
                if (HyperCarRepo.mapObservationAccess != null && SpikeShell.mapServiceBinder != null) return
                // Keep observing the pinned source through temporary grant or UserService loss.
                // The next probe must obtain a fresh live grant before any Binder work.
                resetObserver(stop = !observationWanted(SystemClock.elapsedRealtime()))
                nextProbe = now + 1000L
            }
            return
        }
        HyperCarRepo.mapShellReady(access)
        val request = synchronized(lifecycle) {
            if (revision != revisions.get() || !active || !probes.start(revision + 1)) return
            nextProbe = now + 1000L
            revisions.incrementAndGet()
        }
        val owner = access.owner
        val observedAt = SystemClock.elapsedRealtime()
        // A stalled Binder query consumes one worker only. Its late result cannot resurrect a source.
        clock.schedule({
            synchronized(lifecycle) {
                probes.retire(request)
                if (revisions.compareAndSet(request, request + 1)) {
                    if ((owner == CarWithSourceProvider.Xiaomi.packageName || owner == CarWithSourceProvider.Oppo.packageName) &&
                        now >= nextMapDiagnostic) {
                        val label = if (owner == CarWithSourceProvider.Oppo.packageName) "Car+" else "CarWith"
                        HyperCarRepo.log("CARWITH-MAP: $label waiting reason=observer_timeout")
                        nextMapDiagnostic = now + 30_000
                    }
                    published = null
                    splitHud = null
                    splitHandoff.clear()
                    foreground.observe(null, null)
                    state.clear()
                }
            }
        }, CarWithHudMapDemand.PROOF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                val fields = SpikeShell.observeCarWithMap(binder, owner)
                val label = when (owner) {
                    CarWithSourceProvider.Xiaomi.packageName -> "CarWith"
                    CarWithSourceProvider.Oppo.packageName -> "Car+"
                    else -> "CarLife+"
                }
                val observation = CarWithMapObservation.parse(fields, owner)
                val pair = observation.splitHud
                val source = observation.source?.takeUnless { it.xiaomiAmap && (it.amapWindowToken == null || it.surfaceKey == null) }
                val previous = published?.ticket
                val map = source?.takeIf { it.boundXiaomiWindow || it.boundCarPlusAmap || it.systemMapWindow }
                    ?.let { it.layerPackage ?: it.mapProvider?.packageName }
                val sameWindow = previous != null && previous.source == source &&
                    previous.service === binder && previous.access === access
                if (revisions.get() != request || HyperCarRepo.verifyMapObservationAccess() !== access) return@execute
                fun commit() = synchronized(lifecycle) {
                    val finishedAt = SystemClock.elapsedRealtime()
                    if (revisions.get() != request || !active || SpikeShell.mapServiceBinder !== binder ||
                        !observationWanted(finishedAt) || HyperCarRepo.mapObservationAccess !== access ||
                        !HyperCarRepo.carWithInstrumentMapAllowed && !hudDemand.verified(observedAt, finishedAt))
                        return@synchronized
                    val current = published
                    val priorSplit = splitHud?.takeIf { it.service === binder && it.access === access }
                    val recovered = splitHandoff.take(binder, access, source, pair)
                    val sameSplit = priorSplit?.takeIf { it.pair.matchesVideo(source) }?.proof ?: recovered
                    val proof = if (source?.boundLinkAmap == true) {
                        val sameHud = sameWindow || previous != null && previous.service === binder &&
                            previous.access === access && source.sameSplitWindows(previous.source)
                        hudDemand.confirm(current?.hudProof.takeIf { sameHud && current?.ticket === previous } ?: sameSplit,
                            request, observedAt, finishedAt)
                            ?: return@synchronized
                    } else null
                    // Complete the request so its timeout does not retire a successful observation.
                    revisions.incrementAndGet()
                    foreground.observe(observation.focused, observation.parentId)
                    foregroundAccess = access
                    if (pair != null) {
                        val prior = priorSplit?.takeIf { it.pair == pair }
                        val videoProof = current?.takeIf {
                            it.ticket.service === binder && it.ticket.access === access && pair.matchesVideo(it.ticket.source)
                        }?.hudProof ?: recovered
                        val confirmed = hudDemand.confirm(prior?.proof ?: videoProof, request, observedAt, finishedAt)
                        published = null
                        state.clear()
                        if (HyperCarRepo.carWithInstrumentMapAllowed) {
                            if (missingSince == null) missingSince = now
                            nextProbe = finishedAt + carPlusProbeDelay(finishedAt - (missingSince ?: now))
                        }
                        if (confirmed == null) {
                            splitHud = null
                        } else if (confirmed !== prior?.proof) {
                            splitHud = null
                            if (confirmed !== videoProof)
                                CarWithNavigation.onVerifiedMap(MapProvider.AMAP.packageName, finishedAt, confirmed.generation)
                            splitHud = SplitHud(pair, binder, access, confirmed)
                            HyperCarRepo.log("CARWITH-MAP: Car+ mode=hud_only proof=split_host " +
                                "mapDisplay=${pair.card.id} hostDisplay=${pair.host.id} video=false")
                        }
                        return@synchronized
                    }
                    splitHud = null
                    if (source == null) {
                        if (missingSince == null) missingSince = now
                        if (owner == CarWithSourceProvider.Oppo.packageName && HyperCarRepo.carWithInstrumentMapAllowed) {
                            val finished = SystemClock.elapsedRealtime()
                            nextProbe = finished + carPlusProbeDelay(finished - (missingSince ?: now))
                        }
                        if (now >= nextMapDiagnostic || published != null) {
                            val reason = when {
                                fields?.size == 2 && fields[0] == "away" -> fields[1]
                                observation.focused == true -> "parent_focused_without_map"
                                fields == null -> "observation_failed"
                                else -> "no_verified_map"
                            }
                            HyperCarRepo.log("CARWITH-MAP: $label waiting reason=$reason previousDisplay=${published?.ticket?.source?.id} focused=${observation.focused}")
                            nextMapDiagnostic = now + 30_000
                        }
                        if (published != null) HyperCarRepo.log("CARWITH-MAP: native map display no longer available")
                        published = null
                        state.clear()
                    } else {
                        val waitMs = missingSince?.let { now - it } ?: 0L
                        missingSince = null
                        val ticket = if (sameWindow) requireNotNull(previous) else state.update(source, binder, access)
                        if (current == null || current.ticket !== ticket || current.hudProof !== proof) {
                            if (map != null && (proof == null || proof !== sameSplit && proof !== current?.hudProof))
                                CarWithNavigation.onVerifiedMap(map, SystemClock.elapsedRealtime(), proof?.generation)
                            published = Binding(ticket, proof)
                            val density = if (source.boundCarPlusMap) " dpi=${source.carPlusDpi ?: "unknown"}" else ""
                            val mode = if (HyperCarRepo.carWithInstrumentMapAllowed) "video" else "hud_only"
                            val proofLabel = when {
                                source.carPlusSplitHost != null -> "split_host hostDisplay=${source.carPlusSplitHost.id}"
                                source.dedicatedMiniMap -> "dedicated"
                                source.contentWindow -> "visible_surface"
                                else -> "ucar"
                            }
                            HyperCarRepo.log("CARWITH-MAP: native map display=${source.id} provider=$label size=${source.width}x${source.height}$density " +
                                "windowBound=${source.windowToken != null || source.boundXiaomiWindow} focused=${observation.focused} " +
                                "waitMs=$waitMs map=${source.mapProvider?.name ?: "dedicated"} proof=$proofLabel mode=$mode")
                        }
                    }
                }
                // Same lock order as navigation reset. No shell calls while publishing.
                if (pair != null || splitHud != null || source?.boundLinkAmap == true || map != null && !sameWindow ||
                    source == null && previous?.source?.boundLinkAmap == true)
                    HudSourceWrites.publish { commit() }
                else commit()
            } finally { probes.finish(request) }
        }
    }
}

// Short reacquisition burst during a UCar task switch, then normal discovery cadence.
internal fun carPlusProbeDelay(missingMs: Long) = if (missingMs in 0L until 2_000L) 250L else 1_000L
