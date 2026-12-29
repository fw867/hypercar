package io.github.hypercar.core

import io.github.hypercar.spike.visibleProjectedMap
import io.github.hypercar.spike.xiaomiMapDisplay
import io.github.hypercar.spike.matchesVisibleAmap
import io.github.hypercar.spike.amapWriteCandidates
import io.github.hypercar.spike.ProjectedWindows
import io.github.hypercar.spike.projectedWindowFocus
import io.github.hypercar.spike.carWithMapIdentity
import io.github.hypercar.spike.projectedWindows
import io.github.hypercar.spike.ShellInstrumentMap
import io.github.hypercar.carui.MapProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithBaiduMapTest {
    private val host = "com.miui.carlink"
    private val mini = "com.baidu.hicar.minimap.MiniMapActivity"
    private val big = "com.baidu.hicar.HiCarMapsActivity"
    private val card = CarWithMapIdentity(12, "virtual:$host,10156,com.xiaomi.ucar.minimap,9",
        "com.xiaomi.ucar.minimap", 10156, host, 5, 2074, 766)
    private val full = card.copy(id = 14, uniqueId = "virtual:$host,10156,$host,11",
        name = host, width = 2932, height = 800)
    private val launcher = full.copy(id = 13, uniqueId = "virtual:$host,10156,$host,10")
    private val sources = listOf(launcher, full, card)

    @Test fun onlyCarWithAmapUsesTheNewSnapshotPath() {
        assertTrue(card.xiaomiAmap)
        assertTrue(full.xiaomiAmap)
        assertFalse(card.copy(id = 0).xiaomiAmap)
        assertFalse(card.copy(type = 1).xiaomiAmap)
        assertFalse(card.copy(ownerPackage = "com.other.host").xiaomiAmap)
        assertFalse(card.copy(windowToken = "baidu").xiaomiAmap)
    }

    @Test fun directQueriesNeverReuseThePreviousWindowOnTimeoutOrSwitch() {
        var reads = 0
        var forks = 0
        fun query(fast: Boolean = true) = ShellInstrumentMap.queryWindow(fast, {
            when (++reads) {
                1 -> listOf("old")
                2 -> null
                3 -> listOf("new")
                else -> throw SecurityException("binder dumps unavailable")
            }
        }, { forks++; listOf("shell") })
        assertEquals(listOf("old"), query())
        assertNull(query())
        assertEquals(listOf("new"), query())
        assertEquals(0, forks)
        assertEquals(listOf("shell"), query())
        assertEquals(listOf("shell"), query(false))
        assertEquals(4, reads)
        assertEquals(2, forks)
    }

    private fun title(activity: String, token: String) = "Window{$token u0 com.baidu.BaiduMap/$activity}"
    private fun display(id: Int, focus: String = "null") = """
        Display: mDisplayId=$id (organized)
        mCurrentFocus=$focus
        InsetsSource id=3 type=ime frame=[0,0][0,0] visible=false
    """.trimIndent()
    private val displays = sources.joinToString("\n  mImeWindow=null  ") { display(it.id) }
    private fun window(id: Int = 12, activity: String = mini, token: String = "abc", visible: Boolean = true) = """
        Window #1 ${title(activity, token)}:
          mDisplayId=$id taskId=12
          mOwnerUid=10309 showForAllUsers=false package=com.baidu.BaiduMap appop=NONE
          mObscured=false
          mFullConfiguration={1.0 sw438dp w1185dp h438dp 280dpi nrml long}
          mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
          Surface: shown=true mDrawState=HAS_DRAWN mLastHidden=false
          isOnScreen=$visible
          isVisible=$visible
          mSurfaceController=Surface(name=VRI-com.baidu.BaiduMap/$activity#4207)/@0xac57382
    """.trimIndent()

    private fun select(windows: String, info: String = displays, hosts: List<CarWithMapIdentity> = sources) =
        visibleProjectedMap(hosts, info.lines(), windows.lines()) { 10309 }?.first

    private fun layer(id: Int, pkg: String, activity: String, token: String = "c412500") =
        window(id, activity, token).replace("com.baidu.BaiduMap", pkg)
            .replace("isReadyForDisplay()=true", "isReadyForDisplay()=true mWindowRemovalAllowed=false")

    @Test fun autoMovesWithItsWindowTokenBetweenMiniMapAndOneOfTwoIdenticalParentDisplays() {
        val auto = MapProvider.AMAP_AUTO
        val home = layer(13, host, "com.carwith.launcher.home.HomeActivity", "75d344a")
        fun autoLayer(id: Int) = layer(id, auto.packageName, auto.mapActivity)
        fun observe(info: String, dump: String) = xiaomiMapDisplay(sources, info.lines(), { (home + "\n" + dump).lines() }) {
            assertEquals(auto.packageName, it)
            10309
        }
        val compact = requireNotNull(observe(displays, autoLayer(12)))
        val focused = display(14, "Window{c412500 u0 ${auto.packageName}/${auto.mapActivity}}")
        val expanded = requireNotNull(observe(focused, autoLayer(14)))
        assertEquals(card, compact.displayOnly())
        assertEquals(full, expanded.displayOnly())
        assertEquals(compact.windowToken, expanded.windowToken)
        assertEquals(auto, expanded.mapProvider)
        assertFalse(expanded.xiaomiBaidu)
        assertTrue(expanded.requiresWindowProof)
        assertEquals(expanded, CarWithMapObservation.parse(expanded.wire() + "focused").source)
        assertEquals(compact, CarWithMapObservation.parse(compact.wire() + "away").source)
        assertNull(CarWithMapObservation.parse(compact.wire() + "focused").source)
        assertNull(observe(displays, autoLayer(0)))
        assertNull(observe(displays, autoLayer(12) + "\n" + autoLayer(14)))
        assertNull(observe(displays, autoLayer(12).replace("HAS_DRAWN", "DRAW_PENDING")))
        assertNull(observe(displays.replace("visible=false", "visible=true"), autoLayer(12)))
        val replaced = requireNotNull(observe(displays, autoLayer(12).replace("4207", "4208")))
        val state = CarWithMapBindingState<Any>()
        val owner = Any()
        val old = state.update(compact, owner)
        assertFalse(state.verifyWindow(old) { it == expanded })
        assertFalse(state.verifyWindow(old) { it == replaced })
        state.update(expanded, owner)
        assertEquals(0L, state.acquireWrite(old))
    }

    @Test fun unregisteredLayerOnlyAllowedOnVerifiedDedicatedMiniMap() {
        fun content(id: Int) = layer(id, "org.example.nav", "org.example.nav.Map")
        val src = requireNotNull(select(content(12)))
        assertNull(src.mapProvider)
        assertTrue(src.contentWindow)
        assertFalse(src.xiaomiBaidu)
        assertEquals(src, CarWithMapIdentity.parse(src.wire()))
        assertNull(select(content(14)))
        assertNull(select(content(0)))
        assertNull(select(content(12).replace("10309", "10156")))
        assertNull(select(content(12).replace("package=org.example.nav", "package=org.other")))
        assertNull(CarWithMapIdentity.parse(full.wire() + src.wire()[8]))
        assertNull(CarWithMapIdentity.parse(src.wire().also { it[8] += ":extra" }))
        assertNull(CarWithMapIdentity.parse(src.wire().also { it[1] = "virtual:other" }))
    }

    @Test fun systemCarLifeBindsAnAutoLayerWithoutAcceptingTheLauncherOrPhysicalDisplay() {
        val owner = "com.baidu.carlife.xiaomi"
        val system = full.copy(ownerPackage = owner, name = "CarLife", uniqueId = "virtual:$owner,10156,CarLife,5")
        val auto = MapProvider.AMAP_AUTO
        val content = layer(14, auto.packageName, auto.mapActivity)
        fun find(dump: String) = select(dump, display(14), listOf(system))
        val src = requireNotNull(find(content))
        assertEquals(system, src.displayOnly())
        assertEquals(auto, src.mapProvider)
        assertTrue(src.contentWindow && src.systemMapWindow)
        assertTrue(src.requiresWindowProof)
        assertFalse(src.boundXiaomiWindow)
        assertEquals(src, CarWithMapObservation.parse(src.wire() + "away", owner).source)
        assertNull(CarWithMapObservation.parse(src.wire() + "away", host).source)
        assertNull(find(content.replace("mDisplayId=14", "mDisplayId=0")))
        assertNull(find(content.replace(auto.mapActivity, "com.autonavi.amapauto.WelcomeActivity")))
        assertNull(find(layer(14, owner, "$owner.Launcher")))
        assertNull(find(layer(14, "org.example.other", "org.example.other.Video")))
    }

    @Test fun systemUcarProofRejectsDesktopAndLateFramesEvenIfTheTokenDidNotChange() {
        val hostPkg = "com.baidu.carlife.vivo"
        val system = full.copy(ownerPackage = hostPkg, name = "virtual", uniqueId = "virtual:$hostPkg,10156,virtual,5")
        val other = system.copy(id = 12, uniqueId = "virtual:$hostPkg,10156,virtual,6")
        val app = MapProvider.AMAP
        val ucar = layer(14, app.packageName, app.mapActivity)
        val auto = layer(12, MapProvider.AMAP_AUTO.packageName, MapProvider.AMAP_AUTO.mapActivity, "fea")
        val home = layer(14, hostPkg, "$hostPkg.HomeActivity", "11aa")
        fun proof(info: String, detail: String) = visibleProjectedMap(listOf(system, other), info.lines(),
            detail.lines(), writing = true) { 10309 }?.first
        val old = requireNotNull(proof(displays, ucar))
        assertTrue(old.requiresWindowProof)
        assertTrue(old.systemMapWindow)
        assertEquals(old, CarWithMapIdentity.parse(old.wire()))
        assertNotNull(old.surfaceKey)
        val replacement = requireNotNull(proof(displays, ucar.replace("4207", "4210")))
        assertEquals(old.windowToken, replacement.windowToken)
        assertNotEquals(old, replacement)
        val legacy = ucar.lines().filterNot { "mSurfaceController=" in it }.joinToString("\n")
        val tokenOnly = requireNotNull(proof(displays, legacy))
        assertNull(tokenOnly.surfaceKey)
        assertEquals(old.windowToken, tokenOnly.windowToken)
        for (broken in listOf(ucar.replace("ac57382", "0"), ucar.replace("280dpi", "unknown"),
            ucar.replace("mOwnerUid=10309", "mOwnerUid=invalid"),
            ucar.substringBefore("mSurfaceController=") + "mSurfaceController",
            ucar.lines().filterNot { "mOwnerUid=" in it }.joinToString("\n"),
            ucar.replace("mSurfaceController=Surface(", "mSurface=invalid("),
            ucar + "\n  mSurface=Surface(name=other#123)/@0xcafe")) {
            assertNull(proof(displays, broken))
            assertNull(select(broken, displays, listOf(system, other)))
        }
        val focusedHome = display(14, "Window{11aa u0 $hostPkg/$hostPkg.HomeActivity}")
        assertNull(proof(focusedHome, ucar))
        assertEquals(old, proof(focusedHome + "\n mTopFullscreenOpaqueWindowState=" +
            "Window{c412500 u0 ${app.packageName}/${app.mapActivity}}", ucar))
        assertNull(proof(displays, ucar + "\n" + home))
        assertNull(proof(displays, home + "\n" + ucar))
        assertNull(proof(display(14) + "\n mTopFullscreenOpaqueWindowState=Window{11aa u0 $hostPkg/$hostPkg.HomeActivity}", ucar))
        assertNull(proof(displays, ucar + "\n" + auto))
        assertNull(proof(displays, ucar.replace("HAS_DRAWN", "DRAW_PENDING")))
        assertNull(proof(displays, ucar.replace("mDisplayId=14", "mDisplayId=0")))
        assertEquals(old, proof(displays, ucar + "\n" + home.replace("mDisplayId=14", "mDisplayId=0")))
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val ticket = state.update(old, service)
        assertFalse(state.verifyWindow(ticket) { it == replacement })
        assertFalse(state.verifyWindow(ticket) { it == proof(displays, auto) })
        assertFalse(state.verifyWindow(ticket) { state.update(requireNotNull(proof(displays, auto)), service); true })
        assertEquals(0L, state.acquireWrite(ticket))
    }

    @Test fun competingUnregisteredMiniMapForcesFullArbitrationOnUcarWrite() {
        val app = MapProvider.AMAP
        val main = layer(14, app.packageName, app.mapActivity)
        val bound = requireNotNull(select(main))
        val competing = layer(12, "org.example.nav", "org.example.nav.Map", "ffa")
        val dump = ProjectedWindows(displays.lines(), (main + "\n" + competing).lines())
        val candidates = amapWriteCandidates(bound, dump) { sources }
        assertEquals(sources, candidates)
        assertFalse(matchesVisibleAmap(bound, candidates, dump))
        val staleTop = display(14) + "\n mTopFullscreenOpaqueWindowState=Window{111 u0 $host/$host.HomeActivity}"
        assertFalse(matchesVisibleAmap(bound, sources, ProjectedWindows(staleTop.lines(), main.lines())))
        val switched = display(12, "Window{aee u0 ${app.packageName}/${app.mapActivity}}") + "\n" + display(14)
        val auto = layer(14, MapProvider.AMAP_AUTO.packageName, MapProvider.AMAP_AUTO.mapActivity)
        assertNull(visibleProjectedMap(sources, switched.lines(), auto.lines(), writing = true) { 10309 })
    }

    @Test fun sameTokenDoesNotAuthorizeTheSurfaceBeforeResizeOrRelaunch() {
        val original = requireNotNull(select(window()))
        for (line in listOf(window().replace("4207", "4208"), window().replace("ac57382", "ac57383"),
            window().replace("280dpi", "336dpi"), window(activity = big))) {
            val changed = requireNotNull(select(line))
            assertEquals(original.windowToken, changed.windowToken)
            assertNotEquals(original, changed)
            assertEquals(changed, CarWithMapIdentity.parse(changed.wire()))
        }
        assertNull(select(window().replace("HAS_DRAWN", "DRAW_PENDING")))
        assertNull(select(window().replace("shown=true", "shown=false")))
        assertNull(select(window().replace("mSurfaceController=Surface", "mSurfaceController=null")))
        assertNull(select(window() + "\n  mSurface=Surface(name=VRI-test#4255)/@0xa2"))
        assertNull(select(window() + "\n  mDestroying=true"))
        assertNull(select(window() + "\n  mAnimatingExit=true mDestroying=false"))
        assertNull(select(window().replace("ac57382", "0")))
        assertNull(select(window().replace("mObscured=false", "mObscured=true")))
    }

    @Test fun sameUcarTokenWithNewSurfaceRetiresTheOldEncoderTicket() {
        val app = MapProvider.AMAP
        val visible = layer(14, app.packageName, app.mapActivity)
        val source = requireNotNull(select(visible))
        val resized = requireNotNull(select(visible.replace("4207", "4211")))
        assertEquals(source.amapWindowToken, resized.amapWindowToken)
        assertNotEquals(source.surfaceKey, resized.surfaceKey)
        assertEquals(resized, CarWithMapObservation.parse(resized.wire() + "focused").source)
        val state = CarWithMapBindingState<Any>()
        val owner = Any()
        val old = state.update(source, owner)
        val current = state.update(resized, owner)
        assertFalse(state.clearAfterCapture(old, 1, 1))
        assertEquals(0L, state.acquireWrite(old))
        assertTrue(state.isCurrent(current))
        assertTrue(matchesVisibleAmap(resized, sources, ProjectedWindows(displays.lines(),
            visible.replace("4207", "4211").lines())))
    }

    @Test fun poweredOffMapWithCachedFocusDoesNotVetoTheLiveDisplay() {
        val inactive = CarWithMapDisplaySelectionTest.DisplayInfo(host, full)
        val active = CarWithMapDisplaySelectionTest.DisplayInfo(host, card)
        val cached = title(big, "def")
        val info = display(12, title(mini, "abc")) + "\n" + display(14, cached) +
            "\n mTopFullscreenOpaqueWindowState=$cached"
        fun verify() = visibleProjectedMap(listOfNotNull(
            carWithMapIdentity(card.id, active, requirePowered = true),
            carWithMapIdentity(full.id, inactive, requirePowered = true)),
            info.lines(), window().lines(), writing = true) { 10309 }?.first
        assertNull(verify())
        inactive.state = 1
        assertEquals(card, verify()?.displayOnly())
        inactive.state = 2
        assertNull(verify())
    }

    @Test fun poweredOffDisplayCannotSupplyBaiduFramesEvenIfItsIdentitySurvives() {
        val info = CarWithMapDisplaySelectionTest.DisplayInfo(host, card)
        assertEquals(card, carWithMapIdentity(card.id, info, requirePowered = true))
        info.state = 1 // Display.STATE_OFF
        assertNull(carWithMapIdentity(card.id, info, requirePowered = true))
        assertEquals(card, carWithMapIdentity(card.id, info))
        info.state = 2
        assertEquals(card, carWithMapIdentity(card.id, info, requirePowered = true))
        assertNull(carWithMapIdentity(0, info, requirePowered = true))
    }

    @Test fun sameDumpArbitratesCachedAmapFocusAndVisibleBaiduWithoutInspectingHandset() {
        val amap = "com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity"
        val focus = display(12, title(mini, "abc")) + "\n" + display(14, "Window{def u0 $amap}")
        val old = window(14, big, "def").replace("com.baidu.BaiduMap/$big", amap)
            .replace("package=com.baidu.BaiduMap", "package=com.autonavi.minimap")
        fun choose(lines: String) = xiaomiMapDisplay(sources, focus.lines(), { lines.lines() }) { 10309 }
        assertNull(choose(old + "\n" + window()))
        assertEquals(card, choose(old.replace("isVisible=true", "isVisible=false") + "\n" + window())?.displayOnly())
        val bound = requireNotNull(select(old))
        var enumerations = 0
        fun proof(displays: String, lines: String): Boolean {
            val dump = ProjectedWindows(displays.lines(), lines.lines())
            val candidates = amapWriteCandidates(bound, dump) { enumerations++; sources }
            return matchesVisibleAmap(bound, candidates, dump)
        }
        val fullFocus = display(14, "Window{def u0 $amap}")
        assertTrue(proof(fullFocus, old))
        assertTrue(proof(display(14), old))
        assertEquals(0, enumerations)
        assertFalse(proof(focus, old))
        assertFalse(proof(fullFocus, old + "\n" + window()))
        assertTrue(proof(fullFocus, old + "\n" + window(0)))
        assertEquals(3, enumerations)
        assertFalse(proof(fullFocus, old + "\nDUMP TIMEOUT"))
        assertTrue(proof(fullFocus, old))
        assertEquals(3, enumerations)
        val launcher = "Window #8 Window{abc u0 com.android.launcher/.Home}:"
        assertTrue(proof(fullFocus, "$launcher\n mDisplayId=0 taskId=1\n$old"))
        assertEquals(3, enumerations)
        for (fields in listOf("", " mDisplayId=13", " mDisplayId=0\n mDisplayId=14")) {
            val dump = ProjectedWindows(fullFocus.lines(), "$launcher\n$fields\n$old".lines())
            amapWriteCandidates(bound, dump) { enumerations++; sources }
        }
        assertEquals(6, enumerations)
        assertFalse(proof(fullFocus, old.replace("def", "abc")))
        assertFalse(proof(fullFocus, old.replace("4207", "4208")))
        assertFalse(proof(fullFocus, old.replace("280dpi", "336dpi")))
        assertFalse(proof(fullFocus, old.replace("10309", "10311")))
        assertFalse(proof(fullFocus, old.replace("mSurfaceController=", "unrelated=")))
        assertEquals(bound, CarWithMapIdentity.parse(bound.wire()))
        assertFalse(proof(fullFocus, old.replace("mDisplayId=14", "mDisplayId=0")))
        assertFalse(proof(fullFocus, old.replace("isVisible=true", "isVisible=false")))
        assertEquals(bound, choose(old + "\n" + window(visible = false)))
        assertEquals(bound, choose(old + "\n" + window(0)))
        assertNull(choose(old + "\nDUMP TIMEOUT"))
        assertEquals(bound, xiaomiMapDisplay(sources, display(14, "Window{def u0 $amap}").lines(),
            { old.lines() }) { 10309 })
        val handset = display(0, title(big, "aaa")) + "\n" + display(14, "Window{def u0 $amap}")
        assertEquals(bound, xiaomiMapDisplay(sources, handset.lines(),
            { old.lines() }) { 10309 })
    }

    @Test fun amapWindowProofSurvivesBinderButNotCardReplacementOrReselection() {
        fun focused(id: Int, token: String) = display(id,
            "Window{$token u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}")
        fun selectAmap(id: Int, token: String, suffix: String = ""): CarWithMapIdentity? {
            val app = MapProvider.AMAP
            return xiaomiMapDisplay(sources, (focused(id, token) + suffix).lines(),
                { layer(id, app.packageName, app.mapActivity, token).lines() }) { 10309 }
        }
        val first = requireNotNull(selectAmap(12, "abc"))
        assertEquals(card, first.displayOnly())
        assertEquals("abc", first.amapWindowToken)
        assertTrue(first.boundXiaomiAmap)
        assertFalse(card.boundXiaomiAmap)
        assertFalse(first.copy(id = 0).boundXiaomiAmap)
        assertFalse(first.copy(surfaceKey = null).boundXiaomiAmap)
        assertFalse(first.copy(amapWindowToken = null).boundXiaomiAmap)
        assertFalse(first.copy(layerPackage = MapProvider.AMAP_AUTO.packageName).boundXiaomiAmap)
        assertEquals(first, CarWithMapObservation.parse(first.wire() + "away").source)
        assertNull(CarWithMapObservation.parse(first.wire()).source)
        assertNull(CarWithMapIdentity.parse(card.wire() + "amap:"))
        assertNull(CarWithMapIdentity.parse(card.wire() + "amap:abc:extra"))
        assertNull(CarWithMapIdentity.parse(first.wire().also { it[4] = "com.oplus.test" }))
        assertNull(selectAmap(0, "abc"))
        val switched = focused(12, "abc") + "\n" + focused(14, "def")
        assertFalse(matchesVisibleAmap(first, sources, ProjectedWindows(switched.lines(),
            layer(12, MapProvider.AMAP.packageName, MapProvider.AMAP.mapActivity, "abc").lines())))
        assertNull(selectAmap(12, "abc", "\nDUMP TIMEOUT"))

        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val old = state.update(first, service)
        assertFalse(state.verifyWindow(old) { it == selectAmap(14, "abc") })
        val replacement = requireNotNull(selectAmap(12, "def"))
        assertFalse(state.verifyWindow(old) { it == replacement })
        assertFalse(state.verifyWindow(old) { state.update(replacement, service); true })
        val current = state.update(replacement, service)
        assertNotEquals(old.generation, current.generation)
        assertEquals(0L, state.acquireWrite(old))
        val reopened = requireNotNull(state.forEncoder(current))
        assertFalse(state.clearAfterCapture(current, 1, 1))
        assertFalse(state.clearAfterCapture(reopened, 1, 2))
        assertTrue(state.verifyWindow(reopened) { it == replacement })
    }

    @Test fun transientFocusLossDoesNotAnnounceASecondMapEntry() {
        val src = requireNotNull(select(window(14, big)))
        val info = display(14, title(big, "abc")).lines()
        val foreground = CarWithForegroundEntry()
        fun update(lines: List<String>): Long {
            val obs = CarWithMapObservation.parse(src.wire() + projectedWindowFocus(src, lines))
            assertEquals(src, obs.source)
            foreground.observe(obs.focused, obs.parentId)
            return foreground.current
        }
        val first = update(info)
        assertTrue(first > 0L)
        assertEquals(0L, update(displays.lines()))
        assertEquals(first, update(info))
        assertEquals("away", projectedWindowFocus(requireNotNull(select(window())), displays.lines()))
    }

    @Test fun baiduGuidanceCannotUseDisplayZeroOrAnUnboundOrForgedDisplay() {
        val source = requireNotNull(select(window()))
        assertTrue(source.verifiedXiaomiHost())
        assertFalse(source.displayOnly().xiaomiBaidu)
        assertNull(CarWithMapIdentity.parse(source.wire().also { it[0] = "0" }))
        assertNull(CarWithMapIdentity.parse(source.wire().also { it[1] = "local:0" }))
        assertNull(CarWithMapIdentity.parse(source.wire().also { it[5] = "1" }))
        assertNull(CarWithMapIdentity.parse(source.wire().also { it[8] = "baidu:abc" }))
    }

    @Test fun onlyVisibleBaiduWindowCountsAndCardMayHostTheFullActivity() {
        val onCard = requireNotNull(select(window() + "\n" + window(14, big, "def", false),
            display(12, title(mini, "abc"))))
        assertTrue(onCard.xiaomiBaidu)
        assertEquals(MapProvider.BAIDU, onCard.mapProvider)
        assertEquals(card, onCard.displayOnly())
        assertEquals("abc", onCard.windowToken)
        val expanded = requireNotNull(select(window(14, big, "def") + "\n" + window(visible = false)))
        assertEquals(full, expanded.displayOnly())
        assertEquals(expanded, CarWithMapObservation.parse(expanded.wire() + "focused").source)
        val moved = requireNotNull(select(window(12, big, "def")))
        assertEquals(card, moved.displayOnly())
        assertEquals(expanded.windowToken, moved.windowToken)
        assertNull(onCard.baiduMapDpi)
        assertEquals(280, moved.baiduMapDpi)
        assertNull(full.copy(amapWindowToken = "def").baiduMapDpi)
        assertEquals(280, expanded.baiduMapDpi)
        val resized = requireNotNull(select(window(14, big, "def").replace("280dpi", "336dpi")))
        assertEquals(336, CarWithMapIdentity.parse(resized.wire())?.baiduMapDpi)
        assertNull(resized.copy(id = 0).baiduMapDpi)
        assertNull(select(window() + "\n" + window(14, big, "def")))
        assertNull(select(window(14, mini)))
        assertNull(select(window() + "\n" + window(14, big, "def")
            .replace("com.baidu.BaiduMap/$big", "com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity")))
        assertNull(select(window(visible = false)))
        assertNull(select(window(activity = "com.baidu.hicar.HiCarWelcomeScreen")))
    }

    @Test fun rejectedWithoutExactDisplayOwnerWindowAndImeEvidence() {
        for (bad in listOf(card.copy(id = 0), card.copy(type = 1), card.copy(ownerUid = 1000),
            card.copy(ownerPackage = "com.baidu.carlife.xiaomi"), card.copy(ownerUid = 110156),
            card.copy(uniqueId = full.uniqueId), card.copy(name = "primary"))) {
            assertNull(select(window(bad.id), display(bad.id), listOf(bad)))
        }
        assertNull(select(window(0)))
        assertNull(select(window().replace("10309", "10308")))
        assertNull(select(window().replace("package=com.baidu.BaiduMap", "package=other.app")))
        assertNull(select(window().replace("mObscured=false", "mObscured=true")))
        assertNull(select(window().replace("mHasSurface=true", "mHasSurface=false")))
        assertNull(select(window().replace("u0 ", "u1 ")))
        assertNull(select(window(), display(12, title(mini, "123"))))
        assertNull(select(window(), display(12, "Window{abc u0 other.app/.Other}")))
        assertNull(select(window(), display(12).replace("visible=false", "visible=true")))
        assertNull(select(window(), display(14)))
        assertNull(select(window() + "\nDUMP TIMEOUT"))
        assertNull(select(window(), displays + "\nDUMP TIMEOUT"))
        assertNull(select(window(), display(12).replace("mCurrentFocus=null", "")))
        assertNull(visibleProjectedMap(sources, displays.lines(), window().lines()) { 110309 })
    }

    @Test fun wireIdentityAndStaleSamplesAreBoundToProviderDisplayAndWindow() {
        val bound = requireNotNull(select(window()))
        val fields = bound.wire()
        assertEquals(bound, CarWithMapIdentity.parse(fields))
        assertEquals(bound, CarWithMapObservation.parse(fields + "away").source)
        assertNull(CarWithMapObservation.parse(fields + "focused").source)
        assertNull(CarWithMapObservation.parse(fields).source)
        assertNull(CarWithMapObservation.parse(fields + "away", "com.oplus.ocar").source)
        assertNull(CarWithMapIdentity.parse(card.wire() + "abc"))
        assertNull(CarWithMapObservation.parse(card.wire() + "abc").source)
        assertNull(CarWithMapObservation.parse(card.wire() + "baidu").source)
        assertNull(CarWithMapObservation.parse(card.wire() + "baidu:abc" + "away").source)
        assertNull(CarWithMapIdentity.parse(fields.clone().also { it[4] = "com.baidu.carlife.xiaomi" }))
        assertNull(CarWithMapIdentity.parse(fields.clone().also { it[8] = "baidu:bad-token" }))
        assertNull(CarWithMapIdentity.parse(fields.clone().also { it[8] += ":unexpected" }))
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val first = state.update(bound, service)
        val second = state.update(requireNotNull(select(window(token = "aaa"))), service)
        val third = state.update(requireNotNull(select(window(14, big, "aaa"))), service)
        val fourth = state.update(card, service) // AMap on the same card
        for (old in listOf(first, second, third)) {
            assertEquals(0L, state.acquireWrite(old))
            assertFalse(state.clearIfCurrent(old))
        }
        assertTrue(state.isCurrent(fourth))
        assertFalse(fourth.source.xiaomiBaidu)
        assertEquals(MapProvider.AMAP, fourth.source.mapProvider)
    }

    @Test fun writeCheckRejectsAReplacedSurfaceAndIgnoresALateCheckFromThePreviousSession() {
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val cardSource = requireNotNull(select(window()))
        val ticket = state.update(cardSource, service)
        val resized = requireNotNull(select(window().replace("280dpi", "336dpi")))
        assertTrue(state.verifyWindow(ticket) { it == cardSource })
        assertFalse(state.verifyWindow(ticket) { it == resized })
        assertFalse(state.verifyWindow(ticket) { false })
        assertFalse(state.verifyWindow(ticket) {
            state.clear()
            state.update(cardSource, service, Any())
            it == cardSource
        })
        val current = requireNotNull(state.current)
        assertFalse(state.clearIfCurrent(ticket))
        assertTrue(state.verifyWindow(current) { it == cardSource })
        assertFalse(state.verifyWindow(ticket) { error("retired binding") })
        val amap = state.update(card, service)
        assertTrue(state.verifyWindow(amap) { error("no Baidu check for AMap") })
    }

    @Test fun combinedQueryIsFreshAndKeepsWindowFieldsOutOfDisplayFocus() {
        val prefix = "WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)\n"
        val windows = mutableListOf(window(), window().replace("280dpi", "336dpi"), window(14, big))
        val seen = mutableListOf<String>()
        fun read(): CarWithMapIdentity? {
            val dump = projectedWindows { query ->
                seen += query
                (prefix + displays + "\n" + windows.removeAt(0) + "\n mGlobalConfiguration={}\n mCurrentFocus=null").lines()
            } ?: return null
            assertFalse(dump.displays.any { "Window #" in it })
            return visibleProjectedMap(sources, dump.displays, dump.windows) { 10309 }?.first
        }
        val first = requireNotNull(read())
        assertNotEquals(first, read())
        assertEquals(full, read()?.displayOnly())
        assertEquals(List(3) { "visible-apps" }, seen)
    }

    @Test fun partialOrExitingWindowsCannotAuthorizeTheOldCardDuringASwitch() {
        val prefix = "WINDOW MANAGER DISPLAY CONTENTS\n$displays\n"
        val old = window()
        val incoming = window(14, big, "def")
        assertNull(projectedWindows { (prefix + old).lines() })
        assertNull(projectedWindows { (prefix + old + "\n" + incoming.substringBefore("mHasSurface")).lines() })
        assertNull(select(old + "\n" + incoming.substringBefore("isVisible")))
        assertNull(select(old + "\n" + incoming.substringBefore("mDisplayId")))
        assertNull(select(old + "\n  mActivityRecord.visibleRequested=false"))
        assertNull(select(old + "\n  mRemoveOnExit=true"))
        assertNull(select(old.replace("280dpi", "")))
        assertNull(select(old.replace("mDrawState=HAS_DRAWN", "")))
        assertEquals(card, select(old + "\n" + window(14, big, "def", false))?.displayOnly())
        assertEquals(full, select(window(visible = false) + "\n" + incoming)?.displayOnly())
        assertNull(select(window(visible = false) + "\n" + window(0, big, "def")))
    }

    @Test fun olderDumpLayoutGetsFreshSectionsButTimeoutCannotReuseAPartialAnswer() {
        val queries = mutableListOf<String>()
        val compatible = requireNotNull(projectedWindows { section ->
            queries += section
            when (section) {
                "displays" -> displays.lines()
                "windows" -> window().lines()
                else -> window(14, big).lines()
            }
        })
        assertEquals(listOf("visible-apps", "displays", "windows"), queries)
        assertEquals(window().lines(), compatible.windows)
        assertNull(projectedWindows { null })
        assertNull(projectedWindows { (displays + "\n" + window() + "\nDUMP TIMEOUT").lines() })
        assertNull(projectedWindows { if (it == "windows") null else window().lines() })
    }

    @Test fun expiredWindowRequestsNeverCompleteOrStartAnotherFallback() {
        val combined = ("WINDOW MANAGER DISPLAY CONTENTS\n" + displays + "\n" + window()).lines()
        val queries = mutableListOf<String>()
        var live = true
        assertNull(projectedWindows({ live }) {
            live = false
            combined
        })
        assertNull(projectedWindows({ live }) { error("expired request") })
        live = true
        assertNull(projectedWindows({ live }) {
            queries.add(it)
            if (it == "displays") live = false
            window().lines()
        })
        assertEquals(listOf("visible-apps", "displays"), queries)
    }

    @Test fun combinedDumpPreservesImeAndCompetingDisplayGuards() {
        fun choose(info: String, details: String): CarWithMapIdentity? {
            val dump = requireNotNull(projectedWindows {
                ("WINDOW MANAGER DISPLAY CONTENTS\n" + info + "\n" + details + "\n mGlobalConfiguration={}").lines()
            })
            return visibleProjectedMap(sources, dump.displays, dump.windows) { 10309 }?.first
        }
        assertEquals(card, choose(displays, window())?.displayOnly())
        assertNull(choose(displays.replace("visible=false", "visible=true"), window()))
        assertNull(choose(displays, window() + "\n" + window(14, big, "aaa")))
        assertNull(choose(displays, window(0)))
        assertNull(choose(display(12, title(mini, "def")), window()))
        val current = display(12) + "\n mTopFullscreenOpaqueWindowState=" + title(mini, "abc")
        val switched = display(14, title(big, "def"))
        assertEquals(card, choose(current, window())?.displayOnly())
        assertNull(choose(current.replace("abc", "def"), window()))
        assertNull(choose(current + "\n" + switched, window()))
        assertEquals(card, choose(current + "\n" + display(0, title(big, "def")), window())?.displayOnly())
    }

    @Test fun slowWriteChecksCannotRetireARenewedWindowOrAReconnectedSession() {
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val src = requireNotNull(select(window()))
        val original = state.update(src, service)
        assertFalse(state.verifyWindow(original) {
            // The receiver gave up on this write. Discovery has since successfully
            // observed the same window and intentionally kept the same ticket.
            assertSame(original, state.update(src, service))
            assertTrue(state.verifyWindow(original) { it == src })
            false
        })
        assertSame(original, state.current)
        assertFalse(state.clearAfterCapture(original, 5, 6))
        assertFalse(state.verifyWindow(original) {
            state.update(src, service, Any())
            true
        })
        val new = requireNotNull(state.current)
        assertNotSame(original, new)
        assertFalse(state.clearAfterCapture(original, 6, 6))
        assertTrue(state.verifyWindow(new) { it == src })
        val stamp = state.acquireWrite(new)
        try { assertNotEquals(0L, stamp) } finally { state.releaseWrite(stamp) }
        assertTrue(state.clearAfterCapture(new, 7, 7))
    }

    @Test fun baiduMirrorStopsAtFirstValidFrameAndBoundsTheTotalRetryWait() {
        fun waits(vararg frames: String?): List<Long> {
            val delays = mutableListOf<Long>()
            var reads = 0
            val result = ShellInstrumentMap.captureContentMirror({ delays += it }) { frames[reads++] }
            assertEquals(frames.last(), result)
            assertEquals(frames.size, reads)
            return delays
        }
        assertEquals(emptyList<Long>(), waits("ready"))
        assertEquals(listOf(12L), waits(null, "early"))
        assertEquals(listOf(12L, 28L), waits(null, null, "late"))
        assertEquals(40L, waits(null, null, null).sum())
    }
}
