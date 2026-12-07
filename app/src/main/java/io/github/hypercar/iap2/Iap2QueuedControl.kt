package io.github.hypercar.iap2

/** An optional complete CSM and the condition for assigning its first link sequence. */
internal class Iap2QueuedControl(
    val frame: Iap2Csm.Frame,
    val canStart: () -> Boolean,
    val commitStart: (() -> Boolean)? = null,
    val onWritten: (() -> Unit)? = null,
    val onDiscarded: (() -> Unit)? = null,
    val authorizeFirstWrite: ((cancel: () -> Unit) -> Boolean)? = null,
    val liveSourceAllowsFirstWrite: (() -> Boolean)? = null,
    val onFinalSequenceAssigned: ((Int) -> Unit)? = null,
    val firstWriteDeadline: Long = 0,
    val hudReplay: HudReplayFrame? = null,
    val hudLaneAuthority: HudLaneAuthority? = null,
    val retainHudFieldsOnRetirement: (() -> Unit)? = null,
    val onWrittenAt: ((Long) -> Unit)? = null,
)

internal data class HudReplayFrame(val route: Long, val component: Int, val maneuverIndex: Int)
internal data class HudLaneAuthority(val route: Long, val grant: Long)
