package io.github.hypercar.core

import io.github.hypercar.spike.activeCarWithMapDisplay
import io.github.hypercar.spike.carWithMapIdentity
import io.github.hypercar.spike.carWithForeground
import io.github.hypercar.spike.carPlusMapWindow
import io.github.hypercar.session.CarWithSourceProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithMapDisplaySelectionTest {
    @Test fun carPlusInventorySkipsPhoneAndDoesNotLogRawNamesOrUniqueIds() {
        val inventory = mutableListOf<String>()
        val screen = full.copy(ownerPackage = "com.oplus.test", name = "private name", uniqueId = "secret")
        val info = DisplayInfo(screen.ownerPackage, screen)
        assertNull(carWithMapIdentity(0, info, true, inventory))
        assertNull(carWithMapIdentity(screen.id, info))
        assertEquals(screen, carWithMapIdentity(screen.id, info, true, inventory))
        assertEquals(listOf("13/vendor/app/t5/800x480"), inventory)
        assertNull(CarWithMapIdentity.parse(screen.wire()))
    }

    @Test fun carPlusDelegatedDisplayRequiresSameScreenOwnerAndUniqueWindowToken() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val proxy = full.copy(ownerPackage = "android", ownerUid = 1000, name = "external")
        val car = """
            Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
              mDisplayId=13 mSession=Session{a}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val map = visibleMapWindow(13).replace("a123", "abc13")
        fun select(screen: CarWithMapIdentity = proxy, anchor: String = car, visible: String = map) =
            carPlusMapWindow(listOf(screen), display(13, true).lines(), (anchor + "\n" + visible).lines(), 10456)?.first
        val bound = proxy.copy(windowToken = "abc13")
        assertEquals(bound, select())
        assertNull(select(anchor = car.replace("Id=13", "Id=0")))
        assertNull(select(anchor = car.replace("Uid=10456", "Uid=10457")))
        assertNull(select(anchor = car.replace("isVisible=true", "isVisible=false")))
        assertNull(select(anchor = car.replace("isOnScreen=true", "isOnScreen=false")))
        assertNull(select(anchor = car.replace("package=com.oplus.ocar", "package=com.oplus.ocar.other")))
        assertNull(select(visible = map.replace("abc13", "bad")))
        assertNull(select(visible = map + "\n" + visibleMapWindow(13)))
        assertNull(select(visible = visibleMapWindow(0)))
        assertNull(select(proxy.copy(id = 0)))
        assertNull(select(proxy.copy(type = 1)))
        assertNull(CarWithMapIdentity.parse(proxy.wire()))
        val reply = bound.wire() + "focused"
        assertEquals(bound, CarWithMapObservation.parse(reply, owner).source)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(reply, "com.baidu.carlife.vivo").source)
        assertNull(CarWithMapObservation.parse(bound.copy(ownerPackage = "unrelated.app").wire() + "focused", owner).source)
    }

    @Test fun carPlusDirectScreenSwitchRequiresUniqueVisibleWindowAndRetiresOldTicket() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val first = full.copy(ownerPackage = owner)
        val other = first.copy(id = 14, uniqueId = "virtual:other")
        val displays = (display(13, true) + "\n" + display(14, false) + "\n" + display(0, true)).lines()
        val windows = visibleMapWindow(13).replace("a123", "abc13")
        fun select(visible: String) = carPlusMapWindow(listOf(first, other), displays, visible.lines(), first.ownerUid)?.first
        assertNull(select(visibleMapWindow(0)))
        assertNull(select(windows + "\n" + visibleMapWindow(14)))
        val selected = requireNotNull(select(windows))
        assertEquals("abc13", selected.windowToken)
        assertNull(CarWithMapObservation.parse(first.wire() + "focused", owner).source)
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val old = state.update(selected, service)
        val current = state.update(requireNotNull(select(visibleMapWindow(14))), service)
        assertEquals(0L, state.acquireWrite(old))
        assertFalse(state.clearIfCurrent(old))
        assertTrue(state.isCurrent(current))
    }

    private val mini = CarWithMapIdentity(12, "virtual:mini", "com.xiaomi.ucar.minimap", 10234, "com.miui.carlink", 5, 800, 480)
    private val full = mini.copy(id = 13, uniqueId = "virtual:full", name = "com.miui.carlink")
    private fun display(id: Int, map: Boolean, ime: Boolean = false) = """
        Display: mDisplayId=$id
        mCurrentFocus=Window{abc$id u0 ${if (map) "com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity" else "com.miui.carlink/com.carwith.launcher.MainActivity"}}
        InsetsSource type=ime visible=$ime
    """.trimIndent()

    @Test fun recognizesBothRealMapDisplayNames() {
        assertNotNull(CarWithMapIdentity.parse(mini.wire()))
        assertNotNull(CarWithMapIdentity.parse(full.wire()))
    }

    @Test fun systemCarLifeRequiresASingleVisibleAmapWindowForTheDisplayUser() {
        val system = full.copy(name = "external", ownerPackage = "com.baidu.carlife.vivo")
        assertEquals(system, carWithMapIdentity(system.id, DisplayInfo(system.ownerPackage, system)))
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        assertEquals(system.copy(windowToken = "abc13"), activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()))
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visibleMapWindow(13).lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.replace("isVisible=true", "isVisible=false").lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.replace("u0 ", "u1 ").lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), display(13, true, ime = true).lines()) { visible.lines() })
        val second = system.copy(id = 14, uniqueId = "other")
        val displays = (windows + "\n" + display(14, false)).lines()
        val other = visibleMapWindow(14)
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) { (visible + "\n" + other).lines() })
        assertEquals(second.copy(windowToken = "a123"), activeCarWithMapDisplay(listOf(system, second), displays) { other.lines() })
        // Ambiguity on the first display must not turn the second into a unique match.
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) {
            listOf(visible, visibleMapWindow(13), other).flatMap { it.lines() }
        })
    }

    @Test fun carPlusAcceptsOnlyItsOwnVirtualDisplayWithAnUnambiguousUcarWindow() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "external map", ownerPackage = provider.packageName)
        val displayInfo = DisplayInfo(provider.packageName, source)
        assertEquals(source, carWithMapIdentity(source.id, displayInfo))
        assertNull(carWithMapIdentity(0, displayInfo))
        assertNull(carWithMapIdentity(source.id, DisplayInfo("other.app", source)))
        assertNull(CarWithMapIdentity.parse(source.copy(type = 1).wire()))
        assertNull(CarWithMapIdentity.parse(source.copy(ownerUid = 1000).wire()))
        assertFalse(source.copy(name = full.name).xiaomiParent)
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        fun select(dump: String, maps: String = visible) =
            carPlusMapWindow(listOf(source), dump.lines(), maps.lines(), source.ownerUid)?.first
        assertEquals(source.copy(windowToken = "abc13"), select(windows))
        assertNull(select(windows.replace("u0 ", "u1 ")))
        assertNull(select(display(13, true, true)))
        assertNull(select(display(13, false), ""))
        assertEquals(source.copy(windowToken = "abc13"), select(display(13, false)))
        val card = source.copy(id = 12, uniqueId = "card")
        assertNull(carPlusMapWindow(listOf(source, card), (windows + "\n" + display(12, true)).lines(),
            (visible + "\n" + visibleMapWindow(12)).lines(), source.ownerUid))
    }

    @Test fun delayedObservationsCannotSwitchProviderOrClaimAnotherProvidersFocus() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "map", ownerPackage = provider.packageName)
        val reply = source.wire() + "abc13" + "focused"
        val current = CarWithMapObservation.parse(reply, provider.packageName)
        assertEquals(source.copy(windowToken = "abc13"), current.source)
        assertTrue(current.focused == true)
        assertEquals(source.uniqueId, current.parentId)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(full.wire() + "focused", provider.packageName).source)
        assertNull(CarWithMapObservation.parse(arrayOf("focused", full.uniqueId), provider.packageName).focused)
        assertEquals(false, CarWithMapObservation.parse(arrayOf("away", "no_unique_amap_window"), provider.packageName).focused)
    }

    @Test fun mainContextRequiresFocusOnTheParentDisplay() {
        val windows = (display(12, true) + "\n" + display(13, false)).lines()
        assertEquals(false, carWithForeground(listOf(mini, full), windows))
        assertEquals(true, carWithForeground(listOf(full), display(13, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true).replace("u0 ", "u1 ").lines()))
        assertNull(carWithForeground(listOf(full), listOf("DUMP TIMEOUT")))
    }

    @Test fun foregroundEntrySurvivesUncertainSamplesAndRearmsAfterLeaving() {
        val focus = CarWithForegroundEntry()
        focus.observe(true, full.uniqueId)
        val first = focus.current
        assertTrue(first > 0L)
        focus.observe(null, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertEquals(first, focus.current)
        focus.observe(false, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertTrue(focus.current > first)
    }

    @Test fun twoFocusedMapsKeepParentContextWithoutSelectingPixels() {
        val displays = (display(12, true) + "\n" + display(13, true)).lines()
        val candidates = listOf(mini, full)
        val pixels = activeCarWithMapDisplay(candidates, displays)
        assertNull(pixels)
        assertEquals(true, carWithForeground(candidates, displays))
        val observation = CarWithMapObservation.parse(arrayOf("focused", full.uniqueId))
        assertNull(observation.source)
        val entry = CarWithForegroundEntry()
        entry.observe(observation.focused, observation.parentId)
        assertTrue(entry.current > 0)
        val legacy = CarWithMapObservation.parse(mini.wire())
        assertEquals(mini, legacy.source)
        assertNull(legacy.focused)
    }

    internal class DisplayInfo(@JvmField val ownerPackageName: String?, source: CarWithMapIdentity) {
        @JvmField val ownerUid = source.ownerUid
        @JvmField val uniqueId = source.uniqueId
        @JvmField val name = source.name
        @JvmField val type = source.type
        @JvmField val logicalWidth = source.width
        @JvmField val logicalHeight = source.height
    }

    @Test fun ownerlessSystemDisplayDoesNotAbortDiscoveryOfTheNextMap() {
        val displays = listOf(1 to DisplayInfo(null, mini), mini.id to DisplayInfo(mini.ownerPackage, mini))
        assertEquals(listOf(mini), displays.mapNotNull { (id, info) -> carWithMapIdentity(id, info) })
    }
    @Test fun fullMapWinsWhenCachedMiniAndParentDisplayCoexist() {
        val dump = display(0, false) + "\n" + display(12, false) + "\n" + display(13, true)
        assertEquals(full, activeCarWithMapDisplay(listOf(mini, full), dump.lines()) {
            error("A focused map does not require the visible-window fallback")
        })
    }
    @Test fun keyboardOrAmbiguousActiveMapsCannotSupplyPixels() {
        assertNull(activeCarWithMapDisplay(listOf(mini, full), (display(12, false) + "\n" + display(13, true, true)).lines()))
        assertNull(activeCarWithMapDisplay(listOf(mini, full), (display(12, true) + "\n" + display(13, true)).lines()))
    }
    @Test fun onlyTheVerifiedMapCandidateCanBeSelected() {
        assertNull(activeCarWithMapDisplay(listOf(mini), display(13, true).lines()))
        assertEquals(mini, activeCarWithMapDisplay(listOf(mini, full), (display(12, true) + "\n" + display(13, false)).lines()))
    }

    private fun visibleMapWindow(id: Int, visible: Boolean = true) = """
        Window #0 Window{a123 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}:
          mDisplayId=$id mSession=Session{1 123:u0a314}
          mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
          isOnScreen=$visible
          isVisible=$visible
    """.trimIndent()

    @Test fun resumesAnAlreadyVisibleMapWithoutWindowFocus() {
        val displays = (display(12, false) + "\n" + display(13, false)).lines()
        assertEquals(mini, activeCarWithMapDisplay(listOf(mini, full), displays) { visibleMapWindow(12).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), displays) { visibleMapWindow(0).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), displays) { visibleMapWindow(12, false).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini), display(12, false, ime = true).lines()) { visibleMapWindow(12).lines() })
        assertNull(activeCarWithMapDisplay(listOf(mini, full), displays) {
            (visibleMapWindow(12) + "\n" + visibleMapWindow(13)).lines()
        })
    }
}
