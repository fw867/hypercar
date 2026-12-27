package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.test.runTest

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
        assertEquals(MapProvider.YANDEX, MapApps.fromId("yandex"))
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

    @Test fun yandexNavigatorUsesItsExplicitLauncherComponentOnTheMapDisplay() {
        assertEquals(MapProvider.YANDEX, MapApps.resolve(MapProvider.AMAP, listOf(MapProvider.YANDEX)))
        assertFalse(MapProvider.YANDEX.usesCarInterface)
        assertFalse(MapProvider.YANDEX.supportsAmapOutputs)
        assertFalse(MapProvider.YANDEX.instrumentSource(false))
        assertEquals(240, MapProvider.YANDEX.projectionDensityDpi(240, 480))
        val card = MapProvider.YANDEX.carLaunchCommand(42, MapPresentation.CARD, true)
        assertEquals("am start --activity-single-top -n ru.yandex.yandexnavi/ru.yandex.yandexnavi.core.NavigatorActivity " +
            "--display 42", card)
        assertEquals(card, MapProvider.YANDEX.carLaunchCommand(42, MapPresentation.FULLSCREEN, false))
        for (layout in MapPresentation.entries) {
            assertEquals(card, MapProvider.YANDEX.resumeCommand(42, layout, native = false))
        }
    }

    @Test fun yandexDoesNotDisplaceAnExistingFallbackOrOverridePhoneRecovery() {
        val installed = MapProvider.entries.filter { it == MapProvider.YANDEX || it == MapProvider.AMAP_AUTO }
        assertEquals(MapProvider.AMAP_AUTO, MapApps.resolve(MapProvider.GOOGLE, installed))
        assertEquals(MapProvider.YANDEX, MapApps.resolve(MapProvider.YANDEX, installed))
        assertTrue(MapProvider.BAIDU.resumeCommand(7, MapPresentation.CARD, false).contains("android.intent.category.LAUNCHER"))
        assertTrue(MapProvider.BAIDU.resumeCommand(7, MapPresentation.CARD, true).contains("HiCarWelcomeScreen"))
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
        assertFalse(MapProvider.BAIDU.needsNightShade(true))
        assertEquals(160, MapProvider.AMAP_AUTO.projectionDensityDpi(160, 480, 240))
    }

    @Test fun autoFallbackIsSharedAcrossLayoutsButNotAcrossUnrelatedLaunches() {
        val auto = MapProvider.AMAP_AUTO
        val phone = MapProvider.AMAP
        val installed = listOf(phone, auto)
        val session = MapLaunchSession()
        assertFalse(session.fallbackToPhone(listOf(auto)))
        assertEquals(auto, session.resolve(auto, installed))
        val next = session.forReconnect(null)
        assertTrue(session.fallbackToPhone(installed))
        assertFalse(session.fallbackToPhone(installed))
        assertEquals(phone, session.resolve(auto, installed))
        assertEquals(phone, session.forReconnect(phone).resolve(auto, installed))
        assertEquals(auto, session.forReconnect(null).resolve(auto, installed))
        assertEquals(auto, next.resolve(auto, installed))
        assertEquals(auto, session.resolve(auto, listOf(auto)))
    }

    @Test fun currentMapTracksAnInSessionFallbackWithoutRescanningPackagesOrChangingPreferences() {
        val installed = listOf(MapProvider.AMAP_AUTO, MapProvider.AMAP)
        val preferred = MapProvider.AMAP_AUTO
        val session = androidx.compose.runtime.mutableStateOf(MapLaunchSession())
        val selected = androidx.compose.runtime.derivedStateOf { session.value.resolve(preferred, installed) }
        assertEquals(preferred, selected.value)
        assertTrue(session.value.fallbackToPhone(installed))
        assertEquals(MapProvider.AMAP, selected.value)
        session.value.onBound(preferred, MapProvider.AMAP)
        session.value = session.value.forReconnect(MapProvider.AMAP)
        assertEquals(MapProvider.AMAP, selected.value)
        session.value = session.value.forReconnect(null)
        assertEquals(preferred, selected.value)
    }

    @Test fun uncertainAutoStartCannotSwitchToPhoneButAConfirmedFailureStillCan() {
        val session = MapLaunchSession()
        val both = listOf(MapProvider.AMAP_AUTO, MapProvider.AMAP)
        assertFalse(session.fallbackToPhone(both, unconfirmed = true))
        assertEquals(MapProvider.AMAP_AUTO, session.resolve(MapProvider.AMAP_AUTO, both))
        assertTrue(session.fallbackToPhone(both, unconfirmed = false))
        assertEquals(MapProvider.AMAP, session.resolve(MapProvider.AMAP_AUTO, both))
    }

    @Test fun boundPhoneFallbackKeepsHudAndInstrumentSourceWhenAutoBecomesVisibleAgain() {
        val auto = MapProvider.AMAP_AUTO
        val phone = MapProvider.AMAP
        for (autoInitiallyInstalled in listOf(true, false)) {
            val session = MapLaunchSession()
            if (autoInitiallyInstalled) assertTrue(session.fallbackToPhone(listOf(phone, auto)))
            val actual = session.resolve(auto, listOf(phone))
            assertEquals(phone, actual)
            session.onBound(auto, checkNotNull(actual))
            val instrument = InstrumentMapSource()
            for (mode in listOf(MapPresentation.CARD, MapPresentation.FULLSCREEN, MapPresentation.CARD)) {
                val source = session.resolve(auto, listOf(auto))
                assertEquals(phone, source)
                instrument.bind(19, 1280, 720, mode, nativeLayout = source == phone) { true }
                assertEquals(19, instrument.current?.displayId)
                assertEquals(mode, instrument.current?.presentation)
            }
            assertEquals(phone, session.forReconnect(phone).resolve(auto, listOf(auto)))
            assertEquals(auto, session.forReconnect(null).resolve(auto, listOf(phone, auto)))
            assertEquals(MapProvider.BAIDU, session.resolve(MapProvider.BAIDU, MapProvider.entries))
        }
    }

    @Test fun failedAutoAndUcarLaunchCannotClearThePhoneTask() {
        val entry = phoneFallbackEntry(MapProvider.AMAP_AUTO)
        assertEquals(AmapEntry.PHONE_LAUNCHER, entry)
        val args = amapStartArguments(31, MapPresentation.CARD, entry)
        assertFalse("--activity-clear-task" in args)
        assertTrue("--activity-single-top" in args)
        assertEquals(listOf("--display", "31"), args.takeLast(2))
        assertEquals(AmapEntry.PHONE_SPLASH, phoneFallbackEntry(MapProvider.AMAP))
    }

    @Test fun successfulStartOnThePhoneDoesNotCountAsAnAutoOrBaiduMapOnTheCar() {
        for (provider in listOf(MapProvider.AMAP_AUTO, MapProvider.BAIDU)) {
            val pkg = provider.packageName
            val cls = if (provider == MapProvider.BAIDU) "com.baidu.hicar.HiCarMapsActivity" else MapProvider.AUTO_MAIN_ACTIVITY
            val task = MediaTaskWindow.tasks("RootTask id=11 displayId=7\n  taskId=11: $pkg/.Launcher " +
                "bounds=[0,0][1280,720] visible=true topActivity=ComponentInfo{$pkg/$cls}").single()
            assertTrue(MapApps.hasMapTask(listOf(task), 7, provider))
            assertFalse(MapApps.hasMapTask(listOf(task.copy(displayId = 0)), 0, provider))
            assertFalse(MapApps.hasMapTask(listOf(task.copy(displayId = 0)), 7, provider))
            assertFalse(MapApps.hasMapTask(listOf(task.copy(visible = false)), 7, provider))
            assertFalse(MapApps.hasMapTask(listOf(task.copy(topPackageName = "other")), 7, provider))
            assertFalse(MapApps.hasMapTask(listOf(task), 7, MapProvider.AMAP))
            if (provider == MapProvider.BAIDU) {
                assertFalse(MapApps.hasMapTask(listOf(task, task.copy(id = 12, topPackageName = "other")), 7, provider))
                for (other in listOf(null, "com.baidu.hicar.HiCarWelcomeScreen", "com.baidu.drivemode.HiCarMapsActivity")) {
                    assertFalse(MapApps.hasMapTask(listOf(task.copy(topClassName = other)), 7, provider))
                }
            }
        }
    }

    @Test fun autoCanBindWithoutUcarAndFallbackInvalidatesItsLastFrame() {
        val source = InstrumentMapSource()
        val auto = MapProvider.AMAP_AUTO
        val phone = MapProvider.AMAP
        assertFalse(phone.instrumentSource(false))
        assertFalse(MapProvider.BAIDU.instrumentSource(false))
        assertFalse(MapProvider.GOOGLE.instrumentSource(false))
        val session = MapLaunchSession()
        for (mode in listOf(MapPresentation.CARD, MapPresentation.FULLSCREEN, MapPresentation.CARD)) {
            source.bind(12, 800, 480, mode, nativeLayout = false, provider = auto) { true }
            assertEquals(mode, source.current?.presentation)
        }
        val last = checkNotNull(source.current)
        source.clear()
        assertTrue(session.fallbackToPhone(listOf(auto, phone)))
        val actual = checkNotNull(session.resolve(auto, listOf(auto, phone)))
        assertEquals(phone, actual)
        source.bind(12, 800, 480, MapPresentation.CARD, nativeLayout = true, provider = actual) { true }
        assertEquals(0L, source.tryAcquire(last))
        assertNotEquals(last.generation, source.current?.generation)
    }

    @Test fun autoDoesNotStealAnExistingMapOrPretendToProvideUcarData() {
        val auto = MapProvider.AMAP_AUTO
        assertEquals(MapProvider.BAIDU, MapApps.resolve(MapProvider.AMAP, listOf(MapProvider.BAIDU, auto)))
        assertTrue(MapApps.supportsAmapOutputs(auto, MapProvider.entries))
        assertTrue(MapApps.supportsAmapOutputs(auto, listOf(MapProvider.AMAP)))
        assertFalse(hasResumedUcarActivity("Display #7\n mResumedActivity: ActivityRecord{u0 com.autonavi.amapauto/.MainMapActivity t8}", 7))
        assertFalse(auto.packageName in ProjectionApps.eligiblePackages(listOf(auto.packageName), "self"))
    }

    @Test fun baiduConfirmsALateHiCarLaunchAndStopsOnAStaleDisplay() = runTest {
        val baidu = MapProvider.BAIDU
        val task = MediaTaskWindow.Task(1, "", baidu.packageName, 9, 1, true,
            topPackageName = baidu.packageName, topClassName = MapProvider.BAIDU_MAP_ACTIVITY)
        var polls = 0
        assertTrue(MapApps.confirmMapDisplay(9, baidu, { true }) {
            when (++polls) {
                1 -> null
                in 2..6 -> listOf(task.copy(topClassName = "com.baidu.hicar.HiCarWelcomeScreen"))
                else -> listOf(task)
            }
        })
        assertEquals(7, polls)
        var current = true
        assertFalse(MapApps.confirmMapDisplay(9, baidu, { current }) {
            current = false
            listOf(task)
        })
        polls = 0
        assertFalse(MapApps.confirmMapDisplay(9, baidu, { true }) { polls++; null })
        assertEquals(7, polls)
        polls = 0
        assertFalse(MapApps.confirmMapDisplay(9, MapProvider.AMAP_AUTO, { true }) { polls++; null })
        assertEquals(1, polls)
    }

    @Test fun onlyNativeBaiduCanSupplyItsOwnInstrumentPixelsWithoutAmapFeatures() {
        val baidu = MapProvider.BAIDU
        assertTrue(baidu.supportsInstrumentMap)
        assertTrue(baidu.instrumentSource(true))
        assertFalse(baidu.instrumentSource(false))
        assertFalse(baidu.supportsAmapOutputs)
        for (other in listOf(MapProvider.GOOGLE, MapProvider.YANDEX)) {
            assertFalse(other.supportsInstrumentMap)
            assertFalse(other.instrumentSource(true))
        }
    }

    @Test fun resumedUcarDisplayActivityDistinguishesMapSplashOtherAndEmptyDisplay() {
        val mapSummary = "Display #244 (activities from top to bottom):\n" +
            "  mResumedActivity: ActivityRecord{147 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity t19154}\n"
        assertEquals(UcarDisplayActivity.MAP, resumedUcarDisplayActivity(mapSummary, 244))
        assertEquals(UcarDisplayActivity.NONE, resumedUcarDisplayActivity(mapSummary, 24))

        val splashSummary = "Display #244 (activities from top to bottom):\n" +
            "  topResumedActivity=ActivityRecord{124 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarSplashActivity t19153}\n"
        assertEquals(UcarDisplayActivity.SPLASH, resumedUcarDisplayActivity(splashSummary, 244))

        val emptyAfterBalBlock = "Display #0 (activities from top to bottom):\n" +
            "  topResumedActivity=ActivityRecord{197 u0 com.miui.home/.launcher.Launcher t2}\n" +
            "Display #244 (activities from top to bottom):\n" +
            "  mResumedActivity: null\n"
        assertEquals(UcarDisplayActivity.NONE, resumedUcarDisplayActivity(emptyAfterBalBlock, 244))

        val dialogSummary = "Display #244 (activities from top to bottom):\n" +
            "  mResumedActivity: ActivityRecord{300 u0 com.autonavi.minimap/com.autonavi.map.activity.PrivacyActivity t19155}\n"
        assertEquals(UcarDisplayActivity.OTHER, resumedUcarDisplayActivity(dialogSummary, 244))
    }

    @Test fun guardAmapColdStartWaitsForSplashRecoversOnEmptyAndHandlesShellErrors() = kotlinx.coroutines.runBlocking {
        val splash = "Display #244\n  topResumedActivity=ActivityRecord{1 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarSplashActivity t1}\n"
        val map = "Display #244\n  mResumedActivity: ActivityRecord{2 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity t2}\n"
        val empty = "Display #244\n  mResumedActivity: null\n"
        val other = "Display #244\n  mResumedActivity: ActivityRecord{3 u0 com.autonavi.minimap/com.autonavi.map.activity.PrivacyActivity t3}\n"

        // Splash for 2 polls then empty display on 3rd poll -> recovers once with CAR_MAP.
        val snapshots = ArrayDeque(listOf(splash, splash, empty))
        var launches = 0
        var recoveredResult: String? = null
        val recovered = guardAmapColdStart(
            displayId = 244,
            wait = {},
            stillTarget = { true },
            readSnapshot = { snapshots.removeFirst() },
            launchMap = { launches++; "OK" },
            onRecovered = { recoveredResult = it },
        )
        assertTrue(recovered)
        assertEquals(1, launches)
        assertEquals("OK", recoveredResult)

        // Already on UcarMapActivity or showing another dialog -> never launches.
        for (summary in listOf(map, other)) {
            var count = 0
            assertFalse(guardAmapColdStart(
                displayId = 244,
                wait = {},
                stillTarget = { true },
                readSnapshot = { summary },
                launchMap = { count++; "OK" },
            ))
            assertEquals(0, count)
        }

        // Shell exception is caught cleanly without crashing the coroutine.
        var caught: Exception? = null
        assertFalse(guardAmapColdStart(
            displayId = 244,
            wait = {},
            stillTarget = { true },
            readSnapshot = { throw IllegalStateException("shizuku dead") },
            launchMap = { "OK" },
            onError = { caught = it },
        ))
        assertEquals("shizuku dead", caught?.message)
    }
}
