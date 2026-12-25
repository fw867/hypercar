package io.github.hypercar.shizuku

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Binder identity reads are local. Only the worker performs permission IPC. */
internal class ShizukuAuthorization(
    private val worker: Executor,
    private val current: () -> Any?,
    private val query: (Any) -> Boolean,
    private val timeoutMs: Long = 200,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    class Grant(val binder: Any, val revision: Long)
    private class Check(val binder: Any, val deadline: Long) {
        val result = CompletableFuture<Grant?>()
    }
    private val status = MutableStateFlow(ShizukuState.NotRunning)
    val state = status.asStateFlow()
    @Volatile var revision = 0L
        private set
    // Ready -> Ready may be conflated on the UI flow when the broker is replaced.
    // Wake waiters need the identity of the grant, even across a very fast regrant.
    private val grants = MutableStateFlow<Grant?>(null)
    internal val grantFlow = grants.asStateFlow()
    private var grant: Grant?
        get() = grants.value
        set(value) { grants.value = value }
    val currentGrant get() = grant?.takeIf { current() === it.binder && grant === it }
    val grantedBroker get() = currentGrant?.binder
    private var broker: Any? = null
    private var pending: Check? = null
    private var lastCompleted: Check? = null
    private var retryAt: Long? = null
    private var retryOwner: Any? = null
    private var nextCode = 200
    private var permissionRequest: Int? = null

    @Synchronized fun invalidate() = reset(current())

    private fun reset(nextBroker: Any?) {
        grant = null
        revision++
        pending?.result?.complete(null)
        pending = null
        lastCompleted = null
        retryAt = null
        retryOwner = null
        permissionRequest = null
        broker = nextBroker
        status.value = if (broker == null) ShizukuState.NotRunning else ShizukuState.NotGranted
    }

    // A queued death notification may run after the replacement broker is already ready.
    @Synchronized fun syncBroker(): Boolean {
        val live = current()
        if (broker === live) return false
        reset(live)
        return true
    }

    @Synchronized fun recordInstallation(installed: Boolean) {
        syncBroker()
        if (broker == null) status.value = if (installed) ShizukuState.NotRunning else ShizukuState.NotInstalled
    }

    @Synchronized fun beginRequest(expectedRevision: Long): Int? {
        syncBroker()
        if (broker == null || expectedRevision != revision || grant != null || retryAt != null) return null
        reset(broker)
        return (++nextCode).also { permissionRequest = it }
    }

    @Synchronized fun finishRequest(code: Int): Boolean {
        if (permissionRequest != code || syncBroker()) return false
        // Retire a pre-dialog check even when the service reused the same Binder.
        reset(broker)
        return true
    }

    @Synchronized fun retryNeeded(): Boolean = retryAt != null && broker === current()

    // A delayed retry belongs to one continuous run of timeouts on one broker.
    @Synchronized fun claimRetry(): Any? {
        if (!retryNeeded() || retryOwner != null) return null
        return Any().also { retryOwner = it }
    }

    fun retry(owner: Any): Boolean {
        verifyGrant(retry = owner)
        return synchronized(this) { retryOwner === owner }
    }

    @Synchronized fun releaseRetry(owner: Any) {
        if (retryOwner === owner) retryOwner = null
    }

    suspend fun awaitWakeGrant() {
        suspend fun waitForLiveGrant(ms: Long) {
            if (currentGrant == null) withTimeoutOrNull(ms) {
                grants.first { it != null && it === currentGrant }
            }
        }
        val initialRevision = revision
        val retrying = retryNeeded()
        waitForLiveGrant(1_600)
        // A restart can clear retryAt just before the first wait expires.
        if (retrying || revision != initialRevision || retryNeeded()) waitForLiveGrant(1_900)
    }

    fun refresh() {
        val overlapping = synchronized(this) { pending }
        verifyGrant()
        if (overlapping != null) verifyGrant(after = overlapping)
    }

    fun verify(): Boolean = verifyGrant() != null

    fun verifyGrant(): Grant? = verifyGrant(null, null)

    private fun verifyGrant(retry: Any? = null, after: Check? = null): Grant? {
        val check = synchronized(this) {
            if (retry != null && retryOwner !== retry) return null
            if (after != null && lastCompleted !== after) return null
            if (syncBroker() && (retry != null || after != null)) return null
            val binder = broker ?: return null
            if (retryAt?.let { nanoTime() - it < 0 } == true) return null
            pending ?: Check(binder, nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)).also { check ->
                pending = check
                try {
                    worker.execute {
                        if (synchronized(this) { pending !== check }) return@execute
                        val granted = runCatching { query(binder) }.getOrNull()
                        complete(check, granted)
                    }
                } catch (_: RejectedExecutionException) {
                    complete(check, null)
                }
            }
        }
        return try {
            val remaining = (check.deadline - nanoTime()).coerceAtLeast(0)
            check.result.get(remaining, TimeUnit.NANOSECONDS)?.takeIf { it === currentGrant }
        } catch (_: TimeoutException) {
            complete(check, null)
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    @Synchronized private fun complete(check: Check, granted: Boolean?) {
        if (pending !== check || syncBroker()) return
        pending = null
        val timedOut = granted == null || nanoTime() - check.deadline >= 0
        // Detach a stalled call. Allow a bounded retry on the spare worker even
        // if the old Binder transaction never returns. No per-frame queue.
        lastCompleted = if (timedOut) null else check
        if (!timedOut) retryOwner = null
        retryAt = if (timedOut) nanoTime() + TimeUnit.MILLISECONDS.toNanos(300) else null
        if (!timedOut && granted == true) {
            permissionRequest = null
            if (grant == null) grant = Grant(check.binder, revision)
            status.value = ShizukuState.Ready
        } else {
            if (grant != null) {
                grant = null
                revision++
            }
            status.value = ShizukuState.NotGranted
        }
        check.result.complete(grant)
    }
}
