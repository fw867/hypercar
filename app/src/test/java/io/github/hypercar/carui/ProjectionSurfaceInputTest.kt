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
}
