package io.github.hypercar.bluetooth

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

internal fun firstPairingDiscoverabilityReady(
    manualWaiting: Boolean,
    networkBound: Boolean,
    listenerReady: Boolean,
    preparationKey: () -> String?,
): Boolean = manualWaiting && !networkBound && listenerReady && preparationKey() == null

/** Only a tap on the offer for this invitation wait can supply a foreground Activity. */
internal class BmwInvitationDiscovery(private val reservation: DiscoverabilityReservation = DiscoverabilityReservation()) {
    class Offer internal constructor(val attempt: Long, val urgent: Boolean) {
        internal val selection = CompletableDeferred<SystemDiscoverabilityPrompt>()
        fun choose(prompt: SystemDiscoverabilityPrompt): Boolean = selection.complete(prompt)
    }

    private val pending = MutableStateFlow<Offer?>(null)
    val offer = pending.asStateFlow()

    suspend fun offerWindow(
        attempt: Long,
        current: () -> Boolean,
        waiting: () -> Boolean,
        ready: () -> Boolean,
        urgent: () -> Any? = { null },
        immediate: () -> Boolean = { false },
        opportunity: (() -> Any?)? = null,
        present: suspend (SystemDiscoverabilityPrompt, stillEligible: () -> Boolean) -> Boolean,
    ) {
        while (current() && !waiting()) delay(500)
        if (!current()) return
        withTimeoutOrNull(30_000) {
            while (current() && waiting() && urgent() == null && !immediate()) delay(500)
        }
        // After a selection, only a different explicit opening opportunity can ask again.
        var presented = false
        val handled = mutableListOf<Any>()
        while (current()) {
            val waitingNow = waiting()
            if (!waitingNow && opportunity == null) return
            val urgency = urgent()
            val source = urgency ?: opportunity?.invoke()
            val mayPresent = !presented || source != null && handled.none { it === source }
            if (!waitingNow || !mayPresent || !ready() || reservation.phase != DiscoverabilityReservation.Phase.IDLE) {
                delay(500)
                continue
            }
            val offer = Offer(attempt, urgency != null)
            val invalidated = AtomicBoolean()
            fun stillEligible(): Boolean {
                if (invalidated.get()) return false
                if (!current() || !waiting() || !ready() || urgent() !== urgency ||
                    urgency == null && opportunity?.invoke() !== source)
                    invalidated.set(true)
                return !invalidated.get()
            }
            val selected = awaitOffer(offer, ::stillEligible) ?: continue
            // The Activity may wait for runtime permission or resume before showing the dialog.
            if (present(selected, ::stillEligible) || !invalidated.get()) {
                if (opportunity == null) return
                presented = true
                if (source != null) handled.add(source)
            }
        }
    }

    private suspend fun awaitOffer(offer: Offer, stillEligible: () -> Boolean): SystemDiscoverabilityPrompt? {
        fun canReserve() = stillEligible() && reservation.phase != DiscoverabilityReservation.Phase.STARTED
        pending.value = offer
        try {
            while (canReserve()) {
                val selected = withTimeoutOrNull(500) { offer.selection.await() } ?: continue
                // The watcher briefly reserves on each poll. Keep the click until that
                // reservation clears, provided this invitation and attempt still qualify.
                while (canReserve()) {
                    if (reservation.acquire()) return selected
                    delay(250)
                }
                break
            }
        } finally {
            pending.compareAndSet(offer, null)
            offer.selection.cancel()
        }
        return null
    }
}
