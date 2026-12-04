package io.github.hypercar.carui

import io.github.hypercar.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CarUiTextTest {
    @Test fun shellFailureKeepsItsDiagnosticAndDisplaysTheLocalizedHint() {
        val hint = CarUiText(R.string.car_map_shizuku_failed)
        val failure = CarUiTextError(hint, null, "Shizuku 未运行")

        assertEquals("Shizuku 未运行", failure.message)
        assertSame(hint, failure.asCarUiText(R.string.car_map_retry_needed))
    }

    @Test fun unexpectedPlatformFailureDisplaysTheCallerProvidedFallback() {
        val failure = IllegalStateException("Recognition service disconnected")

        assertEquals(R.string.car_speech_start_failed, failure.asCarUiText(R.string.car_speech_start_failed).id)
    }
}
