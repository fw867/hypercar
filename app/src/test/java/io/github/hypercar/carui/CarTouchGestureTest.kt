package io.github.hypercar.carui

import android.view.MotionEvent
import io.github.hypercar.spike.sendIfMapCardLayoutCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

class CarTouchGestureTest {
    private fun frame(action: Int) = requireNotNull(CarTouchFrame.fromNative(action, intArrayOf(0, 30, 90)))

    @Test fun pageChangesCancelTheOriginalTargetAndRouteFreshGesturesToTheVisiblePage() {
        val page = CarTouchPage()
        val gesture = CarTouchGesture()
        val events = mutableListOf<Pair<Boolean, Int>>()
        fun dispatch(stamp: CarTouchPage.Stamp, action: Int) {
            val grant = CarTouchGesture.Grant(1, 0, stamp)
            gesture.dispatch(frame(action), grant, stamp == page.snapshot()) {
                CarTouchGesture.Target({ stamp == page.snapshot() }, { events += stamp.map to it.masked })
            }
        }
        val home = page.snapshot()
        dispatch(home, MotionEvent.ACTION_DOWN)
        page.showMap(true)
        gesture.cancelIfRetired()
        val map = page.snapshot()
        dispatch(home, MotionEvent.ACTION_UP)
        dispatch(map, MotionEvent.ACTION_DOWN)
        page.showMap(false)
        gesture.cancelIfRetired()
        dispatch(map, MotionEvent.ACTION_UP)
        dispatch(page.snapshot(), MotionEvent.ACTION_DOWN)
        dispatch(page.snapshot(), MotionEvent.ACTION_UP)
        assertEquals(listOf(
            false to MotionEvent.ACTION_DOWN, false to MotionEvent.ACTION_CANCEL,
            true to MotionEvent.ACTION_DOWN, true to MotionEvent.ACTION_CANCEL,
            false to MotionEvent.ACTION_DOWN, false to MotionEvent.ACTION_UP,
        ), events)
    }

