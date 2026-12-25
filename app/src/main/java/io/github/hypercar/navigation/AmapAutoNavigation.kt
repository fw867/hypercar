package io.github.hypercar.navigation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.hypercar.carui.CarReceiverUi
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapLaunchSession
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Register only after the Auto task has been located on our own virtual display. */
internal object AmapAutoNavigation {
    private const val ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND"
    private val main = Handler(Looper.getMainLooper())
    private val strings = StatusStrings { id, args -> HyperCarRepo.applicationResources?.getString(id, *args).orEmpty() }
    @Volatile private var active: Reader? = null

    @Synchronized
    fun bind(context: Context, display: MapPreview.ProjectionDisplay, session: MapLaunchSession, owner: Long?) {
        if (owner == null || owner != HyperCarRepo.projectionOwner.value) return
        if (!MapPreview.ownsAutoDisplay(display) || session !== MapApps.launchSession ||
            !HyperCarRepo.autoMapNavigationAllowed) return
        if (active?.current() == true) return // same task, card <-> fullscreen
        stop()
        val app = context.applicationContext
        val uid = runCatching { app.packageManager.getApplicationInfo(MapProvider.AMAP_AUTO.packageName, 0).uid }
            .getOrNull() ?: return
        // A late phone Link callback or notification snapshot must not reappear on fallback.
        AmapLinkProbe.stop()
        AmapLinkNavigation.clear()
        AmapNavigation.clear()
        val reader = Reader(app, display, session, owner, uid)
        active = reader
        try {
            ContextCompat.registerReceiver(app, reader, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
            reader.watchVehicle()
            HyperCarRepo.log("AMAP-AUTO: 监听导航 display=${display.id} owner=$owner")
        } catch (e: RuntimeException) {
            stop()
            HyperCarRepo.log("AMAP-AUTO: 导航广播注册失败 ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun stop() {
        val reader = active ?: return
        HudSourceWrites.publish {
            active = null
            main.removeCallbacks(reader.expiry)
            if (reader.state.generation != null && reader.owner == HyperCarRepo.projectionOwner.value) {
                RustCoreBridge.nativeEndNavigationRoute()
            }
        }
        reader.vehicleJob?.cancel()
        runCatching { reader.app.unregisterReceiver(reader) }
    }

    fun snapshot(now: Long = SystemClock.elapsedRealtime(), forHud: Boolean = false): NavigationCue? {
        val reader = active ?: return null
        return reader.state.snapshot(now, forHud, strings)?.takeIf { reader.current() }
    }

    private class Reader(
        val app: Context, val display: MapPreview.ProjectionDisplay, val session: MapLaunchSession,
        val owner: Long, val uid: Int,
    ) : BroadcastReceiver() {
        val state = AmapAutoNavigationState()
        private var signalSeen = false
        private val uiSession = CarReceiverUi.state.value.session
        private val appearance = AmapAutoAppearance(uiSession, ::current, ::sendLamp, ::queryMode, ::sendDayNightMode)
        var vehicleJob: Job? = null
            private set

        private fun systemNight(): Boolean =
            (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        fun watchVehicle() {
            vehicleJob = CoroutineScope(Dispatchers.Main).launch {
                launch(Dispatchers.IO) {
                    AmapAutoGps(app, owner, ::current).watch()
                }
                // StateFlow supplies the current value even when /info arrived before Auto.
                combine(CarReceiverUi.state, CarUiSettings.themeModeFlow) { ui, theme -> ui to theme }
                    .collect { (ui, theme) -> appearance.sync(ui, theme, systemNight()) }
            }
        }

        private fun sendLamp(lamp: Int) = sendAppearance(10017, lamp)

        private fun sendDayNightMode(mode: Int): Boolean {
            val command = Intent("AUTONAVI_STANDARD_BROADCAST_RECV")
                .setPackage(MapProvider.AMAP_AUTO.packageName)
                .putExtra("KEY_TYPE", 10048)
                .putExtra("EXTRA_DAY_NIGHT_MODE", mode)
            return try {
                if (!current()) return false
                app.sendBroadcast(command)
                HyperCarRepo.log("AMAP-AUTO: TX 10048 mode=$mode display=${display.id}")
                true
            } catch (e: RuntimeException) {
                HyperCarRepo.log("AMAP-AUTO: 昼夜模式 10048 失败 ${e.javaClass.simpleName}")
                false
            }
        }

        private fun queryMode() {
            sendAppearance(13030)
        }

        private fun sendAppearance(key: Int, lamp: Int? = null): Boolean {
            // Report the vehicle signal only. Do not overwrite Auto's saved map preference.
            val command = Intent("AUTONAVI_STANDARD_BROADCAST_RECV")
                .setPackage(MapProvider.AMAP_AUTO.packageName).putExtra("KEY_TYPE", key)
            if (lamp != null) command.putExtra("EXTRA_TYPE", 0)
                .putExtra("EXTRA_STATE", lamp).putExtra("EXTRA_HEADLIGHT_STATE", lamp)
            return try {
                if (!current()) return false
                app.sendBroadcast(command)
                if (lamp != null) HyperCarRepo.log("AMAP-AUTO: TX 10017 night=${lamp == 0} display=${display.id}")
                true
            } catch (e: RuntimeException) {
                HyperCarRepo.log("AMAP-AUTO: 昼夜信号 $key 失败 ${e.javaClass.simpleName}")
                false
            }
        }

        val expiry = Runnable { update { state.expire(SystemClock.elapsedRealtime()) } }

        fun current() = active === this && owner == HyperCarRepo.projectionOwner.value &&
            CarReceiverUi.state.value.session == uiSession && session === MapApps.launchSession &&
            MapPreview.ownsAutoDisplay(display) &&
            HyperCarRepo.autoMapNavigationAllowed

        private fun update(change: () -> Unit) = HudSourceWrites.publish {
            if (!current()) return@publish
            val before = state.generation
            change()
            val after = state.generation
            if (before == after || !current()) return@publish
            // Replanning invalidates queued HUD data without stopping the active guidance audio.
            if (after == null) RustCoreBridge.nativeEndNavigationRoute()
            else if (before == null) RustCoreBridge.nativeBeginNavigationRoute()
            HyperCarRepo.log("AMAP-AUTO: display=${display.id} route=${after ?: "end"}")
        }

        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION || isInitialStickyBroadcast || !current()) return
            // Auto 9.5 does not opt into sharing the sender UID. Reject mismatches when supplied.
            if (Build.VERSION.SDK_INT >= 34 && sentFromUid >= 0 && sentFromUid != uid) return
            try {
                val type = intent.getIntExtra("KEY_TYPE", -1)
                if (type == 10016 || type == 60020 || type == 10019) {
                    val status = intent.getIntExtra("EXTRA_STATE", -1)
                    if (type == 10019 && (status == 37 || status == 38)) {
                        HyperCarRepo.log("AMAP-AUTO: RX 10019 night=${status == 38} display=${display.id}")
                    }
                    val kind = intent.getIntExtra("EXTRA_TYPE", -1)
                    appearance.receive(CarReceiverUi.state.value, type, kind, status, CarUiSettings.themeMode, systemNight())
                    return
                }
                if (type != 10001 && type != 60073 && type != 12103) return
                val extras = intent.extras ?: return
                val receivedAt = SystemClock.elapsedRealtime()
                val epoch = System.currentTimeMillis() / 1000
                update {
                    val now = SystemClock.elapsedRealtime()
                    val age = now - receivedAt
                    if (age >= AmapAutoNavigationState.GUIDE_TTL) return@update
                    val previousAt = state.lastGuideAt
                    state.receive(receivedAt, epoch) { extras.get(it) }
                    if (previousAt != state.lastGuideAt) {
                        main.removeCallbacks(expiry)
                        if (state.generation != null) main.postDelayed(expiry, AmapAutoNavigationState.GUIDE_TTL - age)
                    } else if (type == 60073 && !signalSeen && state.snapshot(now, forHud = true)?.hudSignal != null) {
                        signalSeen = true
                        HyperCarRepo.log("AMAP-AUTO: 收到有效信号灯倒计时 display=${display.id}")
                    }
                }
            } catch (_: RuntimeException) {
                // Malformed extras in an implicit broadcast must not interrupt projection.
            }
        }
    }
}
