package io.github.hypercar.voice

import io.github.hypercar.carui.MapController.VoiceMapResult
import io.github.hypercar.carui.MapController.PageRequest
import io.github.hypercar.carui.MapController.VoicePage
import io.github.hypercar.carui.MapPreview.ProjectionDisplay
import io.github.hypercar.carui.YandexSearchBudget
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceMapReplyTest {
    @Test fun lateNavigationCannotReopenAfterBackEvenWithSameDisplay() {
        for (startedFullscreen in listOf(true, false)) {
            val pages = AtomicReference(PageRequest(startedFullscreen))
            val page = VoicePage(pages) { true }
            assertTrue(page.current())
            val home = PageRequest(false)
            pages.set(home)
            assertFalse(page.current())
            assertFalse(page.promote { fail() })
            assertSame(home, pages.get())
        }
    }

    @Test fun recycledDisplayIdInvalidatesVoiceLaunchEvenAfterEntryWasQueued() {
        val pages = AtomicReference(PageRequest(false))
        var display = ProjectionDisplay(1, 42)
        val page = VoicePage(pages, { display }) { true }
        assertTrue(page.promote { assertTrue(page.current()) })
        display = ProjectionDisplay(1, 42)
        assertFalse(page.current())
        assertFalse(page.promote { fail() })
    }

    @Test fun cardCanPromoteExactlyOnceAndLosesToConcurrentBack() {
        val pages = AtomicReference(PageRequest(false))
        val page = VoicePage(pages) { true }
        assertTrue(page.promote { assertSame(it, pages.get()) })
        assertTrue(page.promote { fail() })
        assertTrue(pages.get().fullscreen)
        pages.set(PageRequest(false))
        val home = PageRequest(false)
        val racing = VoicePage(pages) { pages.set(home); true }
        assertFalse(racing.promote { fail() })
        assertSame(home, pages.get())
    }

    @Test fun coldTimeoutWithdrawsOnlyItsOwnEntry() = runTest {
        val pages = AtomicReference(PageRequest(false))
        val page = VoicePage(pages) { true }
        var exits = 0
        assertFalse(page.awaitFullscreen({ false }, { assertTrue(it.fullscreen) }, {
            assertSame(pages.get(), it)
            exits++
        }))
        assertEquals(12_000L, testScheduler.currentTime)
        assertFalse(pages.get().fullscreen)
        assertFalse(page.current())
        assertEquals(1, exits)
        val manual = PageRequest(true)
        pages.set(manual)
        assertFalse(VoicePage(pages) { true }.awaitFullscreen({ false }, { fail() }, { fail() }))
        assertSame(manual, pages.get())
    }

    @Test fun cancelDuringColdStartCannotExitReplacementPage() = runTest {
        val pages = AtomicReference(PageRequest(false))
        val page = VoicePage(pages) { true }
        val waiting = async { page.awaitFullscreen({ false }, {}, { fail() }) }
        runCurrent()
        assertTrue(pages.get().fullscreen)
        val replacement = PageRequest(true)
        pages.set(replacement)
        waiting.cancelAndJoin()
        assertSame(replacement, pages.get())
    }

    @Test fun coldBackDoesNotCountAsReadyAndCancelledTurnCleansUp() = runTest {
        val pages = AtomicReference(PageRequest(false))
        val page = VoicePage(pages) { true }
        assertFalse(page.awaitFullscreen({ false }, { pages.set(PageRequest(false)) }, { fail() }))
        val next = VoicePage(pages) { true }
        val waiting = async { next.awaitFullscreen({ false }, {}, {}) }
        runCurrent()
        waiting.cancelAndJoin()
        assertFalse(pages.get().fullscreen)
        assertFalse(next.current())
    }

    @Test fun cancelledOrNeverStartedRequestReleasesBudgetAndBlocksLateStart() {
        val ticket = YandexSearchBudget.Ticket()
        assertFalse(ticket.admit { false })
        assertTrue(ticket.refund(null))
        assertFalse(ticket.admit { true })
        assertFalse(ticket.refund(null))
    }

    @Test fun onlyDefiniteLaunchFailureCanRefundAdmittedTicket() {
        fun refund(message: String?): Boolean {
            val ticket = YandexSearchBudget.Ticket()
            assertTrue(ticket.admit { true })
            return ticket.refund(message)
        }
        assertFalse(refund(null))
        assertFalse(refund("命令超时"))
        assertFalse(refund("Starting: Intent ..."))
        assertTrue(refund("Starting: Intent ...\nError: Activity not started, unable to resolve Intent ..."))
        assertTrue(refund("Error type 3\nError: Activity class {pkg/Activity} does not exist."))
    }

    @Test fun rollingWindowOnlyReleasesExpiredAttempts() {
        val day = 86_400_000L
        val history = listOf(1L, 2L, 2L, 3L, 4L)
        assertNull(YandexSearchBudget.reserve(history, day))
        assertEquals(history.drop(1) + (day + 1), YandexSearchBudget.reserve(history, day + 1))
        assertFalse(CarVoiceActionExecutor.mapReply(VoiceMapResult.SEARCH_LIMIT).handled)
    }

    @Test fun noExitOrStopRequestIsNotACompletedExit() {
        for (result in listOf(VoiceMapResult.ALREADY_HOME, VoiceMapResult.FAILED, VoiceMapResult.STOP_SENT)) {
            val reply = CarVoiceActionExecutor.mapReply(result)
            assertFalse(reply.replyFor(CarVoiceIntent.StopNavigation, "已退出").contains("已退出"))
        }
    }

    @Test fun searchIsNotNavigationEvenWithAnOptimisticCloudReply() {
        val reply = CarVoiceActionExecutor.mapReply(VoiceMapResult.SEARCH, "正在导航")
        assertTrue(reply.handled)
        assertTrue(reply.spokenReply.contains("搜索"))
        assertEquals(reply.spokenReply, reply.replyFor(CarVoiceIntent.Navigate("机场"), "导航已开始"))
    }

    @Test fun unsupportedFavoritesPromptForAnAddress() {
        val reply = CarVoiceActionExecutor.mapReply(VoiceMapResult.UNSUPPORTED_FAVORITE)
        assertFalse(reply.handled)
        for (intent in listOf(CarVoiceIntent.NavigateHome, CarVoiceIntent.NavigateWork)) {
            assertTrue(reply.replyFor(intent, "已开始导航").contains("具体地址"))
        }
        assertEquals("正在导航", CarVoiceActionExecutor.mapReply(VoiceMapResult.NAVIGATION, "正在导航").spokenReply)
    }
}
