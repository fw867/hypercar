package io.github.hypercar.spike

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import io.github.hypercar.session.AsyncLogcat as Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import io.github.hypercar.BuildConfig
import io.github.hypercar.carui.AmapEntry
import io.github.hypercar.carui.APPLE_MUSIC_PACKAGE
import io.github.hypercar.carui.MapPresentation
import io.github.hypercar.carui.amapStartArguments
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ShellHostContext<T : Any>(
    initial: T?,
    private val uid: (T) -> Int,
    private val packageForCaller: (String, Int) -> T?,
) {
    private val expectedUid = initial?.let(uid)
    // Shizuku 13 can supply an Application with the profile's UID but the shell's user-0
    // PackageManager. Resolve a fresh package context for secondary users before publishing it.
    @Volatile var context: T? = initial?.takeIf { uid(it) in 0 until 100_000 }
        private set

    @Synchronized fun authorize(callerUid: Int): Boolean {
        if (expectedUid != null && expectedUid != callerUid) return false
        context?.let { return uid(it) == callerUid }
        val resolved = packageForCaller(BuildConfig.APPLICATION_ID, callerUid) ?: return false
        if (uid(resolved) != callerUid) return false
        context = resolved
        return true
    }
}

/**
 * SPIKE-P0：跑在 **Shizuku UserService** 进程里的最小 shell 端。
 *
 * 为什么需要它：Android 14+ 起，普通 App 建「非 OWN_CONTENT_ONLY」虚拟屏会被当成屏幕共享，
 * 直接 `SecurityException: Requires CAPTURE_VIDEO_OUTPUT`；而要让副屏能接受触摸/拥有焦点，
 * 还需要 `SUPPORTS_TOUCH | OWN_FOCUS | TRUSTED` 这些隐藏 flag。shell UID 具备
 * `CAPTURE_VIDEO_OUTPUT` / `ADD_MIRROR_DISPLAY`，且非 App UID 不受 hidden-API 限制——
 * 所以把「建屏」这一步搬到 shell 进程（与 headless-android / ShadowAuto 同款做法）。
 *
 * 进程模型：Shizuku 用 app_process 以 shell 身份加载本类并实例化；它不是 Android Service，
 * 通过客户端 Binder 的死亡通知释放虚拟屏，即使 App 被更新或强制退出。
 */
class SpikeShellService @JvmOverloads constructor(context: Context? = null) : ISpikeShell.Stub() {

    private val hostContext = ShellHostContext(context?.takeIf { it.packageName == BuildConfig.APPLICATION_ID },
        { it.applicationInfo.uid }, ::packageContextForCaller)
    private val appContext: Context? get() = hostContext.context

