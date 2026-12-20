package io.github.hypercar.iap2

import java.util.concurrent.Executor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only the outbound worker claims a check. A slow Bluetooth binder call must never block its retry. */
internal class SelectedServiceDiagnostics {
    private var last: Triple<Long, Long, RfcommCarSelection>? = null
    @Volatile private var active: Any? = null

    fun claim(ticket: Long, attempt: Long, selection: RfcommCarSelection): Boolean {
        if (selection.target == null) return false
        val key = Triple(ticket, attempt, selection)
        if (last == key) return false
        last = key
        return true
    }

    fun schedule(deadline: Long, now: () -> Long, current: () -> Boolean, executor: Executor = background,
                 observe: (() -> Boolean) -> Unit) {
        val token = Any()
        active = token
        executor.execute {
            fun valid() = active === token && now() < deadline && current()
            if (valid()) observe(::valid)
        }
    }

    fun cancel() { active = null }

    companion object {
        // Keep at most one observation in flight. Never queue old requests or run them on the caller.
        private val background = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, SynchronousQueue(),
            { task -> Thread(task, "iap2-selected-sdp").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())

        fun inspect(knownCar: Boolean, current: () -> Boolean, cache: () -> List<java.util.UUID>?,
                    fetch: () -> String): String? {
            if (!current()) return null
            val before = cache()
            val cached = before?.contains(Iap2Bluetooth.ACCESSORY_IAP2_UUID) == true
            val result = when {
                cached -> "cached"
                knownCar -> "reconnect_cache_only"
                !current() -> return null
                else -> fetch()
            }
            if (result == "cancelled" || !current()) return null
            val after = if (cached || knownCar) before else cache()
            if (!current()) return null
            return "cache_before=${before?.let { cached } ?: "unknown"} fetch=$result " +
                "cache_after=${after?.contains(Iap2Bluetooth.ACCESSORY_IAP2_UUID) ?: "unknown"} ${bmwUuidSummary(after)}"
        }
    }
}
