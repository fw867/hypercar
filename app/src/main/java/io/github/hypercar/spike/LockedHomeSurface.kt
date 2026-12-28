package io.github.hypercar.spike

/** Check the display flags Android actually granted, not the VirtualDisplay creation flags. */
private const val DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 8

internal fun lockedProjectionTarget(id: Int, name: String, map: Boolean): Boolean =
    id > 0 && if (map) name.startsWith("hypercar-map-") else name == "hypercar-d1"

internal fun projectionPowerTarget(id: Int, name: String, media: Boolean): Boolean =
    if (media) id > 0 && name == SpikeShell.MEDIA_CARD_DISPLAY_NAME
    else lockedProjectionTarget(id, name, true) || lockedProjectionTarget(id, name, false)

internal fun lockedProjectionCaller(hostUid: Int, callerUid: Int, serviceUid: Int): Boolean =
    callerUid == hostUid && (serviceUid == 2000 || serviceUid == 0)

/** Only a parked map may be finished. A live retry may discard an empty display only. */
internal fun admitAmapDisplayRemoval(id: Int, name: String, retiring: Boolean, attached: Boolean,
                                     finishUcar: Boolean, current: Boolean): Boolean =
    current && id > 0 && name == "hypercar-map-amap" && (if (retiring) !attached else !finishUcar)

/** All output comparisons use the shell's own Surface references. Binder unmarshals a
 * new object even when the caller sends the same producer again. */
internal class LockedProjectionOutput<T : Any>(
    private val lock: Any,
    private val previous: T,
    private val attached: (T) -> Boolean,
    private val previousValid: () -> Boolean,
    private val ownerCurrent: () -> Boolean,
    private val current: () -> Boolean,
    private val attach: (T?) -> Unit,
) {
    private fun owns(expected: T) = attached(expected) && previousValid() && ownerCurrent()

    private fun replace(expected: T, next: T): Boolean = synchronized(lock) {
        // An admission callback can re-enter Binder and change the display or its output.
        if (!owns(expected) || !current() || !owns(expected)) return@synchronized false
        attach(next)
        true
    }

    fun refresh(surface: T): Boolean = replace(previous, surface)

    fun reconnectAmap(id: Int, name: String, replacement: T, temporary: T,
                      awaitFrame: () -> Boolean): Boolean =
        id > 0 && name == "hypercar-map-amap" && reconnect(replacement, temporary, awaitFrame)

    // Keep the display on during the handoff. Wait for one intermediate frame outside
    // the display lock so the compositor cannot coalesce two consecutive setSurface calls.
    fun reconnectHome(id: Int, name: String, displayFlags: Int, replacement: T, temporary: T,
                      awaitFrame: () -> Boolean): Boolean {
        if (!lockedProjectionTarget(id, name, map = false) || displayFlags and DISPLAY_FLAG_OWN_DISPLAY_GROUP == 0)
            return false
        return reconnect(replacement, temporary, awaitFrame)
    }

    private fun reconnect(replacement: T, temporary: T, awaitFrame: () -> Boolean): Boolean {
        var rebound = false
        return try {
            rebound = replace(previous, temporary) && awaitFrame() && replace(temporary, replacement)
            rebound
        } finally {
            // The reader closes on return, even if the lease or the old producer died.
            // Only the exact display and temporary surface pair belongs to this cleanup.
            if (!rebound) synchronized(lock) {
                try {
                    if (attached(temporary) && previousValid()) attach(previous)
                } finally {
                    // The old producer may have disappeared before or during restoration.
                    if (attached(temporary)) attach(null)
                }
            }
        }
    }
}
