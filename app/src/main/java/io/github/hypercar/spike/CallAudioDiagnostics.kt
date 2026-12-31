package io.github.hypercar.spike

// API 36+. Log only device types, never device names, addresses or exception messages.
internal inline fun callUplinkRoutedTypes(sdk: Int, query: () -> List<Int>): String {
    if (sdk < 36) return "unsupported"
    return runCatching { query().distinct().sorted().toString() }.getOrDefault("unavailable")
}

// Only stable stage and exception types. Reflection errors can contain phone/account data.
internal fun callRouteFailure(stage: String, rate: Int, error: Exception): String {
    val cause = error.cause ?: error
    val reason = when (cause) {
        is SecurityException -> "permission_denied"
        is NoSuchMethodException, is NoSuchFieldException, is ClassNotFoundException -> "api_missing"
        else -> cause.javaClass.simpleName
    }
    return "${stage.replace(' ', '_')}_rate_${rate}_failed_$reason"
}

internal data class CallAudioDiagnosticBatch(val firstSequence: Long, val lines: List<String>)

private val legacyActiveCall = Regex("""active_pstn=TC@[0-9]+""")

// Older shell services included the per-call Telecom ID even on failed queries.
internal fun redactLegacyCallDiagnostic(line: String): String =
    if ("active_pstn=TC@" in line) legacyActiveCall.replace(line, "active_pstn=true") else line

internal class CallAudioDiagnostics {
    private val entries = ArrayDeque<String>()
    private var nextSequence = 1L

    @Synchronized
    fun record(line: String) {
        if (entries.size == 48) entries.removeFirst()
        entries.addLast(line)
        nextSequence++
    }

    @Synchronized
    fun readAfter(publishedThrough: Long): CallAudioDiagnosticBatch {
        val oldest = nextSequence - entries.size
        val first = publishedThrough.coerceIn(0L, nextSequence - 1) + 1
        val available = maxOf(first, oldest)
        return CallAudioDiagnosticBatch(available, entries.drop((available - oldest).toInt()))
    }
}

/** Shared by the monitor and exporter within one shell binding. */
internal class CallAudioDiagnosticDelivery {
    @Volatile var publishedThrough = 0L
        private set

    @Synchronized
    fun publish(batch: CallAudioDiagnosticBatch, log: (String) -> Unit) {
        if (batch.lines.isEmpty()) return
        val missing = batch.firstSequence - publishedThrough - 1
        if (missing > 0) log("identity_diagnostics dropped=$missing")
        batch.lines.forEachIndexed { offset, line ->
            val sequence = batch.firstSequence + offset
            if (sequence > publishedThrough) {
                log(redactLegacyCallDiagnostic(line))
                publishedThrough = sequence
            }
        }
    }
}
