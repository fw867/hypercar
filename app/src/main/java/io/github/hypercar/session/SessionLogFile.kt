package io.github.hypercar.session

import io.github.hypercar.spike.redactLegacyCallDiagnostic
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

// A resynchronized fragment can appear under a known, unrelated ID. Never trust
// the ID of a historical hex dump. A clipped prefix may leave just its last delimiter.
private const val PRIVATE_DUMP = "已 ACK 未处理（EA/私有通道）="
// A file can begin inside the last UTF-8 character before "=". For an ambiguous
// delimiter require a long hex value or a hex letter, not a normal decimal count.
private val legacyDump = Regex(
    """原始体(?=\s*[=（])|$PRIVATE_DUMP|[体）\uFFFD]=(?=[0-9a-f]{16}|(?=[0-9a-f]{6})[0-9]*[a-f])""",
    RegexOption.IGNORE_CASE,
)
// A long orphaned dump may have no newline separating it from the next record.
private val hexTail = Regex(
    """^((?:\u001eHC:[^\t]*\t)?[ \t]*(?:\d\d:\d\d:\d\d\.\d{3}[ \t]+)?)(=?)([0-9a-fA-F]{16,}|[0-9a-fA-F]{6,}(?=(?:…|\.\.\.)?(?:$|\d\d:\d\d:\d\d\.\d{3}|\u001eHC:|!!! CRASH)))"""
)

internal fun redactIap2Log(line: String): String {
    if ('\n' in line || '\r' in line) return line.lineSequence().joinToString("\n", transform = ::redactIap2Log)
    val safe = redactLegacyCallDiagnostic(line)
    // The first physical row can start inside a dump after an interrupted rotation.
    // Preserve the journal tag and timestamp, and leave ordinary decimal counters alone.
    val tail = hexTail.find(line)
    if (tail != null) {
        val hex = tail.groupValues[3]
        if (tail.groupValues[2].isNotEmpty() || hex.length >= 16 || hex.any { it !in '0'..'9' }) {
            return tail.groupValues[1] + "[已脱敏]"
        }
    }
    if ("原始体" !in safe && "）=" !in safe && "体=" !in safe && "\uFFFD=" !in safe) return safe
    val marker = legacyDump.find(safe) ?: return safe
    val label = when {
        marker.value.equals(PRIVATE_DUMP, ignoreCase = true) -> "已 ACK 未处理（内容已省略）"
        marker.value == "原始体" -> "原始体=[已脱敏]"
        else -> "[已脱敏]"
    }
    return safe.take(marker.range.first) + label
}

