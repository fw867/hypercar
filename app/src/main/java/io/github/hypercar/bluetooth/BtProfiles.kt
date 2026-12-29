package io.github.hypercar.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import io.github.hypercar.session.AsyncLogcat as Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 蓝牙「**只配对、不连接**」策略：iAP2 建链前断开目标设备的 HFP/A2DP/LeAudio。
 *
 * cardeck 奥迪 MIB3 实测（2026-10-18）：手机与车机处于蓝牙**已连接**状态
 * （HFP 通话 / A2DP 媒体配置文件在线）时，车机不开放无线 CarPlay 的 iAP2 服务
 * 窗口——表现为出站连接每 3 秒失败。真 iPhone 的无线 CarPlay 也不依赖这些配置
 * 文件：控制通道走 iAP2 RFCOMM（独立 SDP 服务），声音走 WiFi 上的 AirPlay。
 * 因此正确形态是：**系统级配对 + iAP2 RFCOMM，其余配置文件一律不连**。
 *
 * 实现约束：
 * - `BluetoothHeadset/A2dp/LeAudio.disconnect(BluetoothDevice)` 是 **@SystemApi**
 *   （编译期不可见），运行时只要 `BLUETOOTH_CONNECT`（本应用已声明）——反射调用；
 * - 查询状态用公开的 `getProfileProxy` + `connectedDevices`，其回调经**主线程
 *   Handler 投递**——所以本对象所有入口**必须在后台线程调用**（主线程调用必然
 *   等满 1.2s 超时并返回 null，还白卡 UI）；
 * - **只对「声明 iAP2 服务或用户选定」的设备调用**（闸门在 Iap2Bluetooth 的
 *   候选过滤里），别误伤耳机/手表的音频连接。
 *
 * cardeck 曾试过把这段挪到 Shizuku UserService（shell uid）执行，实测不可行：
 * UserService 里 `BluetoothManager.getAdapter()` 返回 null（无主 Looper 的应用
 * 上下文），查询恒为「未连接」，反而掩盖真实状态。故固定在应用进程内做。
 */
object BtProfiles {
    internal val dropGate = ProfileDropGate()
    private const val TAG = "BT-PROFILE"

    /** 「自己断开」宽限窗口：足够覆盖广播到达延迟，又不至于把真正的下车事件吞掉。 */
    private const val SELF_DROP_GRACE_MILLIS = 6_000L

    /** 地址 → 宽限截止时刻（uptimeMillis）。见 [markSelfDrop]。 */
    private val selfDropUntil = ConcurrentHashMap<String, Long>()