    override fun seekAppleMusic(token: MediaSession.Token, mediaId: String, positionMs: Long,
                                admission: IPlaybackMediaRefreshAdmission): Boolean {
        val context = appContext ?: return false
        if (Binder.getCallingUid() != context.applicationInfo.uid || mediaId.isBlank()) return false
        val identity = Binder.clearCallingIdentity()
        return try {
            val player = MediaController(context.createPackageContext("com.android.shell", 0), token)
            if (player.packageName != APPLE_MUSIC_PACKAGE) return false
            val actions = player.playbackState?.actions ?: return false
            val track = player.metadata ?: return false
            if (actions and PlaybackState.ACTION_SEEK_TO == 0L ||
                track.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) != mediaId ||
                positionMs !in 0L..track.getLong(MediaMetadata.METADATA_KEY_DURATION) ||
                !admission.isCurrent) return false
            player.transportControls.seekTo(positionMs)
            true
        } catch (_: Exception) {
            false
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun divertedPlaybackCounts(): IntArray = readDivertedCounts(strict = false)
    override fun corsairDivertedPlaybackCounts(): IntArray = readDivertedCounts(strict = true)

    private fun readDivertedCounts(strict: Boolean): IntArray {
        val context = appContext ?: return intArrayOf()
        val uid = context.applicationInfo.uid
        if (android.os.Binder.getCallingUid() != uid) return intArrayOf()
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val audio = checkNotNull(context.getSystemService(android.media.AudioManager::class.java))
            io.github.hypercar.yadea.HeadsetPlayback.divertedCounts(audio, uid, strict)
        } catch (_: Exception) {
            intArrayOf()
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    private val callAudioLifetime = CallAudioServiceLifetime()
    private val idle = ShellServiceIdle(SystemClock.elapsedRealtime(), IDLE_TIMEOUT_MS)
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "hypercar-shell-idle").apply { isDaemon = true }
    }
    private val hostLock = Any()
    private val hostDeath = IBinder.DeathRecipient { stopForServiceExit("host_died") }
    private var host: IBinder? = null
    private val callAudioBrokerLock = Any()
    private val callAudioBrokerDeath = IBinder.DeathRecipient { stopForServiceExit("shizuku_died") }
    @Volatile private var callAudioBroker: IBinder? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Shizuku invokes this reserved transaction when replacing or removing a UserService.
        if (code == IBinder.LAST_CALL_TRANSACTION - 100) {
            data.enforceInterface(ISpikeShell.DESCRIPTOR)
            if (android.os.Binder.getCallingUid() != Process.myUid()) return false
            stopForServiceExit("shizuku_destroyed")
            return true
        }
        if (code !in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
            return super.onTransact(code, data, reply, flags)
        }
        if (!hostContext.authorize(android.os.Binder.getCallingUid()))
            throw SecurityException("HyperCar UserService caller UID mismatch")
        if (!idle.begin()) throw DeadObjectException()
        return try { super.onTransact(code, data, reply, flags) }
        finally { idle.end(SystemClock.elapsedRealtime()) }
    }

    private fun retireIfIdle() {
        val checkStarted = SystemClock.elapsedRealtime()
        val displayInUse = synchronized(lock) { displays.isNotEmpty() || physicalScreenOff }
        if (displayInUse || carPlusWatcher != null || playbackAudio.hasActiveCapture() || splitPlaybackAudio.hasActiveCapture() ||
            wifiSelection.hasActiveLease() || bluetoothDiscovery.hasActiveLease() ||
            (callAudio.isInitialized() && callAudio.value.hasActiveResources())) {
            idle.noteBusy(SystemClock.elapsedRealtime())
            return
        }
        // A Binder call may have arrived while we checked the resources.
        if (idle.tryRetire(checkStarted)) stopForServiceExit("idle")
    }

    private fun stopForServiceExit(reason: String) {
        if (!callAudioLifetime.startStopping()) return
        idle.stop()
        idleExecutor.shutdown()
        Log.i(TAG, "USER-SERVICE: retiring reason=$reason pid=${Process.myPid()}")
        Thread({
            // If AudioService is stuck, process exit releases the OFD lock and preserves the journal.
            SystemClock.sleep(750)
            Process.killProcess(Process.myPid())
        }, "hypercar-shell-exit").apply { isDaemon = true; start() }
        Thread({
            runCatching { wifiSelection.stopActive() }
        }, "hypercar-shell-wifi-cleanup").apply { isDaemon = true; start() }
        Thread({
            if (callAudio.isInitialized()) callAudio.value.stopForServiceExit()
            runCatching { carPlusWatcher?.second?.close() }
            runCatching { stopAudioCapture() }
            runCatching { releaseDisplay() }
            runCatching { bluetoothDiscovery.stopActive() }
        }, "hypercar-shell-cleanup").apply { isDaemon = true; start() }
    }

    override fun attachHost(host: IBinder?): Boolean {
        if (host == null || android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        return synchronized(hostLock) {
            if (callAudioLifetime.stopping) return@synchronized false
            val attached = this.host
            if (attached != null) return@synchronized attached == host && host.isBinderAlive
            runCatching { host.linkToDeath(hostDeath, 0) }.getOrElse {
                stopForServiceExit("host_unavailable")
                return@synchronized false
            }
            callAudioLifetime.whileRunning { this.host = host } != null
        }
    }

    override fun attachCallAudioBroker(broker: IBinder?): Boolean {
        if (broker == null || android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        return synchronized(callAudioBrokerLock) {
            if (callAudioLifetime.stopping) return@synchronized false
            val attached = callAudioBroker
            if (attached != null) return@synchronized attached == broker && broker.isBinderAlive
            // A broker crash cannot send the reserved destroy transaction to its UserService.
            runCatching { broker.linkToDeath(callAudioBrokerDeath, 0) }.getOrElse {
                stopForServiceExit("shizuku_unavailable")
                return@synchronized false
            }
            callAudioLifetime.whileRunning { callAudioBroker = broker } != null
        }
    }

    private fun acceptsCallAudio() = !callAudioLifetime.stopping && callAudioBroker?.isBinderAlive == true

    private val playbackAudio = ShellPlaybackAudio()
    private val splitPlaybackAudio = SplitPlaybackAudio()
    private val callDiagnostics = CallAudioDiagnostics()
    private val callIdentity: ShellCallIdentity by lazy {
        ShellCallIdentity(onRevoked = { id ->
            if (callAudio.isInitialized()) callAudio.value.revoke(id)
        }, trace = callDiagnostics::record)
    }
    private val callStateMonitor by lazy { ShellCallStateMonitor(callIdentity, callDiagnostics::record) }
    private val callAudio: Lazy<ShellCallAudio> = lazy { ShellCallAudio(callIdentity, callDiagnostics::record, callAudioLifetime) }

    override fun pollCallAudioIdentity(verify: Boolean, publishedThrough: Long): Array<String>? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val active = if (verify && acceptsCallAudio()) callStateMonitor.run { callIdentity.currentBridgeIdentity() } else null
            val batch = callDiagnostics.readAfter(publishedThrough)
            (listOf(active?.lease.orEmpty(), active?.retryKey.orEmpty(), batch.firstSequence.toString()) + batch.lines)
                .toTypedArray()
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun callAudioStatus(): String? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return null
        val endpoint = if (callAudio.isInitialized()) callAudio.value.diagnosticStatus() else "idle"
        return "identity=${callIdentity.diagnosticStatus()} endpoint=$endpoint"
    }

    override fun callAudioOfferStatus(token: Long, offer: Long): String? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid || !callAudio.isInitialized()) return null
        return callAudio.value.diagnosticStatus(token, offer)
    }

    override fun openCallAudio(owner: IBinder, token: Long, offer: Long, callId: String, rate: Int,
                               route: ICallAudioRoute): android.os.ParcelFileDescriptor? {
        val context = appContext ?: return null
        if (!acceptsCallAudio() || android.os.Binder.getCallingUid() != context.applicationInfo.uid) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try { callAudio.value.open(context, owner, token, offer, callId, rate, route) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun closeCallAudio(token: Long, offer: Long) {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return
        val identity = android.os.Binder.clearCallingIdentity()
        try { if (callAudio.isInitialized()) callAudio.value.close(token, offer) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun revokeCallAudio(token: Long, offer: Long) {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid || !callAudio.isInitialized()) return
        val identity = android.os.Binder.clearCallingIdentity()
        try { callAudio.value.revokeOffer(token, offer) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun setCallOutputJournal(journal: ParcelFileDescriptor?, bootCount: Int): Boolean {
        val context = appContext
        if (journal == null) return false
        if (!acceptsCallAudio() || context == null || android.os.Binder.getCallingUid() != context.applicationInfo.uid || bootCount < 0) {
            runCatching { journal.close() }
            return false
        }
        return callAudio.value.setOutputJournal(context, journal, bootCount)
    }

    override fun hasCallOutputJournal(): Boolean = acceptsCallAudio() &&
        android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid &&
        callAudio.isInitialized() && callAudio.value.hasOutputJournal()
    @Volatile private var splitCaptureRequested = false
    private val bluetoothDiscovery = ShellBluetoothDiscovery()
    private val wifiSelection = ShellWifiSelection()
    override fun startWifiSelection(owner: IBinder, token: String, ssid: String, bssid: String, uid: Int, protocolFrequency: Int): String {
        if (android.os.Binder.getCallingUid() != uid || appContext?.applicationInfo?.uid != uid)
            return "ERR Wi-Fi request owner mismatch"
        val identity = android.os.Binder.clearCallingIdentity()
        return try { wifiSelection.start(owner, token, ssid, bssid, uid, protocolFrequency) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }
    override fun stopWifiSelection(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { wifiSelection.stop(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun isWifiSelectionAwaitingChoice(token: String): Boolean =
        android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid && wifiSelection.isAwaitingChoice(token)

    override fun hasSavedWifiWithAutojoin(ssid: String): Boolean {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try { runCatching { ShellCarWifi.hasSavedWifiWithAutojoin(ssid) }.getOrDefault(false) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }
    override fun startBluetoothDiscoverable(owner: IBinder, token: String, seconds: Int): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.start(appContext, owner, token, seconds) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun isWifiStationJoiningOrConnected(ssid: String): Boolean {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try { runCatching { ShellCarWifi.isWifiStationJoiningOrConnected(ssid) }.getOrDefault(false) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun stopBluetoothDiscoverable(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.stop(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun renewBluetoothDiscoverable(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.renew(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startAudioCapture(owner: IBinder): android.os.ParcelFileDescriptor? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            splitPlaybackAudio.stop()
            splitCaptureRequested = false
            appContext?.let { playbackAudio.start(it, owner) }
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startSplitAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = true
            appContext?.let { splitPlaybackAudio.start(it, owner, navigationUid) }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startTimedAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = navigationUid >= 0
            appContext?.let { context ->
                if (splitCaptureRequested) splitPlaybackAudio.start(context, owner, navigationUid, timedMedia = true)
                else playbackAudio.start(context, owner, timedMedia = true)?.let { arrayOf(it) }
            }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Volatile private var carPlusWatcher: Pair<IBinder, WechatCallAudio>? = null
    private val watcherLock = Any()

    override fun watchCarPlusWechat(owner: IBinder, token: Long, offer: IWechatAudioOffer): Boolean {
        val context = appContext ?: return false
        if (android.os.Binder.getCallingUid() != context.applicationInfo.uid || !acceptsCallAudio() ||
            Build.VERSION.SDK_INT < 36 || Process.myUid() != 2000 || token <= 0) return false
        val identity = android.os.Binder.clearCallingIdentity()
        try {
            val uid = context.packageManager.getApplicationInfo("com.tencent.mm", 0).uid
            if (uid < 10000 || offer.currentToken() != token) return false
            val call = WechatCallAudio(context, uid, offer, ::acceptsCallAudio, token)
            synchronized(watcherLock) {
                // A stale registration must never displace a newer projection.
                if (carPlusWatcher != null || !acceptsCallAudio()) return false
                carPlusWatcher = owner to call
            }
            var installed = false
            try {
                call.listen()
                installed = acceptsCallAudio() && offer.currentToken() == token && carPlusWatcher?.second === call
                return installed
            } finally {
                if (!installed) retireWechatWatcher(owner)
            }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    private fun retireWechatWatcher(owner: IBinder) {
        val call = synchronized(watcherLock) {
            val active = carPlusWatcher?.takeIf { it.first == owner } ?: return
            carPlusWatcher = null
            active.second
        }
        call.close()
    }

    override fun stopCarPlusWechat(owner: IBinder) {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return
        val identity = android.os.Binder.clearCallingIdentity()
        try { retireWechatWatcher(owner) } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun matchesCarPlusWechat(token: Long, attempt: Long): Boolean {
        if (Binder.getCallingUid() != appContext?.applicationInfo?.uid ||
            !acceptsCallAudio() || Process.myUid() != 2000) return false
        val watcher = carPlusWatcher?.second ?: return false
        val identity = Binder.clearCallingIdentity()
        return try {
            watcher.matchesCall(token, attempt) && carPlusWatcher?.second === watcher
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    override fun endCarPlusWechat(token: Long, attempt: Long, guard: IWechatClickGuard): Boolean {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid ||
            !acceptsCallAudio() || Process.myUid() != 2000) return false
        val watcher = carPlusWatcher?.second ?: return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            inspection.wechat {
                WechatVoiceWindow.hangup {
                    carPlusWatcher?.second === watcher && guard.isCurrent() && watcher.matchesCall(token, attempt)
                }
            }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startWechatSplitCapture(owner: IBinder, navigationUid: Int, wechatUid: Int,
                                                       offer: IWechatAudioOffer): Array<ParcelFileDescriptor>? {
        val context = appContext ?: return null
        if (android.os.Binder.getCallingUid() != context.applicationInfo.uid || !acceptsCallAudio() ||
            Build.VERSION.SDK_INT < 37 || Process.myUid() != 2000 || wechatUid < 10000) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            if (context.packageManager.getApplicationInfo("com.tencent.mm", 0).uid != wechatUid) return null
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = true
            splitPlaybackAudio.start(context, owner, navigationUid, timedMedia = true,
                wechat = WechatCallAudio(context, wechatUid, offer, ::acceptsCallAudio))
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    private fun wechatWindow(caller: String, answer: Boolean, guard: IWechatClickGuard?): Boolean {
        val context = appContext ?: return false
        val uid = android.os.Binder.getCallingUid()
        if (uid != context.applicationInfo.uid || uid !in 10000..99999 ||
            Process.myUid() != 2000 || !acceptsCallAudio()) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            inspection.wechat { WechatVoiceWindow.inspect(caller, answer, guard) }
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    override fun findWechatVoiceWindow(caller: String) = wechatWindow(caller, false, null)

    override fun clickWechatVoiceButton(caller: String, answer: Boolean, guard: IWechatClickGuard) =
        wechatWindow(caller, answer, guard)

    override fun readBaiduGuidance(owner: IBinder, displayId: Int): String? {
        val context = appContext ?: return null
        if (displayId <= 0 || context.packageName != BuildConfig.APPLICATION_ID ||
            android.os.Binder.getCallingUid() != context.applicationInfo.uid ||
            Process.myUid() != 2000 && Process.myUid() != 0) return null
        val deadline = SystemClock.elapsedRealtime() + 900
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val (vd, surface) = synchronized(lock) {
                val display = displays[displayId] ?: return null
                display to (display.surface ?: return null)
            }
            // Never hold the registry lock while talking to Accessibility or the map process.
            fun attached() = !callAudioLifetime.stopping && owner.isBinderAlive && surface.isValid &&
                synchronized(lock) { displayLease.owns(owner) && displays[displayId] === vd && vd.surface === surface } &&
                SystemClock.elapsedRealtime() < deadline
            fun target() = attached() && vd.display.isValid && vd.display.displayId == displayId &&
                BaiduGuidanceWindow.target(displayId, vd.display.name)
            inspection.map { allowed ->
                if (!target()) return@map null
                BaiduGuidanceWindow.read(displayId) { allowed() && attached() }
                    ?.takeIf { target() && SystemClock.elapsedRealtime() < deadline }
            }
        } catch (_: Exception) { null }
        catch (_: LinkageError) { null }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun setWechatIncoming(owner: IBinder, incoming: Boolean) {
        if (acceptsCallAudio() && android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid)
            splitPlaybackAudio.setWechatIncoming(owner, incoming)
    }

    @Synchronized override fun stopAudioCapture() {
        val identity = android.os.Binder.clearCallingIdentity()
        try {
            splitPlaybackAudio.stop()
            playbackAudio.stop()
            splitCaptureRequested = false
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun audioCaptureStatus(): String = if (splitCaptureRequested) splitPlaybackAudio.status else playbackAudio.status

    @Synchronized override fun requestPlaybackMediaRefresh(owner: IBinder, admission: IPlaybackMediaRefreshAdmission): Boolean =
        if (splitCaptureRequested) splitPlaybackAudio.requestMediaRefresh(owner, admission)
        else playbackAudio.requestMediaRefresh(owner, admission)

    // Both Shizuku constructor paths run after ActivityThread.systemMain().
    private fun packageContextForCaller(packageName: String, callerUid: Int): Context? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("currentActivityThread").invoke(null) ?: return null
            val system = activityThread.getMethod("getSystemContext").invoke(thread) as Context
            Context::class.java.getMethod("createPackageContextAsUser", String::class.java,
                Integer.TYPE, UserHandle::class.java)
                .invoke(system, packageName, 0, UserHandle.getUserHandleForUid(callerUid)) as Context
        } catch (e: Exception) {
            Log.w(TAG, "USER-SERVICE: cannot resolve host package for uid=$callerUid", e)
            null
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    init {
        Log.i(TAG, "service init context=${appContext != null}")
        idleExecutor.scheduleWithFixedDelay({
            runCatching { retireIfIdle() }.onFailure { Log.w(TAG, "USER-SERVICE: idle check failed", it) }
        }, 10_000L, 10_000L, TimeUnit.MILLISECONDS)
    }

    override fun createDisplay(
        owner: IBinder,
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
        flags: Int,
        name: String,
    ): String {
        val ctx = appContext ?: return "ERR 没有 Context"
        // 关键：Android 17 的 DisplayManagerService 会校验 packageName 与调用 uid 的包列表。
        // UserService 的 uid 是 shell(2000)，Context 却是宿主 App 的（io.github.hypercar）→
        //   SecurityException: packageName must match the owner uid
        // 传 null 也会被拒（已实测）。这里把包名覆盖成 shell uid 自己登记的包名再试。
        synchronized(lock) {
            if (!displayLease.bind(owner) { callback ->
                    val death = IBinder.DeathRecipient { callback() }
                    runCatching {
                        owner.linkToDeath(death, 0)
                        val unlink: () -> Unit = { runCatching { owner.unlinkToDeath(death, 0) } }
                        unlink
                    }.getOrNull()
                }) return "ERR display owner disconnected"
            val base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            // 隐藏 flag（AOSP DisplayManager.java）：SUPPORTS_TOUCH=1<<6、
            // TRUSTED=1<<10、OWN_FOCUS=1<<14。OWN_FOCUS 要求 display 同时 TRUSTED。
            val touch = 1 shl 6
            val trusted = 1 shl 10
            val ownFocus = 1 shl 14
            // cardeck 2026-10-23 实测：虚拟屏必须进自己的 DisplayGroup，否则物理主屏
            // 断电/锁屏时整组跟着 OFF（车机侧表现为黑屏/冻结）。OWN_DISPLAY_GROUP 要求
            // TRUSTED（shell 已具备）；ALWAYS_UNLOCKED 另有权限，部分 ROM 不给，故三级降级。
            val ownGroup = SpikeShell.OWN_DISPLAY_GROUP_FLAG
            val alwaysUnlocked = SpikeShell.ALWAYS_UNLOCKED_DISPLAY_FLAG
            val candidates = intArrayOf(
                base or flags or touch or ownFocus or trusted or ownGroup or alwaysUnlocked,
                base or flags or touch or ownFocus or trusted or ownGroup,
                base or flags or touch or ownFocus or trusted,
                base or flags or touch or ownFocus,
                base or flags or touch,
                base or flags,
            )

            var lastError: Throwable? = null
            var lastLabel = ""
            val failedCandidates = mutableListOf<String>()
            for (pkg in listOf("com.android.shell", "android")) {
                val dm = runCatching {
                    val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                    ctor.isAccessible = true
                    ctor.newInstance(PackageOverrideContext(ctx, pkg)) as DisplayManager
                }.getOrElse {
                    SpikeReport.add("SHELL", "构造 DisplayManager(pkg=$pkg) 失败: ${it.message}")
                    failedCandidates += "$pkg/manager=${it.javaClass.simpleName}:${it.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(160)}"
                    null
                } ?: continue
                SpikeReport.add("SHELL", "尝试 package=$pkg（真实 uid=${android.os.Process.myUid()}）")
                for (candidate in candidates) {
                    try {
                        val vd = dm.createVirtualDisplay(name, width, height, dpi, surface, candidate)
                        if (vd != null) {
                            display = vd
                            displays[vd.display.displayId] = vd
                            displaySizes[vd.display.displayId] = Triple(width, height, dpi)
                            displayCreationFlags[vd.display.displayId] = candidate
                            // Trusted secondary displays still default to FALLBACK_DISPLAY on some ROMs.
                            // Set this before launching any activity so search keyboards join the encoded display.
                            val flagsGranted = runCatching { vd.display.flags }.getOrNull()
                            val ime = ShellDisplayWindow.configureIme(vd.display, flagsGranted)
                            val grantedFlags = flagsGranted?.let { "0x${it.toString(16)}" } ?: "unknown"
                            val failures = failedCandidates.joinToString(" | ").ifEmpty { "none" }
                            val migration = if (name == SpikeShell.MEDIA_CARD_DISPLAY_NAME &&
                                android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
                                ShellDisplayWindow.movesContentToPrimary(vd.display.displayId)) "moveToPrimary=true " else ""
                            val msg = "OK id=${vd.display.displayId} ${migration}flags=0x${candidate.toString(16)} package=$pkg ime=$ime " +
                                "grantedDisplayFlags=$grantedFlags rejected=[$failures]"
                            Log.i(TAG, "createDisplay $msg")
                            SpikeReport.add("SHELL", "createDisplay $msg")
                            return msg
                        }
                        Log.w(TAG, "createDisplay(pkg=$pkg) 返回 null，flags=0x${candidate.toString(16)}")
                        failedCandidates += "$pkg/0x${candidate.toString(16)}=null"
                    } catch (t: Throwable) {
                        lastError = t
                        lastLabel = "pkg=$pkg flags=0x${candidate.toString(16)}"
                        failedCandidates += "$pkg/0x${candidate.toString(16)}=${t.javaClass.simpleName}:${t.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(160)}"
                        Log.w(TAG, "createDisplay $lastLabel 失败: $t")
                    }
                }
            }
            val stack = lastError?.stackTraceToString()?.take(1200).orEmpty()
            return "ERR 全部失败（$lastLabel）: ${lastError?.javaClass?.name}: ${lastError?.message}\n$stack\n" +
                "rejected=[${failedCandidates.joinToString(" | ")}]"
        }
    }

    override fun releaseDisplay(): String = synchronized(lock) {
        val had = displays.size
        releaseDisplaysLocked()
        if (physicalScreenOff) {
            runCatching { setPhysicalScreenPower(true) }
        }
        "OK released=$had"
    }

    // Keep the original Binder slot, but never execute a request without the caller's current ticket.
    override fun restoreProjectionDisplayPower(owner: IBinder, displayId: Int): String = "stale"

    override fun detachMapSurface(owner: IBinder, displayId: Int,
                                  admission: IMapCardTouchAdmission): String = synchronized(lock) {
        if (displayId <= 0 || !owner.isBinderAlive || !displayLease.owns(owner)) return@synchronized "stale"
        val vd = displays[displayId] ?: return@synchronized "missing"
        runCatching {
            val target = vd.display
            if (!target.isValid || target.displayId != displayId || !target.name.startsWith("hypercar-map-") ||
                vd.surface?.isValid != true || target.state != Display.STATE_ON ||
                !admission.isCurrent || target.state != Display.STATE_ON) return@synchronized "stale"
            vd.surface = null
            "OK"
        }.getOrElse { "ERR ${it.javaClass.simpleName}" }
    }

    override fun restoreCurrentProjectionPower(owner: IBinder, displayId: Int,
                                               admission: IMapCardTouchAdmission): String =
        restoreAuthorizedPower(owner, displayId, admission, media = false)

    override fun restoreCurrentMediaPower(owner: IBinder, displayId: Int,
                                          admission: IMapCardTouchAdmission): String =
        restoreAuthorizedPower(owner, displayId, admission, media = true)

    private fun restoreAuthorizedPower(owner: IBinder, displayId: Int, admission: IMapCardTouchAdmission,
                                       media: Boolean): String {
        val ctx = appContext ?: return "stale"
        if (ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, android.os.Binder.getCallingUid(), Process.myUid()))
            return "stale"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            restoreDisplayPower(owner, displayId, admission, media)
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    private fun restoreDisplayPower(owner: IBinder, displayId: Int, admission: IMapCardTouchAdmission,
                                    media: Boolean): String = synchronized(lock) {
        // Keep release and surface detachment serialized with the per-display request.
        if (displayId <= 0 || !owner.isBinderAlive || !displayLease.owns(owner)) return@synchronized "stale"
        val vd = displays[displayId] ?: return@synchronized "missing"
        runCatching {
            val target = vd.display
            if (!target.isValid || target.displayId != displayId || vd.surface?.isValid != true ||
                !projectionPowerTarget(displayId, target.name, media)) return@synchronized "inactive"
            if (target.state != Display.STATE_OFF) return@synchronized "already_changed"
            // This is deliberately display-scoped. Never use a device wake or a global power fallback.
            val api = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val instance = api.getMethod("getInstance").invoke(null)
            val request = api.getMethod("requestDisplayPower", Integer.TYPE, Integer.TYPE)
            if (!admission.isCurrent || !owner.isBinderAlive || !target.isValid ||
                vd.surface?.isValid != true || target.state != Display.STATE_OFF) return@synchronized "stale"
            // Display queries can block across a pane change. Recheck the app's visibility
            // after them, while surface replacement and display release are still serialized.
            if (media && (!admission.isCurrent || target.state != Display.STATE_OFF)) return@synchronized "stale"
            val result = request.invoke(instance, displayId, Display.STATE_ON)
            "accepted=$result"
        }.getOrElse { "failed=${(it.cause ?: it).javaClass.simpleName}" }
    }

    override fun refreshLockedProjectionSurface(owner: IBinder, displayId: Int, surface: Surface, map: Boolean,
                                                admission: IMapCardTouchAdmission): Boolean =
        repairLockedOutput(owner, displayId, surface, map, admission, reconnect = false) == "OK"

    override fun reconnectLockedHomeSurface(owner: IBinder, displayId: Int, surface: Surface,
                                             admission: IMapCardTouchAdmission): String =
        repairLockedOutput(owner, displayId, surface, false, admission, reconnect = true)

    override fun reconnectAmapSurface(owner: IBinder, displayId: Int, surface: Surface,
                                      admission: IMapCardTouchAdmission): String =
        repairLockedOutput(owner, displayId, surface, true, admission, reconnect = true)

    private fun repairLockedOutput(owner: IBinder, displayId: Int, surface: Surface, map: Boolean,
                                   admission: IMapCardTouchAdmission, reconnect: Boolean): String {
        val ctx = appContext ?: return "stale"
        if (ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, android.os.Binder.getCallingUid(), Process.myUid()))
            return "stale"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            repairLockedOutputAsShell(owner, displayId, surface, map, admission, reconnect)
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    private fun repairLockedOutputAsShell(owner: IBinder, displayId: Int, surface: Surface, map: Boolean,
                                          admission: IMapCardTouchAdmission, reconnect: Boolean): String {
        val (vd, previous) = synchronized(lock) {
            if (displayId <= 0 || !owner.isBinderAlive || !displayLease.owns(owner)) return "stale"
            val vd = displays[displayId] ?: return "missing"
            val previous = vd.surface ?: return "inactive"
            // Only exclude a second repair of this VD. Release and normal page changes must
            // remain free to replace it while the compositor is busy.
            if (!repairingOutputs.add(vd)) return "busy"
            vd to previous
        }
        return try {
            val target = vd.display
            if (!lockedProjectionTarget(displayId, target.name, map)) return "wrong_display"
            val output = LockedProjectionOutput(lock, previous,
                attached = { expected -> displays[displayId] === vd && vd.surface === expected },
                previousValid = { previous.isValid },
                ownerCurrent = { owner.isBinderAlive && displayLease.owns(owner) },
                current = {
                    admission.isCurrent && target.isValid && target.displayId == displayId &&
                        target.state == Display.STATE_ON && surface.isValid
                }, attach = { vd.surface = it })
            val submitted = if (!reconnect) output.refresh(surface) else {
                // Use the reader as a fence only. Never resize the display or change its power.
                android.media.ImageReader.newInstance(2, 2, android.graphics.PixelFormat.RGBA_8888, 2).use { reader ->
                    fun awaitFrame(): Boolean {
                        val deadline = SystemClock.uptimeMillis() + 80
                        var image = reader.acquireNextImage()
                        while (image == null && SystemClock.uptimeMillis() < deadline) {
                            SystemClock.sleep(5)
                            image = reader.acquireNextImage()
                        }
                        image?.close()
                        return image != null
                    }
                    if (map) output.reconnectAmap(displayId, target.name, surface, reader.surface, ::awaitFrame)
                    else output.reconnectHome(displayId, target.name, target.flags, surface, reader.surface, ::awaitFrame)
                }
            }
            if (submitted) "OK" else "rejected_or_restored"
        } catch (e: Exception) {
            "ERR ${e.javaClass.simpleName}"
        } finally {
            synchronized(lock) { repairingOutputs.remove(vd) }
        }
    }

    override fun updateDisplaySurface(displayId: Int, surface: Surface?, width: Int, height: Int, dpi: Int): String = synchronized(lock) {
        val vd = displays[displayId] ?: return@synchronized "ERR display=$displayId missing"
        runCatching {
            val name = if (surface != null || width > 0 && height > 0 && dpi > 0) vd.display.name else ""
            val size = ShellDisplayWindow.resizeTarget(name, displaySizes[displayId], width, height, dpi)
            if (size != null) {
                vd.resize(width, height, size.third)
                displaySizes[displayId] = size
            }
            vd.surface = surface
            // A resized or reused map display can return to the ROM's default keyboard policy.
            val ime = if (surface != null && name.startsWith("hypercar-map-")) {
                val grantedFlags = runCatching { vd.display.flags }.getOrNull()
                " ime=${ShellDisplayWindow.configureIme(vd.display, grantedFlags, checkFirst = true)}"
            } else ""
            "OK display=$displayId ${width}x$height surface=${surface != null}$ime"
        }.getOrElse { "ERR ${it.message}" }
    }

    override fun releaseDisplayById(displayId: Int): String = synchronized(lock) {
        val vd = displays[displayId]
        try {
            vd?.release()
        } catch (e: RuntimeException) {
            return@synchronized "ERR display=$displayId release=${e.javaClass.simpleName}"
        }
        displays.remove(displayId)
        displaySizes.remove(displayId)
        displayCreationFlags.remove(displayId)
        mapTouches.remove(displayId)
        if (display === vd) display = displays.values.lastOrNull()
        "OK released=${vd != null} remaining=${displays.size}"
    }

    override fun closeUcarDisplay(owner: IBinder, displayId: Int, retiring: Boolean, finishUcar: Boolean,
                                  lastAttempt: Boolean, admission: IMapCardTouchAdmission): String {
        val ctx = appContext ?: return "ERR no context"
        if (displayId <= 0 || ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, android.os.Binder.getCallingUid(), Process.myUid()))
            return "ERR invalid caller or display"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val owned = synchronized(lock) {
                if (!owner.isBinderAlive || !displayLease.owns(owner)) return "stale"
                displays[displayId] ?: return "OK released=false"
            }
            val surface = owned.surface
            val name = owned.display.name
            fun stillOwned() = displays[displayId] === owned && owned.surface === surface &&
                owner.isBinderAlive && displayLease.owns(owner) && owned !in repairingOutputs
            if (!admitAmapDisplayRemoval(displayId, name, retiring, surface != null, finishUcar, true) ||
                !admission.isCurrent || !synchronized(lock) { stillOwned() }) return "stale"
            // Neither the admission callback nor the window policy RPC may hold the display lock.
            val mode = if (finishUcar) ShellDisplayWindow.destroyContentOnRemoval(displayId) else null
            if (finishUcar && !admission.isCurrent) return "stale"
            synchronized(lock) {
                if (!stillOwned()) return@synchronized "stale"
                if (mode != null && mode != "destroy" && !lastAttempt) return@synchronized "RETRY contentOnRemoval=$mode"
                releaseDisplayById(displayId) + (mode?.let { " contentOnRemoval=$it" } ?: "")
            }
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    override fun closeMediaCardDisplay(displayId: Int): String = synchronized(lock) {
        val owned = displays[displayId] ?: return@synchronized "OK released=false"
        if (owned.display.name != SpikeShell.MEDIA_CARD_DISPLAY_NAME) return@synchronized "ERR not a media display"
        val mode = ShellDisplayWindow.destroyContentOnRemoval(displayId)
        if (mode != "destroy") return@synchronized "UNSUPPORTED contentOnRemoval=$mode"
        "${releaseDisplayById(displayId)} contentOnRemoval=$mode"
    }

    override fun prepareProjection(retainedMapName: String): String = synchronized(lock) {
        val retained = displays.entries.lastOrNull {
            retainedMapName.isNotEmpty() && it.value.display.isValid && it.value.display.name == retainedMapName
        }?.key
        // The card owner restores task/window state before releasing its display.
        val retired = displays.filter { (id, display) ->
            id != retained && display.display.name != SpikeShell.MEDIA_CARD_DISPLAY_NAME
        }.keys
        retired.forEach { releaseDisplayById(it) }
        if (retained == null) return@synchronized "OK id=-1"
        val vd = displays.getValue(retained)
        // No resize or activity relaunch: navigation and the manually selected camera survive.
        vd.surface = null
        val size = displaySizes.getValue(retained)
        val flags = displayCreationFlags[retained]?.toString(16) ?: "0"
        "OK id=$retained flags=0x$flags width=${size.first} height=${size.second} dpi=${size.third}"
    }

    // ---- 物理主屏电源（真息屏；系统保持唤醒，虚拟屏继续渲染） ----

    /**
     * 对物理主屏做硬件级断电/点亮（scrcpy `-S/--turn-screen-off` 同款）：
     * 不按电源键（那会锁屏 + Doze），只切断面板电源。框架仍认为亮屏，
     * 独立显示组的虚拟屏继续 60fps，Keyguard 也不会画到它上面。
     */
    override fun setPhysicalScreenPower(on: Boolean): Boolean {
        val token = internalDisplayToken()
        if (token == null) {
            SpikeReport.add("SHELL", "setPhysicalScreenPower($on) 失败：拿不到物理屏 token")
            Log.w(TAG, "setPhysicalScreenPower($on): no physical display token")
            return false
        }
        val ok = setDisplayPowerMode(token, if (on) POWER_MODE_NORMAL else POWER_MODE_OFF)
        if (ok) physicalScreenOff = !on
        SpikeReport.add("SHELL", "setPhysicalScreenPower($on) ok=$ok")
        Log.i(TAG, "setPhysicalScreenPower($on) ok=$ok")
        return ok
    }

    private fun setDisplayPowerMode(token: IBinder, mode: Int): Boolean = try {
        Class.forName("android.view.SurfaceControl")
            .getMethod("setDisplayPowerMode", IBinder::class.java, Integer.TYPE)
            .invoke(null, token, mode)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "SurfaceControl.setDisplayPowerMode($mode) 失败: $t")
        false
    }

    /**
     * 物理主屏 token。Android 14（SDK 34）删除了 SurfaceControl.getInternalDisplayToken /
     * getPhysicalDisplayToken，只剩 services.jar 里的 DisplayControl——必须用
     * ClassLoaderFactory + SYSTEMSERVERCLASSPATH 造类加载器并注册 libandroid_servers.so
     * （scrcpy / cardeck 同款）。
     */
    private fun internalDisplayToken(): IBinder? {
        if (Build.VERSION.SDK_INT >= 34) {
            displayControlClass?.let { cls ->
                try {
                    val ids = cls.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
                    if (ids.isNotEmpty()) {
                        return cls
                            .getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!)
                            .invoke(null, ids[0]) as? IBinder
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "DisplayControl 取 token 失败: $t")
                }
            }
        }
        try {
            val sc = Class.forName("android.view.SurfaceControl")
            val token = runCatching { sc.getMethod("getInternalDisplayToken").invoke(null) }
                .getOrElse {
                    val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
                    sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!)
                        .invoke(null, ids[0])
                }
            return token as? IBinder
        } catch (t: Throwable) {
            Log.w(TAG, "SurfaceControl 取 token 失败: $t")
        }
        return null
    }

    private val displayControlClass: Class<*>? by lazy {
        try {
            val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val create = factory.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Integer.TYPE,
                java.lang.Boolean.TYPE,
                String::class.java,
            )
            val classpath = System.getenv("SYSTEMSERVERCLASSPATH")
            if (classpath.isNullOrEmpty()) {
                Log.w(TAG, "SYSTEMSERVERCLASSPATH 为空——无法加载 DisplayControl")
                return@lazy null
            }
            val loader = create.invoke(
                null,
                classpath,
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null,
            ) as ClassLoader
            val cls = loader.loadClass("com.android.server.display.DisplayControl")
            registerAndroidServersLibrary(cls)
            Log.i(TAG, "DisplayControl 已就绪")
            cls
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayControl 加载失败（SDK ${Build.VERSION.SDK_INT}）: $t")
            null
        }
    }

    @SuppressLint("BlockedPrivateApi")
    private fun registerAndroidServersLibrary(cls: Class<*>) {
        val loadLibrary0 =
            Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        loadLibrary0.isAccessible = true
        loadLibrary0.invoke(Runtime.getRuntime(), cls, "android_servers")
    }

    override fun status(): String = synchronized(lock) {
        val vd = display ?: return "OK no display"
        val displayId = vd.display.displayId
        val state = runCatching { vd.display.state }.getOrDefault(-1)
        val details = displays.entries.joinToString(" | ") { (id, virtualDisplay) ->
            val displayFlags = runCatching { "0x${virtualDisplay.display.flags.toString(16)}" }.getOrDefault("unknown")
            val power = runCatching { virtualDisplay.display.state }.getOrDefault(-1)
            "$id:creationFlags=0x${displayCreationFlags.getValue(id).toString(16)},displayFlags=$displayFlags,state=$power"
        }
        "OK id=$displayId state=$state flags=0x${displayCreationFlags.getValue(displayId).toString(16)} " +
            "count=${displays.size} displays=[$details]"
    }

    // ------------------------------------------------------------ 触摸注入（shell 身份）

    private var inputManager: Any? = null
    private var injectMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private val touchDisplayId by lazy { InputEvent::class.java.getMethod("getDisplayId") }
    private var inputError: String = "未初始化"

    override fun readDisplayImePolicy(displayId: Int): String = ShellDisplayWindow.readIme(displayId)

    override fun observeCarWithMap() = observeNativeMap(io.github.hypercar.session.CarWithSourceProvider.Xiaomi.packageName)
    override fun observeCarPlusMap() = observeNativeMap(io.github.hypercar.session.CarWithSourceProvider.Oppo.packageName)

    override fun observeSystemCarLifeMap(ownerPackage: String): Array<String>? =
        if (ownerPackage in io.github.hypercar.session.StartupRequirements.SYSTEM_MAP_PACKAGES) observeNativeMap(ownerPackage) else null

    private fun observeNativeMap(owner: String): Array<String>? {
        val ctx = appContext ?: return null
        if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
            android.os.Process.myUid() !in listOf(0, 2000)) return null
        val token = android.os.Binder.clearCallingIdentity()
        return try { ShellCarWithMap.observe(ctx, owner) } catch (_: Exception) { null }
        catch (_: LinkageError) { null }
        finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    override fun readCarWithBaiduGuidance(owner: IBinder, identity: Array<String>?): String? {
        val ctx = appContext ?: return null
        if (ctx.packageName != BuildConfig.APPLICATION_ID || android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
            Process.myUid() != 2000 && Process.myUid() != 0) return null
        val source = io.github.hypercar.core.CarWithMapIdentity.parse(identity)
            ?.takeIf { it.xiaomiBaidu && it.verifiedXiaomiHost() && it.surfaceKey != null } ?: return null
        val deadline = SystemClock.elapsedRealtime() + 900L
        val token = android.os.Binder.clearCallingIdentity()
        return try {
            inspection.map { allowed ->
                fun live() = allowed() && owner.isBinderAlive && !callAudioLifetime.stopping &&
                    SystemClock.elapsedRealtime() < deadline
                fun target() = live() && ShellCarWithMap.matchesWindow(ctx, source) && live()
                if (!target()) return@map null
                BaiduGuidanceWindow.read(source.id, ::live)?.takeIf { target() }
            }
        } catch (_: Exception) { null }
        catch (_: LinkageError) { null }
        finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    override fun matchesCarWithMapWindow(owner: IBinder, identity: Array<String>?): Boolean {
        val ctx = appContext ?: return false
        if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
            android.os.Process.myUid() !in listOf(0, 2000) || !owner.isBinderAlive) return false
        val source = io.github.hypercar.core.CarWithMapIdentity.parse(identity) ?: return false
        if (!source.requiresWindowProof) return false
        val token = android.os.Binder.clearCallingIdentity()
        return try { ShellCarWithMap.matchesWindow(ctx, source) && owner.isBinderAlive }
        catch (_: Exception) { false }
        catch (_: LinkageError) { false }
        finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    override fun captureCarWithMap(owner: IBinder, identity: Array<String>?, areaWidth: Int,
                                    areaHeight: Int, fillBackground: Boolean, cropLeft: Int, cropTop: Int,
                                    pixels: android.os.SharedMemory?): IntArray? {
        if (pixels == null) return null
        return pixels.use { memory ->
            val ctx = appContext ?: return null
            val source = io.github.hypercar.core.CarWithMapIdentity.parse(identity) ?: return null
            if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
                android.os.Process.myUid() !in listOf(0, 2000)) return null
            val token = android.os.Binder.clearCallingIdentity()
            try {
                ShellInstrumentMap.capture(ctx, source.id, source.width, source.height, areaWidth, areaHeight,
                    fillBackground, cropLeft, cropTop, memory,
                    source = source, provider = source.mapProvider) {
                    owner.isBinderAlive && ShellCarWithMap.matches(ctx, source)
                }
            } catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            finally { android.os.Binder.restoreCallingIdentity(token) }
        }
    }

    override fun currentInstrumentTask(owner: IBinder, displayId: Int, mapId: String): Int {
        val ctx = appContext ?: return 0
        if (displayId <= 0 || ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, android.os.Binder.getCallingUid(), Process.myUid())) return 0
        val identity = android.os.Binder.clearCallingIdentity()
        try {
            val vd = synchronized(lock) { displays[displayId] } ?: return 0
            val surface = vd.surface ?: return 0
            val provider = io.github.hypercar.carui.instrumentMapProvider(vd.display.name)
                ?.takeIf { it.id == mapId && it.needsMapTaskCheck } ?: return 0
            fun owns() = synchronized(lock) {
                displays[displayId] === vd && vd.surface === surface && surface.isValid &&
                    owner.isBinderAlive && displayLease.owns(owner)
            }
            if (!owns()) return 0
            // Display-scoped Binder query, never dumpsys or the phone's foreground task.
            val tasks = mapTasks?.invoke(mapTaskService ?: return 0, 8, false, false, displayId) as? List<*> ?: return 0
            var found = 0
            for (item in tasks) {
                val task = item as? android.app.ActivityManager.RunningTaskInfo ?: return 0
                if (task.javaClass.getField("displayId").getInt(task) != displayId) return 0
                if (!task.javaClass.getField("isVisible").getBoolean(task)) continue
                val top = task.topActivity ?: return 0
                if (found != 0 || task.taskId <= 0 || top.packageName != provider.packageName ||
                    top.className != provider.mapActivity) return 0
                found = task.taskId
            }
            return if (owns()) found else 0
        } catch (_: LinkageError) { return 0 }
        catch (_: Exception) { return 0 }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    private val mapTaskService by lazy {
        runCatching { Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) }.getOrNull()
    }
    // Cache absence too. Older frameworks lack the display-scoped overload;
    // a global task list cannot prove focus on a virtual display.
    private val mapTasks by lazy {
        runCatching {
            Class.forName("android.app.IActivityTaskManager").getMethod("getTasks", Integer.TYPE,
                java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, Integer.TYPE)
        }.getOrNull()
    }

    override fun captureInstrumentMap(owner: IBinder, displayId: Int, width: Int, height: Int,
                                      areaWidth: Int, areaHeight: Int, fillBackground: Boolean, cropLeft: Int, cropTop: Int,
                                      pixels: android.os.SharedMemory?): IntArray? {
        if (pixels == null) return null
        return pixels.use { memory ->
            val ctx = appContext ?: return null
            val serviceUid = android.os.Process.myUid()
            if ((serviceUid != 2000 && serviceUid != 0) || ctx.packageName != io.github.hypercar.BuildConfig.APPLICATION_ID ||
                android.os.Binder.getCallingUid() != ctx.applicationInfo.uid || displayId <= 0) return null
            val identity = android.os.Binder.clearCallingIdentity()
            try {
                val (vd, surface) = synchronized(lock) {
                    val vd = displays[displayId] ?: return null
                    vd to (vd.surface ?: return null)
                }
                val name = vd.display.name
                val provider = io.github.hypercar.carui.instrumentMapProvider(name) ?: return null
                ShellInstrumentMap.capture(ctx, displayId, width, height, areaWidth, areaHeight,
                    fillBackground, cropLeft, cropTop, memory, provider = provider) {
                    synchronized(lock) {
                        val size = displaySizes[displayId]
                        val actual = android.graphics.Point()
                        vd.display.getRealSize(actual)
                        owner.isBinderAlive && displayLease.owns(owner) && displays[displayId] === vd &&
                            vd.display.isValid && vd.display.name == name && vd.surface === surface &&
                            surface.isValid && size?.first == width && size.second == height &&
                            actual.x == width && actual.y == height
                    }
                }
            } catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            finally { android.os.Binder.restoreCallingIdentity(identity) }
        }
    }

    override fun inputState(): String {
        val ok = ensureInput()
        return if (ok) "OK inject=${injectMethod != null} displayId=${setDisplayIdMethod != null}"
        else "ERR $inputError"
    }

    override fun motion(
        displayId: Int,
        action: Int,
        x: Int,
        y: Int,
        downTimeMs: Long,
    ): String {
        if (!ensureInput()) return "ERR $inputError"
        val a = when (action) {
            0 -> MotionEvent.ACTION_DOWN
            1 -> MotionEvent.ACTION_UP
            2 -> MotionEvent.ACTION_MOVE
            else -> MotionEvent.ACTION_CANCEL
        }
        val now = SystemClock.uptimeMillis()
        val dt = if (downTimeMs > 0L) downTimeMs else now
        val ev = MotionEvent.obtain(
            dt,
            now,
            a,
            x.toFloat(),
            y.toFloat(),
            1f,
            1f,
            0,
            1f,
            1f,
            0,
            0,
        )
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        val ok = sendAsync(displayId, ev)
        return if (ok) "OK" else "ERR $inputError"
    }

    // A local Binder round-trip keeps the window details inside the shell. A replacement
    // service cannot accept the old process's token, even if the display ID is reused.
    private class VideoObservation(val host: String, val id: Int, val pkg: String, val panel: VirtualDisplay,
                                   val focus: VideoFocus) : android.os.Binder() {
        val claimed = java.util.concurrent.atomic.AtomicBoolean()
    }

    override fun observeShortVideoKey(host: String, panelId: Int, panelPackage: String): IBinder? {
        val ctx = appContext ?: return null
        if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
            android.os.Process.myUid() !in listOf(0, 2000)) return null
        if (host.isNotEmpty()) return null
        val panel = synchronized(lock) {
            displays[panelId]?.takeIf { panelId > 0 && it.display.name == SpikeShell.MEDIA_CARD_DISPLAY_NAME }
        } ?: return null
        val token = android.os.Binder.clearCallingIdentity()
        return try {
            val focus = ShellCarWithMap.videoFocus(ctx, host, panelId, panelPackage)
            VideoObservation(host, panelId, panelPackage, panel, focus)
        } finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    override fun sameShortVideoTarget(first: IBinder, second: IBinder): Boolean {
        val a = first as? VideoObservation ?: return false
        val b = second as? VideoObservation ?: return false
        return a.host == b.host && a.panel === b.panel && a.focus == b.focus
    }

    override fun routeShortVideoKey(observation: IBinder, next: Boolean, key: IShortVideoKey): String {
        val ctx = appContext ?: return "unavailable"
        val proof = observation as? VideoObservation ?: return "expired"
        if (!proof.claimed.compareAndSet(false, true)) return "expired"
        fun panelAttached() = synchronized(lock) {
            displays[proof.id] === proof.panel && proof.panel.display.isValid
        }
        fun current() = panelAttached() && key.isCurrent()
        fun observe() = ShellCarWithMap.videoFocus(ctx, proof.host, proof.id, proof.pkg)
        val token = android.os.Binder.clearCallingIdentity()
        return try {
            dispatchShortVideo(proof.focus, ::current, ::observe, key::prepareSkip) { target ->
                swipeVideo(target, next, ::current, ::panelAttached) { observe() == target }
            }
        } catch (_: Exception) { "failed" }
        catch (_: LinkageError) { "unsupported" }
        finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    private fun swipeVideo(target: VideoFocus.Target, next: Boolean, current: () -> Boolean,
                           panelAttached: () -> Boolean, sameWindow: () -> Boolean): Boolean {
        val id = target.display.id
        if (id <= 0 || !synchronized(lock) { ensureInput() }) return false
        val getId = InputEvent::class.java.getMethod("getDisplayId")
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, y: Float): Boolean {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, target.x, y, 0)
            return try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                setDisplayIdMethod!!.invoke(event, id)
                getId.invoke(event) == id && injectMethod!!.invoke(inputManager, event,
                    if (action == MotionEvent.ACTION_MOVE) 0 else 1) == true
            } finally { event.recycle() }
        }
        // Never hold the display registry lock across a Binder callback or animation.
        val displayMatches = ShellCarWithMap.videoDisplayCheck(target.display)
        return runVideoSwipe(target, next, current, { SystemClock.sleep(16) }, ::send,
            { panelAttached() && displayMatches() }, sameWindow) {
            ShellInstrumentMap.windowDump("displays")?.let { stillFocused(target, it) } == true
        }
    }

    override fun touchEvent(displayId: Int, event: MotionEvent): String = injectTouchEvent(displayId, event)

    override fun startAmapActivity(displayId: Int, layout: Int, entry: Int, admission: IMapCardTouchAdmission?): String {
        val scene = MapPresentation.entries.firstOrNull { it.mode == layout } ?: return "ERR invalid map layout"
        val target = AmapEntry.entries.getOrNull(entry) ?: return "ERR invalid AMap entry"
        if (admission == null) return "ERR map activity admission missing"
        fun mapDisplay() = displays[displayId]?.display?.takeIf { it.isValid && it.name == "hypercar-map-amap" }
        val expected = synchronized(lock) { mapDisplay() } ?: return "ERR map display missing"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            ShellAmapActivity.start(amapStartArguments(displayId, scene, target)) {
                synchronized(lock) { mapDisplay() === expected && admission.isCurrent() }
            }
        } catch (error: Exception) {
            "ERR map activity ${error.cause?.message ?: error.message}"
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun restoreMapFocus(owner: IBinder, displayId: Int, taskId: Int, issuedMs: Long,
                                 admission: IMapCardTouchAdmission): String =
        restoreProjectionFocus(owner, displayId, taskId, "", false, issuedMs, admission)

    override fun restoreProjectionFocus(owner: IBinder, displayId: Int, taskId: Int, packageName: String,
                                        media: Boolean, issuedMs: Long, admission: IMapCardTouchAdmission): String {
        val ctx = appContext ?: return "stale"
        val deadline = io.github.hypercar.carui.MapFocusDeadline(issuedMs)
        if (!deadline.fresh(SystemClock.elapsedRealtime()) || displayId <= 0 || taskId <= 0 || ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, android.os.Binder.getCallingUid(), Process.myUid()))
            return "stale"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val vd = synchronized(lock) { displays[displayId] } ?: return "missing"
            val surface = vd.surface ?: return "stale"
            val panel = vd.display
            if (!projectionTouchTarget(displayId, panel.displayId, panel.name, media)) return "wrong_display"
            val pkg = if (media) {
                io.github.hypercar.carui.ProjectionInputTarget.media(packageName)?.packageName ?: return "invalid_package"
            } else {
                io.github.hypercar.carui.MapProvider.entries.singleOrNull {
                    panel.name == "hypercar-map-${it.id}" && (packageName.isEmpty() || packageName == it.packageName)
                }?.packageName ?: return "not_map"
            }
            // Resolve and query outside the display lock. Never fall back to a global task focus,
            // moveTaskToFront, a launch intent, power changes or synthetic input.
            val api = Class.forName("android.app.IActivityTaskManager")
            val atm = mapTaskService ?: return "unsupported"
            val query = mapTasks ?: return "unsupported"
            val focus = api.getMethod("focusTopTask", Integer.TYPE)
            val tasks = query.invoke(atm, 8, false, false, displayId) as? List<*> ?: return "no_task"
            var found = false
            for (item in tasks) {
                val task = item as? android.app.ActivityManager.RunningTaskInfo ?: return "task_changed"
                if (task.javaClass.getField("displayId").getInt(task) != displayId) return "task_changed"
                if (!task.javaClass.getField("isVisible").getBoolean(task)) continue
                if (found || task.taskId != taskId || task.topActivity?.packageName != pkg) return "task_changed"
                found = true
            }
            if (!found) return "no_task"
            if (!deadline.permits(SystemClock::elapsedRealtime, admission::isCurrent)) return "stale"
            if (!mapFocusDisplay(displayId, vd.display.displayId, vd.display.flags)) return "not_isolated"
            if (!vd.display.isValid || vd.display.state != Display.STATE_ON) return "stale"
            synchronized(lock) {
                if (displays[displayId] !== vd || !displayLease.owns(owner) || !owner.isBinderAlive ||
                    mapTouches[displayId]?.busy == true || vd in repairingOutputs ||
                    vd.surface !== surface || !surface.isValid || !deadline.fresh(SystemClock.elapsedRealtime()))
                    return "stale"
            }
            focus.invoke(atm, displayId)
            "requested"
        } catch (_: LinkageError) {
            "unsupported"
        } catch (e: Exception) {
            "unconfirmed_${(e.cause ?: e).javaClass.simpleName}"
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    override fun touchMapCard(displayId: Int, event: MotionEvent, admission: IMapCardTouchAdmission?): String {
        if (admission != null) return injectTouchEvent(displayId, event, admission)
        event.recycle()
        return "ERR map input admission missing"
    }

    override fun touchProjection(owner: IBinder, displayId: Int, event: MotionEvent, media: Boolean,
                                 waitForFinish: Boolean, admission: IMapCardTouchAdmission): String {
        val ctx = appContext
        if (displayId <= 0 || ctx == null || ctx.packageName != BuildConfig.APPLICATION_ID ||
            !lockedProjectionCaller(ctx.applicationInfo.uid, Binder.getCallingUid(), Process.myUid())) {
            event.recycle()
            return "ERR map target"
        }
        val identity = Binder.clearCallingIdentity()
        return try {
            injectTouchEvent(displayId, event, admission, owner, media, waitForFinish)
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    private fun injectTouchEvent(displayId: Int, event: MotionEvent, admission: IMapCardTouchAdmission? = null,
                                 owner: IBinder? = null, media: Boolean = false, finish: Boolean = false): String {
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        if (admission == null) return synchronized(lock) {
            if (displayId <= 0 || !displays.containsKey(displayId) || !ensureInput()) {
                event.recycle()
                return@synchronized "ERR input unavailable"
            }
            // Legacy unguarded caller. sendAsync owns its unmarshalled copy.
            if (sendAsync(displayId, event)) "OK" else "ERR $inputError"
        }
        try {
            val action = event.actionMasked
            val mode = projectionTouchMode(action, finish)
            val vd: VirtualDisplay
            val state: ShellMapTouchState<IBinder>
            synchronized(lock) {
                if (displayId <= 0 || !ensureInput()) return "ERR map target"
                vd = displays[displayId] ?: return "ERR map target"
                if (owner != null && (!owner.isBinderAlive || !displayLease.owns(owner)))
                    return "ERR display owner changed"
                state = mapTouches.getOrPut(displayId) { ShellMapTouchState() }
            }
            setDisplayIdMethod!!.invoke(event, displayId)
            if (touchDisplayId.invoke(event) != displayId) return "ERR map display mismatch"
            val surface = vd.surface
            var attempted = false
            // Do not hold the display registry over either the admission callback or input IPC.
            // Recheck the lease and surface after the callback. CANCEL only retires its own stream.
            val sent = state.dispatch(admission.asBinder(), event.downTime, action, admission::isCurrent,
                surface, finish = mode == 2) {
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                    val panel = vd.display
                    if (!panel.isValid || !projectionTouchTarget(displayId, panel.displayId, panel.name, media))
                        return@dispatch false
                }
                synchronized(lock) validate@{
                    if (displays[displayId] !== vd || mapTouches[displayId] !== state ||
                        owner != null && (!owner.isBinderAlive || !displayLease.owns(owner)))
                        return@validate false
                    if (owner != null &&
                        (vd.surface !== surface || surface?.isValid != true || vd in repairingOutputs))
                        return@validate false
                    true
                } && run {
                    attempted = true
                    injectMethod!!.invoke(inputManager, event, mode) != false
                }
            }
            if (!attempted) return "ERR map input retired"
            if (mode == 2) return if (sent) "OK finished" else "ERR map input unconfirmed_finish"
            return if (sent) "OK" else "ERR map input rejected"
        } catch (error: Exception) {
            return "ERR map input unconfirmed_${(error.cause ?: error).javaClass.simpleName}"
        } finally { event.recycle() }
    }

    override fun consoleKey(displayId: Int, keyCode: Int, metaState: Int): String = synchronized(lock) {
        if (displayId <= 0 || !displays.containsKey(displayId)) return@synchronized "ERR display missing"
        if (!ensureInput()) return@synchronized "ERR $inputError"
        val downTime = SystemClock.uptimeMillis()
        fun inject(action: Int): Boolean {
            val event = android.view.KeyEvent(downTime, SystemClock.uptimeMillis(), action, keyCode, 0,
                metaState, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            setDisplayIdMethod!!.invoke(event, displayId)
            return injectMethod!!.invoke(inputManager, event, 0) != false
        }
        runCatching {
            if (inject(android.view.KeyEvent.ACTION_DOWN) && inject(android.view.KeyEvent.ACTION_UP)) "OK"
            else "ERR key injection"
        }.getOrElse { "ERR ${it.javaClass.simpleName}" }
    }

    private fun sendAsync(displayId: Int, event: MotionEvent): Boolean {
        if (!ensureInput()) return false
        return try {
            setDisplayIdMethod!!.invoke(event, displayId)
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC：立即返回，不阻塞触摸线程
            injectMethod!!.invoke(inputManager, event, 0) != false
        } catch (t: Throwable) {
            inputError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "inject(async) 失败: $t")
            false
        } finally {
            event.recycle()
        }
    }

    override fun tap(displayId: Int, x: Int, y: Int): String {        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val ok = send(displayId, single(displayId, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), downTime)) &&
            run { SystemClock.sleep(40); true } &&
            send(displayId, single(displayId, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), downTime))
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    override fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val duration = durationMs.coerceAtLeast(120)
        val steps = (duration / 20).coerceAtLeast(6)
        var ok = send(displayId, single(displayId, MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), downTime))
        for (i in 1 until steps) {
            val f = i.toFloat() / steps
            ok = send(
                displayId,
                single(
                    displayId,
                    MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * f,
                    y1 + (y2 - y1) * f,
                    downTime,
                ),
            ) && ok
            SystemClock.sleep(8)
        }
        ok = send(displayId, single(displayId, MotionEvent.ACTION_UP, x2.toFloat(), y2.toFloat(), downTime)) && ok
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    override fun pinch(
        displayId: Int,
        cx: Int,
        cy: Int,
        fromRadius: Int,
        toRadius: Int,
        steps: Int,
    ): String {
        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        var ok = send(displayId, multi(displayId, downTime, MotionEvent.ACTION_DOWN, floatArrayOf(cx - fromRadius.toFloat()), floatArrayOf(cy.toFloat())))
        ok = send(
            displayId,
            multi(
                displayId,
                downTime,
                pointerDown,
                floatArrayOf((cx - fromRadius).toFloat(), (cx + fromRadius).toFloat()),
                floatArrayOf(cy.toFloat(), cy.toFloat()),
            ),
        ) && ok
        val n = steps.coerceAtLeast(4)
        for (i in 1..n) {
            val f = i.toFloat() / n
            val half = fromRadius + (toRadius - fromRadius) * f
            ok = send(
                displayId,
                multi(
                    displayId,
                    downTime,
                    MotionEvent.ACTION_MOVE,
                    floatArrayOf(cx - half, cx + half),
                    floatArrayOf(cy.toFloat(), cy.toFloat()),
                ),
            ) && ok
            SystemClock.sleep(10)
        }
        ok = send(
            displayId,
            multi(
                displayId,
                downTime,
                pointerUp,
                floatArrayOf((cx - toRadius).toFloat(), (cx + toRadius).toFloat()),
                floatArrayOf(cy.toFloat(), cy.toFloat()),
            ),
        ) && ok
        ok = send(
            displayId,
            multi(displayId, downTime, MotionEvent.ACTION_UP, floatArrayOf((cx - toRadius).toFloat()), floatArrayOf(cy.toFloat())),
        ) && ok
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    private fun ensureInput(): Boolean {
        if (inputManager != null && injectMethod != null && setDisplayIdMethod != null) return true
        val ctx = appContext ?: run { inputError = "没有 Context"; return false }
        val im = ctx.getSystemService(Context.INPUT_SERVICE) ?: run {
            inputError = "INPUT_SERVICE 不可用"
            return false
        }
        inputManager = im
        injectMethod = runCatching {
            im.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        }.getOrElse {
            inputError = "injectInputEvent 反射失败: ${it.message}"
            null
        }
        setDisplayIdMethod = runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.getOrElse {
            inputError = "setDisplayId 反射失败: ${it.message}"
            null
        }
        return injectMethod != null && setDisplayIdMethod != null
    }

    private fun single(displayId: Int, action: Int, x: Float, y: Float, downTime: Long): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(
            if (action == MotionEvent.ACTION_DOWN) now else downTime,
            now,
            action,
            x,
            y,
            1f,
            1f,
            0,
            1f,
            1f,
            0,
            0,
        )
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        return ev
    }

    private fun multi(
        displayId: Int,
        downTime: Long,
        action: Int,
        xs: FloatArray,
        ys: FloatArray,
    ): MotionEvent {
        val props = Array(xs.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(xs.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                y = ys[i]
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            xs.size,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    }

    private fun send(displayId: Int, event: MotionEvent): Boolean {
        if (!ensureInput()) return false
        return try {
            setDisplayIdMethod!!.invoke(event, displayId)
            val result = injectMethod!!.invoke(inputManager, event, 2)
            result !is Boolean || result
        } catch (t: Throwable) {
            inputError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "inject 失败: $t")
            false
        } finally {
            event.recycle()
        }
    }

    private companion object {
        private const val TAG = "HyperCar-SpikeShell"
        private const val IDLE_TIMEOUT_MS = 3 * 60_000L
        private val inspection = WindowInspectionGate()
        private val lock = Any()
        private var display: VirtualDisplay? = null
        private val displays = LinkedHashMap<Int, VirtualDisplay>()
        private val repairingOutputs = mutableSetOf<VirtualDisplay>()
        private val displaySizes = LinkedHashMap<Int, Triple<Int, Int, Int>>()
        private val displayCreationFlags = LinkedHashMap<Int, Int>()
        private val mapTouches = mutableMapOf<Int, ShellMapTouchState<IBinder>>()
        private val displayLease = DisplayOwnerLease<IBinder>(lock) {
            val count = displays.size
            releaseDisplaysLocked()
            Log.i(TAG, "display owner retired released=$count")
        }
        private fun releaseDisplaysLocked() {
            displays.values.forEach { runCatching { it.release() } }
            displays.clear()
            displaySizes.clear()
            displayCreationFlags.clear()
            mapTouches.clear()
            display = null
        }

        /** SurfaceControl 显示电源模式：OFF=硬件断电，NORMAL=正常点亮。 */
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2

        private var physicalScreenOff = false
    }
}

/** Caller must recheck the display lease after remote admission, before input IPC. */
internal inline fun sendIfMapCardLayoutCurrent(noinline isCurrent: (() -> Boolean)?, inject: () -> Boolean): Boolean =
    isCurrent?.invoke() != false && inject()
