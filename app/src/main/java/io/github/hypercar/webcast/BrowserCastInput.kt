package io.github.hypercar.webcast

import android.view.MotionEvent
import io.github.hypercar.carui.CarTouchFrame
import org.json.JSONObject

/**
 * 把浏览器发来的触摸事件变成一次手势，交给 [inject] 注入。
 *
 * 为什么坐标用「归一化」：浏览器的显示区域、视频编码尺寸、虚拟屏尺寸三者都可能不同，
 * 浏览器只知道自己的视口大小；归一化后由这边乘上当前编码宽高，换分辨率不用重新协商。
 *
 * 为什么注入方式做成回调：浏览器投屏走的是 app 自己的副屏（直接 `dispatchTouchEvent`，
 * 不需要权限）；而接在 CarPlay 会话上时走 `SpikeShell.touchEvent`（shell 注入）。
 * 两种都实现同一套手势状态机，所以只把最后一跳抽出来。
 */
internal class BrowserCastInput(
    /** 当前编码尺寸；返回 null 或 0 表示画面还没起来。 */
    private val videoSize: () -> Pair<Int, Int>?,
    /** 真正注入：action 是 MotionEvent 常量，points 是 [id, x, y] 三元组。 */
    private val inject: (action: Int, points: IntArray, downTime: Long) -> Boolean,
    /**
     * 按键注入（返回键 / 方向键 / 确认）。
     *
     * 为什么必须有：自绘 UI 的地图卡片进入全屏后，只能靠 BACK 退出。浏览器（尤其是车机
     * 触屏）既没有 Esc 也没有右键，没有这条通路用户就会「卡在全屏地图里出不来」。
     */
    private val onKey: (String) -> Boolean = { false },
    private val log: (String) -> Unit = {},
    /** 时间源：同一手势的 downTime 用；JVM 单测注入假时钟，Android 侧默认 uptimeMillis。 */
    private val nowMs: () -> Long = { android.os.SystemClock.uptimeMillis() },
) {
    private val lock = Any()

    /** 按下中的指针：id → 归一化坐标。**必须有序**，数组下标就是 ACTION_POINTER_INDEX。 */
    private val pointers = LinkedHashMap<Int, Pair<Float, Float>>()

    /** 同一手势内所有事件的 downTime 必须一致，否则会被 system 当成两次手势。 */
    private var downTime = 0L

    /** 文本入口（测试 / 兼容用）：解析后交给 [handleText]。 */
    fun handleText(json: String) {
        val message = runCatching { JSONObject(json) }.getOrNull() ?: return
        handleText(message)
    }

    /** 已解析消息入口：BrowserSession 统一解析后传进来，避免二次解析。 */
    fun handleText(message: JSONObject) {
        when (message.optString("t")) {
            "touch" -> handleTouch(message)
            "key" -> {
                val name = message.optString("k")
                if (name.isNotEmpty() && !onKey(name)) log("WebCast: 按键 $name 未被接受")
            }
            else -> Unit
        }
    }

    private fun handleTouch(message: JSONObject) {
        val action = message.optString("a")
        if (action == "cancel") {
            // 浏览器 touchcancel / 中断不一定带坐标，不能因为缺 x/y 把取消手势丢掉。
            synchronized(lock) { cancel() }
            return
        }
        val id = message.optInt("id", 0)
        val x = message.optDouble("x", Double.NaN).toFloat()
        val y = message.optDouble("y", Double.NaN).toFloat()
        if (!x.isFinite() || !y.isFinite() || id !in 0..31) return
        val nx = x.coerceIn(0f, 1f)
        val ny = y.coerceIn(0f, 1f)
        synchronized(lock) {
            when (action) {
                "down" -> down(id, nx, ny)
                "move" -> move(id, nx, ny)
                "up" -> up(id, nx, ny)
                else -> Unit
            }
        }
    }

    private fun down(id: Int, x: Float, y: Float) {
        if (pointers.isEmpty()) {
            downTime = nowMs()
            pointers[id] = x to y
            send(MotionEvent.ACTION_DOWN)
            return
        }
        if (pointers.containsKey(id) || pointers.size >= 16) return
        pointers[id] = x to y
        val index = pointers.keys.indexOf(id)
        send(MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
    }

    private fun move(id: Int, x: Float, y: Float) {
        if (pointers.isEmpty()) return
        // 未按下的指针（浏览器丢了 down）不参与，避免凭空多出一根手指。
        if (!pointers.containsKey(id)) return
        pointers[id] = x to y
        send(MotionEvent.ACTION_MOVE)
    }

    private fun up(id: Int, x: Float, y: Float) {
        if (!pointers.containsKey(id)) return
        // 抬起前先更新最后位置，避免最后一跳坐标丢失（tap 判定依赖落点）。
        pointers[id] = x to y
        val index = pointers.keys.indexOf(id)
        val action = if (pointers.size == 1) {
            MotionEvent.ACTION_UP
        } else {
            MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        send(action)
        pointers.remove(id)
        if (pointers.isEmpty()) downTime = 0L
    }

    private fun cancel() {
        if (pointers.isEmpty()) return
        send(MotionEvent.ACTION_CANCEL)
        pointers.clear()
        downTime = 0L
    }

    /** 手势被外部打断（会话结束、编码器重建）时调用，保证对端不会收到半截手势。 */
    fun release() = synchronized(lock) { cancel() }

    private fun send(action: Int) {
        val size = videoSize()
        if (size == null || size.first <= 0 || size.second <= 0) {
            log("WebCast: 触摸丢弃——画面尺寸未知")
            return
        }
        val (width, height) = size
        val points = IntArray(pointers.size * 3)
        var index = 0
        for ((pointerId, position) in pointers) {
            points[index] = pointerId
            points[index + 1] = (position.first * (width - 1)).toInt().coerceIn(0, width - 1)
            points[index + 2] = (position.second * (height - 1)).toInt().coerceIn(0, height - 1)
            index += 3
        }
        val accepted = runCatching { inject(action, points, downTime) }.getOrElse { error ->
            log("WebCast: 触摸注入异常 ${error.javaClass.simpleName}: ${error.message}")
            false
        }
        if (!accepted) log("WebCast: 触摸未被接收 action=$action pointers=${pointers.size}")
    }

    /** 给 [inject] 实现方用的辅助：把 points 还原成 CarTouchFrame。 */
    companion object {
        fun frameOf(action: Int, points: IntArray): CarTouchFrame? = CarTouchFrame.fromNative(action, points)
    }
}
