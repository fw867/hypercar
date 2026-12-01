package io.github.hypercar.core

import io.github.hypercar.spike.activeCarWithMapDisplay
import io.github.hypercar.spike.carWithMapIdentity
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
