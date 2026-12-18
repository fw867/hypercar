package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayScreenWakeTest {
    private var interactive = false
    private var requests = 0
    private val wake = CarPlayScreenWake({ interactive }, { requests++ })

    @Test fun disabledConnectionDoesNotWakeEvenIfEnabledLater() {
        wake.onConnected(1, enabled = false)
        wake.onConnected(1, enabled = true)
        assertEquals(0, requests)
    }

    @Test fun screenAlreadyOnDoesNotWakeAfterItSleepsDuringTheSameSession() {
        interactive = true
        wake.onConnected(1, enabled = true)
        interactive = false
        wake.onConnected(1, enabled = true)
        assertEquals(0, requests)
    }

    @Test fun wakesOncePerConnectionAndIgnoresStaleCallbacks() {
        wake.onConnected(1, enabled = true)
        wake.onConnected(1, enabled = true)
        assertEquals(1, requests)
        wake.onConnected(2, enabled = true)
        wake.onConnected(1, enabled = true)
        assertEquals(2, requests)
    }

    @Test fun deniedRequestDoesNotInterruptOrRetryTheConnection() {
        val denied = CarPlayScreenWake({ false }, { requests++; throw SecurityException() })
        denied.onConnected(1, enabled = true)
        denied.onConnected(1, enabled = true)
        assertEquals(1, requests)
    }
}
