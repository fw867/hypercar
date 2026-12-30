package io.github.hypercar.carui

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.view.MotionEvent
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.IMapCardTouchAdmission
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.*
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Keep an explicit home exclusion for both the legacy display and the direct renderer. */
internal fun projectionInputDisplay(id: Int, home: Int) =
    id > 0 && id != home && (home > 0 || home == DirectCarHome.OUTPUT_ID)

/** A new source frame is evidence of output activity only. A stationary map may not draw. */
internal fun projectionFrameAfter(sentAt: Long, sampledAt: Long, frameAt: Long?): String = when {
    sampledAt < sentAt || frameAt == null || frameAt <= 0 || frameAt > sampledAt -> "unknown"
    frameAt > sentAt -> "yes"
    else -> "no"
}

/** A reply timeout is not proof that Android dropped the event. Only a rejected submission
 * (the worker never owned the event) permits the original synchronous dispatch. */
internal fun sendProjectionUp(submit: () -> Boolean, await: () -> String, regular: () -> String): String {
    if (!submit()) return regular()
    return try { await() }
    catch (_: TimeoutException) { "OK pending" }
    catch (_: Exception) { "ERR map input unconfirmed_finish" }
}

/** One gesture. Called from the serial map/app worker, never from Compose or the main looper. */
internal class ProjectionTouch(
    private val app: Context, private val owner: IBinder, private val id: Int,
    private val target: ProjectionInputTarget, private val mode: String, private val page: CarTouchPage.Stamp,
    private val watch: MapInputWatch, private val lastFrame: () -> Long?, private val live: () -> Boolean,
) : IMapCardTouchAdmission.Stub() {
    private val home = CarUiCaster.currentDisplayId
    private val press = CarUiCaster.latestCarPress
    private val sequence = watch.begin(page.screenCycle)
    private val media = target.map == null
    private val role = if (media) "APP" else "MAP"
    private var downResult = "missing"
    private var downCost = 0L
    private var downX = Float.NaN
    private var downY = Float.NaN
    @Volatile private var finishResult: String? = null

    override fun isCurrent() = projectionInputDisplay(id, home) && home == CarUiCaster.currentDisplayId &&
        MapController.touchPageStamp() == page && live()

    private fun latest() = watch.current(sequence) && press != null && press === CarUiCaster.latestCarPress &&
        isCurrent() && SpikeShell.userServiceBinder === owner && press.invoke()

    private fun dispatch(event: MotionEvent, sample: Boolean): String {
        fun regular() = SpikeShell.touchProjection(owner, id, event, media, false, this)
        if (!sample) return regular()
        val copy = MotionEvent.obtainNoHistory(event)
        val issued = SystemClock.uptimeMillis()
        val completion = FutureTask<String> {
            try {
                // Never deliver a late click to a replacement pane. A cancel is tied to the
                // original gesture, display and producer, and cannot complete a click.
                val reply = if (SystemClock.uptimeMillis() - issued > 80 || !isCurrent()) {
                    copy.action = MotionEvent.ACTION_CANCEL
                    SpikeShell.touchProjection(owner, id, copy, media, false, this)
                    "ERR map input retired"
                } else SpikeShell.touchProjection(owner, id, copy, media, true, this)
                finishResult = if (reply == "OK finished") "finished" else "unconfirmed"
                reply
            } finally { copy.recycle() }
        }
        return sendProjectionUp({
            try { finishers.execute(completion); true }
            catch (_: RejectedExecutionException) { copy.recycle(); false }
        }, { completion.get(32, TimeUnit.MILLISECONDS) }, ::regular)
    }

    fun send(event: MotionEvent, tap: Boolean = false, ime: MapImeDiagnostics? = null,
             keyboard: (suspend () -> Unit)? = null): String {
        val action = event.actionMasked
        val start = SystemClock.uptimeMillis()
        val sample = action == MotionEvent.ACTION_UP && watch.sampleUp(sequence, start) &&
            runCatching { app.mapInputLocked() }.getOrDefault(false)
        val result = dispatch(event, sample)
        val ok = result.startsWith("OK")
        if (action == MotionEvent.ACTION_CANCEL || ok && action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_DOWN) return result
        val now = SystemClock.uptimeMillis()
        val status = when (result) {
            "OK" -> "accepted"
            "OK finished" -> "finished"
            "OK pending" -> "pending"
            "ERR map input rejected" -> "rejected"
            "ERR map input retired" -> "retired"
            "ERR map display mismatch", "ERR map target" -> "invalid_display"
            "ERR display owner changed" -> "owner_changed"
            else -> "unconfirmed"
        }
        if (action == MotionEvent.ACTION_DOWN) {
            downResult = status
            downCost = now - start
            downX = event.x
            downY = event.y
            if (ok) {
                // DOWN has already waited for InputDispatcher's result. Record it even if UP
                // never reaches this display. Never replay or wait for an app to finish DOWN.
                // Sample both sides of a screen transition without a power/lock Binder call
                // in the DOWN path. The lifecycle entry carries the matching screen cycle.
                if (watch.sampleDown(sequence, now)) {
                    HyperCarRepo.log("$role-TOUCH: $mode display=$id home=$home cycle=${page.screenCycle} " +
                        "seq=$sequence action=down wait=result down=$status downMs=$downCost")
                }
                return result
            }
        }
        if (watch.logEdge(now, ok && status != "pending")) {
            HyperCarRepo.log("$role-TOUCH: $mode display=$id home=$home cycle=${page.screenCycle} seq=$sequence " +
                "down=$downResult downMs=$downCost action=$action result=$status injectMs=${now - start}")
        }
        if (status != "retired") inspect(ok && tap, ime, keyboard, status, start)
        return if (ok) "OK" else result
    }

    private fun inspect(tap: Boolean, ime: MapImeDiagnostics?, keyboard: (suspend () -> Unit)?, dispatch: String,
                        sentAt: Long) {
        scope.launch {
            if (!latest()) return@launch
            if (!app.mapInputLocked()) {
                if (tap) ime?.tap()
                return@launch
            }
            fun current() = isActive && latest() && app.mapInputLocked() && latest()
            delay(600)
            if (!current() || !watch.probe(sequence, SystemClock.uptimeMillis())) return@launch
            val label = "$role-INPUT: locked ${target.map?.id ?: "app"} $mode display=$id home=$home " +
                "cycle=${page.screenCycle} seq=$sequence"
            suspend fun sample(): Pair<LockedMapInput, MapFocusDeadline>? {
                val frameAt = lastFrame()
                val sampledAt = SystemClock.uptimeMillis()
                val frames = "frameAfterSend=${projectionFrameAfter(sentAt, sampledAt, frameAt)} observeMs=${sampledAt - sentAt}"
                val result = ShizukuTools.exec(LockedMapInput.probe(id, target), 2_500, ::current)
                val deadline = MapFocusDeadline(SystemClock.elapsedRealtime())
                if (!current()) return null
                val evidence = "down=$downResult dispatch=${finishResult ?: dispatch} $frames"
                if (!result.ok) {
                    HyperCarRepo.log("$label $evidence probeFailed=${result.code}")
                    return null
                }
                val snapshot = LockedMapInput.parse(id, target, result.out)
                HyperCarRepo.log("$label $evidence ${snapshot.geometry(downX, downY)} ${snapshot.summary}")
                return snapshot to deadline
            }
            val first = sample()?.first ?: return@launch
            if (tap && !page.map && first.keyboardOnMap && current()) keyboard?.invoke()
            if (!first.lostFocus) return@launch
            delay(350)
            if (!current()) return@launch
            val (second, deadline) = sample() ?: return@launch
            val task = first.confirmedTask(second) ?: return@launch
            if (dispatch == "pending" && finishResult == null) return@launch
            if (!deadline.permits(SystemClock::elapsedRealtime, ::current) ||
                !watch.recover(sequence, SystemClock.uptimeMillis())) return@launch
            val restored = SpikeShell.restoreProjectionFocus(owner, id, task, target.packageName, media, deadline.issued) {
                deadline.permits(SystemClock::elapsedRealtime, ::current)
            }
            if (!current()) return@launch
            HyperCarRepo.log("$label focus=$restored")
            if (restored == "requested") {
                delay(500)
                if (current()) sample()
            }
        }
    }

    private companion object {
        // A frozen target can block WAIT_FOR_FINISH for seconds. No backlog and no shared
        // display or map lock held by the waiter. Keep using WAIT_FOR_RESULT under load.
        val finishers = ThreadPoolExecutor(0, 2, 10, TimeUnit.SECONDS, SynchronousQueue<Runnable>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            HyperCarRepo.log("PROJECTION-INPUT: probe unavailable ${error.javaClass.simpleName}")
        })
    }
}

