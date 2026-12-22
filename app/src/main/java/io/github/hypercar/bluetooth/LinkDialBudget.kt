package io.github.hypercar.bluetooth

import java.util.Locale

/**
 * 「车机蓝牙连上后敲一次门」的次数预算。
 *
 * 被动档案平时只等车机连入（`allowOutboundIap2 = false`）。林肯 SYNC+ 实测车机要等
 * 2 分多钟才主动连入，而车机蓝牙其实早就连上了，所以这类档案允许在车机蓝牙连上时由
 * 手机先敲门：每连上一次最多敲 [attemptsPerLink] 次，仍不通就停手，同一设备冷却
 * [cooldownMillis]，等它下次连上再开新一轮。不会去轮询其它已配对设备；车机不在范围内
 * 时不会敲门。
 *
 * 只在出站循环线程里使用，不做同步。
 */
internal class LinkDialBudget(
    private val attemptsPerLink: Int = 3,
    private val cooldownMillis: Long = 30_000L,
) {
    private val addresses = mutableListOf<String>()
    private val quietUntil = mutableMapOf<String, Long>()
    private var attemptsLeft = 0

    /** 每开出一个新回合加一；调用方用它判断要不要重新给「等车机自己连入」的宽限。 */
    var epoch: Long = 0L
        private set

    val isOpen: Boolean get() = attemptsLeft > 0 && addresses.isNotEmpty()

    fun devices(): List<String> = addresses.toList()

    /** 车机蓝牙连上（或启动时已确认是车机）：返回 false 表示该设备正在冷却或已在当前回合里。 */
    fun open(address: String, now: Long): Boolean {
        if (now < (quietUntil[address.uppercase(Locale.ROOT)] ?: 0L)) return false
        if (addresses.any { it.equals(address, ignoreCase = true) }) return false
        addresses += address
        if (attemptsLeft <= 0) {
            attemptsLeft = attemptsPerLink
            epoch += 1
        }
        return true
    }

    /** 敲过一次门：回合还开着返回 true；次数用尽返回 false（此时已自动进入冷却）。 */
    fun consume(now: Long): Boolean {
        if (!isOpen) return false
        attemptsLeft -= 1
        if (attemptsLeft > 0) return true
        close(now)
        return false
    }

    /** 结束当前回合。[quiet] = true 时让这些设备冷却一段时间，false 表示随时可以再开。 */
    fun close(now: Long, quiet: Boolean = true) {
        if (quiet) addresses.forEach { quietUntil[it.uppercase(Locale.ROOT)] = now + cooldownMillis }
        addresses.clear()
        attemptsLeft = 0
    }
}
