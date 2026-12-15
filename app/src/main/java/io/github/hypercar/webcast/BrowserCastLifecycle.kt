package io.github.hypercar.webcast

/**
 * 浏览器投屏「启动/停止/重建」的代际状态机（纯 JVM，可单测）。
 *
 * 为什么单独抽出来：画面源启动是跨线程的（Shizuku 授权最长 30s、建屏/编码器几秒、IO 协程），
 * 期间用户可能停止、重开、或浏览器断开触发重建。旧实现用裸 `generation` + `starting`
 * 两个变量跨协程读写，存在两个竞态：
 *  1. 旧启动收尾时无条件 `starting = false`，会把新一次启动的「启动中」清掉 → 并发拉起两套画面源；
 *  2. `startSessionGranted` 检查完代际、在赋值 `session` 前若发生 stop，会把已停止的会话装回去。
 *
 * 规则：
 *  - 每次开始启动或停止/重建都推进 `current` 代际；
 *  - `begin()` 把「启动中」绑定到新代际；`invalidate()` 推进代际并清空「启动中」；
 *  - `finishStarting(gen)` 只对仍持有「启动中」的代际生效——旧协程收尾不会影响新启动；
 *  - `isCurrent(gen)` 是安装会话/发错误提示前的最终校验；配合调用方锁内安装即可消除竞态。
 */
internal class BrowserCastSessionGeneration {
    private val lock = Any()
    private var current = 0
    private var startingGen = 0

    /** 开始一次新的启动：推进代际并把「启动中」绑定到新代际；返回新代际号。 */
    fun begin(): Int = synchronized(lock) {
        current++
        startingGen = current
        current
    }

    /** 停止/重建：推进代际并清空「启动中」；返回新代际号（所有在途启动随之作废）。 */
    fun invalidate(): Int = synchronized(lock) {
        current++
        startingGen = 0
        current
    }

    fun isCurrent(gen: Int): Boolean = synchronized(lock) { gen == current }

    /** 是否已有启动在进行（入口去重用）。 */
    val starting: Boolean get() = synchronized(lock) { startingGen != 0 }

    /** 该代际是否仍占用「启动中」。 */
    fun isStarting(gen: Int): Boolean = synchronized(lock) { startingGen == gen }

    /** 只有仍占用「启动中」的代际才能清除它；返回是否真的清除（旧代际返回 false）。 */
    fun finishStarting(gen: Int): Boolean = synchronized(lock) {
        if (startingGen == gen) {
            startingGen = 0
            true
        } else {
            false
        }
    }

    /** 当前代际号（诊断/测试用）。 */
    val currentGeneration: Int get() = synchronized(lock) { current }
}
