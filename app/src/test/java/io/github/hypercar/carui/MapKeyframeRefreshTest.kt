package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 全屏地图请求 IDR 的顺序约定（R3-P1-1）：只 requestSyncFrame 不会产生新帧，
 * 必须先 requestSyncFrame 再强制 overlay 刷新一次。
 */
class MapKeyframeRefreshTest {
    @Test
    fun requestsSyncFrameThenForcesOverlayRefresh() {
        val order = mutableListOf<String>()
        MapKeyframeRefresh.request(
            requestSyncFrame = { order += "requestSyncFrame" },
            refreshOverlay = { order += "refreshOverlay" },
        )
        assertEquals(listOf("requestSyncFrame", "refreshOverlay"), order)
    }
}
