package io.github.hypercar.ui.components

import kotlin.math.abs

// Keep Android 13 classes out of the signatures used on Android 12.
internal inline fun <T> glassOrNull(build: () -> T): T? = try {
    build()
} catch (_: RuntimeException) {
    null
}

internal fun useGlassShaders(sdk: Int, hardwareAccelerated: Boolean) =
    sdk >= 33 && hardwareAccelerated

internal fun lensStrength(progress: Float): Float =
    if (progress <= 0.02f) 0f else progress.coerceAtMost(1f)

internal enum class TabGesture { Tap, Drag, Cancel }

// Once cancelled, a second finger or a return to the bar must not commit the drag.
internal fun TabGesture.advance(
    dx: Float,
    dy: Float,
    slop: Float,
    inside: Boolean,
    exclusive: Boolean,
): TabGesture = when {
    this == TabGesture.Cancel || !exclusive || !inside -> TabGesture.Cancel
    this == TabGesture.Drag -> TabGesture.Drag
    abs(dy) > slop && abs(dy) >= abs(dx) -> TabGesture.Cancel
    abs(dx) > slop -> TabGesture.Drag
    else -> TabGesture.Tap
}

internal fun logicalTab(slot: Int, count: Int, rtl: Boolean): Int {
    val index = slot.coerceIn(0, count - 1)
    return if (rtl) count - 1 - index else index
}
