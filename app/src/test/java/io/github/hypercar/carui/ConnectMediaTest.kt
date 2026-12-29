package io.github.hypercar.carui

import android.media.session.PlaybackState
import org.junit.Assert.*
import org.junit.Test

class ConnectMediaTest {
    @Test fun projectionNeverFallsBackToSavedMusic() {
        fun select(fixed: String, current: String?) =
            connectMedia(MusicCardMode.PROJECTION, fixed, current, "music", "preferred", "saved")
        assertEquals(ConnectMedia("video", true), select("video", "music"))
        assertEquals(ConnectMedia("active", true), select("", "active"))
        assertNull(select("", null))
    }

    @Test fun infoKeepsPlayerPriorityAndDoesNotRestartActivePlayback() {
        fun select(default: String, preferred: String?, saved: String?) =
            connectMedia(MusicCardMode.INFO, "video", "current", default, preferred, saved)
        assertEquals(ConnectMedia("music", false), select("music", "preferred", "saved"))
        assertEquals("preferred", select("", "preferred", "saved")?.pkg)
        assertEquals("saved", select("", null, "saved")?.pkg)
        assertEquals("current", select("", null, null)?.pkg)
        assertFalse(needsConnectPlay(PlaybackState.STATE_PLAYING))
        assertFalse(needsConnectPlay(PlaybackState.STATE_CONNECTING))
        assertFalse(needsConnectPlay(PlaybackState.STATE_BUFFERING))
        assertTrue(needsConnectPlay(PlaybackState.STATE_PAUSED))
    }

    @Test fun videoTrimPreservesTaskBoundsAndMapsTouchToVisibleRegion() {
        val size = PhoneProjectionSize(640, 400, 160)
        assertNull(MediaCardProjection.WindowViewport(size, null, false).visibleRegion)
        val cropped = MediaCardProjection.WindowViewport(size, null, false, bottomCrop = 20)
        assertEquals(ProjectionRegion(0, 0, 640, 320), cropped.visibleRegion)
        val task = ProjectionRegion(10, 20, 610, 320)
        val moved = cropped.withRegion(task)
        assertEquals(task, moved.region)
        val source = requireNotNull(moved.visibleRegion)
        assertEquals(260, source.bottom)
        assertEquals(140, source.sourceY(100f, 200))
        assertEquals(259, source.sourceY(200f, 200))
        assertEquals(source, moved.withRegion(task).visibleRegion)
    }
}
