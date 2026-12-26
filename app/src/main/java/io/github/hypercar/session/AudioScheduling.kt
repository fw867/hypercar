package io.github.hypercar.session

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import java.io.File
import kotlinx.coroutines.channels.Channel

/** One IO consumer. A delayed /proc or system service read must not stall the media log writer. */
internal class AudioScheduling(private val current: (attempt: Long, engine: Long) -> Boolean = { _, _ -> true }) {
    // Rust's media-log worker retains the listener that produced the sample, even after a
    // reconnect. Stamp there, never by looking up the active engine in the disk writer.
    class Origin(attempt: Long, engine: Long, source: String) {
        private val scope = "attempt=$attempt engine=$engine source=$source"

        fun forward(log: MediaDiagnosticLog, line: String, atMs: Long) {
            if (!line.startsWith(PACING)) {
                log.tryOffer(line, atMs)
                return
            }
            log.tryOffer("$line $scope", atMs)
            // Never conflate a stalled or retired window with a new periodic sample.
            // The pump may already have exited and Linux may have reused its thread ID.
            if (" pumpTid=" in line) windowSummary(line)?.let { log.tryOffer("$it $scope", atMs) }
        }
    }

    private val pending = Channel<Pair<String, Long>>(Channel.CONFLATED)

    fun offer(line: String, epoch: Long = 0) {
        if (line.startsWith(PACING) && " reason=periodic " in line && isCurrent(line)) pending.trySend(line to epoch)
    }

    fun isCurrent(line: String): Boolean = current(line.field("attempt").toLongOrNull() ?: 0,
        line.field("engine").toLongOrNull() ?: 0)

    suspend fun run(sample: suspend (String, Long) -> Unit) {
        for ((line, epoch) in pending) sample(line, epoch)
    }

    data class Stats(val nice: Int?, val group: String, val cpuNs: Long?, val waitNs: Long?, val comm: String? = null)
    private data class Sample(val stream: String, val tid: Int, val at: Long, val peakMs: Long, val stats: Stats) {
        fun previous(old: Sample?, now: Long) =
            old?.takeIf { it.stream == stream && it.tid == tid && now - it.at <= 10_000_000_000L }

        // A slow codec call (including a rebuild) warrants a snapshot, not a diagnosis of scheduler delay.
        fun stable(old: Sample?) = old != null && peakMs < 20 &&
            old.stats.nice == stats.nice && old.stats.group == stats.group
    }
    private var lastPump: Sample? = null
    private var lastAac: Sample? = null
    private var reportedAt = 0L

    fun observe(line: String, now: Long, epoch: Long = 0, read: (Int) -> Stats? = ::readThread): String? {
        if (!line.startsWith(PACING) || " reason=periodic " !in line || !isCurrent(line)) return null
        val at = line.field("monoNs").toLongOrNull() ?: return null
        val stream = line.field("streamConnectionID").takeIf { it.toULongOrNull() != null } ?: return null
        val scope = line.substringAfter(" attempt=", "").let { if (it.isEmpty()) "" else " attempt=$it" }
        val streamKey = "$epoch:${line.substringBefore(" streamConnectionID=")}:$stream$scope"
        if (at <= 0 || now - at !in 0..1_000_000_000L || at <= (lastPump?.at ?: 0L)) return null
        fun sample(key: String, name: String, skipTid: Int? = null): Sample? {
            val (tid, peak) = line.peak(key, at) ?: return null
            if (tid == skipTid) return null
            val stats = read(tid) ?: return null
            if (stats.comm != null && stats.comm != name) return null
            return Sample(streamKey, tid, at, peak, stats)
        }
        val pump = sample("wake", "hypercar-audio") ?: return null
        val aac = sample("aac", "hypercar-aac", pump.tid)
        if (!isCurrent(line)) return null
        val previous = pump.previous(lastPump, now)
        val oldAac = aac?.previous(lastAac, now)
        lastPump = pump
        lastAac = aac
        if (pump.stable(previous) && (aac == null || aac.stable(oldAac)) && at - reportedAt < 30_000_000_000L) return null
        reportedAt = at
        fun delta(value: Long?, old: Long?) =
            if (value != null && old != null && value >= old) ((value - old) / 1_000_000).toString() else "NA"
        val encoder = if (aac == null) "" else
            " aacTid=${aac.tid} aacPeakMs=${aac.peakMs} aacNice=${aac.stats.nice ?: "NA"} aacGroup=${aac.stats.group} " +
                "aacIntervalMs=${delta(at, oldAac?.at)} aacCpuMs=${delta(aac.stats.cpuNs, oldAac?.stats?.cpuNs)} " +
                "aacWaitMs=${delta(aac.stats.waitNs, oldAac?.stats?.waitNs)}"
        val current = pump.stats
        return "AUDIO-SCHED: streamConnectionID=$stream tid=${pump.tid} monoNs=$at wakeLateMs=${pump.peakMs} " +
            "nice=${current.nice ?: "NA"} group=${current.group} intervalMs=${delta(at, previous?.at)} " +
            "cpuMs=${delta(current.cpuNs, previous?.stats?.cpuNs)} waitMs=${delta(current.waitNs, previous?.stats?.waitNs)}$encoder$scope"
    }

