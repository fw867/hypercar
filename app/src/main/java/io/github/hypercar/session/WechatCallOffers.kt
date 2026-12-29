package io.github.hypercar.session

import android.os.Binder
import android.os.ParcelFileDescriptor
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.spike.IWechatAudioOffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class WechatRoute(val token: Long, val attempt: Long)

internal class WechatRouteOwner {
    private val mutableRoute = MutableStateFlow<WechatRoute?>(null)
    val connected = mutableRoute.asStateFlow()
    private var token = 0L
    private var current: () -> Boolean = { false }
    // Cellular offers count up from 1 in the same inbox.
    private var sequence = Long.MAX_VALUE

    @Synchronized fun arm(id: Long, live: () -> Boolean): AutoCloseable? {
        if (!live()) return null
        if (token != id) mutableRoute.value = null
        token = id
        current = live
        return AutoCloseable {
            synchronized(this) {
                if (token == id && current === live) {
                    token = 0
                    current = { false }
                    mutableRoute.value = null
                }
            }
        }
    }

    @Synchronized fun active(): Long = if (current()) token else 0

    @Synchronized fun offer(id: Long, submit: (Long) -> Boolean): Long {
        if (id <= 0 || id != active()) return 0
        val attempt = sequence--
        if (!submit(attempt)) return 0
        mutableRoute.value = WechatRoute(id, attempt)
        return attempt
    }

    fun ended(id: Long, attempt: Long) {
        mutableRoute.compareAndSet(WechatRoute(id, attempt), null)
    }
}

internal object WechatCallOffers : IWechatAudioOffer.Stub() {
    private val owner = WechatRouteOwner()
    val connected = owner.connected

    fun arm(token: Long, current: () -> Boolean) = owner.arm(token) {
        current() && HyperCarRepo.wechatEnabled() && RustCoreBridge.nativeCallAudioArmed(token)
    }

    // Preserve the 714 Binder contract and use the car microphone.
    override fun phoneMic(token: Long) = false

    override fun currentToken() = if (Binder.getCallingUid() == 2000) owner.active() else 0L

    override fun offer(token: Long, socket: ParcelFileDescriptor): Long = socket.use {
        if (Binder.getCallingUid() != 2000) return 0
        owner.offer(token) { id ->
            RustCoreBridge.nativeOfferCallAudio(token, id, 24_000, socket.detachFd(), false).also {
                HyperCarRepo.log("WECHAT-AUDIO: token=$token offer=$id accepted=$it")
            }
        }
    }

    override fun takeMicTest(token: Long, attempt: Long): ByteArray = byteArrayOf()

    override fun ended(token: Long, attempt: Long) {
        if (Binder.getCallingUid() == 2000) owner.ended(token, attempt)
    }
}
