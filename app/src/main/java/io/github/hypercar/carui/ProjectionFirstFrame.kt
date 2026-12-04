package io.github.hypercar.carui

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Keep the current video source until its replacement can supply an encoded frame. */
internal suspend fun awaitProjectionFirstFrame(
    current: () -> Boolean,
    drawn: () -> Boolean,
    encoded: () -> Boolean,
): Boolean = withTimeoutOrNull(2_000) {
    while (current()) {
        if (drawn() && encoded() && current()) return@withTimeoutOrNull true
        delay(25)
    }
    false
} == true
