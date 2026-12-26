package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MusicSessionFallbackTest {
    @Test fun queuedAutoplayChecksCommandsAndReceiverOwnershipAgainAfterLookingUpTasks() = runTest {
        val request = MusicLaunchRequest(38, 7, null, autoCommand = 19)
        var command = 19L
        fun current() = request.matches(38, 7, null, command, taken = false)
        assertTrue(current())
        assertFalse(request.matches(38, 7, null, command, taken = true))
        assertFalse(request.matches(39, 7, null, command, taken = false))
        assertFalse(request.matches(38, 8, null, command, taken = false))
        assertFalse(canRetryMusicLaunch(ExecResult(-1, "", "not sent"), ::current) {
            command++ // Pause, a short video or an audio Take supersedes the pending launch.
            false
        })
        assertFalse(current())
    }

    @Test fun manualLaunchBelongsToTheOriginalEngineOrBrowserEvenWithTheSameSelection() {
        val manual = MusicLaunchRequest(38, 7, null)
        assertTrue(manual.matches(38, 7, null, 2, taken = false))
        assertFalse(manual.matches(39, 7, null, 2, taken = false))
        assertFalse(manual.matches(0, 7, null, 2, taken = false))
        val browser = Any()
        val fromBrowser = MusicLaunchRequest(0, 7, browser)
        assertTrue(fromBrowser.matches(0, 7, browser, 2, taken = false))
        assertFalse(fromBrowser.matches(0, 7, Any(), 2, taken = false))
        assertFalse(fromBrowser.matches(0, 7, null, 2, taken = false))
    }

    @Test fun musicLaunchRetriesOnlyADefiniteFailureOnTheSameIdlePlayer() = runTest {
        val notSent = ExecResult(-1, "", "timeout before dispatch")
        assertTrue(canRetryMusicLaunch(notSent, { true }) { false })
        assertFalse(canRetryMusicLaunch(notSent, { true }) { true })
        for (result in listOf(null, notSent.copy(code = 0), notSent.copy(unconfirmed = true),
                notSent.copy(code = 124, unconfirmed = true))) {
            assertFalse(canRetryMusicLaunch(result, { true }) { error("must not retry") })
        }
        var owner = 7
        assertFalse(canRetryMusicLaunch(notSent, { owner == 7 }) { owner++; false })
        assertFalse(canRetryMusicLaunch(notSent, { owner == 7 }) { error("retired session") })
    }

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
