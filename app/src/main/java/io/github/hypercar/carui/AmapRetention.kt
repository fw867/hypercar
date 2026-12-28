package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A display number can be recycled, even by the same shell process. */
internal class ParkedAmap(display: MapPreview.ProjectionDisplay, now: Long, val manual: Boolean) {
    var display = display
        private set
    val deadline = if (manual) now else display.disconnectedAtOr(now) + 60_000L

    // Preparing a new encoder changes the ticket, not the shell display or its expiry.
    fun transfer(previous: MapPreview.ProjectionDisplay, prepared: MapPreview.ProjectionDisplay): Boolean {
        if (manual || display !== previous || prepared.id <= 0 || previous.id != prepared.id ||
            previous.owner !== prepared.owner || prepared.ticket < previous.ticket) return false
        display = prepared
        return true
    }

    fun canReclaim(startedAt: Long, manualThrough: Long) =
        !manual && display.ticket > manualThrough && startedAt <= deadline

    // prepareProjection looks up the display by name. A failed retirement must
    // not turn a manual disconnect or an expired grace period into a reclaim.
    suspend fun beforePrepare(startedAt: Long, manualThrough: Long, retire: suspend () -> Boolean) {
        if (!canReclaim(startedAt, manualThrough) && !retire())
            throw HomeStartFailure(HomeStartFailure.Stage.PREPARE, "AMap display retirement unconfirmed")
    }

    fun due(now: Long, current: MapPreview.ProjectionDisplay, stopped: Boolean, sameService: Boolean) =
        display.id > 0 && current === display && stopped && sameService && now >= deadline
}

internal enum class AmapOccupant(val ucar: Boolean = false) {
    UCAR(true), VISIBLE(true), STARTING(true), EMPTY, OTHER, UNKNOWN
}

internal enum class AmapRecovery { RESUME, REBUILD, WAIT, KEEP }

internal fun amapRecovery(occupant: AmapOccupant, manual: Boolean, current: Boolean,
                          frameArrived: Boolean, ucar: Boolean): AmapRecovery = when {
    !current || frameArrived || !ucar || occupant == AmapOccupant.OTHER -> AmapRecovery.KEEP
    occupant == AmapOccupant.EMPTY && manual -> AmapRecovery.REBUILD
    occupant == AmapOccupant.UNKNOWN -> AmapRecovery.KEEP
    occupant == AmapOccupant.VISIBLE || occupant == AmapOccupant.STARTING -> AmapRecovery.WAIT
    else -> AmapRecovery.RESUME
}

private const val AMAP = "com.autonavi.minimap"

internal fun amapOccupant(id: Int, tasks: List<MediaTaskWindow.Task>?, windows: String? = null): AmapOccupant {
    if (id <= 0 || tasks == null) return AmapOccupant.UNKNOWN
    val local = tasks.filter { it.displayId == id }
    fun isUcar(task: MediaTaskWindow.Task) = task.belongsTo(AMAP) &&
        (task.topClassName == "com.autonavi.map.activity.UcarMapActivity" ||
            task.topClassName == "com.autonavi.map.activity.UcarSplashActivity")
    if (local.any { !it.involves(AMAP) || it.topPackageName != null && !isUcar(it) }) return AmapOccupant.OTHER
    if (local.isNotEmpty()) return when {
        !local.all(::isUcar) -> AmapOccupant.UNKNOWN
        local.any { it.topClassName == "com.autonavi.map.activity.UcarSplashActivity" } -> AmapOccupant.STARTING
        local.any { it.visible } -> AmapOccupant.VISIBLE
        else -> AmapOccupant.UCAR
    }
    // No matching stack alone is not evidence. Require an explicit, empty focus on this
    // display too. Never bring an existing UCar task over from another display.
    if (tasks.any(::isUcar)) return AmapOccupant.OTHER
    if (windows == null) return AmapOccupant.UNKNOWN
    var empty = false
    var occupied = false
    val complete = forDisplayLines(windows.lineSequence(), id) { line ->
        if ("mCurrentFocus=" in line) {
            if (line.trim() == "mCurrentFocus=null") empty = true else occupied = true
        }
        if ("mFocusedApp=" in line && line.trim() != "mFocusedApp=null") occupied = true
    }
    return if (complete && empty && !occupied) AmapOccupant.EMPTY else AmapOccupant.UNKNOWN
}

/** Reconnect, recovery or retirement only. No polling on the map/cluster frame path. */
internal suspend fun inspectAmapDisplay(
    id: Int, checkEmpty: Boolean, current: () -> Boolean,
    exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 1_200, current) },
): AmapOccupant {
    if (id <= 0 || !current()) return AmapOccupant.UNKNOWN
    return withTimeoutOrNull(1_200L) {
        readOccupant(id, checkEmpty, current, exec)
    } ?: AmapOccupant.UNKNOWN
}

private suspend fun readOccupant(id: Int, checkEmpty: Boolean, current: () -> Boolean,
                                 exec: suspend (String) -> ExecResult): AmapOccupant {
    return try {
        val tasks = MediaTaskWindow.snapshot(exec)
        val windows = if (checkEmpty && tasks != null && tasks.none { it.displayId == id } && current())
            exec("dumpsys window displays").takeIf { it.ok }?.out else null
        // The activity can arrive while WindowManager is replying. Never act on the earlier empty snapshot.
        if (!current()) return AmapOccupant.UNKNOWN
        val observed = amapOccupant(id, tasks, windows)
        if (observed != AmapOccupant.EMPTY) return observed
        val confirmed = amapOccupant(id, MediaTaskWindow.snapshot(exec), windows)
        when {
            !current() -> AmapOccupant.UNKNOWN
            confirmed.ucar -> AmapOccupant.STARTING
            else -> confirmed
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AmapOccupant.UNKNOWN
    }
}
