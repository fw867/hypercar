package io.github.hypercar.navigation

import android.content.Context
import android.content.res.Configuration
import io.github.hypercar.carui.CarReceiverUi
import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapLaunchSession
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.ReceiverUiState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShellMutation
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure state machine for mobile AMap's UCar day/night setting (`Settings.Global.ucar_night_mode`).
 * Verified on `com.autonavi.minimap`: `0` = day (`isCarProjectionDayMode() == true`), `1` = night.
 */
internal class AmapUcarAppearanceState {
    private data class SavedOriginal(val value: String?)
    private class Pending(val target: String?, val command: ShellMutation.Uncertain)

    private var savedOriginal: SavedOriginal? = null
    private var applied: String? = null
    private var pending: Pending? = null
    private var verifiedBinding: Any? = null
    val pendingRestore get() = savedOriginal != null

    // Only the last confirmed value and a dispatched, unconfirmed target can be ours.
    // Wait cancellably: a replacement binding must inherit the same fence and backup.
    private suspend fun reconcile(current: () -> Boolean, read: suspend () -> Result<String?>): Boolean {
        val attempt = pending
        attempt?.command?.finished?.await()
        if (!current()) return false
        val live = read().getOrElse { return false }
        if (!current() || (live != null && !DIGITS.matches(live))) return false
        if (live == savedOriginal?.value || (live != applied && (attempt == null || live != attempt.target))) {
            savedOriginal = null
        }
        pending = null
        applied = live
        return true
    }

    suspend fun sync(
        uiSession: Long,
        ui: ReceiverUiState,
        themeMode: CarThemeMode = CarThemeMode.AUTO,
        systemNight: Boolean? = null,
        current: () -> Boolean,
        bindingKey: Any,
        readCurrent: suspend () -> Result<String?>,
        writeValue: suspend (String) -> ShellMutation,
    ): Boolean {
        if (ui.session != uiSession || !current()) return false
        val night = desiredMapNight(ui, themeMode, systemNight) ?: return false
        val target = if (night) "1" else "0"
        if (pending == null && verifiedBinding === bindingKey && applied == target) return false
        // Refresh before every actual overwrite, even after a same-colour no-op.
        if (!reconcile(current, readCurrent)) return false
        verifiedBinding = bindingKey
        if (applied == target) return false
        val original = savedOriginal ?: SavedOriginal(applied)
        return withContext(NonCancellable) {
            if (!current()) return@withContext false
            when (val result = writeValue(target)) {
                ShellMutation.NotStarted -> false
                ShellMutation.Succeeded -> {
                    savedOriginal = original.takeUnless { it.value == target }
                    applied = target
                    true
                }
                is ShellMutation.Uncertain -> {
                    savedOriginal = original
                    pending = Pending(target, result)
                    false
                }
            }
        }
    }

    suspend fun restore(
        current: () -> Boolean,
        readLive: suspend () -> Result<String?>,
        execute: suspend (String?) -> ShellMutation,
    ): Boolean {
        if (!pendingRestore || !reconcile(current, readLive)) return false
        val original = savedOriginal ?: return false
        return withContext(NonCancellable) {
            if (!current()) return@withContext false
            when (val result = execute(original.value)) {
                ShellMutation.NotStarted -> false
                ShellMutation.Succeeded -> {
                    savedOriginal = null
                    applied = original.value
                    true
                }
                is ShellMutation.Uncertain -> {
                    pending = Pending(original.value, result)
                    false
                }
            }
        }
    }

    companion object {
        internal const val SETTING_KEY = "ucar_night_mode"
        private val DIGITS = Regex("^\\d+$")
    }
}