/** Capture admission on the UI thread, serialize Binder calls off it. A retired pane can only
 * cancel its own stream. Do not keep a worker alive for the lifetime of a music player. */
internal class ProjectionTouchQueue(private val scope: CoroutineScope) {
    private class Packet(val touch: ProjectionTouch, val frame: CarTouchFrame, val down: Long, val at: Long)
    private val queue = ArrayDeque<Packet>()
    private var draining = false
    private var gesture: ProjectionTouch? = null

    fun enqueue(frame: CarTouchFrame, down: Long, begin: () -> ProjectionTouch?): Boolean {
        if (frame.masked == MotionEvent.ACTION_DOWN) gesture = begin()
        val touch = gesture ?: return false
        if (frame.masked == MotionEvent.ACTION_UP || frame.masked == MotionEvent.ACTION_CANCEL) gesture = null
        synchronized(queue) {
            if (frame.masked == MotionEvent.ACTION_MOVE && queue.size >= 32) return true
            queue.addLast(Packet(touch, frame, down, SystemClock.uptimeMillis()))
            if (draining) return true
            draining = true
        }
        scope.launch { drain() }
        return true
    }

    private fun drain() {
        while (true) {
            val packet = synchronized(queue) {
                queue.removeFirstOrNull() ?: run { draining = false; return }
            }
            try {
                val event = packet.frame.obtain(packet.down, packet.at)
                try {
                    val result = packet.touch.send(event)
                    if (result != "OK" && packet.frame.masked != MotionEvent.ACTION_DOWN &&
                        packet.frame.masked != MotionEvent.ACTION_CANCEL) {
                        event.action = MotionEvent.ACTION_CANCEL
                        packet.touch.send(event)
                    }
                } finally { event.recycle() }
            } catch (error: Exception) {
                HyperCarRepo.log("APP-TOUCH: dispatch unconfirmed ${error.javaClass.simpleName}")
            }
        }
    }
}
