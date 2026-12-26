package io.github.hypercar.carui

import io.github.hypercar.iap2.Iap2VehicleLocation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopMotionTest {
    private val subscription = Any()
    private fun fix(time: Long, speed: Double?) = Iap2VehicleLocation(
        0.0, 0.0, time, speedMetersPerSecond = speed, bearingDegrees = 45.0, subscription = subscription)
    private val car = MutableStateFlow<Iap2VehicleLocation?>(null)
    private val phone = MutableSharedFlow<PhoneMotion>(extraBufferCapacity = 4)
    private val values = mutableListOf<DesktopMotion?>()
    private var starts = 0

    @Test fun dialSweepIsClampedWithoutChangingTheActualSpeed() {
        assertEquals(0f, gtSpeedSweep(-1), 0f)
        assertEquals(0f, gtSpeedSweep(0), 0f)
        assertEquals(135f, gtSpeedSweep(120), 0f)
        assertEquals(270f, gtSpeedSweep(240), 0f)
        val reading = MotionSamples().read(fix(1000, 75.0), 1000)!!
        assertEquals(270, reading.kmh)
        assertEquals(270f, gtSpeedSweep(reading.kmh), 0f)
    }

    // Distinct clock origins make accidental comparisons between sources observable.
    private fun TestScope.nanos() = (currentTime + 60000L) * 1_000_000L
    private fun TestScope.observe() = desktopMotion(car, phone.onSubscription { starts++ },
        { currentTime }, { nanos() }).onEach { values.add(it) }.launchIn(backgroundScope)

    @Test fun validCarIncludingZeroWinsAndExpiryOpensJustOnePassiveListener() = runTest {
        car.value = fix(0, 0.0)
        val job = observe()
        runCurrent()
        assertEquals(DesktopMotion(0, null), values.last())
        assertEquals(0, starts)
        advanceTimeBy(2000)
        car.value = fix(2000, null) // GGA cannot extend the last velocity
        advanceTimeBy(999)
        assertEquals(0, starts)
        advanceTimeBy(1)
        runCurrent()
        assertNull(values.last())
        assertEquals(1, phone.subscriptionCount.value)
        car.value = null
        runCurrent()
        phone.emit(PhoneMotion(nanos(), 10.0, 90.0))
        runCurrent()
        assertEquals(DesktopMotion(36, 90), values.last())
        assertEquals(1, starts)
        car.value = fix(currentTime, 5.0)
        runCurrent()
        assertEquals(0, phone.subscriptionCount.value)
        assertEquals(DesktopMotion(18, 45), values.last())
        advanceTimeBy(2000)
        car.value = fix(currentTime, 5.0)
        advanceTimeBy(1500)
        assertEquals(1, starts)
        assertEquals(DesktopMotion(18, 45), values.last())
        car.value = null
        runCurrent()
        assertEquals(2, starts)
        assertNull(values.last())
        job.cancelAndJoin()
        assertEquals(0, phone.subscriptionCount.value)
    }

    @Test fun onlyFreshOrderedPhoneSamplesCanAdvanceTheDisplay() = runTest {
        observe()
        runCurrent()
        val start = nanos()
        advanceTimeBy(1500)
        phone.emit(PhoneMotion(start - 1, 10.0, 80.0))
        phone.emit(PhoneMotion(nanos() + 1, 10.0, 80.0))
        runCurrent()
        assertNull(values.last())
        phone.emit(PhoneMotion(start + 500_000_000L, 5.0, 359.9))
        runCurrent()
        assertEquals(DesktopMotion(18, 0), values.last())
        advanceTimeBy(1200)
        phone.emit(PhoneMotion(start, 11.0, 110.0))
        runCurrent()
        assertEquals(DesktopMotion(18, 0), values.last())
        advanceTimeBy(800)
        runCurrent()
        assertNull(values.last())
        phone.emit(PhoneMotion(nanos(), 0.0, 270.0))
        runCurrent()
        assertEquals(DesktopMotion(0, null), values.last())
        advanceTimeBy(500)
        phone.emit(PhoneMotion(nanos(), 4.0, null))
        runCurrent()
        assertEquals(DesktopMotion(14, null), values.last())
        advanceTimeBy(500)
        phone.emit(PhoneMotion(nanos(), null, 87.0))
        runCurrent()
        assertNull(values.last())
    }

    @Test fun oldListenerAndLatePhoneFixCannotAffectReconnect() = runTest {
        val first = observe()
        runCurrent()
        val old = PhoneMotion(nanos(), 12.0, 45.0)
        phone.emit(old)
        runCurrent()
        assertEquals(DesktopMotion(43, 45), values.last())
        first.cancelAndJoin()
        advanceTimeBy(100)
        observe()
        runCurrent()
        phone.emit(old)
        runCurrent()
        assertNull(values.last())
        phone.emit(PhoneMotion(nanos(), 6.0, 180.0))
        runCurrent()
        advanceTimeBy(2000)
        car.value = fix(currentTime, 20.0)
        runCurrent()
        advanceTimeBy(1500)
        assertEquals(DesktopMotion(72, 45), values.last())
        assertEquals(0, phone.subscriptionCount.value)
    }

    @Test fun noPhonePermissionOrFixStillAllowsVehicleRecovery() = runTest {
        desktopMotion(car, emptyFlow(), { currentTime }, { nanos() })
            .onEach { values.add(it) }.launchIn(backgroundScope)
        runCurrent()
        assertNull(values.last())
        car.value = fix(currentTime, 10.0)
        runCurrent()
        assertEquals(DesktopMotion(36, 45), values.last())
    }
}
