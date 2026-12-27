package io.github.hypercar.carui

import io.github.hypercar.spike.ShellDisplayWindow
import org.junit.Assert.*
import org.junit.Test

class HomeSplitTest {
    @Test fun receiverMapsPageFillsTheSameFrameAndReturningRestoresTheDivider() {
        for (edge in CarDockEdge.entries) for (right in listOf(false, true)) {
            val placement = CarHomeArrangement(edge, right)
            fun layout(onlyMap: Boolean) =
                SplitDesktop.layout(1441, 577, 1.24f, placement, .41f, mapOnly = onlyMap)!!
            val home = layout(false)
            val expanded = layout(true)
            assertEquals(home.frame, expanded.frame)
            assertEquals(home.frame, expanded.map)
            assertTrue(home.map.width < home.frame.width)
            assertEquals(home, layout(false))
        }
    }

    @Test fun mapOpenAfterReturningFromAppUsesNewPageButNeverAnotherSessionOrScreenCycle() {
        val maps = MapLaunchSession()
        val receiver = ReceiverUiState(session = 17)
        val page = CarTouchPage()
        val queued = page.snapshot()
        val request = SplitMapOpen(receiver.session, maps, queued.screenCycle)
        page.invalidateHomeLayout()
        assertNotEquals(queued, page.snapshot())
        assertTrue(request.accepts(receiver, maps, page.snapshot()))
        val rebound = receiver.copy(session = 18)
        assertFalse(request.accepts(rebound, maps, page.snapshot()))
        val afterReconnect = SplitMapOpen(rebound.session, maps, page.snapshot().screenCycle)
        assertTrue(afterReconnect.accepts(rebound, maps, page.snapshot()))
        assertFalse(request.accepts(receiver.copy(screenOwned = false), maps, page.snapshot()))
        assertFalse(request.accepts(receiver.copy(destination = CarUiDestination.MUSIC), maps, page.snapshot()))
        assertFalse(request.accepts(receiver.copy(route = UiRequest(5, CarUiDestination.PHONE)), maps, page.snapshot()))
        assertFalse(request.accepts(receiver.copy(limits = UiLimits(true, setOf("japanMaps"))), maps, page.snapshot()))
        assertFalse(request.accepts(receiver, MapLaunchSession(), page.snapshot()))
        page.advanceScreenCycle()
        assertFalse(request.accepts(receiver, maps, page.snapshot()))
    }

    @Test fun splitResizeDuringColdStartKeepsOnlyTheTaskNotTheOldInputOrOutput() {
        val instrument = InstrumentMapSource()
        val cards = MapCardTargets<Any>(instrument)
        val session = MapApps.launchSession
        val first = cards.show(Any(), 1150, 480, false, session)!!
        assertTrue(cards.install(first))
        val canPublish = cards.outputVisibility(MapPresentation.CARD)
        cards.hide(first.texture)
        val next = cards.show(Any(), 1010, 480, false, session)!!
        assertFalse(canPublish())
        assertNull(cards.frameTarget(first.texture))
        assertTrue(cards.ownsSplitLaunch(first, session))
        assertFalse(cards.ownsSplitLaunch(first, MapLaunchSession()))
        assertTrue(cards.install(next))
        assertFalse(cards.ownsSplitLaunch(first, session))
        assertFalse(cards.retire(first.texture))
        assertSame(next, cards.routed)
    }

    @Test fun narrowMapAfterResizeUsesInverseViewportForTouchAndOriginalInstrumentPixels() {
        for (right in listOf(false, true)) for (ratio in listOf(.94f, .36f, null)) {
            val placement = CarHomeArrangement(if (right) CarDockEdge.RIGHT else CarDockEdge.LEFT, right)
            val pane = SplitDesktop.layout(1280, 480, 1f, placement, ratio)!!.map
            val (w, h) = MapCanvas().resolve(pane.width, pane.height)
            val fit = MapFit.inside(w, h, pane.width, pane.height)
            if (ratio == .94f) assertTrue(fit.scale < .5f)
            val binding = MapCardInputState.Binding(Any(), 44, w, h)
            val (sx, sy) = binding.scaleFrom(w, h)
            for (fraction in listOf(.01f, .5f, .99f)) {
                val x = pane.x + pane.width * fraction
                val y = pane.y + pane.height * fraction
                assertEquals(w * fraction, (x - pane.x - fit.x) / fit.scale * sx, 1f)
                assertEquals(h * fraction, (y - pane.y - fit.y) / fit.scale * sy, 1f)
            }
        }
    }

