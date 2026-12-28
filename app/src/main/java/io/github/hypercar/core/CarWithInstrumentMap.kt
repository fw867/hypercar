package io.github.hypercar.core

import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.carui.CarDisplayLayout
import io.github.hypercar.navigation.CarWithNavigation
import io.github.hypercar.navigation.HudSourceWrites
import io.github.hypercar.settings.InstrumentCrop
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Samples CarWith, Car+ or system CarLife+ native map displays without launching navigation. */
internal object CarWithInstrumentMap {
    class Binding internal constructor(internal val ticket: CarWithMapBindingState.Binding<IBinder>) {
        val generation get() = ticket.generation
        val cropRegion get() = ticket.source.let { source ->
            val view = CarDisplayLayout.state.value?.view
            if (source.boundXiaomiWindow) InstrumentCrop.select(source.xiaomiParent)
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
    private val clock = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carwith-map-observer-clock").apply { isDaemon = true }
    }
    private val worker = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "carwith-map-observer").apply { isDaemon = true }
    }
    @Volatile private var active = false
    @Volatile private var published: Binding? = null
    @Volatile private var nextProbe = 0L
    private var nextMapDiagnostic = 0L
    private var missingSince: Long? = null

    init { clock.scheduleWithFixedDelay({ runCatching { probe() } }, 0, 100, TimeUnit.MILLISECONDS) }

    /** Safe on UI threads: schedules discovery and reads immutable state only. */
    fun current(): Binding? {
        refresh()
        return published?.takeIf(::isCurrent)
    }

    fun forEncoder(expected: Binding): Binding? = synchronized(lifecycle) {
        if (!isCurrent(expected)) return null
        val ticket = state.forEncoder(expected.ticket) ?: return null
        probes.retire()
        revisions.incrementAndGet()
        nextProbe = 0L
        Binding(ticket).also { published = it }
    }

    fun refresh() {
        if (HyperCarRepo.carWithInstrumentMapAllowed) active = true
    }

    fun serviceReady(access: Any) {
        synchronized(lifecycle) {
            if (active && access === HyperCarRepo.instrumentMapAccess && published == null) nextProbe = 0L
        }
    }

    fun invalidate() {
        synchronized(lifecycle) {
            active = false
            probes.retire()
            revisions.incrementAndGet()
            published = null
            foregroundAccess = null
            // A source reset can occur without the projected page actually changing.
            foreground.observe(null, null)
            state.clear()
            nextProbe = 0L
            nextMapDiagnostic = 0L
            missingSince = null
        }
    }

    fun isCurrent(binding: Binding): Boolean = active && published === binding &&
        state.isCurrent(binding.ticket) && SpikeShell.mapServiceBinder === binding.ticket.service &&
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
        if (published === binding && state.clearAfterCapture(binding.ticket, captureRevision, revisions.get())) {
            if (binding.ticket.source.requiresWindowProof) probes.retire()
            revisions.incrementAndGet()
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

    fun snapshot(binding: Binding, plan: InstrumentMapCapture): Bitmap? {
        val ticket = binding.ticket
        if (!isCurrent(binding) || HyperCarRepo.verifyInstrumentMapAccess() !== ticket.access) return null
        val captureRevision = revisions.get()
        val frame = SpikeShell.captureCarWithMap(ticket.service, ticket.source, plan) {
            retireIfCurrent(binding, captureRevision)
        } ?: return null
        if (isCurrent(binding) && HyperCarRepo.verifyInstrumentMapAccess() === ticket.access && isCurrent(binding)) return frame
        frame.recycle()
        return null
    }

    private fun probe() {
        val revision = revisions.get()
        val now = SystemClock.elapsedRealtime()
        if (!active || now < nextProbe || !probes.available()) return
        val access = HyperCarRepo.verifyInstrumentMapAccess()
        val binder = SpikeShell.mapServiceBinder
        if (access == null || binder == null) {
            if (access != null && binder == null) HyperCarRepo.restoreMapService(access)
            synchronized(lifecycle) {
                if (revision != revisions.get() || !active) return
                // A slower check may have been superseded by a successful reauthorization.
                if (HyperCarRepo.instrumentMapAccess != null && SpikeShell.mapServiceBinder != null) return
                invalidate()
                // Keep observing the pinned source through temporary grant or UserService loss.
                // The next probe must obtain a fresh live grant before any Binder work.
                active = HyperCarRepo.carWithInstrumentMapAllowed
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
                    foreground.observe(null, null)
                    state.clear()
                }
            }
        }, 2500, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                val fields = SpikeShell.observeCarWithMap(binder, owner)
                val label = when (owner) {
                    CarWithSourceProvider.Xiaomi.packageName -> "CarWith"
                    CarWithSourceProvider.Oppo.packageName -> "Car+"
                    else -> "CarLife+"
                }
                val observation = CarWithMapObservation.parse(fields, owner)
                val source = observation.source?.takeUnless { it.xiaomiAmap && (it.amapWindowToken == null || it.surfaceKey == null) }
                val changedMap = source?.takeIf { (it.boundXiaomiWindow || it.systemMapWindow) &&
                    published?.ticket?.source != it }
                    ?.let { it.layerPackage ?: it.mapProvider?.packageName }
                if (revisions.get() != request || HyperCarRepo.verifyInstrumentMapAccess() !== access) return@execute
                fun commit() = synchronized(lifecycle) {
                    if (revisions.get() != request || !active || SpikeShell.mapServiceBinder !== binder ||
                        HyperCarRepo.instrumentMapAccess !== access) return@synchronized
                    // Complete the request so its timeout does not retire a successful observation.
                    revisions.incrementAndGet()
                    foreground.observe(observation.focused, observation.parentId)
                    foregroundAccess = access
                    if (source == null) {
                        if (missingSince == null) missingSince = now
                        if (owner == CarWithSourceProvider.Oppo.packageName) {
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
                        val ticket = state.update(source, binder, access)
                        if (published?.ticket !== ticket) {
                            if (changedMap != null) CarWithNavigation.onVerifiedMap(changedMap, SystemClock.elapsedRealtime())
                            published = Binding(ticket)
                            val density = if (source.boundCarPlusMap) " dpi=${source.carPlusDpi ?: "unknown"}" else ""
                            val proof = when {
                                source.dedicatedMiniMap -> "dedicated"
                                source.contentWindow -> "visible_surface"
                                else -> "ucar"
                            }
                            HyperCarRepo.log("CARWITH-MAP: native map display=${source.id} provider=$label size=${source.width}x${source.height}$density " +
                                "windowBound=${source.windowToken != null || source.boundXiaomiWindow} focused=${observation.focused} " +
                                "waitMs=$waitMs map=${source.mapProvider?.name ?: "dedicated"} proof=$proof")
                        }
                    }
                }
                // Same lock order as navigation reset. No shell calls while publishing.
                if (changedMap != null) HudSourceWrites.publish { commit() } else commit()
            } finally { probes.finish(request) }
        }
    }
}

// Short reacquisition burst during a UCar task switch, then normal discovery cadence.
internal fun carPlusProbeDelay(missingMs: Long) = if (missingMs in 0L until 2_000L) 250L else 1_000L
