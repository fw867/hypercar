package io.github.hypercar.carui

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProjectionSelectionTest {
    @Test fun browsingDoesNotReplaceAPausedSessionWithAnotherTokenFromTheSameApp() {
        val sessions = listOf("a-old", "a-live", "b-preview")
        fun choose(vararg playing: String) = projectedMusicTarget(sessions, "b", "a",
            { it.substringBefore('-') }, { it in playing }, { it == "a-live" })
        assertSame(sessions[1], choose())
        assertSame(sessions[1], choose("a-old", "a-live"))
        assertSame(sessions[2], choose("a-live", "b-preview"))
    }

    @Test fun browsingKeepsPlayingControllerUntilProjectedPlayerStarts() {
        val a = "com.luna.music"
        val b = "com.tencent.qqmusic"
        fun choose(current: String?, vararg playing: String) =
            projectedMusicTarget(listOf(b, a), b, current, { it }, { it in playing })
        assertSame(a, choose(a, a))
        assertSame(a, choose(null, a))
        assertSame(a, choose(a))
        assertSame(b, choose(a, b))
        assertSame(b, choose(a, a, b))
        assertNull(choose(null))
    }

    private val app = MusicApps.Entry("com.ss.android.ugc.aweme", "Douyin", null)

    @Test fun switchingProjectedPlayersDoesNotPauseAnExistingSession() {
        val playing = android.media.session.PlaybackState.STATE_PLAYING
        assertFalse(pausePreviousPlayer(launchOnPhone = false, automatic = false, state = playing))
        assertTrue(pausePreviousPlayer(launchOnPhone = true, automatic = false, state = playing))
        assertTrue(pausePreviousPlayer(launchOnPhone = false, automatic = true, state = playing))
    }

    @Test fun repeatedPlayerPaneChangesReuseTheLaunchAndProjectionOwner() {
        val player = MusicApps.Entry("com.tencent.qqmusic", "QQ Music", null)
        val launch = MediaProjectionLaunch(player)
        val owner = mediaProjectionKey(launch, null)
        var selection = MediaProjectionSelection(launch, inMusicCard = true)
        repeat(10) {
            selection = requireNotNull(selection.moveToPane(!selection.inMusicCard, UiLimits(), null))
            assertSame(launch, selection.launch)
            assertSame(owner, mediaProjectionKey(selection.launch, null))
            assertNull(selection.moveToPane(selection.inMusicCard, UiLimits(), null))
        }
    }

    @Test fun goingHomeKeepsTheLaunchThatOwnsTheRunningTask() {
        val fullscreen = MediaProjectionSelection(MediaProjectionLaunch(app), inMusicCard = false)
        val card = requireNotNull(fullscreen.moveToPane(true, UiLimits(), dialer = null))
        assertTrue(card.inMusicCard)
        assertSame(fullscreen.launch, card.launch)
        assertNotSame(card.launch, MediaProjectionLaunch(app))
        assertNull(card.moveToPane(true, UiLimits(), dialer = null))
        val expanded = requireNotNull(card.moveToPane(false, UiLimits(), dialer = null))
        assertFalse(expanded.inMusicCard)
        assertSame(fullscreen.launch, expanded.launch)
    }

    @Test fun goingHomeCannotKeepTheProjectionWhenTheReceiverRestrictsCards() {
        val fullscreen = MediaProjectionSelection(MediaProjectionLaunch(app), inMusicCard = false)
        assertNull(fullscreen.moveToPane(true, UiLimits(true, setOf("musicLists")), dialer = null))
        assertNull(fullscreen.moveToPane(true, UiLimits(true, setOf("softKeyboard")), dialer = null))
        val card = fullscreen.copy(inMusicCard = true)
        assertNull(card.moveToPane(false, UiLimits(true, setOf("nonMusicLists")), dialer = null))
        assertNull(card.moveToPane(false, UiLimits(true, setOf("softKeyboard")), dialer = null))
    }
}
