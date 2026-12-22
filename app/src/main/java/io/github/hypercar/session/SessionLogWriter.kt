package io.github.hypercar.session

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Owned by a single consumer, including the rate limiter and timestamp formatter. */
internal class SessionLogWriter(
    private val logcat: (AsyncLogQueue.Line) -> Unit,
    private val append: (List<String>, List<Important>, Long) -> Unit,
    private val publish: (clearId: Long, clear: Boolean, lines: List<String>) -> Unit,
) {
    data class Important(val index: Int, val sequence: Long)

    private class Rate(var start: Long, var count: Int)
    private val rates = HashMap<String, Rate>()
    private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var folded = 0
    private var epoch = -1L

    private fun suppressed(line: AsyncLogQueue.Line): Boolean {
        if (line.warning || line.source == AsyncLogQueue.Source.CRITICAL) return false
        if (rates.size >= 256 && line.text !in rates) rates.clear()
        val rate = rates.getOrPut(line.text) { Rate(line.elapsedMs, 0) }
        if (line.elapsedMs - rate.start >= 10_000) {
            rate.start = line.elapsedMs
            rate.count = 0
        }
        return ++rate.count > 4
    }

    fun write(batch: List<AsyncLogQueue.Line>) {
        val lines = ArrayList<String>(batch.size)
        val important = mutableListOf<Important>()
        var clear = false
        for (line in batch) {
            if (epoch != line.epoch) {
                rates.clear()
                folded = 0
                epoch = line.epoch
            }
            if (line.source == AsyncLogQueue.Source.CLEAR) {
                clear = true
                lines.clear()
                important.clear()
            } else {
                if (!line.recorded) {
                    logcat(line)
                    continue
                }
                if (suppressed(line)) {
                    folded++
                    continue
                }
                logcat(line)
            }
            val stamp = format.format(Date(line.eventWallMs))
            if (folded > 0) {
                lines += "$stamp  LOG: ⚠ 已折叠 $folded 条重复日志（同一行 10s 内超过 4 次）"
                folded = 0
            }
            lines += "$stamp  ${line.text}"
            if (line.important) important += Important(lines.lastIndex, line.sequence)
        }
        if (lines.isEmpty()) return
        try {
            append(lines, important, batch.last().clearId)
        } finally {
            publish(batch.last().clearId, clear, lines)
        }
    }
}
