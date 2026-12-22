package io.github.hypercar.session

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import java.io.File
import kotlinx.coroutines.channels.Channel

/** One IO consumer. A delayed /proc or system service read must not stall the media log writer. */
internal class AudioScheduling {
    private val pending = Channel<Pair<String, Long>>(Channel.CONFLATED)

    fun offer(line: String, epoch: Long = 0) {
        if (line.startsWith("AUDIO-PACING: ") && " reason=periodic " in line) pending.trySend(line to epoch)
    }

    suspend fun run(sample: suspend (String, Long) -> Unit) {
        for ((line, epoch) in pending) sample(line, epoch)
    }

    data class Stats(val nice: Int?, val group: String, val cpuNs: Long?, val waitNs: Long?)
    private data class Sample(val stream: String, val tid: Int, val at: Long, val stats: Stats)
    private var last: Sample? = null
    private var reportedAt = 0L

    fun observe(line: String, now: Long, read: (Int) -> Stats? = ::readThread): String? {
        if (!line.startsWith("AUDIO-PACING: ") || " reason=periodic " !in line) return null
        fun field(key: String) = line.substringAfter(" $key=", "").substringBefore(' ')
        val at = field("monoNs").toLongOrNull() ?: return null
        val stream = field("streamConnectionID").takeIf { it.toULongOrNull() != null } ?: return null
        if (at <= 0 || now - at !in 0..1_000_000_000L || at <= (last?.at ?: 0L)) return null
        val wake = field("wake").split(',')
        if (wake.size != 3) return null
        val start = wake[0].toLongOrNull() ?: return null
        val end = wake[1].toLongOrNull() ?: return null
        val tid = wake[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        if (start <= 0 || end !in start..at) return null
        val current = read(tid) ?: return null
        val previous = last?.takeIf { it.stream == stream && it.tid == tid && now - it.at <= 10_000_000_000L }
        last = Sample(stream, tid, at, current)
        val lateMs = (end - start) / 1_000_000
        if (previous != null && lateMs < 100 && previous.stats.nice == current.nice &&
            previous.stats.group == current.group && at - reportedAt < 30_000_000_000L) return null
        reportedAt = at
        fun delta(value: Long?, old: Long?) =
            if (value != null && old != null && value >= old) ((value - old) / 1_000_000).toString() else "NA"
        return "AUDIO-SCHED: streamConnectionID=$stream tid=$tid monoNs=$at wakeLateMs=$lateMs " +
            "nice=${current.nice ?: "NA"} group=${current.group} intervalMs=${delta(at, previous?.at)} " +
            "cpuMs=${delta(current.cpuNs, previous?.stats?.cpuNs)} waitMs=${delta(current.waitNs, previous?.stats?.waitNs)}"
    }

    private fun readThread(tid: Int): Stats? {
        val task = File("/proc/self/task/$tid")
        fun read(name: String) = runCatching { File(task, name).readText().trim() }.getOrNull()
        if (read("comm")?.let { it != "hypercar-audio" } == true) return null
        val stat = read("schedstat")?.split(' ')
        val cpuset = read("cpuset") ?: read("cgroup")?.lineSequence()?.firstOrNull { ":cpuset:" in it }
        val group = cpuset?.substringAfterLast('/')?.takeIf { it in groups } ?: "NA"
        return Stats(runCatching { Process.getThreadPriority(tid) }.getOrNull(), group,
            stat?.getOrNull(0)?.toLongOrNull(), stat?.getOrNull(1)?.toLongOrNull())
    }

    companion object {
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
