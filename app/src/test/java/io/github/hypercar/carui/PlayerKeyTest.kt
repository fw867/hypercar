package io.github.hypercar.carui

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class PlayerKeyTest {
    @Test fun applePressAlwaysGetsAReleaseAndDoesNotRetryAnAcceptedPress() {
        val events = mutableListOf<Int>()
        assertTrue(sendPlayerKey(APPLE_MUSIC_PACKAGE) {
            events.add(it)
            if (it == KeyEvent.ACTION_UP) error("session closed")
            true
        })
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), events)
    }

    @Test fun rejectedKeysAllowTransportAndQqSkipsKeysEntirely() {
        assertFalse(sendPlayerKey(APPLE_MUSIC_PACKAGE) { false })
        val events = mutableListOf<Int>()
        assertFalse(sendPlayerKey("com.tencent.qqmusic") { events.add(it) })
        assertTrue(events.isEmpty())
    }
}
