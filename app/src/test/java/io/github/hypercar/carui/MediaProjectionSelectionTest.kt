package io.github.hypercar.carui

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProjectionSelectionTest {
    private val app = MusicApps.Entry("com.ss.android.ugc.aweme", "Douyin", null)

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
