package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionAppsTest {
    @Test fun recentShortcutUsesOnlyAppsStillAvailableOnTheCarHome() {
        val weChat = MusicApps.Entry("com.tencent.mm", "WeChat", null)
        val reader = MusicApps.Entry("com.example.reader", "Reader", null)
        assertEquals(reader, ProjectionApps.recentShortcut(listOf(weChat, reader), reader.packageName))
        assertEquals(weChat, ProjectionApps.recentShortcut(listOf(weChat), reader.packageName))
        assertEquals(null, ProjectionApps.recentShortcut(listOf(reader), ""))
    }

    @Test fun recentShortcutExcludesNavigationAndMusicFromSavedAndCurrentChoices() {
        val weChat = MusicApps.Entry(ProjectionApps.WECHAT_PACKAGE, "WeChat", null)
        val maps = MusicApps.Entry(MapProvider.GOOGLE.packageName, "Maps", null)
        val music = MusicApps.Entry("com.tencent.qqmusic", "Music", null)
        val livePlayer = MusicApps.Entry("com.example.liveplayer", "Player", null)
        val apps = listOf(weChat, maps, music, livePlayer)

        assertEquals(weChat, ProjectionApps.recentShortcut(apps, maps.packageName))
        assertEquals(weChat, ProjectionApps.recentShortcut(apps, music.packageName))
        assertEquals(weChat, ProjectionApps.recentShortcut(apps, livePlayer.packageName, livePlayer.packageName))
        assertEquals(livePlayer, ProjectionApps.recentShortcut(apps, livePlayer.packageName, music.packageName))
        assertEquals(null, ProjectionApps.recentShortcut(listOf(maps, music), music.packageName))
    }

    @Test fun filtersBuiltInsAndKeepsOneEntryPerLaunchablePackage() {
        val launcherPackages = listOf(
            "io.github.hypercar", "com.miui.carlink", "com.autonavi.minimap", "com.baidu.BaiduMap",
            "com.tencent.qqmusic", "com.ss.android.ugc.aweme", "com.phoenix.read",
            "com.example.reader", "com.example.video", "com.example.reader",
        )
        assertEquals(listOf("com.example.reader", "com.example.video"),
            ProjectionApps.eligiblePackages(launcherPackages, "io.github.hypercar"))
    }

    @Test fun carListOnlyIncludesSelectedInstalledCustomApps() {
        val saved = setOf("com.example.reader", "com.example.uninstalled", "com.luna.music")
        val installed = listOf("com.luna.music", "com.example.reader", "com.example.other")
        assertEquals(listOf("com.example.reader"),
            ProjectionApps.eligiblePackages(installed.filter { it in saved }, "io.github.hypercar"))
    }

    @Test fun previouslySelectedWeChatDoesNotDuplicateTheBuiltInEntry() {
        val saved = setOf("com.tencent.mm", "com.example.reader")
        assertEquals(listOf("com.example.reader"),
            ProjectionApps.eligiblePackages(saved, "io.github.hypercar"))
    }

    @Test fun googleShortcutIsKeptInPreferencesAndOnlyHiddenWhenItAlreadyHasAMapCard() {
        val google = MapProvider.GOOGLE.packageName
        val saved = listOf(google, "com.example.reader")
        val ownPackage = "io.github.hypercar"

        assertEquals(saved, ProjectionApps.eligiblePackages(saved, ownPackage))
        assertEquals(saved, ProjectionApps.eligiblePackages(saved, ownPackage, activeMap = MapProvider.AMAP))
        assertEquals(listOf("com.example.reader"),
            ProjectionApps.eligiblePackages(saved, ownPackage, activeMap = MapProvider.GOOGLE))
    }
}
