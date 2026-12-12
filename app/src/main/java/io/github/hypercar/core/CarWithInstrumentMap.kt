package io.github.hypercar.core

import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.SpikeShell
import io.github.hypercar.shizuku.ShizukuTools
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Samples CarWith or Car+ native map displays without launching navigation. */
internal object CarWithInstrumentMap {
    class Binding internal constructor(internal val ticket: CarWithMapBindingState.Binding<IBinder>) {
        val generation get() = ticket.generation
    }
    private val state = CarWithMapBindingState<IBinder>()
    private val foreground = CarWithForegroundEntry()
    val foregroundEntry: Long get() = foreground.current
    private val lifecycle = Any()
    private val revisions = AtomicLong()
    private val observing = AtomicBoolean()
    private val clock = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carwith-map-observer-clock").apply { isDaemon = true }
    }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carwith-map-observer").apply { isDaemon = true }
    }
    @Volatile private var active = false
    @Volatile private var published: Binding? = null
    @Volatile private var nextProbe = 0L
    private var nextCarPlusDiagnostic = 0L

    init { clock.scheduleWithFixedDelay({ runCatching { probe() } }, 0, 100, TimeUnit.MILLISECONDS) }

    fun canCapture() = canOffer() && SpikeShell.userServiceBinder != null

    // SETUP is a one-time capability offer; the authorized shell can still be binding here.
    fun canOffer() = HyperCarRepo.carWithInstrumentMapAllowed && ShizukuTools.isReady

    /** Safe on UI threads: schedules discovery and reads immutable state only. */
    fun current(): Binding? {
        refresh()
        return published?.takeIf(::isCurrent)
    }

    fun refresh() {
        if (!canCapture()) { invalidate(); return }
        active = true
    }

    fun invalidate() {
        synchronized(lifecycle) {
            active = false
            revisions.incrementAndGet()
            published = null
            // A source reset can occur without the projected page actually changing.
            foreground.observe(null, null)
            state.clear()
            nextProbe = 0L
            nextCarPlusDiagnostic = 0L
        }
    }

    fun isCurrent(binding: Binding): Boolean = active && canCapture() &&
        binding.ticket.source.ownerPackage == HyperCarRepo.instrumentMapProvider?.packageName &&
        SpikeShell.userServiceBinder === binding.ticket.service && state.isCurrent(binding.ticket)

    fun acquireWrite(binding: Binding): Long {
        if (!isCurrent(binding)) return 0L
        val stamp = state.acquireWrite(binding.ticket)
        if (stamp == 0L || isCurrent(binding)) return stamp
        state.releaseWrite(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) = state.releaseWrite(stamp)

    fun snapshot(binding: Binding, plan: InstrumentMapCapture): Bitmap? {
        if (!isCurrent(binding)) return null
        val ticket = binding.ticket
        val frame = SpikeShell.captureCarWithMap(ticket.service, ticket.source, plan) ?: return null
        if (isCurrent(binding)) return frame
        frame.recycle()
        return null
    }

    private fun probe() {
        if (!active) return
        if (!canCapture()) { invalidate(); return }
        val provider = HyperCarRepo.instrumentMapProvider ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < nextProbe || !observing.compareAndSet(false, true)) return
        nextProbe = now + 1000L
        val binder = SpikeShell.userServiceBinder
        if (binder == null) { observing.set(false); invalidate(); return }
        val request = revisions.incrementAndGet()
        // A stalled Binder query consumes one worker only. Its late result cannot resurrect a source.
        clock.schedule({
            synchronized(lifecycle) {
                if (revisions.compareAndSet(request, request + 1)) {
                    published = null
                    foreground.observe(null, null)
                    state.clear()
                }
            }
        }, 2500, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                val carPlus = provider == CarWithSourceProvider.Oppo
                val fields = SpikeShell.observeCarWithMap(binder, carPlus)
                val observation = CarWithMapObservation.parse(fields, provider)
                val source = observation.source
                synchronized(lifecycle) {
                    if (revisions.get() != request || !active || !canCapture() ||
                        SpikeShell.userServiceBinder !== binder || HyperCarRepo.instrumentMapProvider != provider) return@synchronized
                    // Complete the request so its timeout does not retire a successful observation.
                    revisions.incrementAndGet()
                    foreground.observe(observation.focused, observation.parentId)
                    if (source == null) {
                        if (carPlus && now >= nextCarPlusDiagnostic) {
                            val reason = fields?.takeIf { it.size == 2 && it[0] == "away" }?.get(1) ?: "observation_failed"
                            HyperCarRepo.log("CARWITH-MAP: Car+ waiting reason=$reason")
                            nextCarPlusDiagnostic = now + 30_000
                        }
                        if (published != null) HyperCarRepo.log("CARWITH-MAP: native map display no longer available")
                        published = null
                        state.clear()
                    } else {
                        val ticket = state.update(source, binder)
                        if (published?.ticket !== ticket) {
                            published = Binding(ticket)
                            HyperCarRepo.log("CARWITH-MAP: native map display=${source.id} provider=${provider.label} size=${source.width}x${source.height}")
                        }
                    }
                }
            } finally { observing.set(false) }
        }
    }
}
