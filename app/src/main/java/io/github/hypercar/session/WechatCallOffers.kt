package io.github.hypercar.session

import android.os.Binder
import android.os.ParcelFileDescriptor
import io.github.hypercar.carui.WechatCalls
import io.github.hypercar.carui.WechatNotice
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.spike.IWechatAudioOffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class WechatRoute(val token: Long, val attempt: Long, val invitation: Any? = null)

internal class WechatRouteOwner {
    private val mutableRoute = MutableStateFlow<WechatRoute?>(null)
    val connected = mutableRoute.asStateFlow()
    private var token = 0L
    private var carPlus = false
    class Watch(val token: Long, val bound: () -> Boolean)
    private var watcher: Watch? = null
    private var pending: WechatRoute? = null

    private fun clear() {
        watcher = null
        pending = null
        mutableRoute.value = null
    }

    private var current: () -> Boolean = { false }
    // Cellular offers count up from 1 in the same inbox.
    private var sequence = Long.MAX_VALUE

    @Synchronized fun arm(id: Long, carPlus: Boolean = false, live: () -> Boolean): AutoCloseable? {
        if (!live()) return null
        if (token != id || this.carPlus != carPlus) clear()
        this.carPlus = carPlus
        token = id
        current = live
        return AutoCloseable {
            synchronized(this) {
                if (token == id && current === live) {
                    token = 0
                    current = { false }
                    clear()
                }
            }
        }
    }

    // A service rebind may keep the same Rust token. Invalidate the old callback
    // before starting another watcher, even if the dead service never reported ended().
    @Synchronized fun watch(id: Long, bound: () -> Boolean = { true }): Watch? {
        // A stale registration must not clear a replacement with the same engine token.
        if (!carPlus || id != token || !current() || !bound()) return null
        clear()
        return Watch(id, bound).also { watcher = it }
    }

    @Synchronized fun retire(expected: Watch) {
        if (watcher === expected) clear()
    }

    @Synchronized fun active(expected: Watch? = null): Long =
        if (carPlus == (expected != null) && watcher === expected && current() &&
            (expected == null || expected.bound())) token else 0

    @Synchronized fun offer(id: Long, expected: Watch? = null, invitation: Any? = null,
                            submit: (Long) -> Boolean): Long {
        if (id <= 0 || id != active(expected)) return 0
        if (expected != null && (pending != null || mutableRoute.value != null)) return 0
        val attempt = sequence--
        if (!submit(attempt) || id != active(expected)) return 0
        val route = WechatRoute(id, attempt, invitation)
        if (expected == null) mutableRoute.value = route else pending = route
        return attempt
    }

    // Publish only after the shell rechecks the same recorder following the offer IPC.
    @Synchronized fun confirm(expected: Watch, attempt: Long, ringing: Any?): Boolean {
        val route = pending ?: return false
        if (active(expected) != route.token || route.attempt != attempt ||
            ringing != null && ringing !== route.invitation) return false
        pending = null
        mutableRoute.value = route
        return true
    }

    @Synchronized fun ended(id: Long, attempt: Long, expected: Watch? = null) {
        if (watcher !== expected || carPlus != (expected != null)) return
        fun matches(route: WechatRoute?) = route != null && route.token == id && route.attempt == attempt
        if (matches(pending)) pending = null
        val route = mutableRoute.value
        if (matches(route)) {
            // Only a confirmed Car+ route may retire a ringing key. Rebind cleanup,
            // a failed offer and an old ended callback cannot end a new invitation.
            if (expected != null && expected.bound()) {
                (route?.invitation as? WechatNotice.KeyLifetime)?.end()
            }
            mutableRoute.value = null
        }
    }
}

internal object WechatCallOffers : IWechatAudioOffer.Stub() {
    private val owner = WechatRouteOwner()
    val connected = owner.connected

    fun arm(token: Long, carPlus: Boolean, current: () -> Boolean) = owner.arm(token, carPlus) {
        current() && HyperCarRepo.wechatEnabled() && RustCoreBridge.nativeCallAudioArmed(token)
    }

    override fun currentToken() = if (Binder.getCallingUid() == 2000) owner.active() else 0L

    override fun offer(token: Long, socket: ParcelFileDescriptor) = submit(token, socket, null)

    override fun confirmCarPlus(token: Long, attempt: Long) = false

    fun carPlusOffer(token: Long, bound: () -> Boolean, phoneIdle: () -> Boolean): CarPlusOffer? =
        owner.watch(token, bound)?.let { CarPlusOffer(it, phoneIdle) }

    class CarPlusOffer(private val watch: WechatRouteOwner.Watch,
                       private val phoneIdle: () -> Boolean) : IWechatAudioOffer.Stub(), AutoCloseable {
        override fun currentToken() = if (Binder.getCallingUid() == 2000) owner.active(watch) else 0L

        private fun allowed(token: Long) = token == watch.token && currentToken() == token &&
            runCatching(phoneIdle).getOrDefault(false)

        private fun ringingKey() = WechatCalls.notice.value?.takeIf {
            it.popup.state == Iap2CallState.RINGING && !it.keyLifetime.ended
        }?.keyLifetime

        override fun offer(token: Long, socket: ParcelFileDescriptor): Long {
            val invitation = ringingKey()
            // The phone-state Binder call can outlast the original invitation.
            if (!allowed(token) || ringingKey()?.let { it !== invitation } == true) {
                socket.close()
                return 0L
            }
            return submit(token, socket, watch, invitation)
        }

        override fun confirmCarPlus(token: Long, attempt: Long): Boolean {
            if (!allowed(token)) return false
            return owner.confirm(watch, attempt, ringingKey())
        }

        override fun ended(token: Long, attempt: Long) {
            if (token == watch.token && Binder.getCallingUid() == 2000) owner.ended(token, attempt, watch)
        }

        override fun close() = owner.retire(watch)
    }

    private fun submit(token: Long, socket: ParcelFileDescriptor, expected: WechatRouteOwner.Watch?,
                       invitation: Any? = null): Long = socket.use {
        if (Binder.getCallingUid() != 2000) return 0
        owner.offer(token, expected, invitation) { id ->
            RustCoreBridge.nativeOfferCallAudio(token, id, 24_000, socket.detachFd(), false).also {
                HyperCarRepo.log("WECHAT-AUDIO: token=$token offer=$id accepted=$it")
            }
        }
    }

    override fun ended(token: Long, attempt: Long) {
        if (Binder.getCallingUid() == 2000) owner.ended(token, attempt)
    }
}