    @Test fun splitThemeMatchesClassicInsetsAndKeepsMapAndMusicOnOppositeSides() {
        val left = CarHomeArrangement(CarDockEdge.LEFT, false)
        val right = CarHomeArrangement(CarDockEdge.RIGHT, true)
        val bottom = CarHomeArrangement(CarDockEdge.BOTTOM, false)
        val ref = SplitDesktop.layout(1280, 480, 1f, left, null)!!
        assertEquals(DisplayRect(112, 22, 1146, 421), ref.frame)
        assertEquals(DisplayRect(112, 22, 806, 421), ref.map)
        assertEquals(DisplayRect(362, 22, 806, 421), SplitDesktop.layout(1280, 480, 1f, right, null)!!.map)
        assertEquals(DisplayRect(22, 22, 896, 341), SplitDesktop.layout(1280, 480, 1f, bottom, null)!!.map)
        for ((w, h, density) in listOf(Triple(800, 480, 1f), Triple(1920, 720, 1.5f),
            Triple(2932, 800, 800f / 480), Triple(1441, 577, 1.24f))) {
            for (arrangement in listOf(left, right, bottom, bottom.copy(mapOnRight = true))) {
                for (ratio in listOf(null, .3f, .95f)) {
                    val layout = SplitDesktop.layout(w, h, density, arrangement, ratio)!!
                    assertEquals(layout.map, layout.map.intersect(layout.frame))
                    assertTrue(if (arrangement.mapOnRight) layout.map.right == layout.frame.right
                        else layout.map.x == layout.frame.x)
                    assertTrue(layout.frame.width - layout.map.width >= 180 * density)
                    val (mw, mh) = MapCanvas().resolve(layout.map.width, layout.map.height)
                    assertTrue(mw >= layout.map.width && mh >= layout.map.height)
                }
            }
        }
        assertNull(SplitDesktop.layout(120, 70, 1f, left, null))
    }

    private val split = HomeSplit(1000, 1200, 1f)

    @Test fun lateTextureCleanupAndQueuedResizeCannotRetireResetOutput() {
        val instrument = InstrumentMapSource()
        val cards = MapCardTargets<Any>(instrument)
        val first = checkNotNull(cards.show(Any(), 700, 400, resize = false))
        assertTrue(cards.install(first))
        instrument.bind(44, 700, 400, MapPresentation.CARD, true) { cards.visible === first }
        val old = checkNotNull(instrument.current)
        val drag = checkNotNull(cards.show(Any(), 420, 400, resize = false))
        assertNull(instrument.current)
        assertEquals(0L, instrument.tryAcquire(old))
        val reset = checkNotNull(cards.show(Any(), 700, 400, resize = false))
        assertFalse(cards.install(drag))
        assertTrue(cards.install(reset))
        instrument.bind(44, 700, 400, MapPresentation.CARD, true) { cards.visible === reset }
        val current = checkNotNull(instrument.current)
        for (retired in listOf(drag, first)) {
            cards.hide(retired.texture)
            assertFalse(cards.retire(retired.texture))
            assertNull(cards.show(retired.texture, 345, 400, resize = true))
            assertNull(cards.frameTarget(retired.texture))
            assertSame(reset, cards.routed)
            assertSame(reset, cards.visible)
            assertSame(current, instrument.current)
        }
        val stamp = instrument.tryAcquire(current)
        assertNotEquals(0L, stamp)
        instrument.release(stamp)
    }

