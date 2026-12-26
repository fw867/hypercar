package io.github.hypercar.carui

import io.github.hypercar.carui.MapController.PageRequest
import io.github.hypercar.carui.MapController.VoicePage
import io.github.hypercar.carui.MapPreview.ProjectionDisplay
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceMapAdmissionTest {
    @Test fun cachedAmapTapRequiresTheOriginalPageAndPhoneMapDisplay() {
        val pages = AtomicReference(PageRequest(false))
        var display: ProjectionDisplay? = ProjectionDisplay(1, 42)
        var blocked = false
        val page = VoicePage(pages, { display }, { blocked }) { true }
        assertTrue(page.promote {})
        val first = checkNotNull(display)
        assertTrue(page.canTapAmap(first, MapProvider.AMAP))
        assertFalse(page.canTapAmap(first, MapProvider.AMAP_AUTO))
        assertFalse(page.canTapAmap(first, MapProvider.BAIDU))
        blocked = true
        assertFalse(page.canTapAmap(first, MapProvider.AMAP))
        blocked = false
        display = ProjectionDisplay(1, 42) // Replaced during the delay before the UI dump.
        assertFalse(page.canTapAmap(display, MapProvider.AMAP))
        assertFalse(page.canTapAmap(first, MapProvider.AMAP))

        display = null
        val cold = VoicePage(pages, { display }) { true }
        display = ProjectionDisplay(2, 43)
        val started = display
        assertTrue(cold.canTapAmap(started, MapProvider.AMAP))
        display = ProjectionDisplay(2, 43) // Replaced while waiting for the shell.
        assertFalse(cold.canTapAmap(started, MapProvider.AMAP))
    }

    @Test fun mapRestrictionsBlockLaunchAndPromotionButAllowStopping() {
        for (element in listOf("softKeyboard", "nonMusicLists", "japanMaps")) {
            val pages = AtomicReference(PageRequest(true))
            val limits = UiLimits(true, setOf(element))
            val page = VoicePage(pages, blocked = { limits.blockMapApp }) { true }
            assertFalse(page.current())
            assertFalse(page.promote { fail() })
            assertNotNull(page.claimStop())
            assertFalse(pages.get().fullscreen)
            assertNull(page.claimStop())
        }
    }

    @Test fun arrivingLimitWithdrawsOnlyThePendingVoiceRequest() = runTest {
        var blocked = false
        val pages = AtomicReference(PageRequest(false))
        val page = VoicePage(pages, blocked = { blocked }) { true }
        val waiting = async { page.awaitFullscreen({ false }, {}, { assertSame(it, pages.get()) }) }
        runCurrent()
        assertTrue(pages.get().fullscreen)
        blocked = true
        assertFalse(waiting.await())
        assertFalse(pages.get().fullscreen)
        blocked = false
        assertFalse(page.current())
    }

    @Test fun stopCannotReplaceConcurrentManualEntryOrStopRecycledDisplay() {
        val pages = AtomicReference(PageRequest(false))
        val manual = PageRequest(true)
        val stale = VoicePage(pages) { pages.set(manual); true }
        assertNull(stale.claimStop())
        var display: ProjectionDisplay? = null
        val cold = VoicePage(pages, { display }) { true }
        display = ProjectionDisplay(1, 42)
        assertNull(cold.claimStop())
        val warm = VoicePage(pages, { display }) { true }
        display = ProjectionDisplay(1, 42)
        assertNull(warm.claimStop())
        assertNull(VoicePage(pages) { false }.claimStop())
        assertSame(manual, pages.get())
    }
}
