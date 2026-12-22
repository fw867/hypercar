package io.github.hypercar.session

import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One FIFO, independent budgets. Producers never wait for a writer, disk, or export. */
internal class AsyncLogQueue(
    private val batchDelayMs: Long = 0,
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = 512,
    private val diagnosticCapacity: Int = 128,
    private val errorCapacity: Int = 128,
    private val onFailure: (Exception) -> Unit,
    private val write: suspend (List<Line>) -> Unit,
) {
    enum class Source(val label: String) {
        GENERAL("LOG"), MEDIA("VIDEO-LOG"), AUTH("AUTH-LOG"), HFP("HFP-TIMELINE coverage=unknown"),
        ERROR("ERROR-LOG"), CRITICAL("CRITICAL-LOG"), CLEAR("CLEAR")
    }

    data class Line(
        val text: String, val eventWallMs: Long, val elapsedMs: Long, val recorded: Boolean,
        val source: Source, val tag: String? = null, val throwable: Throwable? = null,
        val warning: Boolean = false, val sequence: Long = 0,
        val epoch: Long = 0, val clearId: Long = 0,
    ) {
        val important get() = source == Source.ERROR || source == Source.CRITICAL
    }

    // Under pressure keep the first failures as well as the latest ones. Stale and
    // paused events have a separate Logcat budget, even if they look like errors.
    private val firstErrors = ArrayDeque<Line>()
    private val firstCritical = ArrayDeque<Line>()
    private val paused = ArrayDeque<Line>()
    private val pending = Array(Source.entries.size) { ArrayDeque<Line>() }
    private val queues = pending + arrayOf(firstErrors, firstCritical, paused)
    private val dropped = IntArray(Source.entries.size)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val readers = Mutex()
    private class Barrier(val through: Long, val run: () -> Unit)
    private var barrier: Barrier? = null
    private var accepted = 0L
    private var size = 0
    private var inFlight: List<Line> = emptyList()
    @Volatile var clearId = 0L
        private set
    @Volatile var epoch = 0L
        private set
    @Volatile var recording = true
        private set
    private var cutoffMs = Long.MIN_VALUE

    fun setRecording(enabled: Boolean) = synchronized(pending) {
        if (enabled != recording) {
            recording = enabled
            cutoffMs = clock()
            epoch++
        }
    }

    fun enqueue(
        text: String, source: Source = Source.GENERAL, eventWallMs: Long? = null,
        tag: String? = null, throwable: Throwable? = null, warning: Boolean = false,
        expectedEpoch: Long? = null, expectedClearId: Long? = null,
    ): Boolean {
        val started = epoch
        val kind = when {
            source == Source.CLEAR || source == Source.CRITICAL -> source
            tag != null -> source
            DiagnosticLogSeverity.isCritical(text) -> Source.CRITICAL
            else -> when (DiagnosticLogSeverity.leadingLevel(text)) {
                'E' -> Source.ERROR
                null -> if (DiagnosticLogSeverity.isFailure(text)) Source.ERROR else source
                else -> source
            }
        }
        val limit = when (kind) {
            Source.GENERAL -> capacity
            Source.ERROR, Source.CRITICAL -> errorCapacity
            Source.CLEAR -> 1
            else -> diagnosticCapacity
        }
        val urgent = kind == Source.CLEAR || kind == Source.CRITICAL || kind == Source.ERROR
        val signal = synchronized(pending) {
            if (expectedEpoch != null && expectedEpoch != epoch) return false
            if (expectedClearId != null && expectedClearId != clearId) return false
            if (kind == Source.CLEAR) {
                queues.forEach { it.clear() }
                size = 0
                dropped.fill(0)
                cutoffMs = clock()
                epoch++
                clearId++
            }
            val record = kind == Source.CLEAR || (recording && started == epoch &&
                (eventWallMs == null || eventWallMs > cutoffMs))
            val queue = if (record) pending[kind.ordinal] else paused
            if (queue.size >= (if (record) limit else diagnosticCapacity)) {
                if (!record) return false
                if (!urgent || (queue.last.text == text && queue.last.tag == tag)) {
                    dropped[kind.ordinal]++
                    return false
                }
                val reserve = if (kind == Source.CRITICAL) firstCritical else firstErrors
                if (reserve.size < errorCapacity) {
                    reserve.addLast(queue.removeFirst())
                } else {
                    queue.removeFirst()
                    dropped[kind.ordinal]++
                    size--
                }
            }
            queue.addLast(Line(text, eventWallMs ?: clock(), System.nanoTime() / 1_000_000,
                record, kind, tag, throwable, warning, ++accepted, epoch, clearId))
            size++
            size == 1 || size == BATCH || (record && urgent)
        }
        if (signal) wake.trySend(Unit)
        return true
    }

    /** Read on the consumer between batches. Never hold the producer lock during the read. */
    suspend fun <T> snapshot(read: () -> T): T = readers.withLock {
        val done = CompletableDeferred<T>()
        val request = synchronized(pending) {
            Barrier(accepted) {
                runCatching(read).fold(done::complete, done::completeExceptionally)
            }.also { barrier = it }
        }
        wake.trySend(Unit)
        try {
            done.await()
        } finally {
            synchronized(pending) { if (barrier === request) barrier = null }
        }
    }

    suspend fun flush() = snapshot { Unit }

    suspend fun <T> exportSnapshot(id: Long, read: () -> T): T? {
        if (id != clearId) return null
        val result = snapshot { if (id == clearId) read() else null }
        return if (id == clearId) result else null
    }

    /** Only the URI created by this request may be discarded. A provider call can block
     * across a clear, so check both sides without holding the producer lock during IPC. */
    fun publishExport(id: Long, write: () -> Unit, publish: () -> Unit, discard: () -> Unit) {
        try {
            check(id == clearId) { "日志已清空" }
            write()
            check(id == clearId) { "日志已清空" }
            publish()
            check(id == clearId) { "日志已清空" }
        } catch (failure: Exception) {
            runCatching(discard).exceptionOrNull()?.let { failure.addSuppressed(it) }
            throw failure
        }
    }

    /** Crash handler only. No disk lock, so even a stalled writer cannot hide a pending failure. */
    data class CrashSnapshot(val clearId: Long, val errors: List<Line>)

    fun crashSnapshot(): CrashSnapshot = synchronized(pending) {
        val errors = (inFlight + firstCritical + firstErrors + pending[Source.CRITICAL.ordinal] + pending[Source.ERROR.ordinal])
            .filter { it.clearId == clearId && it.recorded && it.important }.sortedBy { it.sequence }
        CrashSnapshot(clearId, errors)
    }

    private fun oldest(): ArrayDeque<Line>? {
        var first: ArrayDeque<Line>? = null
        for (queue in queues) {
            val line = queue.peekFirst() ?: continue
            if (first == null || line.sequence < first.first.sequence) first = queue
        }
        return first
    }

    private fun shouldWait() = synchronized(pending) {
        size in 1 until BATCH && barrier == null && pending[Source.CLEAR.ordinal].isEmpty() &&
            pending[Source.ERROR.ordinal].isEmpty() && pending[Source.CRITICAL.ordinal].isEmpty()
    }

    suspend fun run() {
        for (signal in wake) {
            if (batchDelayMs > 0 && shouldWait()) {
                // Fixed window from the first entry. Errors, flush and a full batch wake it early.
                withTimeoutOrNull(batchDelayMs) { while (shouldWait()) wake.receive() }
            }
            val batch = ArrayList<Line>(BATCH + dropped.size)
            val read = synchronized(pending) {
                val next = oldest()?.first
                val request = barrier
                if (request != null && (next == null || next.sequence > request.through)) {
                    barrier = null
                    request
                } else {
                    if (next != null) takeBatch(batch, next, request?.through ?: Long.MAX_VALUE)
                    inFlight = batch
                    null
                }
            }
            try {
                if (read != null) read.run() else if (batch.isNotEmpty()) write(batch)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                onFailure(failure)
            } finally {
                val more = synchronized(pending) {
                    inFlight = emptyList()
                    size > 0 || barrier != null
                }
                if (more) wake.trySend(Unit)
            }
        }
    }

    private fun takeBatch(batch: MutableList<Line>, first: Line, through: Long) {
        for (source in Source.entries) {
            val count = dropped[source.ordinal]
            if (count == 0) continue
            dropped[source.ordinal] = 0
            batch += Line("${source.label}: 队列已满，丢弃 $count 条诊断",
                first.eventWallMs, first.elapsedMs, true, Source.GENERAL, warning = true,
                epoch = first.epoch, clearId = first.clearId)
        }
        repeat(BATCH) {
            val queue = oldest() ?: return
            if (queue.first.sequence > through) return
            batch += queue.removeFirst()
            size--
        }
    }

    private companion object { const val BATCH = 32 }
}