    @Test fun delayedCallbackAndQueuedEglBufferCannotSatisfyAReattachedCard() {
        val card = MapCardTargets.Target(Any(), 700, 400)
        val old = card.frames
        card.frames = MapCardTargets.Frames(fromNs = 500)
        assertTrue(old.record(22) { 490 })
        assertEquals(0L, card.lastFrameAtMs)
        assertFalse(card.frames.record(23) { 499 })
        assertEquals(0L, card.lastFrameAtMs)
        assertTrue(card.frames.record(24) { 500 })
        assertTrue(card.frames.record(25) { error("steady state must not read the buffer timestamp") })
        assertEquals(25L, card.lastFrameAtMs)
    }

    @Test fun onlyTheFirstFrameAtTheCommittedSizeEnablesTouch() {
        val instrument = InstrumentMapSource()
        val cards = MapCardTargets<Any>(instrument)
        val texture = Any()
        val old = checkNotNull(cards.show(texture, 700, 400, resize = false))
        assertTrue(cards.install(old))
        old.frames.record(20) { 0 }
        assertTrue(cards.readyForTouch(texture, 700, 400))
        instrument.bind(44, 700, 400, MapPresentation.CARD, true) { true }
        val initial = instrument.current
        assertNull(cards.show(texture, 700, 400, resize = true))
        assertSame(initial, instrument.current)
        val resized = checkNotNull(cards.show(texture, 550, 400, resize = true))
        assertNull(cards.frameTarget(texture))
        assertFalse(cards.readyForTouch(texture, 700, 400))
        assertTrue(cards.install(resized))
        assertFalse(cards.readyForTouch(texture, 550, 400))
        checkNotNull(cards.frameTarget(texture)).frames.record(25) { 0 }
        assertFalse(cards.readyForTouch(texture, 700, 400))
        assertTrue(cards.readyForTouch(texture, 550, 400))
        cards.hide(texture)
        assertFalse(cards.readyForTouch(texture, 550, 400))
        assertTrue(cards.retire(texture))
        assertFalse(cards.retire(texture))
    }

