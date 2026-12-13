package io.github.hypercar.iap2

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 本轮 iAP2 会话的**对端车机**（蓝牙地址 + 名称）。
 *
 * 为什么需要：`AutoStart` 的 ACL 广播可能没被收到（App 是用户手动点「连接」拉起来的，
 * 或进程被冷启动时车机 ACL 早已建立）。这时 [io.github.hypercar.session.HyperCarRepo]
 * 里的 `aclCarMac` 是空的，而"已配对车机"记录需要车机 MAC 才能和蓝牙列表对上——
 * 于是从 iAP2 socket 的 `remoteDevice` 直接取（入站 accept / 出站 connect 两侧都行）。
 */
object Iap2Peer {
    @Volatile
    var address: String? = null
        private set

    @Volatile
    var name: String? = null
        private set

    /** 最近一次记录的单调时间（毫秒），便于判断是不是本轮的值。 */
    @Volatile
    var at: Long = 0L
        private set

    private var softwareIdentity: String? = null

    internal data class Model(val peer: String, val name: String)
    private val identified = MutableStateFlow<Model?>(null)
    internal val identifiedModel = identified.asStateFlow()
    private var densoOutback = false

    @Synchronized
    fun isDensoOutback(address: String?): Boolean =
        address != null && address.equals(this.address, ignoreCase = true) && densoOutback

    @Synchronized
    fun modelFor(address: String?): String? =
        identified.value?.takeIf { it.peer.equals(address, ignoreCase = true) }?.name

    @Synchronized
    fun rememberIdentification(address: String?, identity: String, model: String? = null, manufacturer: String? = null) {
        if (address != null && address.equals(this.address, ignoreCase = true)) {
            softwareIdentity = identity
            identified.value = model?.let { Model(address, it) }
            densoOutback = io.github.hypercar.net.DensoOutbackProbe.matches(model, manufacturer)
        }
    }

    @Synchronized
    fun softwareIdentityFor(address: String?): String? =
        if (address != null && address.equals(this.address, ignoreCase = true)) softwareIdentity else null

    @Synchronized
    fun remember(address: String?, name: String?) {
        val mac = address?.trim().orEmpty()
        if (mac.isEmpty()) return
        softwareIdentity = null
        identified.value = null
        densoOutback = false
        this.address = mac
        this.name = name?.takeIf { it.isNotBlank() }
        at = System.currentTimeMillis()
    }

    @Synchronized
    fun clear() {
        softwareIdentity = null
        identified.value = null
        densoOutback = false
        address = null
        name = null
        at = 0L
    }
}
