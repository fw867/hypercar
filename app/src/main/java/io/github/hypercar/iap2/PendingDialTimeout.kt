package io.github.hypercar.iap2

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** One outbound socket. A queued cleanup has no authority until it rechecks the socket. */
internal class PendingDialTimeout {
    class Expired : SocketTimeoutException("RFCOMM connect timeout after 8000ms")

    private enum class State { PENDING, FINISHED, EXPIRED }
    private var state = State.PENDING

    @Synchronized private fun claimTimeout(connected: () -> Boolean): Boolean {
        // BluetoothSocket can already be connected before connect() returns to our caller.
        if (state != State.PENDING || connected()) return false
        state = State.EXPIRED
        return true
    }

    @Synchronized private fun finish(): Boolean {
        if (state == State.EXPIRED) return false
        state = State.FINISHED
        return true
    }

    fun connect(
        timer: ScheduledExecutorService,
        cleanup: Executor,
        connected: () -> Boolean,
        abort: () -> Unit,
        dial: () -> Unit,
    ) {
        val task = timer.schedule({
            cleanup.execute {
                if (claimTimeout(connected)) abort()
            }
        }, 8_000L, TimeUnit.MILLISECONDS)
        var failure: IOException? = null
        val completed: Boolean
        try {
            dial()
        } catch (error: IOException) {
            failure = error
        } finally {
            // Revoke queued cleanup even on unexpected platform exceptions.
            completed = finish()
            task.cancel(false)
        }
        if (!completed) throw Expired().apply { initCause(failure) }
        failure?.let { throw it }
    }
}