    /** 关心的配置文件（按断开优先级排列）。 */
    private val profiles: List<Int> =
        listOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            BluetoothProfile.LE_AUDIO,
        )

    private fun profileName(profile: Int): String =
        when (profile) {
            BluetoothProfile.HEADSET -> CALL_AUDIO_NAME
            BluetoothProfile.A2DP -> "音频(A2DP)"
            BluetoothProfile.LE_AUDIO -> "低功耗音频(LE)"
            else -> "profile#$profile"
        }

    /** 通话配置文件（HFP）的显示名；保留通话链路时用它从日志里滤掉。 */
    internal const val CALL_AUDIO_NAME = "通话(HFP)"

    /** 本次要处理的配置文件；保留通话链路时跳过 HFP。 */
    internal fun targetProfiles(keepCallAudio: Boolean): List<Int> =
        if (keepCallAudio) profiles.filterNot { it == BluetoothProfile.HEADSET } else profiles

    /** profile id → 已获取的代理（进程内复用；代理本身无会话状态）。 */
    private val proxies = HashMap<Int, BluetoothProfile>()

    /** Call off the main thread. Missing permission, proxy or transition state is unknown. */
    internal fun classicAudioState(context: Context, address: String,
                                   allowPartialOnline: Boolean = false): Pair<Boolean, Boolean>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED) return null
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return null
        val device = runCatching { adapter.getRemoteDevice(address.uppercase(Locale.US)) }.getOrNull() ?: return null
        fun connected(profile: Int): Boolean? {
            val service = proxy(context, profile) ?: return null
            return when (runCatching {
                if (adapter.isEnabled) service.getConnectionState(device) else null
            }.getOrNull()) {
                BluetoothProfile.STATE_CONNECTED -> true
                BluetoothProfile.STATE_DISCONNECTED -> false
                else -> null
            }
        }
        val hfp = connected(BluetoothProfile.HEADSET)
        if (!allowPartialOnline && hfp == null) return null
        return classicSample(hfp, connected(BluetoothProfile.A2DP), allowPartialOnline)
    }

    internal fun classicSample(hfp: Boolean?, a2dp: Boolean?, allowPartialOnline: Boolean): Pair<Boolean, Boolean>? {
        // Only the online CAFF probe can proceed on a single confirmed profile.
        // A missing proxy never proves both disconnected.
        if (allowPartialOnline && (hfp == true || a2dp == true)) return (hfp == true) to (a2dp == true)
        return (hfp ?: return null) to (a2dp ?: return null)
    }

    /** A progress hint must never wait for getProfileProxy on the endpoint discovery loop. */
    internal fun hasHfpOnExistingProxy(device: BluetoothDevice): Boolean {
        val service = synchronized(proxies) { proxies[BluetoothProfile.HEADSET] } ?: return false
        return runCatching { service.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED }
            .getOrDefault(false)
    }

    /** 该地址当前在线（已连接）的配置文件名称。 */
    fun connectedNames(
        context: Context,
        address: String,
        classicOnly: Boolean = false,
    ): List<String> =
        profiles.mapNotNull { id ->
            if (classicOnly && id == BluetoothProfile.LE_AUDIO) return@mapNotNull null
            val p = proxy(context, id) ?: return@mapNotNull null
            val connected =
                try {
                    @Suppress("DEPRECATION")
                    p.connectedDevices.any { it.address.equals(address, ignoreCase = true) }
                } catch (_: Throwable) {
                    false
                }
            if (connected) profileName(id) else null
        }

    /**
     * 尽力断开该设备的全部配置文件连接；[keepCallAudio] 为真时保留通话（HFP），只断媒体/低功耗音频。
     *
     * 真断开了东西时会先打一条「自己断开」归因标记（见 [markSelfDrop]）：紧接着的系统
     * `ACTION_ACL_DISCONNECTED` 广播是我们造成的，接收器不能当成下车去拆会话。
     * 什么都没连（返回空列表）则不动标记——别把宽限窗口白白撑大。
     *
     * @return 断开前在线的配置文件（空 = 本来就没连接，无需任何动作）
     */
    fun disconnect(
        context: Context,
        device: BluetoothDevice,
        allowed: () -> Boolean = { true },
        keepCallAudio: Boolean = false,
    ): List<String> {
        val address =
            try {
                device.address
            } catch (_: SecurityException) {
                return emptyList()
            }
        val targets = targetProfiles(keepCallAudio)
        val before = connectedNames(context, address).filter { name -> targets.any { profileName(it) == name } }
        if (before.isEmpty() || Thread.currentThread().isInterrupted || !allowed()) return emptyList()
        var started = false
        for (id in targets) {
            if (profileName(id) !in before) continue
            val service = proxy(context, id) ?: continue
            // Getting the proxy can block while an incoming RFCOMM session is admitted.
            val admitted = dropGate.dropIfCurrent(allowed) {
                if (!started) markSelfDrop(address)
                started = true
                disconnectProfile(service, device)
            }
            if (!admitted) break
        }
        if (!started) return emptyList()
        // 只允许配置文件级操作，不能升级成 BluetoothDevice.disconnect()：
        // 整个设备的断开可能连带影响系统配对及同设备的其它连接。
        if (allowed()) awaitDisconnected(context, address, 1_500L, targets)
        return before
    }

    /**
     * 标记「接下来 [graceMillis] 内该地址的 ACL 断开可能是我们自己造成的」。
     *
     * 为什么要这个标记：iAP2 的「只配对、不连接」策略会主动断车机的 HFP/A2DP
     * （个别 ROM 还退到设备级断开），系统随即广播 `ACTION_ACL_DISCONNECTED`。
     * 那条广播**不是下车**，接收器必须认出来并忽略——否则每次建链都会被自己的
     * 断开广播拆掉会话，还会和前台服务的 ACTION_STOP 串成刷屏回环。
     *
     * 正常不需要直接调：[disconnect] 在真断开前会自动标记。
     */
    fun markSelfDrop(
        address: String,
        graceMillis: Long = SELF_DROP_GRACE_MILLIS,
    ) {
        selfDropUntil[address.uppercase(Locale.US)] = SystemClock.elapsedRealtime() + graceMillis
    }

    /** 该地址此刻是否处在我们主动断开的宽限窗口内（窗口过期自动清掉）。 */
    fun isSelfDrop(address: String): Boolean {
        val key = address.uppercase(Locale.US)
        val until = selfDropUntil[key] ?: return false
        if (SystemClock.elapsedRealtime() <= until) return true
        selfDropUntil.remove(key)
        return false
    }

    /** 断开后仍在线的配置文件（用于日志判断是否真的断开）。 */
    fun stillConnected(
        context: Context,
        address: String,
    ): List<String> = connectedNames(context, address)

    private fun awaitDisconnected(
        context: Context,
        address: String,
        timeoutMillis: Long,
        targets: List<Int> = profiles,
    ): Boolean {
        val names = targets.map(::profileName)

        fun done() = connectedNames(context, address).none { it in names }

        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            if (done()) return true
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return done()
    }

    private fun proxy(
        context: Context,
        profile: Int,
    ): BluetoothProfile? {
        if (Thread.currentThread().isInterrupted) return null
        synchronized(proxies) { proxies[profile]?.let { return it } }
        val adapter =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter
                ?: return null
        // `getProfileProxy` 的回调经**主线程 Handler** 投递：若本方法跑在主线程，
        // 回调永远无法执行 → 必然白等到超时（1.2s）并返回 null。宁可显式失败也不
        // 静默卡顿——调用方必须转到后台线程（Iap2Bluetooth 的连接循环本就是后台）。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Log.w(TAG, "proxy() 在主线程调用——getProfileProxy 回调会被阻塞，返回 null")
            return null
        }
        val request = ProfileProxyRequest(proxies, profile)
        val requested =
            try {
                adapter.getProfileProxy(
                    context.applicationContext,
                    object : BluetoothProfile.ServiceListener {
                        override fun onServiceConnected(
                            id: Int,
                            service: BluetoothProfile,
                        ) {
                            if (!request.connected(service)) {
                                runCatching { adapter.closeProfileProxy(id, service) }
                            }
                        }

                        override fun onServiceDisconnected(id: Int) {
                            // 蓝牙服务重启后旧代理失效：清缓存，下次重新获取
                            request.disconnected()
                        }
                    },
                    profile,
                )
            } catch (_: Throwable) {
                false
            }
        if (!requested) return null
        return request.await(1_200)
    }

    /**
     * 断开某配置文件的连接。`disconnect(BluetoothDevice)` 是 @SystemApi（编译期
     * 不可见），反射调用；失败不抛，由调用方按最终状态判定。
     */
    private fun disconnectProfile(
        proxy: BluetoothProfile,
        device: BluetoothDevice,
    ): Boolean =
        try {
            proxy.javaClass
                .getMethod("disconnect", BluetoothDevice::class.java)
                .invoke(proxy, device)
                ?.let { it as? Boolean }
                ?: true
        } catch (_: Throwable) {
            false
        }
}

