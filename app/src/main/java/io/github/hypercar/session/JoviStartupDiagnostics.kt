package io.github.hypercar.session

import android.content.Context
import io.github.hypercar.carui.forDisplayLines
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.session.JoviCarLifeShortcut.CAR_PACKAGE
import io.github.hypercar.session.JoviCarLifeShortcut.ENGINE_PACKAGE
import io.github.hypercar.session.JoviCarLifeShortcut.LAUNCHER_PACKAGE
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Read-only startup evidence. Neither a process nor frame rate identifies the projected UI. */
internal object JoviStartupDiagnostics {
    enum class Desktop { Unknown, Launcher, OtherApp, Empty }
    data class Sample(val socket: Long, val display: Int, val desktop: Desktop, val uniqueId: String?)
    private val displayId = Regex("""\bdisplayId (\d+)\b""")
    private val uniqueId = Regex("""\buniqueId "([^"]+)"""")
    private val launcher = Regex("""\bcom\.vivo\.carlauncher/(?:com\.vivo\.carlauncher)?\.activity\.CarLauncherActivity\b""")

    fun candidate(system: Boolean, host: CarLifeShortcutHost?, engines: List<String>) =
        system && host == CarLifeShortcutHost.Jovi && engines.singleOrNull() == ENGINE_PACKAGE

    // Match the actual server socket before and after the dump. Never probe 7240.
    fun parse(result: ExecResult, uid: Int): Sample? {
        if (!result.ok || result.err.isNotBlank() || "DUMP TIMEOUT" in result.out) return null
        val lines = result.out.lines().map(String::trim)
        fun socket(prefix: String): Long? {
            val row = lines.singleOrNull { it.startsWith(prefix) } ?: return null
            return row.removePrefix(prefix).takeIf { it.startsWith("$uid ") }
                ?.substringAfter(' ')?.toLongOrNull()?.takeIf { it > 0 }
        }
        val inode = socket("before ") ?: return null
        if (socket("after ") != inode) return null
        val info = lines.singleOrNull { "mBaseDisplayInfo=DisplayInfo{" in it &&
            "type VIRTUAL" in it && "owner $ENGINE_PACKAGE (uid $uid)" in it } ?: return null
        val display = displayId.find(info)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val identity = uniqueId.find(info)?.groupValues?.get(1)
        // A map or player can render without owning input focus. Require the display
        // manager itself to report an empty, powered and stable virtual display.
        val end = lines.indexOf(info)
        val start = lines.subList(0, end).indexOfLast { it.startsWith("mDisplayId=") }
        val block = if (start >= 0 && lines[start] == "mDisplayId=$display")
            lines.subList(start + 1, end) else emptyList()
        fun field(name: String) = block.singleOrNull { it.startsWith("$name=") }?.substringAfter('=')
        val empty = identity != null && "state ON," in info &&
            field("mIsEnabled") == "true" && field("mIsInTransition") == "false" && field("mHasContent") == "false"
        val fields = mutableListOf<String>()
        if (!forDisplayLines(lines.asSequence(), display) { fields.add(it.trim()) }) return null
        val focus = fields.singleOrNull { it.startsWith("mCurrentFocus=") }?.substringAfter('=')
        val app = fields.singleOrNull { it.startsWith("mFocusedApp=") }?.substringAfter('=')
        val opaque = fields.singleOrNull { it.startsWith("mObscuringWindow=") }?.substringAfter('=')
        val desktop = when {
            listOfNotNull(focus, app, opaque).any(launcher::containsMatchIn) -> Desktop.Launcher
            focus?.startsWith("Window{") == true || app?.startsWith("ActivityRecord{") == true ||
                opaque?.startsWith("Window{") == true -> Desktop.OtherApp
            empty && focus == "null" && app == "null" && opaque == "null" && "mixing=1" in lines -> Desktop.Empty
            else -> Desktop.Unknown
        }
        return Sample(inode, display, desktop, identity)
    }

    // Only return focus fields needed to classify the display. Never log window titles or addresses.
    private const val processes =
        """echo "engine=$(pidof $ENGINE_PACKAGE) host=$(pidof $CAR_PACKAGE) launcher=$(pidof $LAUNCHER_PACKAGE)" """
    private val command = """
        cmdOwner() { awk '$2 ~ /:1C48$/ && $4 == "01" {print tag, $8, $10}' tag="$1" /proc/net/tcp /proc/net/tcp6; }
        cmdOwner before
        $processes
        dumpsys -t 2 activity services $CAR_PACKAGE | grep -F 'ServiceRecord{' | grep -F 'CarLifeMixingService' >/dev/null && echo mixing=1
        dumpsys -t 2 display | grep -E 'DUMP TIMEOUT|^[[:space:]]*m(DisplayId|IsEnabled|IsInTransition|HasContent)=|mBaseDisplayInfo=.*com[.]baidu[.]carlife[.]vivo'
        dumpsys -t 2 window displays | grep -E 'DUMP TIMEOUT|Display: mDisplayId=|mCurrentFocus=|mFocusedApp=|mObscuringWindow='
        cmdOwner after
    """.trimIndent()

    fun waiting(previous: Sample?, sample: Sample?) = sample?.desktop == Desktop.Empty && previous == sample

    @Suppress("DEPRECATION")
    suspend fun observe(context: Context, attempt: Long, snapshots: MutableStateFlow<SessionSnapshot>,
                        current: () -> Boolean, log: (String) -> Unit) {
        fun report(message: String) {
            if (current()) log("CARLIFE-JOVI: attempt=$attempt $message")
        }
        val packages = listOf(ENGINE_PACKAGE, CAR_PACKAGE, LAUNCHER_PACKAGE).associateWith {
            runCatching { context.packageManager.getPackageInfo(it, 0) }.getOrNull()
        }
        report(packages.entries.joinToString(" ") { (pkg, info) ->
            "$pkg=" + (info?.let { it.versionName.orEmpty().take(48) + "/" + it.longVersionCode } ?: "unknown")
        })
        val uid = packages[ENGINE_PACKAGE]?.applicationInfo?.uid ?: return
        val grant = ShizukuTools.currentGrant ?: return report("desktop=unknown reason=no_shizuku")
        fun authorized() = current() && grant === ShizukuTools.currentGrant
        if (snapshots.value.newJoviProbe(attempt) == null) {
            val result = ShizukuTools.exec(processes, 2_000, ::authorized)
            if (result.ok && authorized()) report("pids=[${result.out}] waiting_for_video")
        }
        monitor(attempt, uid, snapshots, ::authorized, ::report) { valid ->
            ShizukuTools.exec(command, 7_000, valid)
        }
    }

    // One startup window. Once a desktop, another app or ambiguous evidence is
    // observed, later transitions cannot re-arm the warning on this connection.
    internal suspend fun monitor(
        attempt: Long, uid: Int, snapshots: MutableStateFlow<SessionSnapshot>,
        current: () -> Boolean, report: (String) -> Unit,
        read: suspend (() -> Boolean) -> ExecResult,
    ) {
        var previous: Sample? = null
        var owner: SessionSnapshot.JoviProbe? = null
        try {
            repeat(12) {
                if (!current() || snapshots.value.connectionAttemptId != attempt) return
                if (owner == null) {
                    owner = snapshots.value.newJoviProbe(attempt)
                    owner?.let { probe -> snapshots.update { it.beginJoviProbe(probe) } }
                }
                val probe = owner
                if (probe != null) {
                    fun valid() = current() && snapshots.value.ownsJoviProbe(probe)
                    if (!valid()) return
                    val result = read(::valid)
                    if (!valid()) return
                    val sample = parse(result, uid)
                    val warn = waiting(previous, sample)
                    snapshots.update { if (current()) it.withJoviWaiting(probe, warn) else it }
                    if (!valid()) return
                    val pids = result.out.lineSequence().firstOrNull { it.startsWith("engine=") }
                    report("pids=[$pids] mixing=${"mixing=1" in result.out.lines()} display=${sample?.display} " +
                        "desktop=${sample?.desktop ?: Desktop.Unknown} waiting=$warn exit=${result.code}")
                    if (sample == null || sample.desktop != Desktop.Empty) return
                    previous = sample
                }
                delay(5_000)
            }
        } finally {
            owner?.let { probe -> snapshots.update { it.endJoviProbe(probe) } }
        }
    }
}
