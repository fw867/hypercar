package io.github.hypercar.webcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触摸手势状态机的纯 JVM 测试：不依赖 Android（时间源可注入，MotionEvent 常量在编译期内联）。
 * 覆盖：坐标归一化/裁剪、downTime 一致、多指 pointer index、up 前更新落点、cancel/release、无 down 的 move 丢弃、按键转发。
 */
class BrowserCastInputTest {

    private class Recorder {
        val events = mutableListOf<Triple<Int, List<Int>, Long>>()
        val keys = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val now = longArrayOf(1_000L)
    }

    private fun build(size: Pair<Int, Int>? = 100 to 50, recorder: Recorder = Recorder()): BrowserCastInput =
        BrowserCastInput(
            videoSize = { size },
            inject = { action, points, downTime ->
                recorder.events += Triple(action, points.toList(), downTime)
                true
            },
            onKey = { name ->
                recorder.keys += name
                true
            },
            log = { recorder.logs += it },
            nowMs = { recorder.now[0] },
        )

    // MotionEvent 常量在 Java 里是编译期常量，这里直接用数值避免 JVM 单测触碰 android.jar stub。
    private val actionDown = 0
    private val actionUp = 1
    private val actionMove = 2
    private val actionCancel = 3
    private val actionPointerDown = 5
    private val actionPointerUp = 6
    private val indexShift = 8

    private fun touch(action: String, x: Double, y: Double, id: Int = 0): String =
        """{"t":"touch","a":"$action","x":$x,"y":$y,"id":$id}"""

    @Test fun malformedIdsAndInfiniteCoordinatesCannotCorruptTheNextGesture() {
        val r = Recorder()
        val input = build(recorder = r)
        input.handleText(touch("down", 0.5, 0.5, -1))
        input.handleText(touch("down", 0.5, 0.5, 32))
        input.handleText(touch("down", Double.MAX_VALUE, 0.5))
        input.handleText(touch("down", 0.5, 0.5))
        input.release()
        input.release()
        assertEquals(listOf(actionDown, actionCancel), r.events.map { it.first })
    }

    @Test fun tapSendsDownMoveUpWithSameDownTimeAndMappedPixelPoints() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText(touch("down", 0.0, 0.0))
        r.now[0] = 1_080L
        input.handleText(touch("move", 0.5, 0.5))
        r.now[0] = 1_200L
        input.handleText(touch("up", 1.0, 1.0))

        assertEquals(3, r.events.size)
        assertEquals(listOf(actionDown, actionMove, actionUp), r.events.map { it.first })
        assertEquals("同一手势的 downTime 必须一致", listOf(1_000L, 1_000L, 1_000L), r.events.map { it.third })
        assertEquals(listOf(0, 0, 0), r.events[0].second)
        // 0.5 → (0.5 * 99).toInt() = 49；(0.5 * 49).toInt() = 24
        assertEquals(listOf(0, 49, 24), r.events[1].second)
        assertEquals(listOf(0, 99, 49), r.events[2].second)
        assertTrue(r.logs.isEmpty())
    }

    @Test fun coordinatesAreClampedIntoVideoBounds() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText(touch("down", -0.5, 2.0))
        input.handleText(touch("up", 2.0, -1.0))
        assertEquals(listOf(0, 0, 49), r.events[0].second)
        assertEquals(listOf(0, 99, 0), r.events[1].second)
    }

    @Test fun multiTouchUsesStablePointerIndexAndUpKeepsLastPoint() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText(touch("down", 0.1, 0.1, id = 0))
        input.handleText(touch("down", 0.9, 0.9, id = 1))
        input.handleText(touch("up", 0.8, 0.8, id = 0))

        assertEquals(3, r.events.size)
        assertEquals(actionPointerDown or (1 shl indexShift), r.events[1].first)
        // 两指都在：points = [id0 x y, id1 x y]
        assertEquals(listOf(0, 9, 4, 1, 89, 44), r.events[1].second)
        assertEquals(actionPointerUp or (0 shl indexShift), r.events[2].first)
        // up 前先更新落点：id0 更新为 (0.8, 0.8) → (79, 39)
        assertEquals(79, r.events[2].second[1])
        assertEquals(39, r.events[2].second[2])
    }

    @Test fun moveWithoutDownOrUnknownPointerIsIgnored() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText(touch("move", 0.5, 0.5))
        input.handleText(touch("up", 0.5, 0.5))
        assertTrue(r.events.isEmpty())
        input.handleText(touch("down", 0.1, 0.1, id = 0))
        input.handleText(touch("move", 0.2, 0.2, id = 7))
        input.handleText(touch("up", 0.2, 0.2, id = 7))
        assertEquals(1, r.events.size)
        assertEquals(actionDown, r.events[0].first)
    }

    @Test fun cancelAndReleaseSendActionCancelOnce() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText(touch("down", 0.2, 0.2))
        input.handleText("""{"t":"touch","a":"cancel"}""")
        input.handleText("""{"t":"touch","a":"cancel"}""")
        assertEquals(listOf(actionDown, actionCancel), r.events.map { it.first })

        val r2 = Recorder()
        val input2 = build(100 to 50, r2)
        input2.handleText(touch("down", 0.2, 0.2))
        input2.release()
        input2.release()
        assertEquals(listOf(actionDown, actionCancel), r2.events.map { it.first })
    }

    @Test fun touchIsDroppedWhenVideoSizeIsUnknown() {
        val r = Recorder()
        val input = build(null, r)
        input.handleText(touch("down", 0.5, 0.5))
        assertTrue(r.events.isEmpty())
        assertTrue(r.logs.any { "画面尺寸未知" in it })
    }

    @Test fun keyMessagesAreForwardedAndNotTreatedAsKeyframes() {
        val r = Recorder()
        val input = build(100 to 50, r)
        input.handleText("""{"t":"key","k":"home"}""")
        input.handleText("""{"t":"key","k":"back"}""")
        input.handleText("""{"t":"keyframe"}""")
        input.handleText("""{"t":"touch","a":"down","x":0.5,"y":0.5}""")
        assertEquals(listOf("home", "back"), r.keys)
        assertTrue(r.events.isNotEmpty())
    }

    @Test fun rejectedKeyIsLogged() {
        val r = Recorder()
        val input = BrowserCastInput(
            videoSize = { 100 to 50 },
            inject = { _, _, _ -> true },
            onKey = { false },
            log = { r.logs += it },
            nowMs = { r.now[0] },
        )
        input.handleText("""{"t":"key","k":"select"}""")
        assertTrue(r.logs.any { "按键 select 未被接受" in it })
    }
}
