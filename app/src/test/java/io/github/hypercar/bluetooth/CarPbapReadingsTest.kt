package io.github.hypercar.bluetooth

import org.junit.Assert.*
import org.junit.Test

class CarPbapReadingsTest {
    private val car = "AA:BB:CC:DD:EE:FF"
    private val other = "AA:BB:CC:DD:EE:01"

    @Test fun anEmptyQueryAndAnotherCarsBroadcastCannotConfirmDisconnection() {
        val readings = CarPbapReadings(car)
        readings.update(other, false)
        assertNull(readings.sample(readings.snapshot(), listedConnected = false))
        readings.update(car, false)
        assertEquals(false, readings.sample(readings.snapshot(), listedConnected = false)?.connected)
    }

    @Test fun reconnectInvalidatesBothThePendingQueryAndTheLastReportedSample() {
        val readings = CarPbapReadings(car)
        val pendingQuery = readings.snapshot()
        val first = readings.sample(pendingQuery, listedConnected = true)!!
        assertTrue(first.current())
        readings.update(car, false)
        assertFalse(first.current())
        assertNull(readings.sample(pendingQuery, listedConnected = true))

        readings.update(car, null)
        assertNull(readings.sample(readings.snapshot(), listedConnected = false))
        readings.update(car, true)
        assertNull(readings.sample(readings.snapshot(), listedConnected = false))
        assertTrue(readings.sample(readings.snapshot(), listedConnected = true)!!.connected)
        val replacement = CarPbapReadings(other)
        assertNull(replacement.sample(replacement.snapshot(), listedConnected = false))
    }
}
