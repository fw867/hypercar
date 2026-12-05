package io.github.hypercar.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** User-opened entry to the vivo/iQOO system CarLife connection screen. */
internal object JoviCarLifeShortcut {
    const val ENGINE_PACKAGE = "com.baidu.carlife.vivo"
    private const val LAUNCHER_PACKAGE = "com.vivo.carlauncher"
    private const val CAR_PACKAGE = "com.vivo.car.networking"
    private const val WLAN_ACTION = "vivo.carlauncher.intent.action.CARLIFE_WLAN"
    private const val WLAN_ACTIVITY = "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity"
    private const val SETTINGS_URI = "carlauncher://com.vivo.carlauncher.settings/joviincar?from=8&usejoviincar=true"

    enum class Page { Wireless, Settings }

    val hostPackages = listOf(LAUNCHER_PACKAGE, CAR_PACKAGE)

    private val routes = listOf(
        Page.Wireless to CarLifePageRoute(LAUNCHER_PACKAGE, WLAN_ACTION),
        Page.Wireless to CarLifePageRoute(LAUNCHER_PACKAGE, WLAN_ACTION, activityName = WLAN_ACTIVITY),
        Page.Settings to CarLifePageRoute(LAUNCHER_PACKAGE, Intent.ACTION_VIEW, uri = SETTINGS_URI),
        Page.Settings to CarLifePageRoute(CAR_PACKAGE, Intent.ACTION_VIEW, uri = SETTINGS_URI),
        Page.Settings to CarLifePageRoute(LAUNCHER_PACKAGE, "vivo.carlauncher.intent.action.WIRELESS_CONNECT_GUIDE"),
    )

    fun isAvailable(context: Context): Boolean = routes.any { (_, route) -> route.isAvailable(context) }

    fun open(context: Context): Page? = openFirst { it.open(context) }

    internal fun openFirst(start: (CarLifePageRoute) -> Boolean): Page? =
        routes.firstOrNull { (_, route) -> start(route) }?.first
}

internal val honorCarLifePage = CarLifePageRoute(
    packageName = "com.hihonor.auto",
    action = "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW",
    activityName = "com.hihonor.auto.settings.ManagerActivity",
)

internal enum class CarLifeShortcutHost(val packages: List<String>) {
    Jovi(JoviCarLifeShortcut.hostPackages),
    Honor(listOf(honorCarLifePage.packageName));

    companion object {
        @Suppress("DEPRECATION")
        fun detect(context: Context): CarLifeShortcutHost? = detect(
            canOpen = { host ->
                when (host) {
                    Jovi -> JoviCarLifeShortcut.isAvailable(context)
                    Honor -> honorCarLifePage.isAvailable(context)
                }
            },
            isInstalled = { name ->
                runCatching { context.packageManager.getApplicationInfo(name, 0) }.isSuccess
            },
        )

        internal fun detect(
            canOpen: (CarLifeShortcutHost) -> Boolean,
            isInstalled: (String) -> Boolean,
        ): CarLifeShortcutHost? = entries.firstOrNull(canOpen)
            ?: entries.firstOrNull { host -> host.packages.any(isInstalled) }
    }
}

internal data class CarLifePageRoute(
    val packageName: String,
    val action: String,
    val activityName: String? = null,
    val uri: String? = null,
) {
    fun isAvailable(context: Context): Boolean = resolve(context) != null

    fun open(context: Context): Boolean {
        val intent = resolve(context) ?: return false
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    @Suppress("DEPRECATION")
    private fun resolve(context: Context): Intent? = runCatching {
        val intent = Intent(action).setPackage(packageName)
        if (uri != null) {
            intent.data = Uri.parse(uri)
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.addCategory(Intent.CATEGORY_DEFAULT)
        }
        val pm = context.packageManager
        val info = if (activityName != null) {
            pm.getActivityInfo(ComponentName(packageName, activityName), 0)
        } else {
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
        }
        val permission = info.permission
        if (info.packageName != packageName || !info.applicationInfo.enabled ||
            !info.enabled || !info.exported ||
            !permission.isNullOrEmpty() && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        ) return null
        intent.setClassName(info.packageName, info.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }.getOrNull()
}
