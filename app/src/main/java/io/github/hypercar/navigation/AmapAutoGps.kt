package io.github.hypercar.navigation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import com.autonavi.amapauto.adapter.IAmapAutoService
import com.autonavi.amapauto.adapter.ISetter
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.iap2.Iap2VehicleLocation
import io.github.hypercar.iap2.WifiIap2Bridge
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun Iap2VehicleLocation.autoGpsJson(wallMillis: Long): String? {
    val speed = speedMetersPerSecond ?: 0.0
    val course = bearingDegrees ?: 0.0
    val altitude = altitudeMeters ?: 0.0
    if (fixQuality !in 1..6 || latitudeDegrees !in -90.0..90.0 || longitudeDegrees !in -180.0..180.0 ||
        (latitudeDegrees == 0.0 && longitudeDegrees == 0.0) || speed !in 0.0..120.0 ||
        !altitude.isFinite() || !course.isFinite() || course < 0 || course >= 360) return null
    // AMap expects horizontal accuracy in metres. HDOP is dimensionless.
    val accuracy = hdop?.takeIf { it in 0.1..100.0 }?.let { (it * 5).coerceAtLeast(3.0) } ?: 10.0
    return JSONObject().put("provider", "gps").put("time", wallMillis)
        .put("lat", latitudeDegrees).put("lon", longitudeDegrees).put("alt", altitude)
        .put("speed", speed).put("bearing", course).put("accuracy", accuracy).toString()
}

internal class AutoGpsGate(private val enabledAt: Long, cached: Iap2VehicleLocation? = null) {
    private var lastSent = cached?.receivedAtMillis ?: Long.MIN_VALUE
    private var lastUtc = cached?.utc
    private var subscription = cached?.subscription

    fun accept(fix: Iap2VehicleLocation, now: Long) = fix.receivedAtMillis >= enabledAt &&
        now - fix.receivedAtMillis in 0L until 2_000L &&
        (subscription !== fix.subscription ||
            (fix.receivedAtMillis > lastSent && (fix.utc == null || fix.utc != lastUtc)))

    suspend fun forward(
        fixes: StateFlow<Iap2VehicleLocation?>,
        now: () -> Long,
        owns: (Iap2VehicleLocation) -> Boolean,
        send: (String) -> Unit,
    ) {
        fixes.filterNotNull().collect { sample ->
            if (!accept(sample, now())) return@collect
            // Give a matching RMC sentence time to add motion data to a GGA fix.
            if (sample.utc == null) delay(100)
            val fix = fixes.value ?: return@collect
            val payload = fix.autoGpsJson(System.currentTimeMillis()) ?: return@collect
            if (!currentCoroutineContext().isActive || !accept(fix, now()) || !owns(fix)) return@collect
            send(payload)
            lastSent = fix.receivedAtMillis
            lastUtc = fix.utc
            subscription = fix.subscription
        }
    }
}

/** Owned by a confirmed Auto virtual display. Never changes Auto's configuration or Android location. */
internal class AmapAutoGps(
    private val app: Context,
    private val owner: Long,
    private val current: () -> Boolean,
) {
    private fun now() = System.nanoTime() / 1_000_000
    private fun enabled() = CarUiSettings.autoVehicleGps && current()
    private val fixes = WifiIap2Bridge.vehicleLocation
    private val speeds = WifiIap2Bridge.wheelSpeed

    suspend fun watch() {
        snapshotFlow { CarUiSettings.autoVehicleGps }.collectLatest { selected ->
            if (!selected) return@collectLatest
            // Exclude pre-existing StateFlow values even across a same-millisecond display change.
            val oldFix = fixes.value
            val oldSpeed = speeds.value
            val enabledAt = now()
            val gate = AutoGpsGate(enabledAt, oldFix)
            val pulses = AutoWheelPulseGate(enabledAt, oldSpeed)
            while (currentCoroutineContext().isActive && enabled()) {
                // The car can supply PASCD independently, including during GNSS loss.
                combine(fixes, speeds) { fix, speed ->
                    (fix != null && gate.accept(fix, now()) && WifiIap2Bridge.ownsLocation(owner, fix)) ||
                        (speed != null && pulses.accept(speed, now()) && WifiIap2Bridge.ownsWheelSpeed(owner, speed))
                }.first { it }
                if (!enabled()) return@collectLatest
                try {
                    bindings().collectLatest { binder ->
                        if (binder != null && enabled()) forward(binder, gate, pulses)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (enabled()) HyperCarRepo.log("AMAP-AUTO: GPS AIDL unavailable ${e.javaClass.simpleName}")
                }
                delay(10_000)
            }
        }
    }

    private fun bindings() = callbackFlow<IBinder?> {
        val pkg = MapProvider.AMAP_AUTO.packageName
        val intent = Intent("$pkg.aidl").setClassName(pkg, "$pkg.adapter.internal.AmapAutoService")
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { trySend(service) }
            override fun onServiceDisconnected(name: ComponentName) { trySend(null) }
            override fun onBindingDied(name: ComponentName) {
                // Cancel the current fix collector before completing the binding flow.
                trySend(null)
                close()
            }
            override fun onNullBinding(name: ComponentName) { close() }
        }
        if (!enabled()) { close(); return@callbackFlow }
        try {
            check(app.bindService(intent, connection, Context.BIND_AUTO_CREATE))
            awaitClose()
        } finally {
            runCatching { app.unbindService(connection) }
        }
    }

    private companion object {
        // A cancelled synchronous Binder write may still be in flight when the next display binds.
        @OptIn(ExperimentalCoroutinesApi::class)
        val writes = Dispatchers.IO.limitedParallelism(1)
    }

    private suspend fun forward(
        binder: IBinder, gate: AutoGpsGate, pulses: AutoWheelPulseGate,
    ) = withContext(writes) {
        if (!enabled()) return@withContext
        check(binder.interfaceDescriptor == "com.autonavi.amapauto.adapter.IAmapAutoService")
        val setter: ISetter = checkNotNull(IAmapAutoService.Stub.asInterface(binder).setter)
        check(setter.asBinder().interfaceDescriptor == "com.autonavi.amapauto.adapter.ISetter")
        launch {
            var count = 0
            try {
                pulses.forward(speeds, ::now, SystemClock::elapsedRealtime,
                    { enabled() && WifiIap2Bridge.ownsWheelSpeed(owner, it) }) { payload, interval, txDelta ->
                    setter.setString(0x40000010, payload)
                    if (++count == 1 || count % 60 == 0) {
                        HyperCarRepo.log("AMAP-AUTO: wheel pulse AIDL TX count=$count " +
                            "sampleDeltaMs=$interval txDeltaMs=$txDelta owner=$owner")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A vendor build rejecting pulse input must not interrupt GPS on the same binder.
                if (enabled()) HyperCarRepo.log("AMAP-AUTO: wheel pulse unavailable ${e.javaClass.simpleName}")
            }
        }
        var sent = 0
        gate.forward(fixes, ::now, { enabled() && WifiIap2Bridge.ownsLocation(owner, it) }) { payload ->
            setter.setString(0x4000000D, payload)
            if (++sent == 1 || sent % 60 == 0) HyperCarRepo.log("AMAP-AUTO: GPS AIDL TX count=$sent owner=$owner")
        }
    }
}
