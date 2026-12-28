package io.github.hypercar.carui

import android.view.MotionEvent
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MapCardInputStateTest {
    @Test fun lostTaskRejectsPendingTextureEvenIfTheSameMapReturns() {
        var current = true
        val access = MapTaskAccess { current }
        access.confirm()
        assertTrue(access.verifyTask(7, 1, 2))
        assertEquals(Long.MIN_VALUE, access.frameFloorNs)
        assertFalse(access.verifyTask(0, 4, 5))
        assertFalse(access.verifyTask(7, 3, 6))
        assertTrue(access.verifyTask(7, 7, 8))
        assertEquals(8L, access.frameFloorNs)
        assertTrue(access.verifyTask(7, 9, 10))
        assertEquals(8L, access.frameFloorNs)
        assertTrue(access.verifyTask(8, 11, 12))
        assertEquals(12L, access.frameFloorNs)
        assertFalse(access.verifyTask(8, 13, 121_000_013))
        current = false
        assertFalse(access.verifyTask(8, 122_000_000, 123_000_000))
        assertEquals(121_000_013L, access.frameFloorNs)
    }

    @Test fun keyboardHintToleratesJitterButNotDragPinchOrCancellation() {
        val state = MapCardInputState()
        state.bind(Any(), 44, 800, 400)
        fun tap(action: Int, moveX: Float, upX: Float, pointers: Int = 1): Boolean {
            val gesture = MapPreview.CardGesture(checkNotNull(state.current), CarTouchPage().snapshot())
            gesture.trackTap(MotionEvent.ACTION_DOWN, 100f, 50f, 1)
            gesture.trackTap(action, moveX, 47f, pointers)
            gesture.trackTap(MotionEvent.ACTION_UP, upX, 50f, 1)
            return gesture.tap
        }
        assertTrue(tap(MotionEvent.ACTION_MOVE, 103f, 100f))
        assertTrue(tap(MotionEvent.ACTION_MOVE, 90f, 110f))
        assertFalse(tap(MotionEvent.ACTION_MOVE, 111f, 100f))
        assertFalse(tap(MotionEvent.ACTION_MOVE, 101f, 89f))
        assertFalse(tap(MotionEvent.ACTION_POINTER_DOWN, 100f, 100f, 2))
        assertFalse(tap(MotionEvent.ACTION_MOVE, 100f, 100f, 2))
        assertFalse(tap(MotionEvent.ACTION_CANCEL, 100f, 100f))
    }

    @Test fun cardGesturesAreBoundToOneScreenCycle() {
        val card = Any()
        val state = MapCardInputState()
        val page = CarTouchPage()
        state.bind(card, 44, 800, 400)
        val binding = checkNotNull(state.current)
        val first = MapPreview.CardGesture(binding, page.snapshot())
        val second = MapPreview.CardGesture(binding, page.snapshot())
        assertNotSame(first, second)
        assertTrue(state.accepts(binding, first.page, page.snapshot()))

        page.advanceScreenCycle()
        assertFalse(state.accepts(binding, second.page, page.snapshot()))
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

    @Test fun baiduOnlySharesConfirmedAuthorizedMapSurfacesAndRetiresOldWrites() {
        val source = InstrumentMapSource()
        var live = true
        val access = MapTaskAccess { live }
        fun bind(id: Int, mode: MapPresentation, ticket: MapTaskAccess?, visible: Boolean = true) {
            source.bind(id, 800, 480, mode, true, MapProvider.BAIDU, ticket) { visible }
        }
        bind(0, MapPresentation.CARD, access)
        assertNull(source.current)
        bind(8, MapPresentation.CARD, null)
        assertNull(source.current)
        bind(8, MapPresentation.CARD, access, visible = false)
        assertNull(source.current)
        bind(8, MapPresentation.CARD, access)
        val card = checkNotNull(source.current)
        assertFalse(card.gpuAllowed)
        access.confirm()
        assertTrue(card.gpuAllowed)
        bind(8, MapPresentation.FULLSCREEN, MapTaskAccess { live }, visible = false)
        val full = checkNotNull(source.current)
        assertEquals(0L, source.tryAcquire(card))
        assertFalse(full.gpuAllowed)
        assertFalse(full.hasGuidancePanel)
        checkNotNull(full.baidu).confirm()
        source.renewProjection()
        assertNull(source.current)
        val next = MapTaskAccess { live }
        bind(8, MapPresentation.FULLSCREEN, next, visible = false)
        val rebound = checkNotNull(source.current)
        assertEquals(MapProvider.BAIDU, rebound.provider)
        assertFalse(rebound.gpuAllowed)
        next.confirm()
        assertTrue(rebound.gpuAllowed)
        assertEquals(0L, source.tryAcquire(full))
        val stamp = source.tryAcquire(rebound)
        assertTrue(stamp != 0L)
        source.release(stamp)
        live = false
        assertFalse(rebound.gpuAllowed)
        assertEquals(0L, source.tryAcquire(rebound))
        source.bind(8, 800, 480, MapPresentation.FULLSCREEN, true, MapProvider.AMAP) { false }
        assertTrue(checkNotNull(source.current).hasGuidancePanel)
        assertEquals(0L, source.tryAcquire(rebound))
    }

    @Test fun lockedBaiduCardReplacementRetiresTaskCheckBeforeDeferredLayout() {
        for (resize in listOf(false, true)) {
            val source = InstrumentMapSource()
            var observer = Job()
            val cards = MapCardTargets<Any>(source) { observer.cancel() }
            val first = checkNotNull(cards.show(Any(), 700, 400, resize = false))
            assertTrue(cards.install(first))
            val visible = cards.outputVisibility(MapPresentation.CARD)
            val firstJob = observer
            val old = MapTaskAccess { firstJob.isActive && visible() }
            source.bind(8, 700, 400, MapPresentation.CARD, true, MapProvider.BAIDU, old, cardVisible = visible)
            val original = checkNotNull(source.current)
            source.setPausedForLock(true)
            val texture = if (resize) first.texture else Any()
            val skipped = checkNotNull(cards.show(texture, 610, 400, resize))
            // UI visibility changes before the worker can acquire the map lock.
            assertFalse(old.current())
            old.confirm()
            assertFalse(old.confirmed)
            val next = checkNotNull(cards.show(texture, 600, 400, resize = true))
            assertFalse(cards.install(skipped))
            assertTrue(firstJob.isActive)
            assertTrue(cards.install(next))
            assertTrue(firstJob.isCancelled)
            source.setPausedForLock(false)
            assertNull(source.current)

            observer = Job()
            val nextVisible = cards.outputVisibility(MapPresentation.CARD)
            val fresh = MapTaskAccess { observer.isActive && nextVisible() }
            source.bind(8, 600, 400, MapPresentation.CARD, true, MapProvider.BAIDU, fresh, cardVisible = nextVisible)
            fresh.confirm()
            if (!resize) assertFalse(cards.retire(first.texture))
            assertTrue(checkNotNull(source.current).gpuAllowed)
            assertEquals(0L, source.tryAcquire(original))
            assertTrue(cards.retire(texture))
            assertTrue(observer.isCancelled)
            assertFalse(fresh.current())
        }
    }

    @Test fun oneStaticFrameAndAnOnTimeWindowRestoreOnlyTheRebuiltBaiduBinding() {
        val source = InstrumentMapSource()
        val cards = MapCardTargets<Any>(source)
        val texture = Any()
        fun attach(width: Int): MapTaskAccess {
            val target = checkNotNull(cards.show(texture, width, 400, resize = cards.visible != null))
            assertTrue(cards.install(target))
            val visible = cards.outputVisibility(MapPresentation.CARD)
            val access = MapTaskAccess(visible)
            source.bind(8, width, 400, MapPresentation.CARD, true, MapProvider.BAIDU, access, cardVisible = visible)
            return access
        }
        val previous = attach(700)
        val old = checkNotNull(source.current)
        source.setPausedForLock(true)
        val recovery = MapLockRecovery(initiallyBlocked = true)
        assertTrue(recovery.observe(1_000, false, true, null, null))
        val next = attach(600)
        recovery.invalidateEvidence(sameDisplayAndCycle = true, cardAttachedAt = 1_600, baiduCard = true)
        val card = checkNotNull(cards.frameTarget(texture))
        assertTrue(card.frames.record(1_700) { 0L })
        assertTrue(recovery.observe(3_700, false, true, card.lastFrameAtMs, null))
        assertNull(source.current)
        previous.confirm()
        assertFalse(previous.confirmed)
        next.confirm()
        val window = MapLockRecovery.Sample(2_200, MapLockRecovery.Window.MAP, 3_700)
        val paused = recovery.observe(4_200, false, true, card.lastFrameAtMs, window)
        source.setPausedForLock(paused)
        val binding = checkNotNull(source.current)
        assertSame(next, binding.baidu)
        assertTrue(binding.gpuAllowed)
        assertEquals(0L, source.tryAcquire(old))
        val permit = source.tryAcquire(binding)
        assertNotEquals(0L, permit)
        source.release(permit)
    }

    @Test fun baiduFullscreenCheckDoesNotDependOnTheHiddenCardTexture() {
        val cards = MapCardTargets<Any>(InstrumentMapSource())
        val first = checkNotNull(cards.show(Any(), 700, 400, resize = false))
        assertTrue(cards.install(first))
        val fullscreen = MapTaskAccess(cards.outputVisibility(MapPresentation.FULLSCREEN))
        val card = MapTaskAccess(cards.outputVisibility(MapPresentation.CARD))
        val next = checkNotNull(cards.show(Any(), 600, 400, resize = false))
        assertTrue(cards.install(next))
        cards.hide(next.texture)
        assertTrue(cards.retire(next.texture))
        card.confirm()
        fullscreen.confirm()
        assertFalse(card.confirmed)
        assertTrue(fullscreen.confirmed)
    }

    @Test fun ordinaryMapLayoutsNeedFreshTaskProofBeforeSharingTheTexture() {
        for (provider in listOf(MapProvider.GOOGLE, MapProvider.YANDEX)) {
            val source = InstrumentMapSource()
            var visible = true
            val access = MapTaskAccess { visible }
            source.bind(8, 800, 400, MapPresentation.CARD, false, provider, access) { visible }
            val binding = checkNotNull(source.current)
            assertNull(binding.baidu)
            assertFalse(binding.gpuAllowed)
            access.confirm()
            assertTrue(binding.gpuAllowed)
            visible = false
            assertFalse(binding.authorized)
            source.renewProjection()
            assertNull(source.current)
            assertEquals(0L, source.tryAcquire(binding))
        }
    }

    @Test fun baiduReusedDisplayDoesNotInheritAnOutstandingTaskCheckAcrossReconnectOrLock() {
        val source = InstrumentMapSource()
        for (layout in MapPresentation.entries) {
            var engine = 10
            val oldAccess = MapTaskAccess { engine == 10 }
            source.bind(8, 1200, 480, layout, true, MapProvider.BAIDU, oldAccess) { true }
            val old = checkNotNull(source.current)
            source.setPausedForLock(true)
            source.renewProjection()
            engine++
            source.setPausedForLock(false)
            source.setFullscreenLayoutReady(true)
            assertNull(source.current)
            val newAccess = MapTaskAccess { engine == 11 }
            source.bind(8, 1200, 480, layout, true, MapProvider.BAIDU, newAccess) { true }
            val live = checkNotNull(source.current)
            oldAccess.confirm()
            assertFalse(oldAccess.confirmed)
            assertFalse(live.gpuAllowed)
            assertEquals(0L, source.tryAcquire(old))
            newAccess.confirm()
            assertTrue(live.gpuAllowed)
            assertNotEquals(old.generation, live.generation)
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
        map.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeLayout = true) { false }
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
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeLayout = true) { false }
        val fullscreen = checkNotNull(instrument.current)
        instrument.cardVisibilityChanged { true }
        assertSame(fullscreen, instrument.current)
        assertEquals(44, fullscreen.displayId)
        assertEquals(1920, fullscreen.width)
        assertEquals(720, fullscreen.height)
    }

    @Test fun aRetainedDisplayGetsANewBindingAndStillRequiresVisibleCardOrFullscreen() {
        val instrument = InstrumentMapSource()
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeLayout = true) { false }
        val old = checkNotNull(instrument.current)
        instrument.clear()
        instrument.bind(44, 1782, 701, MapPresentation.CARD, nativeLayout = true) { false }
        assertNull(instrument.current)
        instrument.bind(44, 1782, 701, MapPresentation.CARD, nativeLayout = true) { true }
        assertTrue(checkNotNull(instrument.current).generation > old.generation)
        assertEquals(0L, instrument.tryAcquire(old))
        instrument.cardVisibilityChanged { true }
        assertNull(instrument.current)
        instrument.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeLayout = false) { false }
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
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeLayout = true) { true }
        val captured = checkNotNull(state.current)
        state.clear()
        assertEquals(0L, state.tryAcquire(captured))
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeLayout = true) { true }
        val second = checkNotNull(state.current)
        assertTrue(captured.generation > 0 && second.generation > captured.generation)
        assertEquals(0L, state.tryAcquire(captured))
        val permit = state.tryAcquire(second)
        assertNotEquals(0L, permit)
        state.release(permit)
    }

    @Test fun publishingAReplacementWaitsOnlyForTheFirstWritePermit() {
        val state = InstrumentMapSource()
        state.bind(44, 1782, 701, MapPresentation.CARD, nativeLayout = true) { true }
        val first = checkNotNull(state.current)
        val permit = state.tryAcquire(first)
        assertNotEquals(0L, permit)
        val entering = CountDownLatch(1)
        val published = CountDownLatch(1)
        val publisher = Thread {
            entering.countDown()
            state.bind(44, 1920, 720, MapPresentation.FULLSCREEN, nativeLayout = true) { false }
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
