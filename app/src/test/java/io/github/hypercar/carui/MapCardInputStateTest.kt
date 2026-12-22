package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MapCardInputStateTest {
    @Test fun aCardTapCanJoinADoubleTapOnlyOnTheSameBindingAndScreenCycle() {
        val card = Any()
        val state = MapCardInputState()
        val page = CarTouchPage()
        state.bind(card, 44, 800, 400)
        val binding = checkNotNull(state.current)
        val first = MapPreview.CardGesture(binding, page.snapshot())
        val second = MapPreview.CardGesture(binding, page.snapshot())
        assertNotSame(first, second)
        assertTrue(first.sharesTarget(second))

        page.advanceScreenCycle()
        assertFalse(first.sharesTarget(MapPreview.CardGesture(binding, page.snapshot())))
        assertFalse(state.accepts(binding, first.page, page.snapshot()))
    }
    @Test fun autoEngineRebindInvalidatesWriteTicketsEvenWhenTheSameDisplayWasRetained() {
        for (layout in MapPresentation.entries) {
            val source = InstrumentMapSource()
            source.bind(12, 800, 480, layout, true) { true }
            val first = checkNotNull(source.current)
            source.renewProjection()
            val second = checkNotNull(source.current)
            assertNotEquals(first.generation, second.generation)
            assertEquals(0L, source.tryAcquire(first))
            assertEquals(layout, second.presentation)
            source.setPausedForLock(true)
            source.renewProjection()
            assertNull(source.current)
            source.setPausedForLock(false)
            assertEquals(0L, source.tryAcquire(second))
            source.clear()
            source.renewProjection()
            assertNull(source.current)
        }
    }

    @Test fun lockPauseRetiresCapturedFramesAndRepublishesOnlyTheLatestSurface() {
        val map = InstrumentMapSource()
        map.bind(2, 800, 400, MapPresentation.CARD, true) { true }
        val old = checkNotNull(map.current)
        map.setPausedForLock(true)
        assertNull(map.current)
        assertEquals(0L, map.tryAcquire(old))
        map.bind(2, 1600, 800, MapPresentation.FULLSCREEN, true) { false }
        assertNull(map.current)
        map.setPausedForLock(false)
        val restored = checkNotNull(map.current)
        assertEquals(MapPresentation.FULLSCREEN, restored.presentation)
        assertEquals(0L, map.tryAcquire(old))
        assertTrue(restored.generation > old.generation)
    }
    @Test fun fullscreenResetCanRecoverAfterFailureWithoutReusingTheRetiredBinding() {
        val map = InstrumentMapSource()
        map.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeAmap = true) { false }
        val original = checkNotNull(map.current)
        map.setFullscreenLayoutReady(false)
        assertNull(map.current)
        map.setFullscreenLayoutReady(false)
        map.setFullscreenLayoutReady(true)
        val restored = checkNotNull(map.current)
        assertEquals(original.displayId, restored.displayId)
        assertEquals(original.width, restored.width)
        assertEquals(original.height, restored.height)
        assertTrue(restored.generation > original.generation)
        assertEquals(0L, map.tryAcquire(original))

        map.clear()
        map.setFullscreenLayoutReady(true)
        assertNull(map.current)
    }

    @Test fun fullscreenMapDoesNotRequireACardAndSurvivesCardVisibilityChanges() {
        val instrument = InstrumentMapSource()
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeAmap = true) { false }
        val fullscreen = checkNotNull(instrument.current)
        instrument.cardVisibilityChanged { true }
        assertSame(fullscreen, instrument.current)
        assertEquals(44, fullscreen.displayId)
        assertEquals(1920, fullscreen.width)
        assertEquals(720, fullscreen.height)
    }

    @Test fun aRetainedDisplayGetsANewBindingAndStillRequiresVisibleCardOrFullscreen() {
        val instrument = InstrumentMapSource()
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeAmap = true) { false }
        val old = checkNotNull(instrument.current)
        instrument.clear()
        instrument.bind(44, 1782, 701, MapPresentation.CARD, nativeAmap = true) { false }
        assertNull(instrument.current)
        instrument.bind(44, 1782, 701, MapPresentation.CARD, nativeAmap = true) { true }
        assertTrue(checkNotNull(instrument.current).generation > old.generation)
        assertEquals(0L, instrument.tryAcquire(old))
        instrument.cardVisibilityChanged { true }
        assertNull(instrument.current)
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeAmap = false) { false }
        assertNull(instrument.current)
    }

    @Test fun inputIsBoundToTheActualCardTexture() {
        val state = MapCardInputState()
        val card = Any()
        state.bind(card, 44, 1782, 701)
        assertNotNull(state.acquire(card))
        assertNull(state.acquire(Any()))
    }

    @Test fun fullscreenOrDisconnectInvalidatesQueuedCardEvents() {
        val state = MapCardInputState()
        val card = Any()
        state.bind(card, 44, 1782, 701)
        val gesture = state.acquire(card)!!
        state.clear()
        assertFalse(state.accepts(gesture))
        assertNull(state.acquire(card))
    }

    @Test fun movingTheSameMapCardRetiresQueuedInputUntilTheNextDown() {
        val state = MapCardInputState()
        val page = CarTouchPage()
        val card = Any()
        state.bind(card, 44, 1782, 701)
        val binding = checkNotNull(state.acquire(card))
        val oldDown = page.snapshot()

        assertTrue(state.accepts(binding, oldDown, page.snapshot()))
        assertTrue(page.invalidateHomeLayout())
        val nextDown = page.snapshot()
        assertSame(binding, state.acquire(card))
        assertFalse(state.accepts(binding, oldDown, nextDown))
        assertTrue(state.accepts(binding, nextDown, nextDown))
        page.showMap(true)
        assertFalse(state.accepts(binding, nextDown, page.snapshot()))
        assertFalse(state.accepts(binding, page.snapshot(), page.snapshot()))
    }

    @Test fun returningToSameDisplayAndTextureCannotReviveOldGesture() {
        val state = MapCardInputState()
        val card = Any()
        state.bind(card, 44, 1782, 701)
        val old = state.acquire(card)!!
        state.clear()
        state.bind(card, 44, 1782, 701)
        assertFalse(state.accepts(old))
        assertTrue(state.accepts(state.acquire(card)!!))
    }

    @Test fun changingSizeOrProviderInvalidatesPreviousInputBinding() {
        val state = MapCardInputState()
        val card = Any()
        state.bind(card, 44, 1782, 701)
        val old = state.acquire(card)!!
        state.bind(card, 45, 1920, 720)
        assertFalse(state.accepts(old))
        assertEquals(45, state.acquire(card)!!.displayId)
    }

    @Test fun instrumentSamplesCannotRetargetToAnIdenticalReboundCard() {
        val state = InstrumentMapSource()
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeAmap = true) { true }
        val captured = checkNotNull(state.current)
        state.clear()
        assertEquals(0L, state.tryAcquire(captured))
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeAmap = true) { true }
        val second = checkNotNull(state.current)
        assertTrue(captured.generation > 0 && second.generation > captured.generation)
        assertEquals(0L, state.tryAcquire(captured))
        val permit = state.tryAcquire(second)
        assertNotEquals(0L, permit)
        state.release(permit)
    }

    @Test fun publishingAReplacementWaitsOnlyForTheFirstWritePermit() {
        val state = InstrumentMapSource()
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeAmap = true) { true }
        val first = checkNotNull(state.current)
        val permit = state.tryAcquire(first)
        assertNotEquals(0L, permit)
        val entering = CountDownLatch(1)
        val published = CountDownLatch(1)
        val publisher = Thread {
            entering.countDown()
            state.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeAmap = true) { false }
            published.countDown()
        }
        try {
            publisher.start()
            assertTrue(entering.await(2, TimeUnit.SECONDS))
            assertFalse(published.await(100, TimeUnit.MILLISECONDS))
            assertSame(first, state.current)
        } finally {
            state.release(permit)
            publisher.join(2_000)
        }
        assertTrue(published.await(2, TimeUnit.SECONDS))
        assertEquals(MapPresentation.FULLSCREEN, state.current?.presentation)
        assertEquals(0L, state.tryAcquire(first))
    }

    @Test fun coordinateScaleUsesCardPixelsIndependentlyOfHomeDensityOrPosition() {
        val binding = MapCardInputState.Binding(Any(), 44, 1782, 701)
        assertEquals(1f to 1f, binding.scaleFrom(1782, 701))
        val (sx, sy) = binding.scaleFrom(891, 351)
        assertEquals(891f, 445.5f * sx, 0.001f)
        assertEquals(350.5f, 175.5f * sy, 0.001f)
    }
}
