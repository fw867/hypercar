package io.github.hypercar.carui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withContext

// Unsigned URL launches are limited per device, including launches by other apps.
// This conservative local guard can only count our own attempts. Never persist destinations.
internal object YandexSearchBudget {
    private const val WINDOW = 24 * 60 * 60 * 1000L
    private const val LIMIT = 5

    internal fun reserve(history: List<Long>, now: Long): List<Long>? {
        val recent = history.filter { it > now - WINDOW }
        return if (recent.size >= LIMIT) null else recent + now
    }

    // Admission and cancellation race on one gate: a refunded attempt can never start late.
    internal class Ticket {
        private val open = AtomicBoolean(true)
        fun admit(current: () -> Boolean) = current() && open.compareAndSet(true, false)
        fun refund(diagnostic: String?): Boolean = open.getAndSet(false) ||
            diagnostic?.lineSequence()?.any { line ->
                line.startsWith("Error: Activity not started, unable to resolve Intent") ||
                    line.startsWith("Error: Activity class ") && line.endsWith(" does not exist.")
            } == true
    }

    private fun update(context: Context, change: (List<Long>) -> List<Long>?): Boolean = synchronized(this) {
        val prefs = context.getSharedPreferences("yandex_search", Context.MODE_PRIVATE)
        val history = prefs.getString("attempts", null).orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        val next = change(history) ?: return@synchronized false
        prefs.edit().putString("attempts", next.joinToString(",")).commit()
    }

    suspend fun launch(context: Context, current: () -> Boolean,
                       start: suspend (() -> Boolean) -> io.github.hypercar.shizuku.ExecResult): io.github.hypercar.shizuku.ExecResult? {
        val ticket = Ticket()
        var stamp: Long? = null
        var diagnostic: String? = null
        try {
            withContext(Dispatchers.IO) {
                if (current()) update(context) { history ->
                    val now = System.currentTimeMillis()
                    reserve(history, now)?.also { stamp = now }
                }.also { if (!it) stamp = null }
            }
            if (stamp == null) return null
            return start { ticket.admit(current) }.also { result ->
                diagnostic = result.err + "\n" + result.out
            }
        } finally {
            val reserved = stamp
            if (reserved != null && ticket.refund(diagnostic)) {
                // Equal timestamps are interchangeable; remove exactly one, not every matching attempt.
                withContext(NonCancellable + Dispatchers.IO) { update(context) { it - reserved } }
            }
        }
    }
}
