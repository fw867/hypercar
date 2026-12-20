package io.github.hypercar.shizuku

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** A blocking pipe/Binder read may outlive its caller. Only the caller consumes the
 * result, and only while the same join and Shizuku grant are current. */
internal class WifiShellReader(private val workers: CoroutineScope) {
    suspend fun read(timeoutMs: Long, current: () -> Boolean, query: suspend () -> ExecResult): String? {
        currentCoroutineContext().ensureActive()
        if (timeoutMs <= 0 || !current()) return null
        val task = workers.async {
            try {
                if (current()) query() else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // The service can disappear even after the caller has stopped waiting.
            }
        }
        val result = try {
            withTimeoutOrNull(timeoutMs) { task.await() }
        } finally {
            task.cancel()
        }
        currentCoroutineContext().ensureActive()
        return result?.out?.takeIf { result.ok && current() }
    }
}