private fun Intent.aclTransport(device: BluetoothDevice): Int {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val transport = getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
        if (transport != BluetoothDevice.TRANSPORT_AUTO) return transport
    }
    val deviceType = try {
        device.type
    } catch (_: SecurityException) {
        return BluetoothDevice.TRANSPORT_AUTO
    } catch (_: RuntimeException) {
        return BluetoothDevice.TRANSPORT_AUTO
    }
    return when (deviceType) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> BluetoothDevice.TRANSPORT_BREDR
        BluetoothDevice.DEVICE_TYPE_LE -> BluetoothDevice.TRANSPORT_LE
        else -> BluetoothDevice.TRANSPORT_AUTO
    }
}

internal class CarPbapReadings(private val address: String) {
    class Snapshot(val reported: Boolean?)
    data class Sample(val connected: Boolean, val current: () -> Boolean)

    @Volatile private var reading = Snapshot(null)

    fun snapshot() = reading

    fun update(device: String, connected: Boolean?) {
        if (address.equals(device, ignoreCase = true)) reading = Snapshot(connected)
    }

    fun sample(before: Snapshot, listedConnected: Boolean): Sample? {
        if (reading !== before) return null
        // Android also returns an empty matching-device list on an IPC failure.
        val connected = if (before.reported == false) false else true.takeIf { listedConnected } ?: return null
        return Sample(connected) { reading === before }
    }
}