    private fun readThread(tid: Int): Stats? {
        val task = File("/proc/self/task/$tid")
        fun read(name: String) = runCatching { File(task, name).readText().trim() }.getOrNull()
        val comm = read("comm")
        val stat = read("schedstat")?.split(' ')
        val cpuset = read("cpuset") ?: read("cgroup")?.lineSequence()?.firstOrNull { ":cpuset:" in it }
        val group = cpuset?.substringAfterLast('/')?.takeIf { it in groups } ?: "NA"
        return Stats(runCatching { Process.getThreadPriority(tid) }.getOrNull(), group,
            stat?.getOrNull(0)?.toLongOrNull(), stat?.getOrNull(1)?.toLongOrNull(), comm)
    }

    companion object {
        private const val PACING = "AUDIO-PACING: "
        private fun String.field(key: String) = substringAfter(" $key=", "").substringBefore(' ')

        private fun String.peak(key: String, at: Long): Pair<Int, Long>? {
            val span = field(key).split(',')
            if (span.size != 3) return null
            val start = span[0].toLongOrNull() ?: return null
            val end = span[1].toLongOrNull() ?: return null
            val tid = span[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            if (start <= 0 || end !in start..at) return null
            return tid to (end - start) / 1_000_000
        }

        private fun windowSummary(line: String): String? {
            val reason = line.field("reason").takeIf { it == "retired" || it == "periodic" } ?: return null
            val at = line.field("monoNs").toLongOrNull() ?: return null
            val start = line.field("windowStartMonoNs").toLongOrNull()?.takeIf { it in 1..at } ?: return null
            val wake = line.peak("wake", at)
            val udp = line.peak("udp", at)
            val aac = line.peak("aac", at)
            val tid = line.field("pumpTid").toIntOrNull()?.takeIf { it > 0 }
            val nice = tid?.let { line.field("pumpNice").toIntOrNull() }
            val cpu = tid?.let { line.field("pumpCpuUs").toLongOrNull()?.takeIf { us -> us >= 0 } }
            return "AUDIO-SCHED: ${line.removePrefix(PACING).substringBefore(" monoNs=")} reason=$reason sample=window " +
                "monoNs=$at intervalMs=${(at - start) / 1_000_000} tid=${tid ?: "NA"} nice=${nice ?: "NA"} " +
                "cpuUs=${cpu ?: "NA"} wakeLateMs=${wake?.second ?: "NA"} udpPeakMs=${udp?.second ?: "NA"} " +
                "aacTid=${aac?.first ?: "NA"} aacPeakMs=${aac?.second ?: "NA"}"
        }

        private val groups = setOf("top-app", "foreground", "background", "restricted", "system-background", "audio-app")

        // Sampled after a stall. This describes recovery conditions, not proof of an OS freeze.
        fun backgroundState(context: Context?): String = runCatching {
            val app = context ?: return "process=NA"
            val process = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
            val manager = app.getSystemService(ActivityManager::class.java)
            val power = app.getSystemService(PowerManager::class.java)
            "importance=${process.importance} restricted=${manager.isBackgroundRestricted} " +
                "idle=${power.isDeviceIdleMode} interactive=${power.isInteractive} saver=${power.isPowerSaveMode} " +
                "batteryExempt=${power.isIgnoringBatteryOptimizations(app.packageName)}"
        }.getOrDefault("process=NA")
    }
}
