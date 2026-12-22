package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2VehicleLocation
import java.time.LocalDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AmapAutoGpsTest {
    private val fix = Iap2VehicleLocation(31.0, 121.0, 1_000, 32.0, 8.54, 90.0, hdop = 0.8)

    @Test fun gpsUsesRawDegreesMetersAndMetersPerSecond() {
        val data = JSONObject(fix.autoGpsJson(1_234_567L)!!)
        assertEquals("gps", data.getString("provider"))
        assertEquals(31.0, data.getDouble("lat"), 0.0)
        assertEquals(121.0, data.getDouble("lon"), 0.0)
        assertEquals(8.54, data.getDouble("speed"), 0.0)
        assertEquals(90.0, data.getDouble("bearing"), 0.0)
        assertEquals(32.0, data.getDouble("alt"), 0.0)
        assertEquals(1_234_567L, data.getLong("time"))
        assertTrue(data.getDouble("accuracy") > 0)
    }

    @Test fun rejectInvalidFixesAndAvoidNonFiniteJson() {
        for (invalid in listOf(fix.copy(latitudeDegrees = Double.NaN), fix.copy(longitudeDegrees = 181.0),
            fix.copy(latitudeDegrees = 0.0, longitudeDegrees = 0.0), fix.copy(speedMetersPerSecond = -1.0),
            fix.copy(fixQuality = 0), fix.copy(bearingDegrees = 360.0), fix.copy(altitudeMeters = Double.NaN))) {
            assertNull(invalid.autoGpsJson(123))
        }
        val sparse = JSONObject(Iap2VehicleLocation(31.0, 121.0, 1000).autoGpsJson(123)!!)
        assertEquals(0.0, sparse.getDouble("speed"), 0.0)
        assertTrue(sparse.getDouble("accuracy") > 0)
    }

    @Test fun lateRmcAndGgaSendOnlyOneCombinedFix() = runTest {
        val fixes = MutableStateFlow<Iap2VehicleLocation?>(fix.copy(speedMetersPerSecond = null))
        val sent = mutableListOf<String>()
        val gate = AutoGpsGate(900)
        backgroundScope.launch { gate.forward(fixes, { 1200 }, { true }) { sent.add(it) } }
        advanceTimeBy(40)
        val combined = fix.copy(receivedAtMillis = 1040, utc = LocalDateTime.of(2026, 12, 22, 0, 0))
        fixes.value = combined
        advanceTimeBy(100)
        fixes.value = combined.copy(receivedAtMillis = 1150)
        advanceTimeBy(100)
        assertEquals(8.54, JSONObject(sent.single()).getDouble("speed"), 0.0)
    }

    @Test fun fixLostOrOwnerReplacedDuringMergeDoesNotReachAuto() = runTest {
        val fixes = MutableStateFlow<Iap2VehicleLocation?>(fix)
        var current = true
        var sends = 0
        backgroundScope.launch {
            AutoGpsGate(900).forward(fixes, { 1600 }, { current && fixes.value === it }) { sends++ }
        }
        advanceTimeBy(50)
        fixes.value = null
        advanceTimeBy(100)
        fixes.value = fix.copy(receivedAtMillis = 1200)
        advanceTimeBy(50)
        current = false
        advanceTimeBy(100)
        assertEquals(0, sends)
        current = true
        fixes.value = fix.copy(receivedAtMillis = 1400)
        advanceTimeBy(101)
        assertEquals(1, sends)
    }

    @Test fun noReplayAcrossEnableReconnectOrLateBinding() {
        val gate = AutoGpsGate(999)
        assertFalse(gate.accept(fix, 999))
        assertFalse(gate.accept(fix, 3000))
        assertFalse(gate.accept(fix.copy(receivedAtMillis = 998), 1000))
        assertTrue(gate.accept(fix, 2999))
        assertFalse(AutoGpsGate(1001).accept(fix, 1010))
        assertTrue(gate.accept(fix.copy(receivedAtMillis = 2999), 3000))
    }
}
