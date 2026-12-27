package io.github.hypercar.carui

import android.view.Display
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionPowerRecoveryTest {
    @Test fun restrictionAndReturnBetweenFramesInvalidateOnlyTheOldAdmission() {
        val ui = ReceiverUiStore()
        val pane = MediaPaneVisibility().apply { show(true) }
        fun ticket() = checkNotNull(pane.admission(ui.state.value))
        val first = ticket()
        ui.handle("uiAppearanceUpdate", """{"night":true}""")
        assertTrue(first.current(ui.state.value))
        ui.handle("setLimitedUI", """{"limitedUI":true,"limitedUIElements":["nonMusicLists"]}""")
        ui.handle("setLimitedUI", """{"limitedUI":false}""")
        assertFalse(first.current(ui.state.value))
        val second = ticket()
        ui.handle("setLimitedUI", """{"limitedUI":false}""")
        assertTrue(second.current(ui.state.value))
        ui.handle("screenOwned", """{"owned":false}""")
        ui.handle("screenOwned", """{"owned":true}""")
        assertFalse(second.current(ui.state.value))
        val third = ticket()
        ui.reset()
        assertFalse(third.current(ui.state.value))
        assertTrue(ticket().current(ui.state.value))
    }

    @Test fun changingDestinationsRetiresAppEvenBeforeViewDisposal() {
        val ui = ReceiverUiStore()
        val pane = MediaPaneVisibility().apply { show(true) }
        val previous = checkNotNull(pane.admission(ui.state.value))
        fun allowed(pkg: String) = ui.state.value.allowsMediaPower(
            0, CarTouchPage.Stamp(false, 0, 1), pkg, "dialer", false)
        ui.handle("requestUI", """{"url":"mobilephone:"}""")
        assertFalse(previous.current(ui.state.value))
        assertFalse(allowed("com.luna.music"))
        assertTrue(ui.consumeRoute(checkNotNull(ui.state.value.route)))
        assertTrue(allowed("dialer"))
        assertFalse(allowed("com.luna.music"))
        ui.showDestination(null)
        assertFalse(previous.current(ui.state.value))
        assertTrue(allowed("com.luna.music"))
    }

    @Test fun rejectedOldCardCallsLeaveTheWholeBudgetForTheFullscreenSurface() = runTest {
        val power = ProjectionPowerRecovery()
        val receiver = ReceiverUiState()
        val card = MediaPaneVisibility()
        val full = MediaPaneVisibility()
        repeat(3) {
            card.show(true)
            val old = checkNotNull(card.admission(receiver))
            assertNull(power.restoreIfOff(18, 7, { Display.STATE_OFF }, { old.current(receiver) }) {
                card.show(false)
                null // The shell saw the handoff before invoking requestDisplayPower.
            })
            assertNull(card.admission(receiver))
        }
        full.show(true)
        val next = checkNotNull(full.admission(receiver))
        var calls = 0
        val result = power.restoreIfOff(18, 7,
            { if (calls == 3) Display.STATE_ON else Display.STATE_OFF }, { next.current(receiver) }) {
            calls++
            "accepted=true"
        }
        assertTrue(result!!.contains("restored=true"))
        assertEquals(3, calls)
    }

    @Test fun restrictionDuringDispatchStopsRetriesAndResumedOnDisplayIsLeftAlone() = runTest {
        val ui = ReceiverUiStore()
        val pane = MediaPaneVisibility().apply { show(true) }
        val power = ProjectionPowerRecovery()
        val old = checkNotNull(pane.admission(ui.state.value))
        var calls = 0
        assertNull(power.restoreIfOff(18, 7, { Display.STATE_OFF }, { old.current(ui.state.value) }) {
            calls++
            ui.handle("setLimitedUI", """{"limitedUI":true,"limitedUIElements":["softKeyboard"]}""")
            ui.handle("setLimitedUI", """{"limitedUI":false}""")
            "accepted=true"
        })
        assertEquals(1, calls)
        val resumed = checkNotNull(pane.admission(ui.state.value))
        assertNull(power.restoreIfOff(18, 7, { Display.STATE_ON }, { resumed.current(ui.state.value) }) {
            error("already on")
        })
    }

    @Test fun visibleAppRequiresTheSameReceiverHomeAndUnrestrictedPane() {
        val home = CarTouchPage.Stamp(map = false, revision = 1L, screenCycle = 7L)
        val receiver = ReceiverUiState(session = 11, screenOwned = true)
        val pkg = "com.ss.android.ugc.aweme"
        for (card in listOf(true, false)) {
            fun allowed(state: ReceiverUiState, page: CarTouchPage.Stamp = home) =
                state.allowsMediaPower(11, page, pkg, null, card)
            assertTrue(allowed(receiver))
            assertFalse(allowed(receiver.copy(session = 12)))
            assertFalse(allowed(receiver.copy(screenOwned = false)))
            assertFalse(allowed(receiver, home.copy(map = true)))
            val restricted = UiLimits(true, setOf("nonMusicLists"))
            assertTrue(restricted.keepMediaSurface(pkg, null, card, VideoAudioPreference.ON))
            assertFalse(allowed(receiver.copy(limits = restricted)))
            assertEquals(!card, allowed(receiver.copy(limits = UiLimits(true, setOf("musicLists")))))
        }
    }

    @Test fun hideAndReopenDuringPowerReplyInvalidatesOldAdmissionAndKeepsTheBudget() = runTest {
        val pane = MediaPaneVisibility()
        val power = ProjectionPowerRecovery()
        var requests = 0
        suspend fun observe(reopen: Boolean): String? {
            val receiver = ReceiverUiState()
            val visible = pane.admission(receiver) ?: return null
            return power.restoreIfOff(18, 7, { Display.STATE_OFF }, { visible.current(receiver) }) {
                requests++
                if (reopen) {
                    pane.show(false)
                    pane.show(true)
                }
                "accepted=true"
            }
        }
        assertNull(observe(false))
        assertEquals(0, requests)
        pane.show(true)
        val token = pane.token
        pane.lastFrameAt = 42L
        pane.show(true)
        assertTrue(pane.token === token)
        assertEquals(42L, pane.lastFrameAt)
        assertNull(observe(true))
        assertEquals(-1L, pane.lastFrameAt)
        assertEquals(1, requests)
        assertTrue(observe(false)!!.contains("restored=false"))
        assertEquals(3, requests)
        assertNull(observe(false))
    }

    @Test fun ignoresPhysicalMissingAwakeAndStaleDisplays() = runTest {
        val power = ProjectionPowerRecovery()
        for (id in listOf(-1, 0)) {
            assertNull(power.restoreIfOff(id, 1, { Display.STATE_OFF }, { true }) { error("invalid target") })
        }
        for (state in listOf(null, Display.STATE_ON, Display.STATE_DOZE, Display.STATE_UNKNOWN)) {
            assertNull(power.restoreIfOff(47, 1, { state }, { true }) { error("not OFF") })
        }
        assertNull(power.restoreIfOff(47, 1, { Display.STATE_OFF }, { false }) { error("retired") })
    }

    @Test fun checksActualPowerBeforeLockFallbackAndStillHonoursKeyguard() = runTest {
        val power = ProjectionPowerRecovery()
        var state = Display.STATE_OFF
        val result = power.restoreIfOff(45, 1, { state }, { true }) {
            assertEquals(45, it)
            state = Display.STATE_ON
            "accepted=false"
        }
        assertTrue(result!!.contains("restored=true"))
        val lock = MapLockRecovery()
        assertFalse(lock.observe(100, true, state == Display.STATE_ON, 98, null))
        assertTrue(lock.observe(200, true, true, 190, MapLockRecovery.Sample(150, MapLockRecovery.Window.KEYGUARD)))
    }

    @Test fun persistentOffHasBoundedAttemptsPerCycleAndDisplayEvenIfAccepted() = runTest {
        val power = ProjectionPowerRecovery()
        val requested = mutableListOf<Int>()
        suspend fun attempt(id: Int, cycle: Long) = power.restoreIfOff(id, cycle, { Display.STATE_OFF }, { true }) {
            requested += it
            "accepted=true"
        }
        assertTrue(attempt(47, 1)!!.contains("restored=false"))
        repeat(10) { assertNull(attempt(47, 1)) }
        assertEquals(listOf(47, 47, 47), requested)
        attempt(47, 2)
        attempt(51, 2)
        assertEquals(9, requested.size)
        assertEquals(51, requested.last())
    }

    @Test fun unlockDuringOffReadOrFinalReadRetiresPowerWork() = runTest {
        val power = ProjectionPowerRecovery()
        var current = true
        var reads = 0
        assertNull(power.restoreIfOff(45, 1, {
            if (++reads == 2) current = false
            Display.STATE_OFF
        }, { current }) { error("old cycle requested power") })
        current = true
        reads = 0
        var calls = 0
        assertNull(power.restoreIfOff(45, 2, {
            if (++reads == 4) current = false
            if (calls > 0) Display.STATE_ON else Display.STATE_OFF
        }, { current }) { calls++; "accepted" })
        assertEquals(1, calls)
        assertTrue(power.restoreIfOff(45, 3, { Display.STATE_OFF }, { true }) { "accepted" }!!.contains("attempts=3"))
    }

    @Test fun replacementDuringRequestStopsRetriesAndDiscardsTheResult() = runTest {
        var current = true
        var calls = 0
        val result = ProjectionPowerRecovery().restoreIfOff(45, 1, { Display.STATE_OFF }, { current }) {
            calls++
            current = false
            "accepted=true"
        }
        assertNull(result)
        assertEquals(1, calls)
    }
}
