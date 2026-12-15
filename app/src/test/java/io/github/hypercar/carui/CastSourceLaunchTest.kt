package io.github.hypercar.carui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立 sink 投屏启动的异常安全约定（R3-P1-2）：
 * 无论 start 抛异常（如 EncoderFallbackExhausted）还是返回未运行，cleanup 都必须执行一次，
 * 避免 browserCastActive / independentFrameSink 永久残留。
 */
class CastSourceLaunchTest {

    @Test
    fun cleanupRunsWhenStartReturnsNotRunning() = runBlocking {
        var cleaned = 0
        val result = CastSourceLaunch.run(
            start = { "启动失败原因" },
            isRunning = { false },
            cleanup = { cleaned++ },
        )
        assertEquals("启动失败原因", result)
        assertEquals(1, cleaned)
    }

    @Test
    fun cleanupRunsOnceAndExceptionPropagatesWhenStartThrows() = runBlocking {
        var cleaned = 0
        val error = runCatching {
            CastSourceLaunch.run(
                start = { throw IllegalStateException("所有主屏编码档都无法启动") },
                isRunning = { false },
                cleanup = { cleaned++ },
            )
        }.exceptionOrNull()
        assertTrue("异常应原样抛出: $error", error is IllegalStateException)
        assertEquals("异常路径必须清理半初始化状态", 1, cleaned)
    }

    @Test
    fun cleanupSkippedWhenStartSucceedsAndIsRunning() = runBlocking {
        var cleaned = 0
        val result = CastSourceLaunch.run(
            start = { "启动 ok" },
            isRunning = { true },
            cleanup = { cleaned++ },
        )
        assertEquals("启动 ok", result)
        assertEquals("正常运行不应清理 sink", 0, cleaned)
    }
}
