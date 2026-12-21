package io.github.hypercar

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import io.github.hypercar.yadea.YadeaProjectionService
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.SettingsStore

class HyperCarApp : Application() {

    private var channelLocales: LocaleList? = null

    override fun onCreate() {
        super.onCreate()
        io.github.hypercar.shizuku.ShizukuTools.init(this)
        updateDeviceLanguage()
        io.github.hypercar.iap2.Iap2PowerSource.init(this)
        io.github.hypercar.iap2.Iap2CommunicationsSource.init(this)
        io.github.hypercar.iap2.Iap2DeviceUuid.init(this)
        io.github.hypercar.iap2.WifiIap2Bridge.init(this)
        io.github.hypercar.iap2.Iap2MediaLibrary.init(this)
        SettingsStore.init(this)
        // 兼容已安装的临时排查版：恢复被禁用的组件，将旧停用状态迁移至自动连接开关。
        SettingsStore.migrateLegacyListeningMode(this)
        CarUiSettings.init(this)
        io.github.hypercar.carui.FakeLockRestrictions.recover(this)
        refreshNotificationChannels()
        // 会话总管：注入 ACL 唤醒 handler + Rust 回调监听（秒连链路的第一环）
        HyperCarRepo.init(this)
        HyperCarRepo.log("DEVICE-NAME: display=${io.github.hypercar.bluetooth.LocalDeviceName.snapshot()}（会话开始时读取，不修改系统蓝牙名）")
        if (SettingsStore.autoConnect) HyperCarRepo.startAutomaticListening(this)
        io.github.hypercar.carui.MusicNotificationListener.sync(this)
        // 触发 RustCoreBridge 类加载（loadLibrary + nativeInitLogger）。
        // 注意：这里绝不能再 setListener(null)——Repo 刚注册的监听会被清掉。
        RustCoreBridge.nativeIsRunning()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateDeviceLanguage()
        refreshNotificationChannels()
    }

    private fun updateDeviceLanguage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            io.github.hypercar.iap2.Iap2Messages.systemLanguage =
                getSystemService(android.app.LocaleManager::class.java).systemLocales[0]
        }
    }

    private fun refreshNotificationChannels() {
        val locales = resources.configuration.locales
        if (locales == channelLocales) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_LINK, getString(R.string.notification_channel_link),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        // A channel outlives the service that created it and remains visible in Android settings.
        manager.getNotificationChannel(YadeaProjectionService.CHANNEL)?.let { existing ->
            existing.name = getString(R.string.notification_yadea)
            manager.createNotificationChannel(existing)
        }
        channelLocales = locales
    }

    companion object {
        const val CHANNEL_LINK = "hypercar_link"
    }
}
