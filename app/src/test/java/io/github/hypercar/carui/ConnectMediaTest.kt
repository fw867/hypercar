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

    @Test fun videoTrimKeepsTheOriginalCardAndFullscreenDestination() {
        val size = PhoneProjectionSize(960, 600, 160)
        val task = ProjectionRegion(20, 10, 940, 590)
        for (fit in listOf(true, false)) for (region in listOf(null, task)) {
            val original = MediaCardProjection.WindowViewport(size, region, fit)
            for (percent in listOf(6, 12, 25)) {
                val cropped = MediaCardProjection.WindowViewport(size, region, fit, bottomCrop = percent)
                for ((w, h) in listOf(960 to 600, 2736 to 800)) {
                    val target = cropped.fitRegion(w, h)
                    assertEquals(original.fitRegion(w, h), target)
                    val source = requireNotNull(cropped.visibleRegion)
                    val height = target?.height ?: h
                    assertEquals(source.bottom - 1, source.sourceY(height.toFloat(), height))
                    assertTrue(source.bottom < (region?.bottom ?: size.height))
                }
            }
        }
    }

    @Test fun trimmedTextureAndTouchShareBoundsAcrossLayoutAndResize() {
        val size = PhoneProjectionSize(960, 600, 160)
        val window = MediaCardProjection.WindowViewport(size, ProjectionRegion(17, 9, 933, 583), true, bottomCrop = 25)
        assertNull(window.mapping(0, 0))
        for ((w, h) in listOf(2736 to 800, 719 to 960, 960 to 600)) {
            val mapping = requireNotNull(window.mapping(w, h))
            val source = requireNotNull(mapping.source)
            val target = requireNotNull(mapping.target)
            fun drawX(x: Float) = x * w / size.width * mapping.scaleX + mapping.offsetX
            fun drawY(y: Float) = y * h / size.height * mapping.scaleY + mapping.offsetY
            assertEquals(target.left.toFloat(), drawX(source.left.toFloat()), 0.001f)
            assertEquals(target.bottom.toFloat(), drawY(source.bottom.toFloat()), 0.001f)
            for (x in listOf(source.left, source.left + source.width / 2, source.right - 1)) {
                assertEquals(x, source.sourceX(drawX(x + 0.5f) - target.left, target.width))
            }
            for (y in listOf(source.top, source.top + source.height / 2, source.bottom - 1)) {
                assertEquals(y, source.sourceY(drawY(y + 0.5f) - target.top, target.height))
            }
        }
    }

    @Test fun videoCropCannotCarryThePreviousPaneIntoAPortraitOrSquareResize() {
        val card = MediaCardProjection.WindowViewport(PhoneProjectionSize(732, 628, 160), null, true,
            bottomCrop = 20, viewWidth = 366, viewHeight = 314)
            .withRegion(ProjectionRegion(0, 0, 512, 440))
        assertEquals(352, requireNotNull(card.mapping(366, 314)?.source).bottom)
        for (height in listOf(720, 1280)) {
            assertNull(card.mapping(720, height))
            val full = MediaCardProjection.WindowViewport(PhoneProjectionSize(720, height, 160), null, false,
                bottomCrop = 20, viewWidth = 720, viewHeight = height)
                .withRegion(ProjectionRegion(0, 0, 504, height * 7 / 10))
            assertNull(full.mapping(366, 314))
            val mapping = requireNotNull(full.mapping(720, height))
            val target = requireNotNull(mapping.target)
            val source = requireNotNull(mapping.source)
            assertEquals(ProjectionRegion(0, 0, 720, height), target)
            assertEquals(source.bottom - 1, source.sourceY(height - 0.01f, target.height))
            assertEquals(source.width / 2, source.sourceX(360f, target.width))
        }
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
