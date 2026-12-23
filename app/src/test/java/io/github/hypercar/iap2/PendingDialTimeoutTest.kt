package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingDialTimeoutTest {
    @Test
    fun expiryClosesThePendingSocketExactlyOnce() {
        val timeout = PendingDialTimeout()
        var closes = 0
        assertTrue(timeout.attach { closes++ })
        assertTrue(timeout.expire())
        assertFalse(timeout.expire())
        assertEquals(1, closes)
        assertFalse(timeout.complete())
    }

    @Test
    fun completedConnectionIgnoresLateTimeout() {
        val timeout = PendingDialTimeout()
        var closes = 0
        assertTrue(timeout.attach { closes++ })
        assertTrue(timeout.complete())
        assertFalse(timeout.expire())
        assertEquals(0, closes)
    }

    @Test
    fun expiredAttemptCannotBeReused() {
        val timeout = PendingDialTimeout()
        var closes = 0
        assertTrue(timeout.expire())
        assertFalse(timeout.attach { closes++ })
        assertEquals(1, closes)
    }
}
