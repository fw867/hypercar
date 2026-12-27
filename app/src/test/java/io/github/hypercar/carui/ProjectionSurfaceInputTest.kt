package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class ProjectionSurfaceInputTest {
    private data class Viewport(val texture: Int, val width: Int)
    private val events = mutableListOf<String>()
    private val input = ProjectionSurfaceInput<Viewport> { id, frame, time ->
        events.add("$id:${frame.action}@${frame.x},${frame.y}/$time")
    }
    private fun touch(viewport: Viewport, id: Int, action: Int, x: Int, y: Int, time: Long) =
        input.touch(viewport, id, requireNotNull(CarTouchFrame.fromNative(action, intArrayOf(0, x, y))), time)

    @Test fun firstSwitchIsImmediateButRapidReversalsOnlyResizeTheLastLiveView() {
        val panes = ProjectionPaneChanges()
        val pending = mutableListOf<Pair<Long, Viewport>>()
        fun show(at: Long, card: Boolean) {
            val view = Viewport(pending.size, if (card) 1108 else 2708)
            input.replace(null)
            input.replace(view)
            pending += (at + panes.settleMillis(card, at)) to view
        }
        show(0, false)
        show(400, true)
        assertEquals(listOf(0L, 400L), pending.map { it.first })
        show(800, false)
        show(1200, true)
        show(1600, false)
        assertTrue(pending[2].first > 1200L && pending[3].first > 1600L)
        assertEquals(listOf(4), pending.filter { input.desired === it.second }.map { it.second.texture })
        show(3000, true)
        assertEquals(3000L, pending.last().first)
    }

    @Test fun resizeCancelsOldDragBeforeReplacementAndRequiresFreshDown() {
        val old = Viewport(1, 600)
        val resized = old.copy(width = 900)
        assertTrue(input.replace(old))
        touch(old, 7, 0, 100, 200, 11)
        assertFalse(input.replace(old.copy()))
        touch(old, 7, 2, 130, 210, 11)
        assertTrue(input.replace(resized))
        events.add("resize")
        touch(old, 7, 2, 150, 250, 11)
        touch(resized, 7, 1, 190, 290, 11)
        touch(resized, 7, 0, 300, 400, 12)
        touch(resized, 7, 1, 190, 290, 11)
        touch(resized, 7, 1, 300, 400, 12)
        assertEquals(listOf("7:0@100,200/11", "7:2@130,210/11", "7:3@130,210/11", "resize",
            "7:0@300,400/12", "7:1@300,400/12"), events)
    }

    @Test fun detachCancelsOnOriginalDisplayAndStaleEventsCannotReachReplacement() {
        val old = Viewport(1, 600)
        val fresh = Viewport(2, 600)
        input.replace(old)
        touch(old, 7, 0, 10, 20, 10)
        input.replace(null)
        events.add("detach")
        input.replace(fresh)
        touch(fresh, 9, 2, 13, 20, 10)
        touch(fresh, 9, 0, 30, 40, 20)
        touch(old, 7, 1, 10, 20, 10)
        input.cancel()
        touch(fresh, 9, 1, 30, 40, 20)
        assertEquals(listOf("7:0@10,20/10", "7:3@10,20/10", "detach", "9:0@30,40/20",
            "9:3@30,40/20"), events)
    }

    @Test fun sessionResetRejectsOldTouchesBeforeTheViewDisposesButCanCancelTheGesture() {
        var session = 41L
        val oldSession = session
        val sent = mutableListOf<Int>()
        val card = ProjectionSurfaceInput<Viewport>(active = { session == oldSession }) { _, frame, _ ->
            sent.add(frame.masked)
        }
        val original = Viewport(1, 600)
        assertTrue(card.replace(original))
        val down = requireNotNull(CarTouchFrame.fromNative(0, intArrayOf(0, 10, 20)))
        card.touch(original, 7, down, 10)
        session++
        assertFalse(card.replace(Viewport(2, 600)))
        card.touch(original, 7, requireNotNull(CarTouchFrame.fromNative(2, intArrayOf(0, 30, 40))), 10)
        card.touch(original, 7, down, 11)
        assertTrue(card.replace(null))
        assertEquals(listOf(0, 3), sent)
    }

    @Test fun aRetiredViewCannotClaimAReplacementTextureOrDetachTheNewCard() {
        val detached = mutableListOf<Any>()
        val views = ProjectionViewBindings<Any> { detached.add(it) }
        val oldA = views.bind()
        val a1 = Any()
        val b = Any()
        val a2 = Any()
        assertTrue(oldA.attach(a1))
        val middle = views.bind()
        assertTrue(middle.attach(b))
        val newA = views.bind()
        assertTrue(newA.attach(a2))

        assertFalse(oldA.attach(a1))
        assertFalse(middle.owns(b))
        oldA.detach(a1)
        middle.release()
        assertTrue(newA.owns(a2))
        assertEquals(listOf(a1, b), detached)

        newA.release()
        assertFalse(newA.attach(a2))
        assertEquals(listOf(a1, b, a2), detached)
    }

    @Test fun aHandoffKeepsTheOldProducerUntilTheNewViewCanTakeOver() {
        val retired = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { retired.add(it) }
        val fullscreen = Any()
        val card = Any()
        handoff.prepare(fullscreen)
        assertTrue(handoff.isPending(fullscreen))
        assertFalse(handoff.retainOnDestroy(card))
        assertTrue(handoff.retainOnDestroy(fullscreen))
        assertTrue(retired.isEmpty())
        handoff.finish()
        handoff.finish()
        assertEquals(listOf(fullscreen), retired)
        assertFalse(handoff.retainOnDestroy(fullscreen))
        handoff.prepare(card)
        handoff.finish()
        assertFalse(handoff.retainOnDestroy(card))
        assertEquals(listOf(fullscreen), retired)
    }

    @Test fun liftingFirstPointerThenReplacingSurfaceCancelsOnlyTheRemainingPointer() {
        val old = Viewport(1, 600)
        input.replace(old)
        touch(old, 7, 0, 10, 20, 10)
        val points = intArrayOf(0, 11, 21, 1, 80, 90)
        input.touch(old, 7, requireNotNull(CarTouchFrame.fromNative(261, points)), 10)
        val lifted = requireNotNull(CarTouchFrame.fromNative(6, points))
        assertEquals(2, lifted.pointerCount)
        assertEquals(1, lifted.cancelAfter()?.pointerCount)
        input.touch(old, 7, lifted, 10)
        input.replace(old.copy(texture = 2))
        assertEquals(listOf("7:0@10,20/10", "7:261@80,90/10", "7:6@11,21/10", "7:3@80,90/10"), events)
        assertNull(CarTouchFrame.fromNative(517, points))
        assertNull(CarTouchFrame.fromNative(2, intArrayOf(0, 11, 21, 0, 80, 90)))
    }

    @Test fun rapidPaneSwitchRetainsInFlightSurfaceUntilItsSuccessorTakesOver() {
        val released = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { released.add(it) }
        val card = Any()
        val fullscreen = Any()
        handoff.prepare(card)
        assertTrue(handoff.retainOnDestroy(card))
        handoff.prepare(fullscreen)
        assertTrue(handoff.retainOnDestroy(fullscreen))
        handoff.prepare(fullscreen)
        handoff.finish(keep = fullscreen)
        assertEquals(listOf(card), released)
        assertFalse(handoff.retainOnDestroy(card))
        assertTrue(handoff.isPending(fullscreen))
        handoff.finish(keep = Any())
        handoff.finish()
        assertEquals(listOf(card, fullscreen), released)
    }

    @Test fun failedOrSupersededBinderUpdatesDoNotKeepRetiredTexturesOrReleaseTheProducer() {
        val released = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { released.add(it) }
        val first = Any()
        handoff.finish(keep = first)
        handoff.prepare(first)
        assertTrue(handoff.retainOnDestroy(first))
        repeat(50) { index ->
            val failed = Any()
            handoff.beginUpdate(failed)
            handoff.prepareIfUpdating(failed)
            if (index % 2 == 0) assertTrue(handoff.retainOnDestroy(failed))
            handoff.endUpdate(failed)
            assertFalse(handoff.retainOnDestroy(failed))
            assertEquals(index % 2 == 0, failed in released)
            assertTrue(handoff.isPending(first))
        }
        handoff.beginUpdate(first)
        handoff.endUpdate(first)
        assertFalse(first in released)
        handoff.finish(keep = Any())
        handoff.finish()
        assertEquals(26, released.size)
        assertEquals(first, released.last())
    }

    @Test fun hidingDuringFirstOpenRetainsOnlyUntilDetachAndDoesNotBlockReopening() {
        for (published in listOf(false, true)) {
            val released = mutableListOf<Any>()
            val handoff = ProjectionSurfaceHandoff<Any> { released += it }
            val launch = ProjectionLaunchGuard()
            val first = Viewport(1, 600)
            assertTrue(input.replace(first))
            handoff.beginUpdate(first)
            if (published) handoff.finish(keep = first)
            assertFalse(handoff.holdForHide(first))
            val hidden = input.hide()
            assertTrue(handoff.retainOnDestroy(first))
            if (!published) handoff.finish(keep = first)
            assertFalse(handoff.canObserve(first, null))
            launch.onResult(false, true, false, handoff.canObserve(first, null))
            assertFalse(launch.blocked)
            handoff.endUpdate(first)
            assertTrue(released.isEmpty())
            assertTrue(input.stillHidden(hidden))
            handoff.finish()
            handoff.finish()
            assertEquals(listOf(first), released)
            assertFalse(handoff.retainOnDestroy(first))
        }
    }

    @Test fun disposalBeforeTheDelayedShowReleasesOnlyDestroyedTextures() {
        val released = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { released += it }
        val first = Any()
        val next = Any()
        assertFalse(handoff.holdForHide(first))
        assertTrue(handoff.retainOnDestroy(first))
        assertFalse(handoff.holdForHide(next))
        handoff.finish()
        assertFalse(handoff.retainOnDestroy(next))
        assertEquals(listOf(first), released)
    }

    @Test fun remountAndSecondHideRetireOldCleanupEvenWhenBothViewsAreGone() {
        val released = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { released += it }
        val old = Viewport(1, 600)
        val next = Viewport(2, 900)
        input.replace(old)
        handoff.finish(keep = old)
        handoff.beginUpdate(old)
        assertFalse(handoff.holdForHide(old))
        val firstHide = input.hide()
        assertTrue(handoff.retainOnDestroy(old))
        input.replace(next)
        assertTrue(handoff.canObserve(old, next))
        assertFalse(input.stillHidden(firstHide))
        handoff.endUpdate(old)
        handoff.beginUpdate(next)
        handoff.prepareIfUpdating(next)
        assertTrue(handoff.holdForHide(next))
        val secondHide = input.hide()
        assertTrue(handoff.retainOnDestroy(next))
        handoff.finish(keep = next)
        handoff.endUpdate(next)
        assertTrue(handoff.canObserve(next, null))
        assertFalse(input.stillHidden(firstHide))
        assertEquals(listOf(old), released)
        assertTrue(input.stillHidden(secondHide))
        handoff.finish()
        assertEquals(listOf(old, next), released)
    }

    @Test fun acceptedHandoffBlocksDuplicateStartOnlyUntilDetachedButLostReplyStaysBlocked() {
        val launch = ProjectionLaunchGuard()
        launch.onResult(confirmed = false, accepted = true, unconfirmed = false, handingOff = true)
        assertTrue(launch.blocked)
        launch.onHidden()
        assertFalse(launch.blocked)
        launch.onResult(confirmed = true, accepted = false, unconfirmed = true, handingOff = true)
        assertFalse(launch.blocked)
        launch.onResult(confirmed = false, accepted = false, unconfirmed = true, handingOff = false)
        launch.onHidden()
        assertTrue(launch.blocked)
        val cancelled = ProjectionLaunchGuard()
        cancelled.onTimeout()
        cancelled.onHidden()
        assertTrue(cancelled.blocked)
    }

    @Test fun pendingLaunchIsObservedAcrossRetiredViewsWithoutReleasingTheActiveProducer() {
        val retired = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { retired.add(it) }
        val first = Any()
        val middle = Any()
        val last = Any()
        handoff.beginUpdate(first)
        handoff.prepareIfUpdating(first)
        assertTrue(handoff.retainOnDestroy(first))
        assertTrue(handoff.canObserve(first, null))
        assertTrue(handoff.canObserve(first, middle))
        handoff.endUpdate(first)
        handoff.beginUpdate(middle)
        handoff.endUpdate(first)
        handoff.prepareIfUpdating(middle)
        assertTrue(handoff.retainOnDestroy(middle))
        handoff.finish(keep = middle)
        assertEquals(listOf(first), retired)
        assertFalse(handoff.canObserve(first, last))
        handoff.endUpdate(middle)
        handoff.beginUpdate(last)
        handoff.prepareIfUpdating(first)
        assertFalse(handoff.retainOnDestroy(first))
        handoff.finish(keep = last)
        assertEquals(listOf(first, middle), retired)
        handoff.endUpdate(last)
        handoff.prepareIfUpdating(last)
        assertFalse(handoff.retainOnDestroy(last))
    }
}
