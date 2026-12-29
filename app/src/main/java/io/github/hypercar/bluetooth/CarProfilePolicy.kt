package io.github.hypercar.bluetooth

import io.github.hypercar.headunit.HeadUnitProfiles
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Android delivers profile callbacks on the main thread, possibly after the worker stopped.
 * Publish only one proxy per profile and let only its own listener remove it. */
internal class ProfileProxyRequest<T : Any>(private val cache: MutableMap<Int, T>, private val id: Int) {
    private val ready = CountDownLatch(1)
    private var abandoned = false
    private var published: T? = null

    /** False means this extra proxy must be closed. */
    fun connected(service: T): Boolean = synchronized(cache) {
        val current = cache[id]
        if (!abandoned && current == null) {
            cache[id] = service
            published = service
        }
        ready.countDown()
        cache[id] === service
    }

    fun disconnected() = synchronized(cache) {
        if (published != null && cache[id] === published) cache.remove(id)
        published = null
        ready.countDown()
    }

    fun await(timeoutMillis: Long): T? {
        val arrived = try {
            ready.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return synchronized(cache) {
            if (!arrived || Thread.currentThread().isInterrupted) {
                abandoned = true
                null
            } else cache[id]
        }
    }
}

/** Serialize only the final profile disconnect with target changes and protected RFCOMM admission.
 * Profile discovery, proxy acquisition and waiting for DISCONNECTED stay outside this gate. */
internal class ProfileDropGate {
    @Synchronized fun admit(publish: () -> Unit) = publish()

    @Synchronized fun dropIfCurrent(allowed: () -> Boolean, disconnect: () -> Unit): Boolean {
        if (Thread.currentThread().isInterrupted || !allowed()) return false
        disconnect()
        return true
    }
}

/**
 * 车机 HFP/A2DP 拦截的**纯规则**（可单测；不碰 Looper/蓝牙栈）。
 *
 * 现场依据（2026-11-01 11:05，`dumpsys bluetooth_manager`）：
 * ```
 * 11:05:10.840 HEADSET DISCONNECTED→CONNECTING   ← 手机自己回连 HFP
 * 11:05:13.038 CLASSICAL-DISCONNECTED status=Remote Terminated   ← 车机 0.56s 拆链
 * 11:05:17.237 同样一轮 0.61s
 * ```
 * 两次 iAP2 都没被打开；成功那次（11:07:16）没有 HFP 先行。
 */
object CarProfilePolicy {
    // #586: /info can persist a credential before RECORD. A callback from this
    // ACL must not become eligible just because first pairing has progressed.
    internal class HondaAudio {
        // Mutations are serialized with the final profile disconnect by dropGate.
        @Volatile private var firstPairPeer: String? = null
        private var disconnectedPeer: String? = null
        // Admission invalidates pending profile drops, but not a disconnect
        // already being decoded by the same receiver and profile.
        @Volatile var lifetime = Any()
            private set

        fun protect(address: String, fromRecord: Boolean = false): Boolean {
            // RECORD runs over Wi-Fi and may arrive after the original ACL has gone away.
            if (protects(address) || fromRecord && address.equals(disconnectedPeer, true)) return false
            firstPairPeer = address
            disconnectedPeer = null
            return true
        }
        fun protects(address: String) = address.equals(firstPairPeer, ignoreCase = true)
        fun disconnected(address: String, observedLifetime: Any): Boolean {
            if (observedLifetime !== lifetime) return false
            if (protects(address)) firstPairPeer = null
            disconnectedPeer = address
            return true
        }
        fun clear() {
            firstPairPeer = null
            disconnectedPeer = null
            lifetime = Any()
        }

        fun allows(profileId: String?, address: String, paired: (String) -> Boolean): Boolean =
            profileId != HeadUnitProfiles.HONDA_HFT1_ID || (!protects(address) && paired(address))
    }

    internal fun confirmedForDrop(profileId: String?, credentials: Boolean, paired: () -> Boolean): Boolean =
        credentials && (profileId != HeadUnitProfiles.HONDA_HFT1_ID || paired())

    /** 手动会话也需要档案策略；关闭自动模式只结束空闲时的干预。 */
    fun shouldGuard(dropProfilesBeforeIap2: Boolean, autoConnect: Boolean, hasCurrentSession: Boolean): Boolean =
        dropProfilesBeforeIap2 && (autoConnect || hasCurrentSession)

    // History alone never selects a car. One check per target and guard lifetime.
    internal class StartupChecks {
        private var last: Pair<Long, String>? = null

        @Synchronized fun claim(epoch: Long, target: String?, paired: (String) -> Boolean): Boolean {
            if (target.isNullOrBlank()) return false
            val key = epoch to target.uppercase(java.util.Locale.ROOT)
            if (last == key || !paired(target)) return false
            last = key
            return true
        }
    }

    /** 同一地址两次强制断开的最小间隔：太密会和车机 ACL 重连互相打架。 */
    const val MIN_INTERVAL_MILLIS = 3_000L

    fun shouldEnforce(
        targetAddress: String?,
        eventAddress: String?,
        nowMillis: Long,
        lastEnforceAtMillis: Long,
        minIntervalMillis: Long = MIN_INTERVAL_MILLIS,
    ): Boolean {
        val target = targetAddress?.trim().orEmpty()
        val event = eventAddress?.trim().orEmpty()
        if (target.isEmpty() || event.isEmpty()) return false
        if (!target.equals(event, ignoreCase = true)) return false
        return nowMillis - lastEnforceAtMillis >= minIntervalMillis
    }
}