/** Observes the Android phonebook server for the current receiver. */
internal class CarPbapStatus(context: Context, private val address: String) :
    BluetoothProfile.ServiceListener, AutoCloseable {
    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val lock = Any()
    private val readings = CarPbapReadings(address)
    private var profileProxy: BluetoothProfile? = null
    private var available = false
    private var closed = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isInitialStickyBroadcast) return
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val off = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF
                synchronized(lock) { if (!closed) readings.update(address, false.takeIf { off }) }
                return
            }
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return
            val peer = runCatching { device.address }.getOrNull() ?: return
            val status = when (intent.action) {
                PBAP_CONNECTION_STATE_CHANGED -> when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTED -> true
                    BluetoothProfile.STATE_DISCONNECTED -> false
                    else -> null
                }
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val transport = intent.aclTransport(device)
                    if (transport == BluetoothDevice.TRANSPORT_LE) return
                    false.takeIf { transport == BluetoothDevice.TRANSPORT_BREDR &&
                        intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED }
                }
                else -> return
            }
            synchronized(lock) { if (!closed) readings.update(peer, status) }
        }
    }
    private val registered = runCatching {
        val filter = IntentFilter(PBAP_CONNECTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }.isSuccess

    init {
        runCatching { adapter?.getProfileProxy(app, this, PBAP_SERVER_PROFILE) }
    }

    fun invalidate() = synchronized(lock) { readings.update(address, null) }

    fun connectionState(): CarPbapReadings.Sample? {
        val (before, proxy) = synchronized(lock) {
            if (closed || app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
            readings.snapshot() to profileProxy?.takeIf { available }
        }
        val listedConnected = before.reported != false && proxy != null && runCatching {
            adapter?.isEnabled == true && proxy.getDevicesMatchingConnectionStates(intArrayOf(BluetoothProfile.STATE_CONNECTED))
                .any { address.equals(it.address, ignoreCase = true) }
        }.getOrDefault(false)
        return readings.sample(before, listedConnected)
    }

    override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
        if (profile != PBAP_SERVER_PROFILE) return
        val release = synchronized(lock) {
            if (closed) service else {
                val previous = profileProxy
                if (previous != null && previous !== service) readings.update(address, null)
                profileProxy = service
                available = true
                previous?.takeUnless { it === service }
            }
        }
        release?.let(::releaseProxy)
    }

    override fun onServiceDisconnected(profile: Int) {
        if (profile == PBAP_SERVER_PROFILE) synchronized(lock) {
            available = false
            readings.update(address, null)
        }
    }

    override fun close() {
        val release = synchronized(lock) {
            closed = true
            available = false
            readings.update(address, null)
            profileProxy.also { profileProxy = null }
        }
        if (registered) runCatching { app.unregisterReceiver(receiver) }
        release?.let(::releaseProxy)
    }

    private fun releaseProxy(proxy: BluetoothProfile) {
        runCatching { adapter?.closeProfileProxy(PBAP_SERVER_PROFILE, proxy) }
    }

    private companion object {
        // Android's BluetoothProfile.PBAP (PSE) constant is a system API.
        const val PBAP_SERVER_PROFILE = 6
        const val PBAP_CONNECTION_STATE_CHANGED = "android.bluetooth.pbap.profile.action.CONNECTION_STATE_CHANGED"
    }
}

