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

    fun wirelessRoute(available: (CarLifePageRoute) -> Boolean) =
        routes.firstOrNull { (page, route) -> page == Page.Wireless && available(route) }?.second

    fun open(context: Context): Page? = openFirst { it.open(context) }

    internal fun openFirst(start: (CarLifePageRoute) -> Boolean): Page? =
        routes.firstOrNull { (_, route) -> start(route) }?.first
}

internal val honorCarLifePage = CarLifePageRoute(
    packageName = "com.hihonor.auto",
    action = "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW",
    activityName = "com.hihonor.auto.settings.ManagerActivity",
)

internal object HonorCarLifeShortcut {
    const val ENGINE = "com.baidu.carlife.honor"
    const val BAIDU = "com.baidu.carlife"
    // MagicOS may move the activity. Resolve the same action within the system host only.
    private val routes = listOf(honorCarLifePage, honorCarLifePage.copy(activityName = null))
    fun available(context: Context) = openFirst { it.isAvailable(context) }
    fun open(context: Context) = openFirst { it.open(context) }

    fun openFirst(start: (CarLifePageRoute) -> Boolean) = routes.firstOrNull(start)
}

internal val samsungCarLifePage = CarLifePageRoute(
    packageName = "com.samsung.android.carlink",
    action = "",
    activityName = "com.samsung.android.carlink.setting.activity.carlife.CarLifeConnectCarActivity",
)

/** Auto-reconnect may open one verified connection page, never a generic launcher or chooser. */
internal fun systemCarLifeManagerRoute(available: (CarLifePageRoute) -> Boolean): CarLifePageRoute? =
    listOfNotNull(
        samsungCarLifePage.takeIf(available),
        HonorCarLifeShortcut.openFirst(available),
        JoviCarLifeShortcut.wirelessRoute(available),
    ).singleOrNull()

internal enum class CarLifeShortcutHost(val packages: List<String>) {
    Jovi(JoviCarLifeShortcut.hostPackages),
    Honor(listOf(honorCarLifePage.packageName));

    companion object {
        @Suppress("DEPRECATION")
        fun detect(context: Context): CarLifeShortcutHost? = detect(
            manufacturer = android.os.Build.MANUFACTURER,
            canOpen = { host ->
                when (host) {
                    Jovi -> JoviCarLifeShortcut.isAvailable(context)
                    Honor -> HonorCarLifeShortcut.available(context) != null
                }
            },
            isInstalled = { name ->
                runCatching { context.packageManager.getApplicationInfo(name, 0).enabled }.getOrDefault(false)
            },
        )

        internal fun detect(
            canOpen: (CarLifeShortcutHost) -> Boolean,
            isInstalled: (String) -> Boolean,
            manufacturer: String = "",
        ): CarLifeShortcutHost? = entries.firstOrNull(canOpen)
            ?: entries.firstOrNull { host -> host.packages.any(isInstalled) }
            ?: Honor.takeIf { manufacturer.equals("HONOR", true) && isInstalled(HonorCarLifeShortcut.ENGINE) }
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
    internal fun resolve(context: Context): Intent? = runCatching {
        val intent = Intent().setPackage(packageName)
        if (action.isNotEmpty()) intent.action = action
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
