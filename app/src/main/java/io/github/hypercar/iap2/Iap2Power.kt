package io.github.hypercar.iap2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicReference

/** Null fields are unavailable; connection transport cannot imply charging. */
internal data class Iap2Power(val externalCharger: Boolean? = null, val chargingState: Int? = null, val level: Int? = null) {
    fun fields(requested: Set<Int>, previous: Iap2Power? = null): List<ByteArray> = buildList {
        if (4 in requested && externalCharger != previous?.externalCharger)
            externalCharger?.let { add(Iap2Csm.u8(4, if (it) 1 else 0)) }
        if (5 in requested && chargingState != previous?.chargingState)
            chargingState?.takeIf { it in 0..2 }?.let { add(Iap2Csm.u8(5, it)) }
        if (6 in requested && level != previous?.level)
            level?.takeIf { it in 0..100 }?.let { add(Iap2Csm.u16(6, it)) }
    }
}

internal class Iap2PowerObservation(val read: () -> Iap2Power, val close: () -> Unit)

/** Both transports sample the Android sticky battery broadcast. */
internal object Iap2PowerSource {
    @Volatile private var context: Context? = null
    fun init(context: Context) { this.context = context.applicationContext }

    fun observe(): Iap2PowerObservation? {
        val app = context ?: return null
        // Each registration owns its cache. Even a delivered-after-stop broadcast
        // can only update that retired cache, never a later subscription.
        val latest = AtomicReference<Iap2Power?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) latest.set(parse(intent))
            }
        }
        val sticky = try {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: RuntimeException) {
            return null // Retain the sticky-only read on ROMs that refuse a receiver.
        }
        if (sticky != null) latest.compareAndSet(null, parse(sticky))
        return Iap2PowerObservation(read = { latest.get() ?: Iap2Power() },
            close = { runCatching { app.unregisterReceiver(receiver) } })
    }

    fun snapshot(): Iap2Power {
        val intent = runCatching {
            context?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return Iap2Power()
        return parse(intent)
    }

    private fun parse(intent: Intent): Iap2Power {
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL,-1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE,-1)
        val plugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED,-1)
        val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS,-1)
        return Iap2Power(plugged.takeIf { it >= 0 }?.let { it != 0 }, when(status) {
            android.os.BatteryManager.BATTERY_STATUS_CHARGING -> 1
            android.os.BatteryManager.BATTERY_STATUS_FULL -> 2
            android.os.BatteryManager.BATTERY_STATUS_DISCHARGING, android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> 0
            else -> null
        }, if(scale > 0 && level in 0..scale) (level.toLong()*100/scale).toInt() else null)
    }
}