    @Test fun staleUpAfterRoundTripAndUnlockDoesNotCancelNewDownWithTheSameGrant() {
        val page = CarTouchPage()
        val gesture = CarTouchGesture()
        val events = mutableListOf<Int>()
        val original = page.snapshot()
        fun dispatch(action: Int, stamp: CarTouchPage.Stamp) {
            gesture.dispatch(frame(action), CarTouchGesture.Grant(1, 11, stamp), page.snapshot() == stamp) {
                CarTouchGesture.Target({ page.snapshot() == stamp }, { events += it.masked })
            }
        }
        dispatch(MotionEvent.ACTION_DOWN, original)
        page.showMap(true)
        page.advanceScreenCycle()
        page.showMap(false)
        page.advanceScreenCycle()
        val replacement = page.snapshot()
        dispatch(MotionEvent.ACTION_DOWN, replacement)
        dispatch(MotionEvent.ACTION_UP, original)
        dispatch(MotionEvent.ACTION_UP, replacement)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events)
    }

    @Test fun lockAdvancesTheInputEpochWhileTheShellIsStillHoldingThePageLock() {
        val page = CarTouchPage()
        page.showMap(true)
        val previous = page.snapshot()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            page.dispatch(previous) { entered.countDown(); release.await() }
        }
        try {
            assertTrue(entered.await(2, SECONDS))
            val lock = FutureTask { page.advanceScreenCycle() }
            thread(isDaemon = true) { lock.run() }
            lock.get(2, SECONDS)
            assertTrue(page.snapshot().map)
            assertFalse(previous == page.snapshot())
            assertFalse(sendIfMapCardLayoutCurrent({ page.snapshot() == previous }) { true })
        } finally {
            release.countDown()
            worker.join(2_000)
        }
    }

    @Test fun takesAndReturnsWhileDownAndUpAreWaitingOnMain() {
        val gesture = CarTouchGesture()
        val page = CarTouchPage().snapshot()
        var current = CarTouchGesture.Grant(1, 11, page)
        val old = current
        val events = mutableListOf<Int>()
        val target = { CarTouchGesture.Target({ true }, { events += it.masked }) }
        val queue = listOf<() -> Unit>(
            { gesture.dispatch(frame(MotionEvent.ACTION_DOWN), old, old == current, target) },
            { gesture.dispatch(frame(MotionEvent.ACTION_UP), old, old == current, target) },
        )
        current = CarTouchGesture.Grant(1, 13, page)
        queue.forEach { it() }
        assertEquals(emptyList<Int>(), events)

        gesture.dispatch(frame(MotionEvent.ACTION_DOWN), current, true, target)
        gesture.dispatch(frame(MotionEvent.ACTION_CANCEL), old, false, target)
        gesture.dispatch(frame(MotionEvent.ACTION_UP), current, true, target)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events)
    }

    @Test fun roundTripToSamePageStillCancelsTheOriginalGesture() {
        val page = CarTouchPage()
        val original = page.snapshot()
        val gesture = CarTouchGesture()
        val events = mutableListOf<Int>()
        val target = { CarTouchGesture.Target({ page.snapshot() == original }, { events += it.masked }) }

        gesture.dispatch(frame(MotionEvent.ACTION_DOWN), target)
        page.showMap(true)
        page.showMap(false)
        gesture.dispatch(frame(MotionEvent.ACTION_UP), target)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
    }

    @Test fun lateHomeLayoutCancellationDoesNotCancelTheReplacementGesture() {
        val page = CarTouchPage()
        val gesture = CarTouchGesture()
        val events = mutableListOf<Int>()
        fun target(): CarTouchGesture.Target {
            val stamp = page.snapshot()
            return CarTouchGesture.Target({ page.snapshot() == stamp }, { events += it.masked })
        }
        gesture.dispatch(frame(MotionEvent.ACTION_DOWN), ::target)
        assertTrue(page.invalidateHomeLayout())
        gesture.dispatch(frame(MotionEvent.ACTION_DOWN), ::target)
        gesture.cancelIfRetired()
        gesture.dispatch(frame(MotionEvent.ACTION_UP), ::target)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events)
    }

    @Test fun leavingMapDropsQueuedUpBeforeCancellingTheInjectedDown() {
        val page = CarTouchPage()
        page.showMap(true)
        val map = page.snapshot()
        val events = mutableListOf<Int>()
        page.dispatch(map) { events += MotionEvent.ACTION_DOWN }
        val queuedUp = { page.dispatch(map) { events += MotionEvent.ACTION_UP } }

        page.showMap(false)
        queuedUp()
        events += MotionEvent.ACTION_CANCEL
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
    }

    @Test fun homeLayoutChangeFencesOldTapsWithoutRetiringFullscreenMapInput() {
        val page = CarTouchPage()
        val home = page.snapshot()
        assertTrue(page.invalidateHomeLayout())
        val newHome = page.snapshot()
        assertFalse(newHome.map)
        val events = mutableListOf<String>()
        page.dispatch(home) { events += "old home" }
        page.dispatch(newHome) { events += "new home" }
        page.showMap(true)
        val map = page.snapshot()
        assertFalse(page.invalidateHomeLayout())
        page.dispatch(map) { events += "fullscreen map" }
        assertEquals(listOf("new home", "fullscreen map"), events)
    }

    @Test fun homeLayoutChangeDoesNotWaitForFullscreenInjection() {
        val page = CarTouchPage()
        page.showMap(true)
        val injecting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mapWorker = thread(isDaemon = true) {
            page.dispatch(page.snapshot()) {
                injecting.countDown()
                release.await()
            }
        }
        try {
            assertTrue(injecting.await(2, SECONDS))
            val changed = FutureTask { page.invalidateHomeLayout() }
            thread(isDaemon = true) { changed.run() }
            assertFalse(changed.get(2, SECONDS))
        } finally {
            release.countDown()
            mapWorker.join(2_000)
        }
    }

    @Test fun shellRechecksTheLayoutForAnUpThatWasAlreadyDispatched() {
        val page = CarTouchPage()
        val old = page.snapshot()
        val shellLock = Any()
        val submitted = CountDownLatch(1)
        val injected = mutableListOf<Int>()
        val pending = FutureTask {
            val current = { page.snapshot() == old }
            check(current())
            submitted.countDown()
            synchronized(shellLock) {
                sendIfMapCardLayoutCurrent(current) { injected += MotionEvent.ACTION_UP; true }
            }
        }
        synchronized(shellLock) {
            thread(isDaemon = true) { pending.run() }
            assertTrue(submitted.await(2, SECONDS))
            assertTrue(page.invalidateHomeLayout())
        }
        assertFalse(pending.get(2, SECONDS))
        assertTrue(injected.isEmpty())
        val replacement = page.snapshot()
        assertTrue(sendIfMapCardLayoutCurrent({ page.snapshot() == replacement }) {
            injected += MotionEvent.ACTION_DOWN
            true
        })
        assertEquals(listOf(MotionEvent.ACTION_DOWN), injected)
    }

    @Test fun singleFingerCancellationStaysOnThePageThatReceivedDown() {
        for ((origin, replacement) in listOf("home" to "map", "map" to "home")) {
            var visible = origin
            val events = mutableListOf<Triple<String, Int, Int>>()
            val gesture = CarTouchGesture()
            fun dispatch(action: Int, x: Int) {
                val frame = requireNotNull(CarTouchFrame.fromNative(action, intArrayOf(0, x, 90)))
                gesture.dispatch(frame) {
                    val page = visible
                    CarTouchGesture.Target(
                        isCurrent = { visible == page },
                        send = { events += Triple(page, it.masked, it.x) },
                    )
                }
            }

            dispatch(MotionEvent.ACTION_DOWN, 30)
            dispatch(MotionEvent.ACTION_MOVE, 35)
            visible = replacement
            dispatch(MotionEvent.ACTION_CANCEL, 80)
            dispatch(MotionEvent.ACTION_UP, 80)
            dispatch(MotionEvent.ACTION_DOWN, 81)
            dispatch(MotionEvent.ACTION_UP, 82)
            assertEquals(listOf(
                Triple(origin, MotionEvent.ACTION_DOWN, 30),
                Triple(origin, MotionEvent.ACTION_MOVE, 35),
                Triple(origin, MotionEvent.ACTION_CANCEL, 35),
                Triple(replacement, MotionEvent.ACTION_DOWN, 81),
                Triple(replacement, MotionEvent.ACTION_UP, 82),
            ), events)
        }
    }
}
