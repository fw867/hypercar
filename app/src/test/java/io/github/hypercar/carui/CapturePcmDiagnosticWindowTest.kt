package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CapturePcmDiagnosticWindowTest {
    @Test
    fun reusedCaptureExcludesOldAttemptAndBlocksCrossingTheOwnerChange() {
        val old = CapturePcmDiagnosticWindow.Scope(7, 12, "car_ui", 1_000)
        val current = CapturePcmDiagnosticWindow.Scope(8, 13, "car_ui", 2_000)
        val window = CapturePcmDiagnosticWindow(0)

        window.observe(old, old, 1_100, 100, 2, 2, 3, 18.0)
        assertNull(window.observe(old, current, 1_900, 4500, 2, 2, 5, 50.0))
        assertNull(window.observe(current, current, 1_999, 4501, 2, 2, 5, 50.0))
        val report = window.observe(current, current, 2_200, 9500, 2, 0, 0, 0.0)!!

        assertEquals(current, report.scope)
        assertEquals(4500L, report.startBootMs)
        assertEquals(2L, report.samples)
        assertEquals(0L, report.nonzero)
        assertEquals(0, report.peak)
    }
}