/** Only the log consumer and export use this lock. A fatal exception has an independent file. */
internal class SessionLogFile(
    private val dir: File,
    private val maxBytes: Long = 1_500_000L,
    private val clearSummaries: () -> Unit = {},
    private val openAppend: (File) -> FileOutputStream = { FileOutputStream(it, true) },
) : Closeable {
    private val current = File(dir, NAME)
    private val previous = File(dir, "$NAME.1")
    private val runId = UUID.randomUUID().toString()
    private var stream: FileOutputStream? = null
    private var bytes = 0L
    private val clearing = File(dir, "$NAME.clear")
    private val cleared = File(dir, "$NAME.cleared")
    private data class State(val id: Long = 0, val reset: Boolean = false, val errors: List<String> = emptyList())
    @Volatile private var state = State()
    private var retryAt = 0L
    private var retryRecovery = false

    private fun atomicWrite(file: File, text: String) {
        val staging = File.createTempFile("hc-log-", ".tmp", dir)
        try {
            FileOutputStream(staging).use {
                it.write(text.toByteArray())
                it.fd.sync()
            }
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staging.delete()
        }
    }

    private fun backups(): List<File> = dir.listFiles().orEmpty().filter {
        it.name.startsWith("$NAME.crash-") || it.name == "$NAME.crash" || it.name == "$NAME.recovering"
    }.sortedBy { it.lastModified() }

    private fun resetFiles(token: String, obsolete: List<File>) {
        close()
        // Persist the exact victims. A later process can crash while finishing this same
        // clear, and its new backup must survive the next startup.
        atomicWrite(clearing, (listOf(token) + obsolete.map { it.name }).joinToString("\n"))
        obsolete.forEach { Files.deleteIfExists(it.toPath()) }
        clearSummaries()
        Files.deleteIfExists(previous.toPath())
        Files.deleteIfExists(current.toPath())
        Files.move(clearing.toPath(), cleared.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        bytes = 0L
        state = state.copy(reset = false)
    }

    // Stamp only important events, inside the private journal. The same event can be in
    // flight and backed up during a crash. Identical text at the same millisecond is not an ID.
    private fun tag(sequence: Long, row: String): String {
        val prefix = "$TAG$runId:$sequence:"
        return if ('\n' !in row && '\r' !in row) "${prefix}0\t$row"
        else row.lineSequence().mapIndexed { i, text -> "$prefix$i\t$text" }.joinToString("\n")
    }

    @Synchronized
    fun appendBatch(lines: List<String>, important: List<SessionLogWriter.Important>, clearId: Long) {
        if (retryRecovery && clearId == state.id && System.nanoTime() >= retryAt) {
            runCatching { recoverCrash() }.onFailure { retryAt = System.nanoTime() + RETRY_NS }
        }
        if (important.isEmpty()) return append(lines, clearId = clearId)
        val encoded = lines.toMutableList()
        val errors = important.map { (index, sequence) ->
            tag(sequence, lines[index]).also { encoded[index] = it }
        }
        append(encoded, errors, clearId)
    }

    @Synchronized
    fun append(lines: List<String>, important: List<String> = emptyList(), clearId: Long = state.id) {
        if (clearId < state.id) return
        if (clearId > state.id) {
            state = State(clearId, reset = true)
            retryRecovery = false
            retryAt = 0L
        }
        if (state.reset && retryRecovery) {
            // An older process's unfinished reset owns its marker until recovery succeeds.
            retain(important)
            return
        }
        if (lines.isEmpty() && state.errors.isEmpty() && !state.reset) return
        if (retryAt != 0L && System.nanoTime() < retryAt) {
            retain(important)
            return
        }
        try {
            if (state.reset) {
                val token = "$runId-$clearId"
                resetFiles(token, backups().filterNot { it.name == "$NAME.crash-$token" })
                retryRecovery = false
            }
            val entries = if (state.errors.isEmpty()) lines else state.errors + lines
            val batch = entries.joinToString("\n", postfix = "\n").toByteArray()
            if (stream == null) bytes = current.length()
            if (bytes > 0 && bytes + batch.size > maxBytes) {
                close()
                Files.move(current.toPath(), previous.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                bytes = 0
            }
            // Only check on reopening. Never glue a new error or crash report
            // header onto a half-written dump where redaction can hide it.
            val separate = stream == null && bytes > 0 &&
                RandomAccessFile(current, "r").use { it.seek(bytes - 1); it.read() != '\n'.code }
            val output = stream ?: openAppend(current).also { stream = it }
            try {
                if (separate) output.write('\n'.code)
                output.write(batch)
            } catch (failure: Exception) {
                // A short write followed by ENOSPC can otherwise leave a partial line or duplicate.
                runCatching { output.channel.truncate(bytes) }
                throw failure
            }
            bytes += batch.size + if (separate) 1 else 0
            if (state.errors.isNotEmpty()) state = state.copy(errors = emptyList())
            retryAt = 0L
        } catch (error: Exception) {
            retain(important)
            retryAt = System.nanoTime() + RETRY_NS
            runCatching { close() }
            throw error
        }
    }

    private fun retain(important: List<String>) {
        if (important.isEmpty()) return
        val errors = (state.errors + important).distinct()
        // Preserve initial causes and latest failures separately for fatal and ordinary errors.
        if (errors.size <= 256) {
            state = state.copy(errors = errors)
            return
        }
        val (fatal, other) = errors.partition { DiagnosticLogSeverity.isCritical(it.substringAfter("  ")) }
        fun edges(rows: List<String>) = rows.take(64) + rows.takeLast(64)
        val keep = (edges(fatal) + edges(other)).toHashSet()
        state = state.copy(errors = errors.filter { it in keep })
    }

    private fun readRows(consume: (String) -> Unit) {
        for (file in listOf(previous, current)) if (file.exists()) file.forEachLine(action = consume)
    }

    private fun visible(row: String) = redactIap2Log(if (row.startsWith(TAG)) row.substringAfter('\t') else row)

    private fun missing(): List<String> = state.errors.flatMap { row -> row.lines().map(::visible) }

    @Synchronized
    fun history(): List<String> {
        if (state.reset) return missing()
        return buildList {
            readRows { add(visible(it)) }
            addAll(missing())
        }
    }

    @Synchronized
    fun export(): List<String> {
        if (retryRecovery) runCatching { recoverCrash() }
        if (state.errors.isNotEmpty() || state.reset) {
            retryAt = 0L
            runCatching { append(emptyList()) }
        }
        return history()
    }

    val resetPending get() = state.reset

    fun fallback(recent: List<String>): List<String> {
        val missing = missing()
        val safe = recent.map(::redactIap2Log)
        if (missing.isEmpty()) return safe
        val published = safe.groupingBy { it }.eachCount().toMutableMap()
        return missing.filter {
            val copies = published[it] ?: 0
            if (copies > 0) published[it] = copies - 1
            copies == 0
        } + safe
    }

    // Capture the generation and its retry buffer together without waiting on a stalled disk lock.
    fun saveCrash(thread: Thread, error: Throwable, pending: List<AsyncLogQueue.Line> = emptyList(),
                  clearId: Long = state.id) {
        val snapshot = state
        if (clearId < snapshot.id) return
        val format = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        val token = "$runId-$clearId"
        val backup = buildString {
            if (clearId > snapshot.id || (snapshot.reset && clearId > 0)) appendLine("$RESET $token")
            appendLine("!!! CRASH（线程 ${thread.name}）${System.currentTimeMillis()} ${error.javaClass.name}: ${error.message}")
            error.stackTraceToString().lineSequence().take(80).forEach { appendLine("    $it") }
            appendLine(PENDING)
            if (clearId == snapshot.id) snapshot.errors.forEach { appendLine(it) }
            for (line in pending) {
                if (line.important && line.recorded && line.clearId == clearId) {
                    appendLine(tag(line.sequence, "${format.format(java.util.Date(line.eventWallMs))}  ${line.text}"))
                }
            }
        }
        val target = File(dir, "$NAME.crash-$token")
        atomicWrite(target, redactIap2Log(backup))
        if (state.id > clearId) target.delete()
    }

    @Synchronized
    fun recoverCrash() {
        retryRecovery = true
        retryAt = 0L
        if (clearing.exists()) {
            state = state.copy(reset = true)
            val marker = clearing.readLines()
            val obsolete = marker.drop(1).toSet()
            resetFiles(marker.firstOrNull().orEmpty(), backups().filter { it.name in obsolete })
        }
        val files = backups()
        // A newer clear supersedes every older backup, even one whose import previously failed.
        val reset = files.indexOfLast { file -> file.bufferedReader().use { it.readLine()?.startsWith(RESET) == true } }
        var start = 0
        if (reset >= 0) {
            val token = files[reset].bufferedReader().use {
                it.readLine().removePrefix(RESET).trim().ifEmpty { files[reset].name }
            }
            if (!cleared.exists() || cleared.bufferedReader().use { it.readLine() } != token) {
                state = state.copy(reset = true)
                resetFiles(token, files.take(reset))
                start = reset
            }
        }
        for (file in files.drop(start)) importCrash(file)
        retryRecovery = false
    }

    private fun importCrash(file: File) {
        // Preserve journal IDs for deduplication, but never copy legacy secrets into the new journal.
        val rows = file.readLines().dropWhile { it.startsWith(RESET) }.map(::redactIap2Log)
        if (rows.isNotEmpty()) {
            val stack = rows.takeWhile { it != PENDING }
            val pending = rows.drop(stack.size + 1)
            // Only compare IDs of rows from this backup. Formatted wall time can change
            // between the writer and the crash handler (e.g. a time zone change).
            fun key(row: String) = if (row.startsWith(TAG)) row.substringBefore('\t') else row
            val missing = pending.mapTo(hashSetOf(), ::key)
            var imported = false
            readRows { raw ->
                val row = redactIap2Log(raw)
                if (row == stack.firstOrNull()) imported = true
                missing.remove(key(row))
            }
            val entries = (if (imported) emptyList() else stack) + pending.filter { missing.remove(key(it)) }
            if (entries.isNotEmpty()) append(entries)
        }
        Files.deleteIfExists(file.toPath())
    }

    private companion object {
        const val RETRY_NS = 1_000_000_000L
        const val NAME = "hypercar-session.log"
        const val TAG = "\u001eHC:"
        const val RESET = "!!! RESET LOG HISTORY"
        const val PENDING = "!!! UNSAVED ERRORS"
    }

    @Synchronized
    override fun close() {
        val output = stream
        stream = null
        output?.close()
    }
}
