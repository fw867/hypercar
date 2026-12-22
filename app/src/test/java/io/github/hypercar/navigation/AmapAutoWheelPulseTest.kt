package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2VehicleLocation
import io.github.hypercar.iap2.Iap2WheelSpeed
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AmapAutoWheelPulseTest {
    private val drive = Iap2WheelSpeed(10.0, 1000, 'D', 8000)

    @Test fun pulsesUseSignedKmhAndSampleIntervalsWithoutPeriodicReplay() = runTest {
        val speeds = MutableStateFlow<Iap2WheelSpeed?>(drive)
        val sent = mutableListOf<JSONObject>()
        val txIntervals = mutableListOf<Long>()
        var now = 1000L
        backgroundScope.launch {
            AutoWheelPulseGate(999).forward(speeds, { now }, { now + 5000 }, { true }) { data, interval, txInterval ->
                txIntervals += txInterval
                sent += JSONObject(data)
                assertEquals(interval, sent.last().getLong("interval"))
            }
        }
        runCurrent()
        now += 912
        speeds.value = Iap2WheelSpeed(1.25, now, 'R', 8900)
        runCurrent()
        now += 160
        speeds.value = Iap2WheelSpeed(0.0, now, 'P', 9060)
        runCurrent()
        testScheduler.advanceTimeBy(5000)
        assertEquals(listOf(36.0, -4.5, 0.0), sent.map { it.getDouble("value") })
        assertEquals(listOf(0L, 912L, 160L), txIntervals)
        assertEquals(listOf(0, 900, 160), sent.map { it.getInt("interval") })
        assertEquals(listOf(6000L, 6912L, 7072L), sent.map { it.getLong("tickTime") })
    }

    @Test fun sameArrivalMillisecondStillDeliversNewerStopAndRejectsLateReverse() = runTest {
        val reverse = drive.copy(gear = 'R')
        val speeds = MutableStateFlow<Iap2WheelSpeed?>(reverse)
        val sent = mutableListOf<JSONObject>()
        backgroundScope.launch {
            AutoWheelPulseGate(999).forward(speeds, { 1001 }, { 7000 }, { true }) { data, _, _ ->
                sent += JSONObject(data)
            }
        }
        runCurrent()
        speeds.value = reverse.copy(metersPerSecond = 0.0, sampleTimeMillis = 8160)
        runCurrent()
        speeds.value = reverse.copy(receivedAtMillis = 1001)
        runCurrent()
        assertEquals(listOf(-36.0, 0.0), sent.map { it.getDouble("value") })
        assertEquals(listOf(0, 160), sent.map { it.getInt("interval") })
    }

    @Test fun gpsLossAndMergeOnRecoveryDoNotResetOrBlockWheelStream() = runTest {
        val fix = Iap2VehicleLocation(31.0, 121.0, 1000, speedMetersPerSecond = 19.0)
        val fixes = MutableStateFlow<Iap2VehicleLocation?>(fix)
        val speeds = MutableStateFlow<Iap2WheelSpeed?>(drive)
        val gpsSent = mutableListOf<Double>()
        val intervals = mutableListOf<Long>()
        var now = 1000L
        backgroundScope.launch {
            AutoGpsGate(999).forward(fixes, { now }, { true }) { gpsSent += JSONObject(it).getDouble("speed") }
        }
        backgroundScope.launch {
            AutoWheelPulseGate(999).forward(speeds, { now }, { now }, { true }) { _, interval, _ ->
                intervals += interval
            }
        }
        testScheduler.advanceTimeBy(110)
        fixes.value = null
        runCurrent()
        now = 1900
        speeds.value = drive.copy(receivedAtMillis = now, sampleTimeMillis = 8900)
        runCurrent()
        now = 2800
        fixes.value = fix.copy(receivedAtMillis = now, speedMetersPerSecond = 0.0)
        runCurrent()
        speeds.value = Iap2WheelSpeed(0.0, now, 'P', 9800)
        runCurrent()
        assertEquals(listOf(0L, 900L, 900L), intervals)
        testScheduler.advanceTimeBy(110)
        assertEquals(listOf(19.0, 0.0), gpsSent)
        assertEquals(3, intervals.size)
    }

    @Test fun rejectOldFutureAndAmbiguousSamples() {
        val gate = AutoWheelPulseGate(1000)
        assertTrue(gate.accept(drive, 1000))
        assertFalse(gate.accept(drive.copy(receivedAtMillis = 999), 1000))
        assertFalse(gate.accept(drive, 999))
        assertFalse(gate.accept(drive, 3000))
        for (value in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY, 121.0)) {
            assertFalse(gate.accept(drive.copy(metersPerSecond = value), 1000))
        }
        for (gear in "PN?") assertFalse(gate.accept(drive.copy(gear = gear), 1000))
        assertTrue(gate.accept(drive.copy(gear = 'N', metersPerSecond = 0.0), 1000))
    }

    @Test fun rapidResubscriptionCanSkipNullAndRestartTheVehicleClock() = runTest {
        val first = drive.copy(subscription = Any())
        val speeds = MutableStateFlow<Iap2WheelSpeed?>(first)
        val sent = mutableListOf<Pair<Double, Long>>()
        var time = 1000L
        backgroundScope.launch {
            AutoWheelPulseGate(999).forward(speeds, { time }, { time }, { speeds.value === it }) { data, delta, _ ->
                sent += JSONObject(data).getDouble("value") to delta
            }
        }
        runCurrent()
        time += 10
        speeds.value = null
        val second = Iap2WheelSpeed(1.25, time, 'R', 100, Any())
        speeds.value = second
        runCurrent()
        time += 160
        speeds.value = second.copy(receivedAtMillis = time, gear = 'P', metersPerSecond = 0.0, sampleTimeMillis = 260)
        runCurrent()
        assertEquals(listOf(36.0 to 0L, -4.5 to 0L, 0.0 to 160L), sent)
    }

    @Test fun cachedSignalsAtEnableBoundaryAreNotReplayed() {
        val subscription = Any()
        val speed = drive.copy(subscription = subscription)
        val fix = Iap2VehicleLocation(31.0, 121.0, 1000, subscription = subscription)
        val wheel = AutoWheelPulseGate(1000, speed)
        val gps = AutoGpsGate(1000, fix)
        assertFalse(wheel.accept(speed, 1000))
        assertFalse(gps.accept(fix, 1000))
        assertTrue(wheel.accept(speed.copy(subscription = Any()), 1000))
        assertTrue(gps.accept(fix.copy(subscription = Any()), 1000))
    }

    @Test fun rebindAndRepeatedPacketsDoNotReplayOrLeakIntoAnotherDisplay() = runTest {
        val speeds = MutableStateFlow<Iap2WheelSpeed?>(drive)
        val gate = AutoWheelPulseGate(1000)
        val sent = mutableListOf<Long>()
        var current = true
        var now = 1000L
        fun bind() = backgroundScope.launch {
            gate.forward(speeds, { now }, { now }, { current && speeds.value === it }) { _, interval, _ ->
                sent += interval
            }
        }
        val first = bind()
        runCurrent()
        first.cancel()
        bind()
        runCurrent()
        fun sample(timestamp: Long) {
            now += 100
            speeds.value = drive.copy(receivedAtMillis = now, sampleTimeMillis = timestamp)
            runCurrent()
        }
        sample(8000)
        sample(7999)
        sample(8300)
        current = false
        sample(8400)
        assertEquals(listOf(0L, 0L), sent)
        speeds.value = null
        runCurrent()
        current = true
        sample(8300) // Expiry alone does not make the last sample new.
        assertEquals(listOf(0L, 0L), sent)
        speeds.value = drive.copy(receivedAtMillis = now, sampleTimeMillis = 10, subscription = Any())
        runCurrent()
        assertEquals(listOf(0L, 0L, 0L), sent)
    }
}
