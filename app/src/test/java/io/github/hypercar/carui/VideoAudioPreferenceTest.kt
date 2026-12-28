package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class VideoAudioPreferenceTest {
    private val video = MusicApps.Entry("com.ss.android.ugc.aweme", "Video", null)
    private val pkg = video.packageName
    private val blocked = UiLimits(true, setOf("nonMusicLists"))

    @Test fun onlyExplicitFirstConsentCanEnableAndSwitchingOffKeepsConsent() {
        val initial = VideoAudioPreference.saved(null)
        assertFalse(initial.enabled)
        assertSame(initial, initial.change(true))
        assertSame(initial, initial.change(false, agreed = true))
        val enabled = initial.change(true, agreed = true)
        assertTrue(enabled.enabled)
        assertSame(enabled, VideoAudioPreference.saved(enabled.enabled))
        val off = enabled.change(false)
        assertFalse(off.enabled)
        assertTrue(VideoAudioPreference.saved(off.enabled).change(true).enabled)
    }

    @Test fun restrictionsHideVideoInEitherPaneWithoutChangingOtherAppPolicies() {
        for (card in listOf(true, false)) {
            for (element in listOf("softKeyboard", "nonMusicLists")) {
                val limits = UiLimits(true, setOf(element))
                assertTrue(limits.restrictsVideo(pkg, card))
                assertFalse(limits.allowsProjection(pkg, null))
                for (other in listOf("com.tencent.qqmusic", MapProvider.AMAP.packageName, "custom.app")) {
                    assertFalse(limits.restrictsVideo(other, card))
                }
            }
            assertFalse(UiLimits(true, setOf("japanMaps", "softPhoneKeypad")).restrictsVideo(pkg, card))
            assertEquals(card, UiLimits(true, setOf("musicLists")).restrictsVideo(pkg, card))
            assertFalse(UiLimits().restrictsVideo(pkg, card))
        }
    }

    @Test fun fixedCardCannotColdStartOrTransferToNewSessionWhileRestricted() {
        val on = VideoAudioPreference.ON
        assertNull(retainedVideoCard(null, pkg, blocked, on))
        assertNull(retainedVideoCard(video, "com.smile.gifmaker", blocked, on))
        assertNull(retainedVideoCard(video, "", blocked, on))
        assertNull(retainedVideoCard(video, pkg, blocked, VideoAudioPreference.OFF))
        assertNull(retainedVideoCard(video, pkg, blocked, VideoAudioPreference.UNCONFIRMED))
        val other = video.copy(packageName = "com.tencent.qqmusic")
        assertNull(retainedVideoCard(other, other.packageName, blocked, on))
        assertNull(musicCardTarget(MusicCardMode.PROJECTION, pkg, "", emptyList(), listOf(video),
            emptyList(), blocked, null))
    }

    @Test fun closingOrSelectingMusicOnTheReleaseBoundarySuppressesTheFixedVideo() {
        assertTrue(fixedVideoCard(MusicCardMode.PROJECTION, pkg))
        assertFalse(fixedVideoCard(MusicCardMode.INFO, pkg))
        assertFalse(fixedVideoCard(MusicCardMode.PROJECTION, "com.tencent.qqmusic"))
        assertFalse(fixedVideoCard(MusicCardMode.PROJECTION, ""))
        for (limits in listOf(blocked, UiLimits(), blocked, UiLimits())) {
            val receiver = ReceiverUiState(session = 5, limits = limits)
            assertNull(receiver.automaticVideoCard(5, true, pkg, video, video, VideoAudioPreference.ON))
        }
    }

    @Test fun resetClearsRestrictionsButCannotLaunchFromTheRetiringHomeOrReviveItsTask() {
        val ui = ReceiverUiStore()
        val oldSession = ui.state.value.session
        ui.handle("setLimitedUI", """{"limitedUI":true,"limitedUIElements":["nonMusicLists"]}""")
        assertFalse(ui.state.value.retireVideoTask(oldSession, pkg, true, VideoAudioPreference.ON))
        assertTrue(ui.state.value.retireVideoTask(oldSession, pkg, true, VideoAudioPreference.OFF))
        assertSame(video, ui.state.value.automaticVideoCard(oldSession, false, pkg, null, video, VideoAudioPreference.ON))
        ui.reset()
        val fresh = ui.state.value
        for (automatic in listOf(true, false)) {
            assertTrue(fresh.retireVideoTask(oldSession, pkg, automatic, VideoAudioPreference.ON))
            assertFalse(fresh.retireVideoTask(fresh.session, pkg, automatic, VideoAudioPreference.ON))
        }
        assertNull(fresh.automaticVideoCard(oldSession, false, pkg, video, video, VideoAudioPreference.ON))
        val newVideo = video.copy(label = "New")
        assertSame(newVideo, fresh.automaticVideoCard(fresh.session, false, pkg, newVideo, null, VideoAudioPreference.ON))
        ui.handle("setLimitedUI", """{"limitedUI":true,"limitedUIElements":["softKeyboard"]}""")
        assertNull(ui.state.value.automaticVideoCard(fresh.session, false, pkg, newVideo, null, VideoAudioPreference.ON))
    }

    @Test fun alternatingRestrictionsKeepAnExistingSurfaceButDoNotAllowInputOrNewLaunches() {
        val ui = ReceiverUiStore()
        var previous: MusicApps.Entry? = video
        val originalKey = mediaProjectionKey(null, video)
        repeat(10) {
            for (element in listOf("musicLists", "nonMusicLists", "softKeyboard", "softKeyboard", null, null)) {
                val enabled = element != null
                ui.handle("setLimitedUI", """{"limitedUI":$enabled,"limitedUIElements":["$element"]}""")
                val receiver = ui.state.value
                val limits = receiver.limits
                assertEquals(enabled, limits.restrictsVideo(pkg, true))
                assertTrue(limits.keepMediaSurface(pkg, null, true, VideoAudioPreference.ON))
                assertEquals(!enabled, limits.keepMediaSurface(pkg, null, true, VideoAudioPreference.OFF))
                assertEquals(!enabled, limits.keepMediaSurface("com.tencent.qqmusic", null, true, VideoAudioPreference.ON))
                val target = musicCardTarget(MusicCardMode.PROJECTION, pkg, "", emptyList(),
                    listOf(video), emptyList(), limits, null)
                if (enabled) assertNull(target)
                previous = receiver.automaticVideoCard(receiver.session, false, pkg, target, previous, VideoAudioPreference.ON)
                assertSame(video, previous)
                assertEquals(originalKey, mediaProjectionKey(null, previous))
            }
        }
    }

    @Test fun automaticVideoYieldsToFreshPlaybackEvenWithoutDrivingAudioConsent() {
        val player = NowPlaying(packageName = "com.netease.cloudmusic", playing = true, playbackRun = 3)
        val handoff = VideoMusicHandoff(player)
        for (pref in VideoAudioPreference.values()) {
            assertFalse(handoff.shouldYieldToMusic(player.copy(positionMs = 2000), true, pref))
            assertTrue(handoff.shouldYieldToMusic(player.copy(playbackRun = 4), true, pref))
            assertFalse(handoff.shouldYieldToMusic(player.copy(packageName = "com.phoenix.read"), true, pref))
            assertEquals(pref.enabled, handoff.shouldYieldToMusic(player.copy(playbackRun = 4), false, pref))
        }
    }

    @Test fun onlyNewMusicPlaybackTakesOverFromTheVideo() {
        val player = NowPlaying(packageName = "com.tencent.qqmusic", playing = true, playbackRun = 3)
        val handoff = VideoMusicHandoff(player)
        assertFalse(handoff.musicStarted(player.copy(title = "title", positionMs = 1200)))
        assertFalse(handoff.musicStarted(player.copy(playing = false, playbackRun = 4)))
        assertFalse(handoff.musicStarted(player.copy(packageName = MapProvider.AMAP.packageName)))
        assertFalse(handoff.musicStarted(player.copy(packageName = pkg)))
        assertTrue(handoff.musicStarted(player.copy(packageName = "com.luna.music")))
        assertTrue(handoff.musicStarted(player.copy(playbackRun = 5)))
        assertTrue(VideoMusicHandoff(NowPlaying()).musicStarted(player))
    }

    @Test fun repeatedRestrictionsAndReleaseUseTheOriginalProjectionKey() {
        val ui = ReceiverUiStore()
        val original = MediaProjectionLaunch(video)
        val cardKey = mediaProjectionKey(null, video)
        repeat(2) {
            ui.handle("setLimitedUI", """{"limitedUI":true,"limitedUIElements":["softKeyboard"]}""")
            val limits = ui.state.value.limits
            assertTrue(limits.restrictsVideo(pkg, false))
            val retained = retainedVideoCard(video, pkg, limits, VideoAudioPreference.ON)
            assertSame(video, retained)
            assertEquals(cardKey, mediaProjectionKey(null, retained))
            assertSame(original, mediaProjectionKey(original, null))
        }
        ui.handle("setLimitedUI", """{"limitedUI":false}""")
        val limits = ui.state.value.limits
        assertFalse(limits.restrictsVideo(pkg, false))
        assertFalse(limits.restrictsVideo(pkg, true))
        val restored = musicCardTarget(MusicCardMode.PROJECTION, pkg, "", emptyList(), listOf(video),
            emptyList(), limits, null)
        assertEquals(cardKey, mediaProjectionKey(null, restored))
        assertNull(retainedVideoCard(video, pkg, limits, VideoAudioPreference.ON))
    }
}
