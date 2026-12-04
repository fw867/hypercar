package io.github.hypercar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarAudioCaptureRecoveryTest {
    @Test fun stoppingCaptureForDisplayRecoveryPreservesFallbackUntilSessionEnds() {
        val recovery = CarAudioCaptureRecovery()
        assertTrue(recovery.onReaderExit(wanted = true, wasSplit = true))
        repeat(2) {
            recovery.onCaptureStopped(resetRecovery = false)
            assertFalse(recovery.preferSplit(nativeOutput = true))
        }
        recovery.onCaptureStopped(resetRecovery = true)
        assertTrue(recovery.preferSplit(nativeOutput = true))
    }
    @Test fun splitReaderLossRestartsInMixModeAndMixReaderLossDoesNotResplit() {
        val recovery = CarAudioCaptureRecovery()
        assertTrue(recovery.preferSplit(nativeOutput = true))
        assertFalse(recovery.preferSplit(nativeOutput = false))
        assertTrue(recovery.onReaderExit(wanted = true, wasSplit = true))
        assertFalse(recovery.onReaderExit(wanted = true, wasSplit = true))
        assertFalse(recovery.onReaderExit(wanted = true, wasSplit = false))
        assertFalse(recovery.preferSplit(nativeOutput = true))
        recovery.onCaptureStopped(resetRecovery = true)
        assertFalse(recovery.onReaderExit(wanted = false, wasSplit = true))
        assertTrue(recovery.preferSplit(nativeOutput = true))
    }
}
