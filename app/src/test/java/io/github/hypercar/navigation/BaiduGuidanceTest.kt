package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class BaiduGuidanceTest {
    private val text = listOf("300米 左转", "进入建设路")
    private val turn get() = requireNotNull(BaiduGuidance.parse(text, 1000))
    private val fields = mapOf(
        "nsdk_rg_v2_guide_panel_dist" to "300",
        "nsdk_rg_v2_guide_panel_dist_unit" to "米",
        "nsdk_rg_v2_guide_panel_next_road_name" to "建设路",
        "bnav_rg_toolbox_remain_time_and_dist" to "4.3公里 13分钟",
        "bnav_rg_toolbox_arrive_time" to "12:56到达",
    )

    @Test fun xiaomiDrivingChannelCanBeNonOngoing() {
        val drive = "com.baidu.baidumap.mipush.carguide"
        val local = "com.baidu.baidumap.localnotification"
        assertTrue(BaiduGuidance.driving(local, drive, false))
        assertTrue(BaiduGuidance.driving(drive, null, false))
        assertFalse(BaiduGuidance.driving(local, null, false))
        assertFalse(BaiduGuidance.driving(local, "com.baidu.baidumap.mipush.walkguide", false))
        assertTrue(BaiduGuidance.driving(local, null, true))
    }

    @Test fun normalizeSplitFieldsAndKeepRealDistanceOnly() {
        assertEquals("百度地图", turn.sourceName)
        assertEquals("建设路", turn.nextRoad)
        assertEquals(300L, turn.distanceMeters)
        assertEquals(1, turn.maneuver)
        assertNull(turn.remainingDistanceMeters)
        assertEquals(2, BaiduGuidance.parse(listOf("1.2公里", "右转", "测试街"), 1)?.maneuver)
        assertEquals(3, BaiduGuidance.parse(listOf("1.2公里 请直行"), 1)?.maneuver)
        assertEquals(4, BaiduGuidance.parse(listOf("100米后请掉头"), 1)?.maneuver)
        assertEquals(5, BaiduGuidance.parse(listOf("正在重新规划路线"), 1)?.state)
        assertEquals(0, BaiduGuidance.parse(listOf("导航已结束"), 1)?.state)
        assertNull(BaiduGuidance.parse(listOf("行驶到前方道路", "导航中"), 1))
        assertNull(BaiduGuidance.parse(listOf("左转", "4.3公里 13分钟"), 1))
        assertNull(BaiduGuidance.parse(text + "请勿左转", 1))
        assertNull(BaiduGuidance.parse(text + "200米右转", 1))
        assertNull(BaiduGuidance.parse(text + "进入其它路", 1))
    }

    @Test fun sameNoticeOrMatchingWindowCanSupplyRealTotals() {
        assertEquals(1780L, BaiduGuidance.parse(text + "剩余4.3公里，预计13分钟", 1000)?.estimatedArrivalEpochSeconds)
        assertNull(BaiduGuidance.parse(text + listOf("4.3公里 13分钟", "3.1公里 8分钟"), 1000)?.remainingDistanceMeters)
        val cue = requireNotNull(BaiduGuidance.enrich(turn, fields, 1000))
        assertEquals(4300L, cue.remainingDistanceMeters)
        assertEquals(780L, cue.remainingTimeSeconds)
        assertEquals(1780L, cue.estimatedArrivalEpochSeconds)
        assertEquals(300L, cue.distanceMeters)
        val legacy = mapOf("bnav_rg_sg_after_meters_info" to "300米后",
            "bnav_rg_sg_go_where_info" to "进入建设路",
            "bnav_rg_toolbox_remain_time_and_dist" to "20公里 1小时5分")
        assertEquals(3900L, BaiduGuidance.enrich(turn, legacy, 1000)?.remainingTimeSeconds)
    }

    @Test fun carWithPanelMustProveRoadEvenWhenTurnIconMatches() {
        val noRoad = fields.minus("nsdk_rg_v2_guide_panel_next_road_name") +
            ("nsdk_rg_v2_guide_panel_turn_icon" to "左转")
        assertNotNull(BaiduGuidance.enrich(turn, noRoad, 1000))
        assertNull(BaiduGuidance.enrich(turn, noRoad, 1000, requireRoad = true))
        assertNotNull(BaiduGuidance.enrich(turn, fields, 1000, requireRoad = true))
    }

    @Test fun lastMinuteUsesOnlyTheMatchingArrivalClock() {
        val now = java.time.LocalDateTime.of(2026, 1, 1, 23, 59, 35)
            .atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        val near = fields + ("bnav_rg_toolbox_remain_time_and_dist" to "350米 小于1分钟")
        assertNull(BaiduGuidance.enrich(turn, near, now))
        val cue = BaiduGuidance.enrich(turn, near + ("bnav_rg_toolbox_arrive_time" to "明天00:00到达"), now)!!
        assertEquals(now + 25, cue.estimatedArrivalEpochSeconds)
        assertNull(cue.remainingTimeSeconds)
    }

    @Test fun fuzzyGuidanceOnNewKeyRetiresOlderTurnEvenBeforeItsRemoval() {
        val route = BaiduRoute()
        val old = route.post("a", 100, turn, 100)!!
        route.post("b", 105, null, 105)
        assertNull(route.snapshot(105))
        assertFalse(route.complete(old, turn, 106))
        assertNull(route.post("a", 103, turn, 107))
        assertNotNull(route.post("b", 106, turn, 108))
    }

    @Test fun missingOrContradictoryGuidanceDoesNotEnableHud() {
        fun reject(key: String, value: String) =
            assertNull(BaiduGuidance.enrich(turn, fields + (key to value), 1000))
        reject("nsdk_rg_v2_guide_panel_dist", "600")
        reject("nsdk_rg_v2_guide_panel_next_road_name", "测试街")
        reject("nsdk_rg_v2_guide_panel_turn_icon", "右转")
        reject("bnav_rg_toolbox_remain_time_and_dist", "200米 1分钟")
        reject("bnav_rg_toolbox_remain_time_and_dist", "4.3公里")
        assertNull(BaiduGuidance.enrich(turn, fields - "nsdk_rg_v2_guide_panel_next_road_name", 1000))
        assertNull(BaiduGuidance.enrich(turn, fields - "nsdk_rg_v2_guide_panel_dist", 1000))
    }

    @Test fun oldReadCannotAttachAfterRerouteRemovalOrReplacement() {
        val route = BaiduRoute()
        val old = route.post("a", 100, turn, 100)!!
        val enriched = BaiduGuidance.enrich(turn, fields, 1000)!!
        route.post("a", 101, NavigationCue("正在重新规划路线", null, null, state = 5), 101)
        val fresh = route.post("a", 102, turn, 102)!!
        assertFalse(route.complete(old, enriched, 102))
        assertNull(route.snapshot(102)?.remainingDistanceMeters)
        assertTrue(route.complete(fresh, enriched, 103))
        route.post("a", 104, turn.copy(distanceMeters = 290), 104)
        assertEquals(4300L, route.snapshot(104)?.remainingDistanceMeters)
        route.post("b", 105, turn, 105)
        route.remove("a", 106)
        assertNull(route.snapshot(106)?.remainingDistanceMeters)
        assertEquals(1, route.snapshot(106)?.maneuver)
        val last = route.post("b", 107, turn, 107)!!
        route.remove("b", 107)
        assertFalse(route.complete(last, enriched, 109))
        assertNull(route.snapshot(109))
        assertNull(route.post("b", 107, turn, 110))
    }

    @Test fun expiryAndDifferentSessionInvalidateSampling() {
        val route = BaiduRoute()
        val request = route.post("a", 100, turn, 100)!!
        val next = BaiduRoute()
        next.post("a", 100, turn, 100)
        assertFalse(next.complete(request, turn, 200))
        assertNull(route.snapshot(100_000))
        assertFalse(route.complete(request, turn, 100_000))
    }

    @Test fun staleKeysCannotRetireNewRouteAndTiedStopWins() {
        val route = BaiduRoute()
        route.post("a", 100, turn, 100)
        route.post("b", 101, turn, 101)
        val active = route.snapshot(101)!!
        route.post("a", 102, null, 102)
        route.post("a", 103, turn.copy(state = 0), 103)
        route.remove("a", 103)
        assertEquals(active, route.snapshot(103))
        route.post("b", 101, turn.copy(state = 5, maneuver = null), 101)
        assertEquals(5, route.snapshot(104)?.state)
        assertNull(route.post("b", 101, turn, 104))
        route.post("b", 102, turn, 105)
        assertNotEquals(active.routeGeneration, route.snapshot(105)?.routeGeneration)
        route.post("b", 102, turn.copy(state = 0, maneuver = null), 105)
        assertEquals(0, route.snapshot(106)?.state)
    }

    @Test fun replanningInLayoutGapInvalidatesBothHudAndTextureButOrdinaryUpdatesDoNot() {
        var ns = 100L
        val route = BaiduRoute { ns }
        val pending = route.post("a", 1, turn, 1)!!
        val first = route.snapshot(1)!!.routeGeneration
        route.post("a", 2, turn.copy(distanceMeters = 290), 2)
        assertEquals(Long.MIN_VALUE, route.frameFloorNs)
        assertEquals(first, route.snapshot(2)?.routeGeneration)
        val replan = BaiduGuidance.parse(text + "正在为您重新规划路线…", 2)!!
        assertEquals(5, replan.state)
        route.post("a", 3, replan, 3)
        assertEquals(100L, route.frameFloorNs)
        ns = 200L
        route.post("a", 4, turn, 4)
        route.rebind()
        route.reconcile(setOf("a"))
        assertNotEquals(first, route.snapshot(5)!!.routeGeneration)
        assertFalse(route.complete(pending, turn, 5))
        assertEquals(200L, route.frameFloorNs)
        ns = 300L
        route.reconcile(emptySet())
        assertNull(route.snapshot(6))
        assertEquals(300L, route.frameFloorNs)
        assertNull(route.post("a", 4, turn, 4))
    }

    @Test fun rebindRequiresCurrentNoticeAndReconnectRejectsEarlierPosts() {
        val route = BaiduRoute(100)
        val old = route.post("a", 101, turn, 1)!!
        val total = BaiduGuidance.enrich(turn, fields, 1000)!!
        assertTrue(route.complete(old, total, 2))
        val id = route.snapshot(2)!!.routeGeneration
        route.rebind()
        assertNull(route.snapshot(3)?.remainingTimeSeconds)
        assertFalse(route.complete(old, total, 3))
        assertEquals(id, route.snapshot(3)?.routeGeneration)
        assertNotSame(old, route.pending(3))
        route.remove("a", 101)
        route.rebind()
        assertNull(route.post("a", 101, turn, 1))
        assertNull(route.snapshot(5))
        val reconnect = BaiduRoute(104)
        assertNull(reconnect.post("a", 101, total, 1))
        assertNull(reconnect.snapshot(6))
        assertNotNull(reconnect.post("a", 105, turn, 7))
        assertNotEquals(id, reconnect.snapshot(7)?.routeGeneration)
    }

    @Test fun aSuccessfulReadDoesNotPollOrRecomputeEtaAndMissesAreBounded() {
        val route = BaiduRoute()
        route.post("a", 100, turn, 100)
        val cue = route.snapshot(101)!!
        assertNull(route.claim(9999, 101))
        val read = route.claim(cue.routeGeneration!!, 101)!!
        val total = BaiduGuidance.enrich(turn, fields, 1000)!!
        assertTrue(route.complete(read, total, 102))
        assertNull(route.claim(cue.routeGeneration, 8_000))
        assertEquals(total.estimatedArrivalEpochSeconds, route.snapshot(8_000)?.estimatedArrivalEpochSeconds)
        route.post("a", 200, turn, 8_001)
        assertNull(route.snapshot(8_001)?.estimatedArrivalEpochSeconds)
        repeat(3) { n ->
            val now = 9_000L + n * 5_000
            assertTrue(route.complete(route.claim(cue.routeGeneration, now)!!, null, now))
        }
        assertNull(route.claim(cue.routeGeneration, 25_000))
    }

    @Test fun overlappingPanelsCannotCompleteEachOther() {
        val legacy = mapOf("bnav_rg_sg_go_where_info" to "进入建设路", "bnav_rg_sg_after_meters_info" to "300米")
        val partial = fields - "nsdk_rg_v2_guide_panel_next_road_name"
        assertNull(BaiduGuidance.enrich(turn, partial + legacy, 1000))
        assertNull(BaiduGuidance.enrich(turn, (fields - "nsdk_rg_v2_guide_panel_dist") + legacy, 1000))
        assertNull(BaiduGuidance.enrich(turn, fields + ("bnav_rg_sg_after_meters_info" to "30米"), 1000))
    }
}
