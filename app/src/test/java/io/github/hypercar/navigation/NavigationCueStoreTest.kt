package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class NavigationCueStoreTest {
    private val cue = NavigationCue("右转", 2, 100)

    @Test fun namedClosureInSameNotificationGroupCannotClearATurnOntoAnotherRoad() {
        val store = NavigationCueStore()
        val generation = store.generation()
        fun post(key: String, text: String, at: Long) = store.applyAmapNotice(generation, key, at, at, at,
            AmapNotificationParser.parseNotice(listOf(text), true), fromActiveSnapshot = false, scope = navigationScope)
        assertTrue(post("route", "300米后右转进入人民路", 1000))
        assertFalse(post("warning", "300米后右转进入解放路（道路封闭）", 1200))
        assertEquals("人民路", store.snapshot(1200)?.nextRoad)
        assertFalse(post("warning", "300米后右转进入人民路（道路封闭）", 1300))
        assertNull(store.snapshot(1300))
    }

    @Test fun onlyADifferentDistanceWarningMayRetainTheTurnDuringSnapshotReplay() {
        fun replay(warning: String, now: Long): NavigationCue? {
            val store = NavigationCueStore()
            fun post(text: String, at: Long, fromSnapshot: Boolean = false) =
                store.applyAmapNotice(store.generation(), "route", at, at, if (fromSnapshot) now else at,
                    AmapNotificationParser.parseNotice(listOf(text), true), fromActiveSnapshot = fromSnapshot)
            assertTrue(post("300米后右转", 1000))
            store.disconnectListener()
            post(warning, 2000, fromSnapshot = true)
            store.finishActiveSnapshot(store.generation())
            return store.snapshot(now)
        }
        assertEquals(300L, replay("900米后道路封闭", 3000)?.distanceMeters)
        assertNull(replay("300米后道路封闭", 3000))
        assertNull(replay("900米后道路封闭", 91_001))
        assertNull(replay("高德地图推荐", 3000))
    }

    @Test fun warningInAnUpdatedRouteNotificationDoesNotRemoveTheTurnAtAnotherDistance() {
        val store = NavigationCueStore()
        val generation = store.generation()
        fun post(fields: List<String>, at: Long) = store.applyAmapNotice(generation, "route", at, at, at,
            AmapNotificationParser.parseNotice(fields, true), fromActiveSnapshot = false)
        assertTrue(post(listOf("300米后右转"), 1000))
        assertTrue(post(listOf("300米后右转", "900米后道路封闭"), 1100))
        assertEquals(2, store.snapshot(1100)?.maneuver)
        assertFalse(post(listOf("900米后道路暂未开放"), 1150))
        assertEquals(2, store.snapshot(1150)?.maneuver)
        assertFalse(post(listOf("300米后右转", "300米后道路封闭"), 1200))
        assertNull(store.snapshot(1200))
    }

    @Test fun newerUnrelatedWarningsCannotWithdrawTheArrow() {
        val store = NavigationCueStore()
        val generation = store.generation()
        fun post(key: String, text: String, time: Long, scope: AmapNotificationScope?) =
            store.applyAmapNotice(generation, key, time, time, time,
                AmapNotificationParser.parseNotice(listOf(text), true), fromActiveSnapshot = false, scope = scope)
        assertTrue(post("route", "300米后右转", 1000, navigationScope))
        val warnings = listOf(
            Triple("traffic", "前方道路封闭", null),
            Triple("another-route", "请勿右转", navigationScope.copy(groupKey = "another-group")),
            Triple("another-channel", "请勿右转", navigationScope.copy(channelId = "traffic")),
            Triple("far-junction", "900米后禁止右转", navigationScope),
        )
        warnings.forEachIndexed { index, (key, text, scope) ->
            val time = 1100L + index * 100
            assertFalse(post(key, text, time, scope))
            assertEquals(key, 2, store.snapshot(time)?.maneuver)
        }
    }

    @Test fun listenerReconnectDoesNotReplayGuidanceBlockedByAWarningThatHasDisappeared() {
        val store = NavigationCueStore()
        fun post(key: String, text: String, at: Long, now: Long = at, snapshot: Boolean = false) =
            store.applyAmapNotice(store.generation(), key, at, at, now,
                AmapNotificationParser.parseNotice(listOf(text), true), fromActiveSnapshot = snapshot, scope = navigationScope)
        assertTrue(post("route", "100米后右转", 1000))
        assertFalse(post("warning", "请勿右转", 1200))
        store.remove("warning", postTime = 1200)
        store.disconnectListener()
        assertFalse(post("route", "80米后右转", 1100, now = 1400, snapshot = true))
        store.clear()
        assertFalse(post("route", "80米后右转", 1100, now = 1500, snapshot = true))
        assertNull(store.snapshot(1500))
        assertTrue(post("route", "40米后右转", 1600))
    }

    private val navigationScope = AmapNotificationScope(groupKey = "amap-route", channelId = "guidance")

    @Test fun newerChineseWarningOnAnotherKeyWithdrawsTheOldHudArrow() {
        val store = NavigationCueStore()
        val generation = store.generation()
        val link = AmapLinkNavigationState()
        fun post(key: String, text: String, time: Long) = store.applyAmapNotice(generation, key, time, time, time,
            AmapNotificationParser.parseNotice(listOf(text), true), fromActiveSnapshot = false, scope = navigationScope)

        assertTrue(post("route", "300米后右转", 1000))
        assertFalse(post("older-warning", "前方道路封闭", 900))
        assertFalse(post("unrelated", "高德地图推荐", 1100))
        assertFalse(post("left-warning", "请勿左转", 1200))
        assertEquals(2, link.hudSnapshot(1200, store.clusterRoute(1200))?.maneuver)
        assertFalse(post("right-warning", "请勿右转", 1300))
        assertNull(link.hudSnapshot(1300, store.clusterRoute(1300)))
        assertFalse(post("route", "200米后右转", 1250))
        assertTrue(post("route", "50米后直行", 1400))
        assertEquals(3, link.hudSnapshot(1400, store.clusterRoute(1400))?.maneuver)
    }

    @Test fun activeSnapshotCannotRestoreAnOlderTurnAfterReadingTheClosureFirst() {
        val store = NavigationCueStore()
        assertTrue(store.applyAmapNotice(store.generation(), "route", 1000, 1000, 1000,
            AmapNavigationNotice(cue), fromActiveSnapshot = false, scope = navigationScope))
        store.disconnectListener()
        val generation = store.generation()
        val closure = AmapNotificationParser.parseNotice(listOf("前方道路封闭"), true)
        assertFalse(store.applyAmapNotice(generation, "warning", 1200, 1200, 1300, closure,
            fromActiveSnapshot = true, scope = navigationScope))
        val old = AmapNotificationParser.parseNotice(listOf("100米后右转"), true)
        assertFalse(store.applyAmapNotice(generation, "route", 1000, 1000, 1300, old,
            fromActiveSnapshot = true, scope = navigationScope))
        assertNull(store.snapshot(1300))
    }
    @Test fun doesNotReplayExpiredOrFutureData() {
        val s = NavigationCueStore(); s.put(s.generation(), "route", cue, 1000)
        assertNull(s.snapshot(999)); assertEquals(cue, s.snapshot(91_000)); assertNull(s.snapshot(91_001))
    }
    @Test fun clearedSessionRejectsLateCallback() {
        val s = NavigationCueStore(); val old = s.generation(); s.clear(); s.put(old, "old", cue, 1000)
        assertNull(s.snapshot(1000))
        s.put(s.generation(), "new", cue, 1000); assertEquals(cue, s.snapshot(1000))
    }
    @Test fun removingOtherNotificationCannotEraseCurrentRoute() {
        val s = NavigationCueStore(); s.put(s.generation(), "route", cue, 1000)
        s.remove("other"); assertEquals(cue, s.snapshot(1000))
        s.remove("route"); assertNull(s.snapshot(1000))
    }

    @Test fun onlyAnExplicitEndAdvancesTheRouteAfterNotificationLoss() {
        val store = NavigationCueStore()
        val generation = store.generation()
        store.put(generation, "route", cue, 1_000)
        store.remove("route")
        assertEquals(0L, store.explicitRouteEnd())
        store.put(generation, "arrival", cue.copy(state = 2), 2_000)
        store.put(generation, "arrival", cue.copy(state = 2), 3_000)
        assertEquals(2_000L, store.explicitRouteEnd())
    }

    @Test fun aLateActivePostCannotReplaceArrival() {
        val store = NavigationCueStore()
        val generation = store.generation()
        store.put(generation, "route", cue, 1_000)
        store.put(generation, "route", cue.copy(state = 2), 2_000)
        store.put(generation, "route", cue, 1_900)
        assertEquals(2, store.snapshot(2_100)?.state)
        assertEquals(2_000L, store.explicitRouteEnd())
    }

    @Test fun olderAndroidPostAndRemovalCannotReplaceNewerSameKeyGuidance() {
        val store = NavigationCueStore()
        val generation = store.generation()
        val next = cue.copy(distanceMeters = 50)
        store.put(generation, "route", cue, 1_000, postTime = 10_000)
        store.put(generation, "route", next, 2_000, postTime = 11_000)
        store.put(generation, "route", cue, 2_001, postTime = 10_000)
        store.remove("route", postTime = 10_000)
        assertEquals(next, store.snapshot(2_002))
    }

    @Test fun aSupersededKeyCannotEndTheCurrentRouteWithALaterAndroidPost() {
        val store = NavigationCueStore()
        val generation = store.generation()
        val next = cue.copy(instruction = "新路线")
        store.put(generation, "old", cue, 1_000, postTime = 11_000)
        store.put(generation, "next", next, 1_100, postTime = 11_100)
        store.put(generation, "old", cue.copy(state = 2), 1_200, postTime = 11_200)
        assertEquals(next, store.snapshot(1_200))
        assertEquals(0L, store.explicitRouteEnd())
    }

    @Test fun aSupersededKeyCannotTakeBackGuidanceWithALaterAndroidPost() {
        val store = NavigationCueStore()
        val generation = store.generation()
        val next = cue.copy(instruction = "新路线")
        store.put(generation, "old", cue, 1_000, postTime = 11_000)
        store.put(generation, "next", next, 1_100, postTime = 11_100)
        store.put(generation, "old", cue, 1_300, postTime = 11_300)
        assertEquals(next, store.snapshot(1_300))
        store.put(generation, "next", next.copy(distanceMeters = 50), 1_350, postTime = 11_350)
        assertEquals(50L, store.snapshot(1_350)?.distanceMeters)
    }

    @Test fun aRemovedKeyCanStartAfterSessionClearWithoutReplayingItsOldPost() {
        val store = NavigationCueStore()
        val oldGeneration = store.generation()
        store.put(oldGeneration, "first", cue, 1_000, postTime = 11_000)
        store.put(oldGeneration, "second", cue, 2_000, postTime = 12_000)
        store.remove("first", postTime = 11_000, at = 2_500)
        store.clear()
        store.put(store.generation(), "first", cue, 3_000, postTime = 11_000)
        assertNull(store.snapshot(3_000))
        val next = cue.copy(instruction = "新路线")
        store.put(store.generation(), "first", next, 5_000, postTime = 15_000)
        assertEquals(next, store.snapshot(5_000))
    }

    @Test fun aNewRouteCanReuseTheNotificationKeyAfterArrivalWithoutRemoval() {
        val store = NavigationCueStore()
        val generation = store.generation()
        val next = NavigationCue("左转进入新路", 1, 300)
        store.put(generation, "route", cue, 1_000, postTime = 11_000)
        val before = store.clusterRoute(1_000).routeGeneration
        store.put(generation, "route", cue.copy(state = 2), 2_000, postTime = 12_000)
        assertFalse(store.put(generation, "route", cue.copy(distanceMeters = 50), 2_050, postTime = 12_050))
        assertTrue(store.put(generation, "route", next, 5_000, postTime = 15_000))
        store.remove("route", postTime = 12_000, at = 5_001)
        assertFalse(store.put(generation, "route", cue, 5_002, postTime = 15_002))
        val current = store.clusterRoute(5_002)
        assertEquals(next, current.cue)
        assertEquals(5_000L, current.confirmedStartedAt)
        assertNotEquals(before, current.routeGeneration)
    }

    @Test fun theSameStillActiveSystemPostCanBeSeenAfterListenerReconnect() {
        val store = NavigationCueStore(maxAgeMillis = 1_000)
        store.put(store.generation(), "route", cue, 1_000, postTime = 11_000)
        val before = store.clusterRoute(1_000).routeGeneration
        store.disconnectListener()
        val generation = store.generation()
        assertNull(store.snapshot(1_500))
        assertFalse(store.put(generation, "route", cue, 1_500, postTime = 11_000))
        assertTrue(store.restoreActiveNotification(generation, "route", cue, 11_000, 1_500))
        assertEquals(cue, store.snapshot(1_500))
        assertEquals(before, store.clusterRoute(1_500).routeGeneration)
        assertEquals(1_000L, store.timedSnapshot(1_500)?.updatedAt)
        assertNull(store.snapshot(2_001))
    }

    @Test fun reconnectCannotRestoreARemovedOrExpiredNotification() {
        val store = NavigationCueStore(maxAgeMillis = 1_000)
        store.put(store.generation(), "route", cue, 1_000, postTime = 11_000)
        store.disconnectListener()
        assertFalse(store.restoreActiveNotification(store.generation(), "route", cue, 11_000, 2_001))
        store.finishActiveSnapshot(store.generation())
        assertFalse(store.restoreActiveNotification(store.generation(), "route", cue, 11_000, 1_500))

        store.put(store.generation(), "route", cue, 3_000, postTime = 13_000)
        store.disconnectListener()
        store.remove("route", postTime = 13_000, at = 3_100)
        assertFalse(store.restoreActiveNotification(store.generation(), "route", cue, 13_000, 3_101))
        assertNull(store.snapshot(3_101))
    }

    @Test fun aGreaterDistanceForTheSameTurnCanConfirmARestartAfterArrival() {
        val store = NavigationCueStore()
        val generation = store.generation()
        store.put(generation, "route", cue, 1_000, postTime = 11_000)
        store.put(generation, "route", cue.copy(distanceMeters = 10), 1_900, postTime = 11_900)
        store.put(generation, "route", cue.copy(state = 2), 2_000, postTime = 12_000)
        assertFalse(store.put(generation, "route", cue, 2_050, postTime = 12_050))
        val next = cue.copy(distanceMeters = 400)
        assertTrue(store.put(generation, "route", next, 2_100, postTime = 12_100))
        assertFalse(store.put(generation, "route", cue, 2_101, postTime = 12_101))
        assertEquals(next, store.snapshot(2_100))
    }
}
