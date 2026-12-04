package io.github.hypercar.carui

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionFirstFrameTest {
    @Test fun aDrawWithoutEncodedVideoTimesOutSoTheCallerCanKeepItsOldSource() = runTest {
        assertFalse(awaitProjectionFirstFrame(current = { true }, drawn = { true }, encoded = { false }))
    }

    @Test fun aSlowFirstFrameIsAcceptedAfterBothDrawingAndEncoding() = runTest {
        var drawn = false
        var encoded = false
        launch {
            delay(600)
            drawn = true
            delay(200)
            encoded = true
        }
        assertTrue(awaitProjectionFirstFrame(current = { true }, drawn = { drawn }, encoded = { encoded }))
    }

    @Test fun aFrameFromAWithdrawnPageRequestCannotSwitchTheStream() = runTest {
        var current = true
        var encoded = false
        launch {
            delay(100)
            current = false
            encoded = true
        }
        assertFalse(awaitProjectionFirstFrame(current = { current }, drawn = { true }, encoded = { encoded }))
    }
}