internal class CarScoRoute(private val address: String, private val onConnected: (Long) -> Unit = {},
                          private val current: () -> Boolean = { true }) {
    data class Snapshot(val generation: Long = 0, val reportedConnected: Boolean = false, val classicLinkDown: Boolean = false)

    private val state = AtomicReference(Snapshot())
    val generation: Long get() = state.get().generation
    val reportedConnected: Boolean get() = current() && state.get().reportedConnected
    fun snapshot(): Snapshot = state.get()

    fun connected(device: String): Boolean {
        if (!current() || !address.equals(device, ignoreCase = true)) return false
        val previous = state.getAndUpdate {
            // Every broadcast supersedes a concurrent profile query, including repeat notifications.
            if (it.classicLinkDown) it else if (it.reportedConnected) it.copy() else Snapshot(it.generation + 1, true)
        }
        if (previous.classicLinkDown) return false
        if (!previous.reportedConnected && current()) onConnected(previous.generation + 1)
        return true
    }

    fun disconnected(device: String) {
        if (address.equals(device, ignoreCase = true)) state.updateAndGet { it.copy(reportedConnected = false) }
    }

    fun classicLinkChanged(device: String, connected: Boolean) {
        if (!current() || !address.equals(device, ignoreCase = true)) return
        state.updateAndGet { it.copy(reportedConnected = connected && it.reportedConnected, classicLinkDown = !connected) }
    }

    fun reconcileObservation(before: Snapshot, profileSco: Boolean?, selectedSco: Boolean?): Boolean? {
        // BluetoothHeadset returns false on some IPC failures. Only the actual route can prove release.
        val observed = if (profileSco == true) true else selectedSco
        if (!current() || state.get() !== before) return null
        if (before.classicLinkDown) return false
        if (observed != null && before.reportedConnected != observed) {
            val next = if (observed) Snapshot(before.generation + 1, true)
                else before.copy(reportedConnected = false)
            if (!state.compareAndSet(before, next)) return null
            if (observed && current()) onConnected(next.generation)
        }
        return observed.takeIf { current() }
    }

    fun mayStart(offeredAt: Long, scoConnected: () -> Boolean?): Boolean {
        if (!current()) return false
        val initial = state.get()
        if (offeredAt != initial.generation || initial.reportedConnected) return false
        val observed = scoConnected()
        if (observed == true) {
            reconcileObservation(initial, profileSco = true, selectedSco = null)
            return false
        }
        // Once this car had SCO, require a fresh release proof before reopening AirPlay.
        if (offeredAt != 0L && observed == null) return false
        return current() && state.get().let { it.generation == offeredAt && !it.reportedConnected }
    }

    companion object {
        fun confirmsRelease(currentNonCarRoute: Boolean, carScoPortListed: Boolean, bluetoothScoOn: Boolean?): Boolean =
            currentNonCarRoute && (!carScoPortListed || bluetoothScoOn == false)
    }
}

