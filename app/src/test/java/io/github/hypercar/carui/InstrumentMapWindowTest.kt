package io.github.hypercar.carui

import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.ShellInstrumentMap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentMapWindowTest {
    private fun instrumentMapFocused(dump: String, id: Int) = instrumentMapWindow(dump.lineSequence(), id) != null
    private val map = "mCurrentFocus=Window{abc23 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}"
    private val phone = "Display: mDisplayId=0 rootTasks=2\n$map"
    private val card = "mImeWindow=null Display: mDisplayId=12 (organized)"

    @Test fun missingCarPlusWindowExplainsWhyWithoutAcceptingAPhoneOrHiddenMap() {
        val header = "Window #2 " + map.substringAfter('=') + ":"
        val surface = "mHasSurface=true isReadyForDisplay()=true\nisVisible=true\nisOnScreen=true"
        fun reason(dump: String): String? {
            var result: String? = null
            assertTrue(visibleInstrumentMapWindows(dump.lines(), setOf(12)) { result = it }.isEmpty())
            return result
        }
        assertEquals("dump_timeout", reason("DUMP TIMEOUT"))
        assertEquals("no_ucar_activity", reason(header.replace("UcarMapActivity", "OtherActivity")))
        assertEquals("ucar_outside_candidates", reason("$header\nmDisplayId=0\n$surface"))
        assertEquals("ucar_surface_not_visible", reason("$header\nmDisplayId=12\n$surface\nmObscured=true"))
    }

    @Test fun unfocusedStaticCardNeedsOneVisibleMapOfTheCorrectProviderUserAndUid() {
        val noFocus = "$phone\n$card\nmCurrentFocus=null\nmImeWindow=null"
        for (provider in MapProvider.entries) {
            val pkg = provider.packageName
            val activity = provider.mapActivity
            val window = """
                Window #2 Window{abcd u0 $pkg/$activity}:
                  mDisplayId=12 taskId=123
                  mOwnerUid=10309 showForAllUsers=false package=$pkg appop=NONE
                  mHasSurface=true isReadyForDisplay()=true
                  isVisible=true
                  isOnScreen=true
            """.trimIndent()
            fun capture(dump: String) = dedicatedMapWindow(noFocus.lines(), 12, provider, 10309) { dump.lines() }
            assertEquals(InstrumentMapWindow("abcd", 0), capture(window))
            for (invalid in listOf(window.replace("Id=12", "Id=0"), window.replace("abcd u0", "abcd u10"),
                window.replace("10309", "10308"), window.replace(activity, "SearchActivity"),
                window.replace("package=$pkg", "package=com.example"), window.replace("isVisible=true", "isVisible=false"),
                "$window\n$window", "$window\nmObscured=true", "$window\nDUMP TIMEOUT")) assertNull(capture(invalid))
            for (dump in listOf(noFocus.replace("mCurrentFocus=null", ""), "$noFocus\ntype=ime visible=true",
                noFocus.replace("mCurrentFocus=null", "mCurrentFocus=Window{aaaa u0 Dialog}"), "$noFocus\nDUMP TIMEOUT")) {
                assertNull(dedicatedMapWindow(dump.lines(), 12, provider, 10309) { error("unverified display") })
            }
            assertNull(dedicatedMapWindow(noFocus.lines(), 0, provider, 10309) { error("physical display") })
            val other = MapProvider.entries.first { it != provider }
            assertNull(dedicatedMapWindow(noFocus.lines(), 12, other, 10309) { window.lines() })
        }
    }

    @Test fun onlyFocusedNativeCardWithConfirmedHiddenImeCanSupplyClusterPixels() {
        val ime = "InsetsSource id=3 type=ime frame=[0,0][0,0] visible="
        assertTrue(instrumentMapFocused("$phone\n${ime}true\n$card\n$map\n${ime}false", 12))
        assertTrue(instrumentMapFocused("$card\n$map\nmImeWindow=null", 12))
        assertFalse(instrumentMapFocused("$phone\n$card\nmCurrentFocus=null\n${ime}false", 12))
        assertFalse(instrumentMapFocused("$card\n$map\nmImeWindow=null\n${ime}true", 12))
        assertFalse(instrumentMapFocused("$card\n$map", 12))
        assertFalse(instrumentMapFocused("$card\nmCurrentFocus=Window{abc01 u0 Permission Dialog}\n${ime}false", 12))
        assertFalse(instrumentMapFocused("$card\n$map\n${ime}false", 2))
    }

    @Test fun autoRequiresTheDedicatedDisplayAndExactAutoWindowWithoutIme() {
        val auto = "mCurrentFocus=Window{bf94ddb u0 com.autonavi.amapauto/com.autonavi.amapauto.MainMapActivity}"
        val provider = checkNotNull(instrumentMapProvider("hypercar-map-amap_auto"))
        assertEquals(MapProvider.AMAP_AUTO, provider)
        assertEquals(MapProvider.AMAP, instrumentMapProvider("hypercar-map-amap"))
        assertNull(instrumentMapProvider("hypercar-map-amap_auto2"))
        assertNull(instrumentMapProvider("hypercar-d1"))
        val valid = "$card\n$auto\nmImeWindow=null"
        assertEquals(InstrumentMapWindow("bf94ddb", 0), instrumentMapWindow(valid.lineSequence(), 12, provider))
        assertNull(instrumentMapWindow(valid.lineSequence(), 12))
        assertNull(instrumentMapWindow(valid.replace(auto, map).lineSequence(), 12, provider))
        assertNull(instrumentMapWindow(valid.replace("MainMapActivity", "SearchActivity").lineSequence(), 12, provider))
        assertNull(instrumentMapWindow("$valid\ntype=ime visible=true".lineSequence(), 12, provider))
        assertNull(instrumentMapWindow(valid.replace("Id=12", "Id=0").lineSequence(), 0, provider))
        assertNull(instrumentMapWindow("$phone\n$card\nmImeWindow=null".lineSequence(), 12, provider) {
            InstrumentMapWindow("abc23", 0)
        })
    }

    @Test fun baiduRequiresItsDedicatedHiCarMapWindowAndHiddenIme() {
        val provider = checkNotNull(instrumentMapProvider("hypercar-map-baidu"))
        assertEquals(MapProvider.BAIDU, provider)
        assertNull(instrumentMapProvider("hypercar-map-baidu2"))
        val focus = "mCurrentFocus=Window{af21 u10 com.baidu.BaiduMap/com.baidu.hicar.HiCarMapsActivity}"
        val valid = "$card\n$focus\nmImeWindow=null"
        fun window(dump: String, id: Int = 12) = instrumentMapWindow(dump.lineSequence(), id, provider) {
            error("Baidu cannot borrow a CarWith window")
        }
        assertEquals(InstrumentMapWindow("af21", 10), window(valid))
        assertNull(instrumentMapWindow(valid.lineSequence(), 12, MapProvider.AMAP))
        assertNull(window(valid.replace(focus, map)))
        assertNull(window(valid.replace("HiCarMapsActivity", "HiCarWelcomeScreen")))
        assertNull(window(valid.replace("BaiduMap/", "BaiduMap.fake/")))
        assertNull(window(valid.replace("Id=12", "Id=0"), 0))
        assertNull(window("Display: mDisplayId=0\n$focus\n$card\nmImeWindow=null"))
        assertNull(window("$valid\ntype=ime visible=true"))
        assertNull(window("$valid\nDUMP TIMEOUT"))
    }

    data class Layer(val uid: Int, val secure: Boolean, val label: String)
    class LayerArgsBuilder {
        private var filter = -1L
        private var secure = true
        fun setUid(uid: Long) { filter = uid }
        fun setCaptureSecureLayers(include: Boolean) { secure = include }
        fun build(): (Layer) -> Boolean = { layer ->
            (filter == -1L || layer.uid.toLong() == filter) && (secure || !layer.secure)
        }
    }

    class PolicyArgsBuilder {
        var owner = -1L
        var secure = -1
        var protected = -1
        fun setUid(value: Long) { owner = value }
        fun setSecureContentPolicy(value: Int) { secure = value }
        fun setProtectedContentPolicy(value: Int) { protected = value }
        fun build() = this
    }
    class PolicyValues {
        companion object {
            const val SECURE_CONTENT_POLICY_REDACT = 5
            const val PROTECTED_CONTENT_POLICY_REDACT = 9
        }
    }

    @Test fun newerLayerCaptureUsesExplicitRedactionForSecureAndProtectedContent() {
        val builder = PolicyArgsBuilder()
        ShellInstrumentMap.filteredArgs(builder, 10291) { PolicyValues::class.java }
        assertEquals(10291L, builder.owner)
        assertEquals(5, builder.secure)
        assertEquals(9, builder.protected)
    }

    @Test fun mixedOwnersOnlyContributeMapUidLayers() {
        val layers = listOf(Layer(10291, false, "map"), Layer(10291, true, "secure"),
            Layer(1000, false, "overlay"), Layer(10031, false, "keyboard"))
        val result = readInstrumentMap(10291, 0, { InstrumentMapWindow("abc23", 0) },
            { uid ->
                @Suppress("UNCHECKED_CAST")
                val predicate = ShellInstrumentMap.filteredArgs(LayerArgsBuilder(), uid) as (Layer) -> Boolean
                layers.filter(predicate).map { it.label }
            }, { it }, {})
        assertEquals(listOf("map"), result)
    }

    @Test fun emptyCompositorResultCannotQualifyAsMapPixels() {
        val plan = checkNotNull(InstrumentMapCapture.plan(3, 1, 3, 1, fillBackground = true))
        fun detail(vararg pixels: Int) = plan.hasMapPixels(java.nio.IntBuffer.wrap(pixels), 3, 1)
        assertFalse(detail())
        assertFalse(detail(0, 0, 0))
        assertFalse(detail(-16777216, -16777216, -16777216))
        assertTrue(detail(-16777216, -16777216, -1))
    }

    @Test fun aNewDisplayMirrorGetsOneChanceToLatchBeforeCaptureEnds() {
        fun capture(vararg frames: String?): Triple<String?, Int, Int> {
            var waits = 0
            var reads = 0
            val result = ShellInstrumentMap.captureLatchedMirror(waitForCommit = { waits++ }) { frames[reads++] }
            return Triple(result, waits, reads)
        }
        assertEquals(Triple("ready", 0, 1), capture("ready"))
        assertEquals(Triple("latched", 1, 2), capture(null, "latched"))
        assertEquals(Triple(null, 1, 2), capture(null, null))
    }

    @Test fun rejectsImeFocusAndWindowReplacementDuringReadAndDisposesUnpublishedFrame() {
        val initial = "$card\n$map\nmImeWindow=null"
        for (after in listOf(initial.replace("abc23", "abc77"), initial.replace("mImeWindow=null", "type=ime visible=true"),
            initial.replace("u0 ", "u10 "), initial.replace("UcarMapActivity", "SearchActivity"))) {
            val observations = listOf(initial, after).iterator()
            var released = false
            val result = readInstrumentMap(10291, 0, { instrumentMapWindow(observations.next().lineSequence(), 12) },
                { "captured" }, { it }, { released = true })
            assertNull(result)
            assertTrue(released)
        }
    }
}
