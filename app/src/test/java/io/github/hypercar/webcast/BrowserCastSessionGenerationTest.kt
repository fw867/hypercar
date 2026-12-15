package io.github.hypercar.webcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话代际状态机的纯 JVM 单测（R3-P2-2）：
 *  - 旧启动收尾不得清掉新启动的「启动中」；
 *  - stop/重建（invalidate）后，旧代际不能再安装会话；
 *  - 「授权等待期间 stop 再 start」模拟。
 */
class BrowserCastSessionGenerationTest {

    @Test
    fun beginBindsStartingToNewGenerationAndFinishOnlyClearsOwnGeneration() {
        val gen = BrowserCastSessionGeneration()
        assertFalse(gen.starting)
        val g1 = gen.begin()
        assertTrue(gen.starting)
        assertTrue(gen.isStarting(g1))
        assertTrue(gen.isCurrent(g1))

        // 停止/重建后立刻开始新一代：旧协程的 finishStarting(g1) 不能清掉 g2 的启动中
        gen.invalidate()
        val g2 = gen.begin()
        assertTrue(gen.isStarting(g2))
        assertFalse("旧代际收尾不得清掉新启动", gen.finishStarting(g1))
        assertTrue("新代际仍处于启动中", gen.starting)
        assertTrue(gen.isStarting(g2))
        assertFalse(gen.isCurrent(g1))
        assertTrue(gen.isCurrent(g2))

        // 自己这一代收尾才会清掉
        assertTrue(gen.finishStarting(g2))
        assertFalse(gen.starting)
        assertTrue(gen.isCurrent(g2))
    }

    @Test
    fun invalidateInvalidatesInFlightStartAndClearsStarting() {
        val gen = BrowserCastSessionGeneration()
        val g1 = gen.begin()
        val gInvalid = gen.invalidate()
        assertFalse(gen.isCurrent(g1))
        assertFalse(gen.isStarting(g1))
        assertFalse(gen.starting)
        assertTrue(gen.isCurrent(gInvalid))
        // 旧协程完成时 finish 返回 false（不会覆盖任何新状态）
        assertFalse(gen.finishStarting(g1))
        // 旧代际的启动结果也不能安装（isCurrent 已为 false）
        assertFalse(gen.isCurrent(g1))
    }

    @Test
    fun stopDuringShizukuWaitThenRestartSimulation() {
        val gen = BrowserCastSessionGeneration()
        // t0: first start begins, then waits on Shizuku authorization
        val startA = gen.begin()
        // t1: user stops → invalidate
        gen.invalidate()
        // t2: user starts again while old coroutine is still waiting
        val startB = gen.begin()
        // t3: old coroutine wakes up, sees it's no longer current, cleans only its own slot
        assertFalse(gen.isCurrent(startA))
        assertFalse(gen.finishStarting(startA))
        assertTrue("新启动仍在启动中（不会被旧协程清掉）", gen.isStarting(startB))
        // t4: new coroutine completes and installs
        assertTrue(gen.isCurrent(startB))
        assertTrue(gen.finishStarting(startB))
        // begin(1) → invalidate(2) → begin(3)：每次开始/停止都会推进代际
        assertEquals(3, gen.currentGeneration)
    }
}