    @Test fun oldCardRetirementBeforeInstallKeepsPendingTargetAndFullscreenMap() {
        val instrument = InstrumentMapSource()
        val cards = MapCardTargets<Any>(instrument)
        val old = checkNotNull(cards.show(Any(), 500, 400, resize = false))
        assertTrue(cards.install(old))
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, true) { false }
        val full = checkNotNull(instrument.current)
        cards.hide(old.texture)
        val pending = checkNotNull(cards.show(Any(), 700, 400, resize = false))
        assertTrue(cards.retire(old.texture))
        assertSame(pending, cards.visible)
        assertTrue(cards.install(pending))
        assertSame(full, instrument.current)
    }

    @Test fun defaultUsesSafeWidthButSavedRatioUsesCardSpace() {
        assertEquals(300, split.musicWidth(null))
        assertEquals(500, split.musicWidth(.5f))
        assertEquals(400, HomeSplit(800, 980, 1f).musicWidth(.5f))
        assertEquals(300, split.musicWidth(Float.NaN))
    }

    @Test fun draggingTracksThePhysicalDividerOnEitherSide() {
        assertEquals(440, split.drag(300, -140f, mapOnRight = false))
        assertEquals(440, split.drag(300, 140f, mapOnRight = true))
        assertEquals(240, split.drag(300, 60f, mapOnRight = false))
        assertEquals(240, split.drag(300, -60f, mapOnRight = true))
    }

    @Test fun clampForTransportControlsAndNavigation() {
        assertEquals(180, split.drag(300, 9999f, false))
        assertEquals(700, split.drag(300, -9999f, false))
        assertEquals(360, HomeSplit(1800, 2100, 2f).musicWidth(.01f))
        assertEquals(360, HomeSplit(600, 760, 1f).musicWidth(.99f))
    }

    @Test fun narrowScreenStillLeavesBothCardsVisible() {
        val narrow = HomeSplit(300, 410, 1f)
        assertEquals(120, narrow.musicWidth(.001f))
        assertEquals(150, narrow.musicWidth(.99f))
        assertEquals(0, HomeSplit(0, 120, 1f).musicWidth(null))
    }

    @Test fun gripAndBothPanesStayInsideTheRowAtEitherExtreme() {
        for (right in listOf(false, true)) for (density in listOf(.75f, 1f, 1.5f, 2f)) {
            val gap = (20 * density).toInt()
            for (available in listOf(2, 3, 17, 51, 300, 601, 1060, 2489)) {
                val model = HomeSplit(available, available + gap + 80, density)
                val saved = model.musicWidth(null)
                for (dx in listOf(-1e6f, -50f, 0f, 108f, 1e6f)) {
                    val width = model.drag(saved, dx, right)
                    val row = model.layout(saved, width, right, gap, (48 * density).toInt())
                    val left = if (right) row.music else row.map
                    val other = if (right) row.map else row.music
                    assertEquals(0, left.x)
                    assertTrue(left.preview > 0 && other.preview > 0)
                    assertEquals(left.preview + gap, other.x)
                    assertEquals(available + gap, other.x + other.preview)
                    assertTrue(row.gripX in 0..left.preview)
                    assertTrue(row.gripX + row.gripWidth in other.x..(available + gap))
                }
            }
        }
    }

    @Test fun repeatedDragsCommitOnlyOnReleaseAndResetReusesTheOriginalGeometry() {
        for (right in listOf(false, true)) {
            var saved = split.musicWidth(null)
            val initial = split.layout(saved, null, right, 20, 48)
            repeat(20) { round ->
                val before = split.layout(saved, null, right, 20, 48)
                for (dx in listOf(-5000f, 100f, -300f, 5000f)) {
                    val preview = split.layout(saved, split.drag(saved, dx, right), right, 20, 48)
                    assertEquals(before.map.committed, preview.map.committed)
                    assertEquals(before.music.committed, preview.music.committed)
                }
                // Cancellation discards the preview. Release persists only the last width.
                assertEquals(before, split.layout(saved, null, right, 20, 48))
                val released = split.drag(saved, if (round % 2 == 0) 5000f else -5000f, right)
                saved = split.musicWidth(released.toFloat() / split.available)
                assertEquals(split.available - released, split.layout(saved, null, right, 20, 48).map.committed)
            }
            assertEquals(initial, split.layout(split.musicWidth(null), null, right, 20, 48))
        }
    }

    @Test fun resizeAndResetRejectOldTouchesAndFramesWithoutChangingAmapDensity() {
        val input = MapCardInputState()
        val instrument = InstrumentMapSource()
        val initial = Triple(700, 400, 192)
        var size = initial
        for (ratio in listOf(null, .7f, .18f, .45f, null)) {
            val pane = split.layout(split.musicWidth(ratio), null, true, 20, 48).map
            size = ShellDisplayWindow.resizeTarget("hypercar-map-amap", size, pane.committed, 400, 240) ?: size
            assertEquals(192, size.third)
            val oldTouch = input.current
            val oldFrame = instrument.current
            val texture = Any()
            input.bind(texture, 44, size.first, size.second)
            instrument.bind(44, size.first, size.second, MapPresentation.CARD, true) { true }
            oldTouch?.let { assertFalse(input.accepts(it)) }
            oldFrame?.let { assertEquals(0L, instrument.tryAcquire(it)) }
            val binding = checkNotNull(input.acquire(texture))
            val (sx, sy) = binding.scaleFrom(pane.preview, 400)
            assertEquals(1f to 1f, sx to sy)
            val live = checkNotNull(instrument.current)
            assertEquals(binding.displayId, live.displayId)
            assertEquals(pane.preview, live.width)
            val permit = instrument.tryAcquire(live)
            assertNotEquals(0L, permit)
            instrument.release(permit)
        }
        assertEquals(initial, size)
    }
}
