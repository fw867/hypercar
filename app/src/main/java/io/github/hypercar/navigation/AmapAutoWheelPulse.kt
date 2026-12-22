package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2WheelSpeed
import io.github.hypercar.iap2.WHEEL_SPEED_LIFETIME_MILLIS
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import org.json.JSONObject

/** One gate per enabled Auto session. Never substitute RMC speed or repeat a cached speed on a timer. */
internal class AutoWheelPulseGate(private val enabledAt: Long, cached: Iap2WheelSpeed? = null) {
    private var lastSent = cached

    fun accept(speed: Iap2WheelSpeed, now: Long): Boolean {
        if (speed.receivedAtMillis < enabledAt || now - speed.receivedAtMillis !in 0L until 2_000L ||
            speed.metersPerSecond !in 0.0..120.0 || speed.sampleTimeMillis < 0) return false
        // PASCD provides magnitude only. A moving vehicle in neutral has no reliable direction.
        if (speed.gear !in "DR" && !(speed.gear in "PN" && speed.metersPerSecond == 0.0)) return false
        val previous = lastSent ?: return true
        // Two PASCD sentences can share an ingress millisecond, including the final stop.
        return speed.receivedAtMillis >= previous.receivedAtMillis &&
            (speed.subscription !== previous.subscription || speed.sampleTimeMillis > previous.sampleTimeMillis)
    }

    suspend fun forward(
        speeds: StateFlow<Iap2WheelSpeed?>,
        now: () -> Long,
        tick: () -> Long,
        owns: (Iap2WheelSpeed) -> Boolean,
        send: (payload: String, intervalMs: Long, txDeltaMs: Long) -> Unit,
    ) {
        // Auto 9.5 measures the interval again on receipt. Bursting all points of a PASCD
        // batch would imply a series of near-zero intervals at the fusion engine.
        var previousTick: Long? = null
        speeds.collect { speed ->
            if (speed == null) {
                // Expiry breaks timing continuity but must not make an old packet fresh again.
                previousTick = null
                return@collect
            }
            if (!accept(speed, now())) return@collect
            val time = tick()
            val previous = lastSent
            val lastTick = previousTick
            // Source sampling time and Android delivery time can diverge during Wi-Fi jitter.
            val continuous = previous != null && previous.subscription === speed.subscription &&
                lastTick != null && time - lastTick in 0L until WHEEL_SPEED_LIFETIME_MILLIS &&
                speed.sampleTimeMillis - previous.sampleTimeMillis in 1L until WHEEL_SPEED_LIFETIME_MILLIS
            val interval = if (continuous) speed.sampleTimeMillis - previous.sampleTimeMillis else 0L
            val txDelta = if (continuous) time - lastTick else 0L
            val value = when {
                speed.metersPerSecond == 0.0 -> 0.0
                speed.gear == 'R' -> -speed.metersPerSecond * 3.6
                else -> speed.metersPerSecond * 3.6
            }
            val payload = JSONObject().put("value", value).put("interval", interval)
                .put("tickTime", time).toString()
            if (!currentCoroutineContext().isActive || !owns(speed)) return@collect
            send(payload, interval, txDelta)
            lastSent = speed
            previousTick = time
        }
    }
}
