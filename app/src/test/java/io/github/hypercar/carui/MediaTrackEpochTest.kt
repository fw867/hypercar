package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class MediaTrackEpochTest {
    @Test fun returningToTheSameTrackCannotRestoreAnOldAction() {
        val epoch = MediaTrackEpoch()
        val first = epoch.update(listOf("player", "one", 1L))
        assertEquals(first, epoch.update(listOf("player", "one", 1L)))
        val second = epoch.update(listOf("player", "two", 2L))
        val returned = epoch.update(listOf("player", "one", 1L))
        assertNotEquals(first, second)
        assertNotEquals(first, returned)
    }
}
