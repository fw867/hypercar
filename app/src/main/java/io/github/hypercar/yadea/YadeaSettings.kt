package io.github.hypercar.yadea

import android.content.Context
import android.content.SharedPreferences
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.shizuku.ShizukuTools
import java.util.Locale
import org.json.JSONObject

internal enum class YadeaSource(val key: String, val title: String) {
    SelfDraw("car_ui", "自绘界面"),
    CarWith("carwith", "CarWith"),
    SystemCarLife("system_carlife", "CarLife+");

    fun installed(context: Context): Boolean = when (this) {
        SelfDraw -> ShizukuTools.isReady
        CarWith -> StartupRequirements.carWithSourceProvider(context) != null
        SystemCarLife -> StartupRequirements.systemCarLifePackage(context) != null
    }
}

internal enum class YadeaConnectionMode(val key: String, val label: String) {
    Manual("manual", "手动 IP"),
    P2p("p2p", "P2P 扫描"),
    Ap("ap", "AP 扫描"),
}

internal data class YadeaRememberedTarget(val name: String, val address: String?) {
    fun matches(name: String, address: String): Boolean =
        this.address.equals(address, ignoreCase = true) && this.name.equals(name, ignoreCase = true)
}

internal class YadeaSettings(private val preferences: () -> SharedPreferences) {
    var source: YadeaSource?
        get() = preferences().getString("yadea_source", null)?.let { saved ->
            YadeaSource.entries.firstOrNull { it.key == saved }
        }
        set(value) = preferences().edit().putString("yadea_source", value?.key).apply()

    var instrumentIp: String
        get() = preferences().getString("yadea_instrument_ip", YadeaAp.TARGET_IP).orEmpty()
        set(value) = preferences().edit().putString("yadea_instrument_ip", value).apply()

    var connectionMode: YadeaConnectionMode
        get() = preferences().getString("yadea_connection_mode", null)?.let { saved ->
            YadeaConnectionMode.entries.firstOrNull { it.key == saved }
        } ?: YadeaConnectionMode.Manual
        set(value) = preferences().edit().putString("yadea_connection_mode", value.key).apply()

    /** 是否按仪表命名规则过滤 P2P 与 AP 候选；关闭后显示全部设备/热点。 */
    var filterInstrumentNames: Boolean
        get() = preferences().getBoolean("yadea_filter_instrument_names", false)
        set(value) = preferences().edit().putBoolean("yadea_filter_instrument_names", value).apply()

    fun rememberedTarget(mode: YadeaConnectionMode, bluetoothAddress: String): YadeaRememberedTarget? {
        val saved = preferences().getString(targetKey(mode, bluetoothAddress), null) ?: return null
        return runCatching {
            val target = JSONObject(saved)
            YadeaRememberedTarget(target.getString("name"), target.optString("address").ifBlank { null })
        }.getOrNull()
    }

    fun rememberTarget(mode: YadeaConnectionMode, bluetoothAddress: String, target: YadeaRememberedTarget) {
        val value = JSONObject().put("name", target.name).put("address", target.address.orEmpty())
        preferences().edit().putString(targetKey(mode, bluetoothAddress), value.toString()).apply()
    }

    private fun targetKey(mode: YadeaConnectionMode, bluetoothAddress: String): String =
        "yadea_verified_${mode.key}_${bluetoothAddress.uppercase(Locale.US)}"

    fun allowsWifiDirect(target: ProjectionTarget): Boolean =
        target == ProjectionTarget.Yadea && connectionMode == YadeaConnectionMode.P2p
}
