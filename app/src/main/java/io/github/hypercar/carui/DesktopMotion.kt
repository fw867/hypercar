package io.github.hypercar.carui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.iap2.Iap2VehicleLocation
import io.github.hypercar.iap2.WifiIap2Bridge
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlin.math.roundToInt

/** GPS course over ground, not handset orientation. No coordinates reach the theme. */
internal data class DesktopMotion(val kmh: Int, val degrees: Int?)

private const val MOTION_TTL = 3000L

private fun motion(speed: Double?, course: Double?): DesktopMotion? {
    if (speed == null || speed !in 0.0..200.0) return null
    val bearing = course?.takeIf { speed >= 1.0 && it >= 0 && it < 360 }
    return DesktopMotion((speed * 3.6).roundToInt(), bearing?.roundToInt()?.rem(360))
}

internal class MotionSamples {
    private var previous: Iap2VehicleLocation? = null
    val deadline get() = previous?.let { it.receivedAtMillis + MOTION_TTL }

    fun read(fix: Iap2VehicleLocation?, now: Long): DesktopMotion? {
        // GGA can arrive just before RMC for the new second. Never extend the previous RMC's lifetime.
        val sample = if (fix != null && fix.subscription != null && previous?.subscription === fix.subscription &&
            fix.speedMetersPerSecond == null && fix.utc == null && fix.fixQuality > 0) previous else fix
        previous = null
        if (sample == null || sample.fixQuality <= 0 || now - sample.receivedAtMillis !in 0L until MOTION_TTL) return null
        val reading = motion(sample.speedMetersPerSecond, sample.bearingDegrees) ?: return null
        previous = sample
        return reading
    }
}

internal data class PhoneMotion(val atNanos: Long, val speed: Double?, val course: Double?)

// A new listener and cutoff for each fallback. Never request a fix or read a cached location.
private fun passiveGps(context: Context, owner: Long) = callbackFlow<PhoneMotion> {
    val manager = context.getSystemService(LocationManager::class.java)
    if (manager == null || context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
        PackageManager.PERMISSION_GRANTED) {
        close()
        return@callbackFlow
    }
    val listener = LocationListener { fix ->
        if (fix.provider == LocationManager.GPS_PROVIDER && !fix.isMock && HyperCarRepo.projectionOwner.value == owner) {
            trySend(PhoneMotion(fix.elapsedRealtimeNanos,
                if (fix.hasSpeed()) fix.speed.toDouble() else null,
                if (fix.hasBearing()) fix.bearing.toDouble() else null))
        }
    }
    val request = LocationRequest.Builder(LocationRequest.PASSIVE_INTERVAL)
        .setMinUpdateIntervalMillis(500L).build()
    try {
        manager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, request, context.mainExecutor, listener)
    } catch (_: RuntimeException) {
        close()
        return@callbackFlow
    }
    awaitClose { runCatching { manager.removeUpdates(listener) } }
}.conflate()

// Android GPS timestamps include deep sleep. The car worker uses System.nanoTime instead.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun desktopMotion(
    car: Flow<Iap2VehicleLocation?>, phone: Flow<PhoneMotion>,
    carMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    phoneNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() },
): Flow<DesktopMotion?> = flow {
    val samples = MotionSamples()
    val vehicle = car.transformLatest { fix ->
        val reading = samples.read(fix, carMillis())
        emit(reading)
        samples.deadline?.let {
            delay(it - carMillis())
            emit(null)
        }
    }.distinctUntilChanged()
    emitAll(vehicle.transformLatest { reading ->
        emit(reading)
        if (reading != null) return@transformLatest
        val start = phoneNanos()
        var last = Long.MIN_VALUE
        emitAll(phone.filter { fix ->
            val now = phoneNanos()
            fix.atNanos >= start && fix.atNanos > last && now - fix.atNanos in 0L until MOTION_TTL * 1_000_000L
        }.transformLatest { fix ->
            last = fix.atNanos
            val value = motion(fix.speed, fix.course)
            emit(value)
            if (value != null) {
                delay(MOTION_TTL - (phoneNanos() - fix.atNanos) / 1_000_000L)
                emit(null)
            }
        }.buffer(0))
    }.buffer(0))
}.distinctUntilChanged()

@Composable
internal fun MotionWidgets(host: DesktopHost) {
    val owner by HyperCarRepo.projectionOwner.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    key(owner) {
        val current = owner
        val readings = remember(context, current) {
            if (current == null) flowOf(null) else desktopMotion(
                WifiIap2Bridge.vehicleLocation.map { fix ->
                    fix?.takeIf { WifiIap2Bridge.ownsLocation(current, it) }
                },
                passiveGps(context, current),
            ).flowOn(Dispatchers.Default).buffer(0)
        }
        val reading by readings.collectAsStateWithLifecycle(initialValue = null)
        val night = CarDark
        host.slots[DesktopSlot.SPEED]?.let { rect ->
            val look = host.look(DesktopSlot.SPEED)
            val panel = Modifier.inSlot(rect).widgetSurface(look).shieldMap()
            if (look.gtDial) {
                val dial = remember(night) { GtDial(night) }
                Canvas(panel) { dial.draw(this, size.width, size.height, DesktopSlot.SPEED, reading?.kmh, look.font) }
            } else BoxWithConstraints(panel, contentAlignment = Alignment.Center) {
                val font = minOf(maxWidth.value * .42f, maxHeight.value * .5f, 46f * look.font / 100)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(reading?.kmh?.toString() ?: "—", color = CarInk, fontSize = font.sp,
                        lineHeight = (font * 1.12f).sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("km/h", color = CarMuted, fontSize = (font * .36f).sp, lineHeight = (font * .46f).sp, maxLines = 1)
                }
            }
        }
        host.slots[DesktopSlot.COMPASS]?.let { rect ->
            val look = host.look(DesktopSlot.COMPASS)
            val accent = CarAccent
            val ink = CarInk
            val panel = Modifier.inSlot(rect).widgetSurface(look).shieldMap()
            if (look.gtDial) {
                val dial = remember(night) { GtDial(night) }
                Canvas(panel) { dial.draw(this, size.width, size.height, DesktopSlot.COMPASS, reading?.degrees, look.font) }
            } else BoxWithConstraints(panel, contentAlignment = Alignment.Center) {
                val diameter = minOf(maxWidth.value, maxHeight.value) * .86f
                val course = reading?.degrees
                Canvas(Modifier.size(diameter.dp)) { drawCompassDial(center, size.minDimension, ink, accent, course) }
                Text(course?.let { "$it°" } ?: "—", color = ink, fontWeight = FontWeight.SemiBold,
                    fontSize = (diameter * .19f * (look.font / 100f).coerceAtMost(1.2f)).sp, maxLines = 1)
            }
        }
    }
}

internal fun DrawScope.drawCompassDial(at: Offset, diameter: Float, ink: Color, accent: Color, course: Int?) {
    val r = diameter / 2f
    drawCircle(ink.copy(alpha = .25f), r * .96f, at, style = Stroke(r * .035f))
    for (i in 0..7) rotate(i * 45f, at) {
        drawLine(if (i == 0) accent else ink.copy(alpha = .65f),
            at - Offset(0f, r * .9f), at - Offset(0f, r * (if (i % 2 == 0) .7f else .8f)), r * .055f)
    }
    if (course != null) rotate(course.toFloat(), at) {
        drawCircle(accent, r * .135f, at - Offset(0f, r * .84f))
    }
}
