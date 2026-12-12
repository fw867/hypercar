package io.github.hypercar.core

import io.github.hypercar.spike.activeCarWithMapDisplay
import io.github.hypercar.spike.carWithMapIdentity
import io.github.hypercar.spike.carWithForeground
import io.github.hypercar.session.CarWithSourceProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithMapDisplaySelectionTest {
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
        assertEquals(source, activeCarWithMapDisplay(listOf(source), windows.lines()))
        assertNull(activeCarWithMapDisplay(listOf(source), windows.replace("u0 ", "u1 ").lines()))
        assertNull(activeCarWithMapDisplay(listOf(source), display(13, true, true).lines()))
        assertNull(activeCarWithMapDisplay(listOf(source), display(13, false).lines()))
        assertEquals(source, activeCarWithMapDisplay(listOf(source), display(13, false).lines()) { visibleMapWindow(13).lines() })
        val card = source.copy(id = 12, uniqueId = "card")
        assertNull(activeCarWithMapDisplay(listOf(source, card), (windows + "\n" + display(12, true)).lines()))
    }

    @Test fun delayedObservationsCannotSwitchProviderOrClaimAnotherProvidersFocus() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "map", ownerPackage = provider.packageName)
        val reply = source.wire() + "focused"
        val current = CarWithMapObservation.parse(reply, provider)
        assertEquals(source, current.source)
        assertTrue(current.focused == true)
        assertEquals(source.uniqueId, current.parentId)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi).source)
        assertNull(CarWithMapObservation.parse(full.wire() + "focused", provider).source)
        assertNull(CarWithMapObservation.parse(arrayOf("focused", full.uniqueId), provider).focused)
        assertEquals(false, CarWithMapObservation.parse(arrayOf("away", "no_unique_amap_window"), provider).focused)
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