/** One stopped binding owns the retry. Only its display ID survives while Shizuku is down. */
internal class AmapUcarRestore(
    private val scope: CoroutineScope,
    private val mutex: Mutex,
    private val state: AmapUcarAppearanceState,
    private val grants: StateFlow<Any?>,
    private val currentGrant: () -> Any?,
    private val execute: suspend (String?, () -> Boolean) -> ShellMutation,
    private val readLive: suspend (() -> Boolean) -> Result<String?>,
    private val restored: (Int) -> Unit,
) {
    private var retry: Job? = null
    private var displayId = 0

    // Called under the binding lock, before publishing a replacement binding. The next
    // binding inherits the original if the previous write still needs to be undone.
    fun bind() {
        retry?.cancel()
        retry = null
    }

    fun stop(stoppedDisplay: Int?) {
        if (stoppedDisplay == null && retry?.isActive != true) return
        if (stoppedDisplay != null) displayId = stoppedDisplay
        val id = displayId
        retry?.cancel()
        retry = scope.launch {
            val owner = this
            // Never sleep under the settings mutex. A new grant interrupts backoff;
            // after the last attempt only a new grant or repeat stop can retry.
            grants.first { grant ->
                fun current() = owner.isActive && grant != null && currentGrant() === grant
                for (delayMs in longArrayOf(0, 300, 1_000, 3_000, 10_000)) {
                    if (delayMs > 0) {
                        if (!current()) return@first false
                        withTimeoutOrNull(delayMs) { grants.first { it !== grant } }
                    }
                    val finished = mutex.withLock {
                        if (state.restore(::current, { readLive(::current) }) { execute(it, ::current) }) restored(id)
                        !state.pendingRestore
                    }
                    if (finished) return@first true
                }
                false
            }
        }
    }
}

/** Syncs CarUI day/night state into `Settings.Global.ucar_night_mode` while mobile AMap runs in UCar mode. */
internal object AmapUcarAppearance {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val state = AmapUcarAppearanceState()
    private val restore = AmapUcarRestore(scope, mutex, state, ShizukuTools.grantFlow, { ShizukuTools.currentGrant }, ::execSetting,
        readLive = ::readSetting) {
        HyperCarRepo.log("AMAP-UCAR: 已恢复原 ucar_night_mode display=$it")
    }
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
        restore.bind()
        val binding = Binding(context.applicationContext, display, session, uiSession)
        active = binding
        binding.job = scope.launch {
            var previousGrant: Any? = null
            var bindingKey = Any()
            combine(CarReceiverUi.state, CarUiSettings.themeModeFlow, ShizukuTools.grantFlow) { ui, theme, grant -> Triple(ui, theme, grant) }
                .collect { (ui, theme, grant) ->
                    if (grant !== previousGrant) bindingKey = Any()
                    previousGrant = grant
                    if (grant == null) return@collect
                    mutex.withLock {
                        fun current() = binding.current() && ShizukuTools.currentGrant === grant
                        val sysNight = binding.systemNight()
                        val wrote = state.sync(
                            uiSession = binding.uiSession,
                            ui = ui,
                            themeMode = theme,
                            systemNight = sysNight,
                            current = ::current,
                            bindingKey = bindingKey,
                            readCurrent = { readSetting(::current) },
                            writeValue = { value -> execSetting(value, ::current) },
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
        val old = active
        active = null
        old?.job?.cancel()
        restore.stop(old?.display?.id)
    }

    private suspend fun readSetting(current: () -> Boolean): Result<String?> = try {
        val result = ShizukuTools.exec("settings get global ${AmapUcarAppearanceState.SETTING_KEY}", 2_000, current)
        check(result.ok && result.out.isNotBlank() && result.err.isBlank())
        val value = result.out.takeUnless { it == "null" }
        check(value == null || value.all { it in '0'..'9' })
        Result.success(value)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun execSetting(value: String?, current: () -> Boolean): ShellMutation {
        val key = AmapUcarAppearanceState.SETTING_KEY
        val command = if (value == null) "settings delete global $key" else "settings put global $key $value"
        val result = ShizukuTools.mutateSetting(command, current)
        if (result != ShellMutation.Succeeded) {
            val reason = if (result is ShellMutation.Uncertain) "结果待核对" else "未派发"
            HyperCarRepo.log("AMAP-UCAR: 写入 $key=$value $reason")
        }
        return result
    }
}
