package io.github.hypercar.carui

/**
 * 全屏地图「立即出一个 IDR」的刷新顺序。
 *
 * 全屏地图静止时编码器没有新输入帧：只调 `SpikeCaster.requestSyncFrame()` 只是打一个
 * 「下一帧要出同步帧」的标记，并不会产生帧；必须再让 overlay 强制刷新一次（
 * `MapHomeOverlay.refreshFrame()` → `CodecSurfaceBridge.refreshProjectionFrame()` 会驱动一次
 * surface 合成，即使地图画面没变）。两步都做才能保证新连入/接管/请求关键帧的浏览器拿到 IDR。
 */
internal object MapKeyframeRefresh {
    /** 先请求编码器在下一帧出同步帧，再强制 overlay 送一帧（顺序固定，便于测试）。 */
    fun request(requestSyncFrame: () -> Unit, refreshOverlay: () -> Unit) {
        requestSyncFrame()
        refreshOverlay()
    }
}