/** Read-only HEADSET state for the car associated with the active projection. */
internal class CarHfpAudio(context: Context, private val address: String, private val current: () -> Boolean,
                           onScoConnected: (Long) -> Unit) :
    BluetoothProfile.ServiceListener, AutoCloseable {
    private data class Headset(val proxy: BluetoothHeadset, val available: Boolean)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val audio = app.getSystemService(AudioManager::class.java)
    private val ready = CompletableDeferred<Unit>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val route = CarScoRoute(address, onScoConnected, current)
    val routeGeneration: Long get() = route.generation
    private val lock = Any()
    private var headset: Headset? = null
    private var closed = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isInitialStickyBroadcast || !current()) return
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF
            ) {
                route.disconnected(address)
                changed.trySend(Unit)
                return
            }
            if (intent.action != BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED &&
                intent.action != BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED &&
                intent.action != BluetoothDevice.ACTION_ACL_CONNECTED &&
                intent.action != BluetoothDevice.ACTION_ACL_DISCONNECTED
            ) return
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return
            if (!address.equals(device.address, ignoreCase = true)) return
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED || intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
                val transport = intent.aclTransport(device)
                if (transport != BluetoothDevice.TRANSPORT_BREDR) return
                route.classicLinkChanged(device.address, intent.action == BluetoothDevice.ACTION_ACL_CONNECTED)
            } else if (intent.action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> route.classicLinkChanged(device.address, true)
                    BluetoothProfile.STATE_DISCONNECTED -> route.disconnected(device.address)
                }
            } else {
                when (state) {
                    BluetoothHeadset.STATE_AUDIO_CONNECTED -> route.connected(device.address)
                    BluetoothHeadset.STATE_AUDIO_DISCONNECTED -> route.disconnected(device.address)
                }
            }
            changed.trySend(Unit)
        }
    }
    private val registered = runCatching {
        val filter = IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED).apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }.isSuccess

    init {
        val requested = runCatching {
            adapter?.getProfileProxy(app, this, BluetoothProfile.HEADSET) == true
        }.getOrDefault(false)
        if (!requested) ready.complete(Unit)
    }

    suspend fun awaitInitialState() { withTimeoutOrNull(1_200L) { ready.await() } }

    suspend fun awaitChange(timeoutMs: Long) { withTimeoutOrNull(timeoutMs) { changed.receive() } }

    override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
        if (profile != BluetoothProfile.HEADSET || service !is BluetoothHeadset) return
        val release = synchronized(lock) {
            if (closed) {
                service
            } else {
                val previous = headset
                headset = Headset(service, available = true)
                previous?.proxy?.takeUnless { it === service }
            }
        }
        release?.let(::releaseProxy)
        ready.complete(Unit)
        changed.trySend(Unit)
    }

    override fun onServiceDisconnected(profile: Int) {
        if (profile != BluetoothProfile.HEADSET) return
        // Retain the previous proxy for release. Its SCO query fails while the profile is offline.
        synchronized(lock) { headset = headset?.copy(available = false) }
        ready.complete(Unit)
        changed.trySend(Unit)
    }

    /** Classic HFP control can be connected while SCO is still inactive. */
    fun readCallAudioState(): Boolean? {
        val observed = observeCallAudio()
        if (!current()) return null
        return if (route.reportedConnected) true else observed
    }

    private fun observeCallAudio(): Boolean? {
        val active = synchronized(lock) { if (closed || !current()) return null else headset }
        val before = route.snapshot()
        val profileSco = active?.takeIf { it.available }?.let { querySco(it.proxy) }
        val selectedSco = if (profileSco == true) null else selectedCallSco()
        return synchronized(lock) {
            if (closed || headset !== active) return@synchronized null
            route.reconcileObservation(before, profileSco, selectedSco)
        }
    }

    @Suppress("DEPRECATION") // The audio service's SCO state distinguishes an available port from active audio.
    private fun selectedCallSco(): Boolean? {
        val manager = audio ?: return null
        return runCatching {
            if (manager.mode != AudioManager.MODE_IN_CALL) return@runCatching null
            val device = manager.communicationDevice ?: return@runCatching null
            if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                if (address.equals(device.address, ignoreCase = true)) return@runCatching true
                if (device.address.isBlank()) return@runCatching null
            }
            if (device.type == AudioDeviceInfo.TYPE_UNKNOWN) return@runCatching null
            // A fallback earpiece can be reported when the communication route is unresolved.
            // Verify the selected port and distinguish a listed SCO port from active SCO audio.
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val selectedExists = outputs.any { it.id == device.id && it.type == device.type && it.address == device.address }
            val targetScoExists = outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                    (it.address.isBlank() || address.equals(it.address, ignoreCase = true))
            }
            val bluetoothScoOn = if (selectedExists && targetScoExists) manager.isBluetoothScoOn else null
            val stillSelected = manager.communicationDevice
            val currentNonCarRoute = selectedExists && manager.mode == AudioManager.MODE_IN_CALL &&
                stillSelected != null && stillSelected.id == device.id && stillSelected.type == device.type &&
                stillSelected.address == device.address
            false.takeIf { CarScoRoute.confirmsRelease(currentNonCarRoute, targetScoExists, bluetoothScoOn) }
        }.getOrNull()
    }

    private fun querySco(proxy: BluetoothHeadset): Boolean? {
        return try {
            proxy.connectedDevices.any { it.address.equals(address, true) && proxy.isAudioConnected(it) }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    fun mayStart(offeredAt: Long): Boolean {
        val allowed = route.mayStart(offeredAt, ::observeCallAudio)
        if (!allowed) changed.trySend(Unit)
        return allowed
    }

    override fun close() {
        if (registered) app.unregisterReceiver(receiver)
        val release = synchronized(lock) {
            closed = true
            headset?.proxy.also { headset = null }
        }
        release?.let(::releaseProxy)
    }

    private fun releaseProxy(proxy: BluetoothHeadset) {
        runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
    }
}
