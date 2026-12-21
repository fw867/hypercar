package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class MapAppsTest {
    @Test fun amapUsesFullCanvasHeightEvenWhenTheFirstSurfaceIsACard() {
        assertEquals(192, MapProvider.AMAP.projectionDensityDpi(120, 480))
        assertEquals(240, MapProvider.AMAP.projectionDensityDpi(160, 600))
        assertEquals(280, MapProvider.AMAP.projectionDensityDpi(240, 720))
        assertEquals(280, MapProvider.AMAP.projectionDensityDpi(240, 1080))
        assertEquals(120, MapProvider.AMAP.projectionDensityDpi(120, 240))
        assertEquals(280, MapProvider.AMAP.projectionDensityDpi(120, 0))
    }

    @Test fun liveMapKeepsItsDensityUntilTheDisplayIsReplaced() {
        val card = MapProvider.AMAP.projectionDensityDpi(120, 480)
        val fullscreen = MapProvider.AMAP.projectionDensityDpi(120, 480, card)
        assertEquals(card, fullscreen)
        assertEquals(card, MapProvider.AMAP.projectionDensityDpi(200, 720, fullscreen))
        assertEquals(280, MapProvider.AMAP.projectionDensityDpi(200, 720, null))
        assertEquals(192, MapProvider.AMAP.projectionDensityDpi(120, 480, -1))
        assertEquals(200, MapProvider.BAIDU.projectionDensityDpi(200, 480, card))
        assertEquals(240, MapProvider.GOOGLE.projectionDensityDpi(240, 480))
    }

    @Test fun installedPreferredMapWinsWhenBothArePresent() {
        assertEquals(MapProvider.BAIDU, MapApps.resolve(MapProvider.BAIDU, MapProvider.entries))
        assertEquals(MapProvider.AMAP, MapApps.resolve(MapProvider.AMAP, MapProvider.entries))
    }

    @Test fun missingPreferredMapFallsBackToTheOnlyInstalledMap() {
        assertEquals(MapProvider.BAIDU, MapApps.resolve(MapProvider.AMAP, listOf(MapProvider.BAIDU)))
        assertEquals(MapProvider.AMAP, MapApps.resolve(MapProvider.BAIDU, listOf(MapProvider.AMAP)))
        assertNull(MapApps.resolve(MapProvider.BAIDU, emptyList()))
    }

    @Test fun amapOutputsFollowTheEffectiveProviderAfterGoogleBecomesUnavailable() {
        assertFalse(MapApps.supportsAmapOutputs(MapProvider.GOOGLE, MapProvider.entries))
        assertTrue(MapApps.supportsAmapOutputs(MapProvider.GOOGLE, listOf(MapProvider.AMAP, MapProvider.BAIDU)))
        assertFalse(MapApps.supportsAmapOutputs(MapProvider.GOOGLE, listOf(MapProvider.BAIDU)))
        assertFalse(MapApps.supportsAmapOutputs(MapProvider.AMAP, emptyList()))
    }

    @Test fun persistedSelectionSurvivesKnownIdsAndHandlesUnknownValues() {
        assertEquals(MapProvider.BAIDU, MapApps.fromId("baidu"))
        assertEquals(MapProvider.GOOGLE, MapApps.fromId("google"))
        assertEquals(MapProvider.AMAP, MapApps.fromId(null))
        assertEquals(MapProvider.AMAP, MapApps.fromId("removed-provider"))
    }

    @Test fun googleMapsUsesItsAndroidLauncherOnTheMapDisplay() {
        assertEquals(MapProvider.GOOGLE, MapApps.resolve(MapProvider.AMAP, listOf(MapProvider.GOOGLE)))
        assertFalse(MapProvider.GOOGLE.usesCarInterface)
        val card = MapProvider.GOOGLE.carLaunchCommand(42, MapPresentation.CARD, true)
        assertEquals("am start --activity-single-top -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
            "-p com.google.android.apps.maps --display 42", card)
        assertEquals(card, MapProvider.GOOGLE.carLaunchCommand(42, MapPresentation.FULLSCREEN, false))
    }

    @Test fun baiduUsesInstalledCarInterfaceOnTheSameDisplay() {
        val launch = MapProvider.BAIDU.carLaunchCommand(42, MapPresentation.CARD, true)
        assertTrue(launch.contains("com.baidu.BaiduMap/com.baidu.hicar.HiCarWelcomeScreen"))
        assertTrue(launch.contains("-a com.ucar.intent.action.UCAR"))
        assertTrue(launch.contains("--ei screenMode 1"))
        assertTrue(launch.endsWith("--display 42"))
    }

    @Test fun amapCardUsesNativeCarWithPreviewContract() {
        val launch = MapProvider.AMAP.carLaunchCommand(42, MapPresentation.CARD, true)
        assertTrue(launch.contains("UcarSplashActivity"))
        assertTrue(launch.contains("--ei screenMode 2"))
        assertTrue(launch.contains("-c com.ucar.intent.category.MAP_PREVIEW "))
        assertTrue(launch.contains("--ez isUCarNaviUseVerticalScreenLayout false"))
        assertFalse(launch.contains("--activity-clear-task"))
    }

    @Test fun fullscreenReusesMapActivityWithoutReenteringSplashOrPreview() {
        val command = MapProvider.AMAP.carLaunchCommand(42, MapPresentation.FULLSCREEN, false)
        assertTrue(command.contains("UcarMapActivity"))
        assertTrue(command.contains("--ei screenMode 1"))
        assertTrue(command.contains("-c com.ucar.intent.category.UCAR "))
        assertFalse(command.contains("SplashActivity"))
        assertFalse(command.contains("--activity-clear-task"))
    }

    @Test fun oneTimeNativeOrientationOptionCannotLeakPortraitLayoutFromCardIntoFullscreen() {
        for (presentation in MapPresentation.entries) for (initial in listOf(true, false)) {
            val command = MapProvider.AMAP.carLaunchCommand(42, presentation, initial)
            assertTrue(command.contains("--ez isUCarNaviUseVerticalScreenLayout false"))
            assertFalse(command.contains("--ez isUCarNaviUseVerticalScreenLayout true"))
        }
    }

    @Test fun amapProjectionKeepsItsNativeDisplayMetricsInBothPresentations() {
        for (presentation in MapPresentation.entries) {
            for (entry in listOf(AmapEntry.CAR_SPLASH, AmapEntry.CAR_MAP)) {
                assertFalse(amapStartArguments(42, presentation, entry).contains("isActivityMetricsFirst"))
            }
            for (entry in listOf(AmapEntry.PHONE_LAUNCHER, AmapEntry.PHONE_SPLASH)) {
                assertFalse(amapStartArguments(42, presentation, entry).contains("isActivityMetricsFirst"))
            }
        }
    }

    @Test fun launchAndLayoutUpdatesLetMapControlItsOwnCruise() {
        for (provider in MapProvider.entries) {
            for (presentation in MapPresentation.entries) {
                assertFalse(provider.carLaunchCommand(42, presentation, true).contains("-d "))
                assertFalse(provider.carLaunchCommand(42, presentation, false).contains("-d "))
            }
        }
    }

    @Test fun amapAutoIsSelectableAndFallsBackToPhoneAmapWhenMissing() {
        assertEquals(MapProvider.AMAP_AUTO, MapApps.resolve(MapProvider.AMAP_AUTO, MapProvider.entries))
        assertEquals(MapProvider.AMAP, MapApps.resolve(MapProvider.AMAP_AUTO, listOf(MapProvider.AMAP, MapProvider.BAIDU)))
        assertEquals(MapProvider.BAIDU, MapApps.resolve(MapProvider.AMAP_AUTO, listOf(MapProvider.BAIDU)))
        assertEquals(MapProvider.AMAP_AUTO, MapApps.fromId("amap_auto"))
    }

    @Test fun amapAutoOnlyProjectsItsOwnLauncherWithoutUCarContract() {
        val launch = MapProvider.AMAP_AUTO.carLaunchCommand(42, MapPresentation.CARD, true)
        assertEquals(
            "am start --activity-single-top -n com.autonavi.amapauto/com.autonavi.amapauto.MainMapActivity --display 42",
            launch,
        )
        assertFalse(MapProvider.AMAP_AUTO.usesCarInterface)
        assertFalse(MapProvider.AMAP_AUTO.needsNightShade(true))
        assertFalse(MapProvider.AMAP.needsNightShade(true))
        assertTrue(MapProvider.BAIDU.needsNightShade(true))
        assertEquals(160, MapProvider.AMAP_AUTO.projectionDensityDpi(160, 480, 240))
    }

}
