package io.github.hypercar.carui

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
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

    @Test fun onlyManuallyOpenedShortVideoCardsFloatTheToolbar() {
        for (pkg in ShortVideoApps.packages + listOf("com.tencent.qqmusic", "example.custom")) {
            val automatic = ProjectedCardToolbar.forApp(pkg, automatic = true)
            assertEquals(ProjectedCardToolbar.NONE, automatic)
            assertEquals(0, automatic.insetDp)
            val manual = ProjectedCardToolbar.forApp(pkg, automatic = false)
            if (pkg in ShortVideoApps.packages) {
                assertEquals(ProjectedCardToolbar.FLOATING, manual)
                assertEquals(0, manual.insetDp)
            } else {
                assertEquals(ProjectedCardToolbar.INLINE, manual)
                assertEquals(44, manual.insetDp)
            }
        }
    }

    @Test fun moreAppsUsesFullCanvasThenReusesTheLaunchAtThemedCardDensity() {
        val phone = PhoneProjectionSize(1208, 2624, 480)
        for (pkg in listOf("com.luna.music", app.packageName, "example.custom")) {
            val launch = MediaProjectionLaunch(MusicApps.Entry(pkg, pkg, null))
            val fullscreen = MediaProjectionSelection(launch, inMusicCard = false)
            val owner = mediaProjectionKey(launch, null)
            val card = requireNotNull(fullscreen.moveToPane(true, UiLimits(), null))
            val expanded = requireNotNull(card.moveToPane(false, UiLimits(), null))
            for (selection in listOf(fullscreen, card, expanded)) {
                assertSame(owner, mediaProjectionKey(selection.launch, null))
                val density = 1.5f.takeIf { selection.inMusicCard }
                val size = if (selection.inMusicCard) phone.forPane(pkg, 750, 681, density)
                    else phone.forPane(pkg, 2708, 800, density)
                assertEquals(if (selection.inMusicCard) PhoneProjectionSize.musicCard(750, 681, 1.5f)
                    else phone.expanded(2708, 800), size)
            }
        }
    }

    @Test fun portraitFullscreenKeepsClassicSizingAndWeChatKeepsPhoneDensity() {
        val phone = PhoneProjectionSize(1208, 2624, 480)
        assertEquals(phone.expanded(800, 1250), phone.forPane(app.packageName, 800, 1250, null))
        val weChat = ProjectionApps.WECHAT_PACKAGE
        assertEquals(phone.expanded(2752, 800).forApp(weChat, phone.dpi, false),
            phone.forPane(weChat, 2752, 800, null))
        assertEquals(phone.dpi, phone.forPane(weChat, 640, 720, 1.5f).dpi)
    }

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
