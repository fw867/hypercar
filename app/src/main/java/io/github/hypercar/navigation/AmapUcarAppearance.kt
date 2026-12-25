package io.github.hypercar.navigation

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import io.github.hypercar.carui.CarReceiverUi
import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapLaunchSession
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.ReceiverUiState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure state machine for mobile AMap's UCar day/night setting (`Settings.Global.ucar_night_mode`).
 * Verified on `com.autonavi.minimap`: `0` = day (`isCarProjectionDayMode() == true`), `1` = night.
 */
internal class AmapUcarAppearanceState {
    private data class SavedOriginal(val value: String?)

    private var savedOriginal: SavedOriginal? = null
    private var applied: String? = null
    private var modified = false

    suspend fun sync(
        uiSession: Long,
        ui: ReceiverUiState,
        themeMode: CarThemeMode = CarThemeMode.AUTO,
        systemNight: Boolean? = null,
        current: () -> Boolean,
        readCurrent: () -> String?,
        writeValue: suspend (String) -> Boolean,
    ): Boolean {
        if (ui.session != uiSession || !current()) return false
        val night = desiredMapNight(ui, themeMode, systemNight) ?: return false
        val target = if (night) "1" else "0"
        if (applied == target) return false
        if (savedOriginal == null) {
            val original = readCurrent()
            savedOriginal = SavedOriginal(original)
            if (original == target) {
                applied = target
                return false
            }
        }
        if (!current()) return false
        if (!writeValue(target)) {
            if (!modified) savedOriginal = null
            return false
        }
        modified = true
        applied = target
        return true
    }

    suspend fun restore(
        writeValue: suspend (String) -> Boolean,
        deleteValue: suspend () -> Boolean,
    ): Boolean {
        val original = savedOriginal
        val lastApplied = applied
        val wasModified = modified
        if (!wasModified || original == null) {
            savedOriginal = null
            applied = null
            modified = false
            return false
        }
        val value = original.value
        val restored = if (value != null && DIGITS.matches(value)) {
            if (lastApplied == value) {
                savedOriginal = null
                applied = null
                modified = false
                return false
            }
            writeValue(value)
        } else {
            deleteValue()
        }
        if (restored) {
            savedOriginal = null
            applied = null
            modified = false
        }
        return restored
    }

    companion object {
        internal const val SETTING_KEY = "ucar_night_mode"
        private val DIGITS = Regex("^\\d+$")
    }
}

/** Syncs CarUI day/night state into `Settings.Global.ucar_night_mode` while mobile AMap runs in UCar mode. */
internal object AmapUcarAppearance {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val state = AmapUcarAppearanceState()
    @Volatile private var active: Binding? = null

    private class Binding(
        val app: Context,
        val display: MapPreview.ProjectionDisplay,
        val session: MapLaunchSession,
        val uiSession: Long,
    ) {
        @Volatile var job: Job? = null

        fun current(): Boolean =
            active === this &&
                CarReceiverUi.state.value.session == uiSession &&
                session === MapApps.launchSession &&
                MapPreview.ownsPhoneAmapDisplay(display)

        fun systemNight(): Boolean =
            (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    @Synchronized
    fun bind(context: Context, display: MapPreview.ProjectionDisplay, session: MapLaunchSession) {
        val uiSession = CarReceiverUi.state.value.session
        val existing = active
        if (existing != null && existing.display === display && existing.session === session && existing.uiSession == uiSession) {
            return
        }
        existing?.job?.cancel()
        val binding = Binding(context.applicationContext, display, session, uiSession)
        active = binding
        binding.job = scope.launch {
            combine(CarReceiverUi.state, CarUiSettings.themeModeFlow) { ui, theme -> ui to theme }
                .collect { (ui, theme) ->
                    mutex.withLock {
                        val sysNight = binding.systemNight()
                        val wrote = state.sync(
                            uiSession = binding.uiSession,
                            ui = ui,
                            themeMode = theme,
                            systemNight = sysNight,
                            current = binding::current,
                            readCurrent = { readSetting(binding.app) },
                            writeValue = { value -> writeSetting(value, binding.display.id, binding::current) },
                        )
                        if (wrote) {
                            val targetNight = desiredMapNight(ui, theme, sysNight)
                            HyperCarRepo.log("AMAP-UCAR: ucar_night_mode=${if (targetNight == true) 1 else 0} night=$targetNight display=${binding.display.id}")
                        }
                    }
                }
        }
    }

    @Synchronized
    fun stop() {
        val old = active ?: return
        active = null
        old.job?.cancel()
        scope.launch {
            mutex.withLock {
                if (active != null) return@withLock
                val restored = state.restore(
                    writeValue = { value -> execSetting("settings put global ${AmapUcarAppearanceState.SETTING_KEY} $value") },
                    deleteValue = { execSetting("settings delete global ${AmapUcarAppearanceState.SETTING_KEY}") },
                )
                if (restored) {
                    HyperCarRepo.log("AMAP-UCAR: 已恢复原 ucar_night_mode display=${old.display.id}")
                }
            }
        }
    }

    private fun readSetting(app: Context): String? =
        runCatching { Settings.Global.getString(app.contentResolver, AmapUcarAppearanceState.SETTING_KEY) }.getOrNull()

    private suspend fun writeSetting(value: String, displayId: Int, current: () -> Boolean): Boolean {
        if (!current()) return false
        return try {
            val result = ShizukuTools.exec("settings put global ${AmapUcarAppearanceState.SETTING_KEY} $value", 2_000, current)
            if (!result.ok) {
                HyperCarRepo.log("AMAP-UCAR: 写入 ucar_night_mode=$value 失败 display=$displayId ${result.err.ifBlank { result.out }}")
            }
            result.ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HyperCarRepo.log("AMAP-UCAR: 写入 ucar_night_mode=$value 异常 display=$displayId ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun execSetting(command: String): Boolean = try {
        ShizukuTools.exec(command, 2_000).ok
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        HyperCarRepo.log("AMAP-UCAR: 恢复 ucar_night_mode 异常 ${e.javaClass.simpleName}")
        false
    }
}
