package io.github.hypercar.bluetooth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Only a tap on the offer for this invitation wait can supply a foreground Activity. */
internal class BmwInvitationDiscovery {
    class Offer internal constructor(val attempt: Long, val urgent: Boolean) {
        internal val selection = CompletableDeferred<SystemDiscoverabilityPrompt>()
        fun choose(prompt: SystemDiscoverabilityPrompt): Boolean = selection.complete(prompt)
    }

    private val pending = MutableStateFlow<Offer?>(null)
    val offer = pending.asStateFlow()

    suspend fun awaitSelection(
        attempt: Long,
        current: () -> Boolean,
        waiting: () -> Boolean,
        ready: () -> Boolean,
        urgent: () -> Boolean = { false },
    ): SystemDiscoverabilityPrompt? {
        while (current() && !waiting()) delay(500)
        if (!current()) return null
        withTimeoutOrNull(30_000) {
            while (current() && waiting() && !urgent()) delay(500)
        }
        while (current() && waiting()) {
            if (!ready()) {
                delay(500)
                continue
            }
            val offer = Offer(attempt, urgent())
            pending.value = offer
            try {
                while (current() && waiting() && ready() && offer.urgent == urgent()) {
                    val selected = withTimeoutOrNull(500) { offer.selection.await() } ?: continue
                    return selected.takeIf { current() && waiting() && ready() && offer.urgent == urgent() }
                }
            } finally {
                pending.compareAndSet(offer, null)
                offer.selection.cancel()
            }
        }
        return null
    }
}
