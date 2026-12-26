package io.github.hypercar.spike

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BaiduGuidanceWindowTest {
    private val pkg = "com.baidu.BaiduMap"
    private val icon = "nsdk_rg_v2_guide_panel_turn_icon"
    private val distance = "nsdk_rg_v2_guide_panel_dist"
    private val trip = "bnav_rg_toolbox_remain_time_and_dist"

    @Test fun onlyTheDedicatedSecondaryDisplayIsEligible() {
        assertTrue(BaiduGuidanceWindow.target(5, "hypercar-map-baidu"))
        assertFalse(BaiduGuidanceWindow.target(0, "hypercar-map-baidu"))
        assertFalse(BaiduGuidanceWindow.target(-1, "hypercar-map-baidu"))
        assertFalse(BaiduGuidanceWindow.target(5, "hypercar-map-amap"))
        assertFalse(BaiduGuidanceWindow.target(5, "hypercar-map-baidu-shadow"))
    }

    @Test fun returnsOnlyVisibleFieldsAndUsesDescriptionOnlyForTheTurnIcon() {
        val fields = BaiduGuidanceFields(12)
        assertTrue(fields.accept(12, pkg, false, "$pkg:id/$distance") { error("hidden") })
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/unrelated") { error("unrelated") })
        assertTrue(fields.accept(12, pkg, true, "other:id/$distance") { error("foreign id") })
        assertNull(fields.json())
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/$distance") { if (it) "wrong" else " 300 " })
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/$icon") { if (it) "右转" else "wrong" })
        val values = JSONObject(checkNotNull(fields.json()))
        assertEquals(2, values.length())
        assertEquals("300", values.getString(distance))
        assertEquals("右转", values.getString(icon))
    }

    @Test fun partialGuidanceKeepsTripWithoutInventingATurn() {
        val fields = BaiduGuidanceFields(12)
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/$trip") { "10分钟 3.1公里" })
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/$icon") { if (it) null else "→" })
        val values = JSONObject(checkNotNull(fields.json()))
        assertEquals(1, values.length())
        assertEquals("10分钟 3.1公里", values.getString(trip))
    }

    @Test fun changedWindowPackageAndConflictingValuesRejectTheSample() {
        val fields = BaiduGuidanceFields(12)
        assertFalse(fields.accept(9, pkg, true, "$pkg:id/$trip") { error("wrong window") })
        assertFalse(fields.accept(12, "com.baidu.carlife", true, "$pkg:id/$trip") { error("other app") })
        assertTrue(fields.accept(12, pkg, true, "$pkg:id/$distance") { "30" })
        assertFalse(fields.accept(12, pkg, true, "$pkg:id/$distance") { "200" })
        assertFalse(fields.accept(12, pkg, true, "$pkg:id/$trip") { "a".repeat(1024) })
    }

    @Test fun aWechatRequestRetiresAnInFlightMapReadAndSkipsConcurrentScans() {
        val gate = WindowInspectionGate()
        val pool = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        try {
            val map = pool.submit(Callable {
                gate.map { current ->
                    entered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (current() && System.nanoTime() < deadline) Thread.yield()
                    "stale"
                }
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertNull(gate.map { error("duplicate scan") })
            val wechat = pool.submit(Callable {
                gate.wechat {
                    assertNull(gate.map { error("WeChat owns the connection") })
                    true
                }
            })
            assertTrue(wechat.get(2, TimeUnit.SECONDS))
            assertNull(map.get(2, TimeUnit.SECONDS))
            assertEquals("fresh", gate.map { "fresh" })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun aTimedOutWechatRequestStillInvalidatesTheBlockedMapProbe() {
        val gate = WindowInspectionGate(wechatWaitMs = 0)
        assertNull(gate.map { current ->
            assertTrue(current())
            assertFalse(gate.wechat { error("the automation owner is still in Binder") })
            assertFalse(current())
            "late"
        })
        assertTrue(gate.wechat { true })
        assertEquals("fresh", gate.map { "fresh" })
    }

    @Test fun missingTripEndsTheScanAtTheFirstLookup() {
        val fields = BaiduGuidanceFields(9)
        val visited = mutableListOf<String>()
        assertFalse(fields.collect { visited += it; true })
        assertEquals(listOf("$pkg:id/$trip"), visited)
    }

    @Test fun onlyOneLayoutIsReadAndTheTripMustRemainStable() {
        fun scan(lastTrip: String?): Boolean {
            val fields = BaiduGuidanceFields(9)
            var first = true
            return fields.collect { id ->
                val text = when (id) {
                    "$pkg:id/$trip" -> if (first) "3.1公里 10分钟".also { first = false } else lastTrip
                    "$pkg:id/$distance" -> "300"
                    "$pkg:id/nsdk_rg_v2_guide_panel_dist_unit" -> "米"
                    "$pkg:id/nsdk_rg_v2_guide_panel_next_road_name" -> "示例路"
                    "$pkg:id/$icon" -> "左转"
                    else -> error("unexpected lookup $id")
                }
                fields.accept(9, pkg, true, id) { text }
            }
        }
        assertTrue(scan("3.1公里 10分钟"))
        assertFalse(scan("1.2公里 7分钟"))
        assertFalse(scan(null))
    }

    @Test fun legacyTurnCanReadTheArrivalClockWithoutCombiningPanels() {
        val fields = BaiduGuidanceFields(9)
        val expected = mapOf(trip to "150米 小于1分钟", "bnav_rg_toolbox_arrive_time" to "12:00到达",
            "bnav_rg_sg_after_meters_info" to "100", "bnav_rg_sg_after_label_info" to "米后",
            "bnav_rg_sg_go_where_info" to "示例路")
        assertTrue(fields.collect { id ->
            val key = id.substringAfter(":id/")
            assertTrue(key == distance || key in expected)
            fields.accept(9, pkg, true, id) { expected[key] }
        })
        val json = JSONObject(checkNotNull(fields.json()))
        expected.forEach { (key, value) -> assertEquals(value, json.getString(key)) }
    }
}
