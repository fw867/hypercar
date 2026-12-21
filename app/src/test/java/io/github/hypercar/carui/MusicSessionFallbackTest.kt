package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class MusicSessionFallbackTest {
    @Test fun onlyAuthorizedSelfDrawnSessionWithoutListenerCanQuery() {
        assertTrue(useMusicSessionFallback("car_ui", access = true, attached = false))
        assertFalse(useMusicSessionFallback("car_ui", access = false, attached = false))
        assertFalse(useMusicSessionFallback("car_ui", access = true, attached = true))
        for (source in listOf(null, "carwith", "system_carlife", "browser")) {
            assertFalse(useMusicSessionFallback(source, access = true, attached = false))
        }
    }

    @Test fun listenerRecoveryInvalidatesPendingFallbackEvenForSamePlayer() {
        val deliveries = mutableListOf<() -> Unit>()
        val query = LatestMusicQuery<String>("test", { deliveries.add(it) }, { throw it }, { it.run() })
        val applied = mutableListOf<String>()
        query.submit({ "fallback" }) { applied.add(it) }
        query.invalidate()
        query.submit({ "listener" }) { applied.add(it) }
        deliveries.reversed().forEach { it() }
        assertEquals(listOf("listener"), applied)
    }

    @Test fun listenerHandoffPreservesManualSelectionButNewSessionUsesConfiguredPlayer() {
        val selected = "com.apple.android.music"
        val default = "com.huawei.music"
        assertTrue(MusicApps.isKnownPlayer(selected))
        assertTrue(MusicApps.isKnownPlayer(default))
        assertEquals(selected, musicSessionPreference(true, selected, null, default, default))
        assertEquals(default, musicSessionPreference(false, selected, null, default, selected))
        assertEquals(selected, musicSessionPreference(false, null, selected, default, null))
        assertNull(musicSessionPreference(true, null, null, default, selected))
    }

    @Test fun disconnectDiagnosticOnlyMatchesRecentClickOnItsOwnEngine() {
        val click = MusicDockClick(4, 19, 1000)
        assertEquals(1548L, click.ageMs(4, 19, 2548))
        assertNull(click.ageMs(5, 19, 2548))
        assertNull(click.ageMs(4, 20, 2548))
        assertNull(click.ageMs(4, 19, 999))
        assertNull(click.ageMs(4, 19, 11001))
    }
}
