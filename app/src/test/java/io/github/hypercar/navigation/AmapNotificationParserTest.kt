package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class AmapNotificationParserTest {
    @Test fun namedClosureInSeparateClauseKeepsTheOtherRoadAtTheSameDistance() {
        val turn = "300米后右转进入人民路"
        val notice = AmapNotificationParser.parseNotice(listOf("$turn，前方解放路封闭"), true)
        assertEquals("人民路", notice.cue?.nextRoad)
        assertEquals(setOf(AmapTurnRestriction(null, 300, "解放路")), notice.restrictions)
    }

    @Test fun blockedDestinationDoesNotConflictWithAnOpenRoadAtTheSameDistance() {
        val blocked = "300米后右转进入解放路，解放路暂未开放"
        val open = "300米后右转进入人民路"
        val notice = AmapNotificationParser.parseNotice(listOf(blocked, open), true)
        assertEquals("人民路", notice.cue?.nextRoad)
        assertEquals(setOf(AmapTurnRestriction(null, 300, "解放路")), notice.restrictions)
        assertNull(AmapNotificationParser.parse(listOf(blocked), true))
    }
    @Test fun namedClosuresApplyToTheirOwnRoadAndNotToAnotherRoadAtTheSameDistance() {
        val turn = "300米后右转进入人民路"
        for (warning in listOf("300米后右转进入解放路（道路封闭）", "300米后解放路道路封闭")) {
            val cue = AmapNotificationParser.parse(listOf(turn, warning), true)
            assertEquals(warning, "人民路", cue?.nextRoad)
            assertEquals(warning, 2, cue?.maneuver)
        }
        assertNull(AmapNotificationParser.parse(listOf(turn, "300米后人民路道路封闭"), true))
        assertNull(AmapNotificationParser.parse(listOf(turn, "300米后右转进入人民路（道路封闭）"), true))
    }

    @Test fun aUturnBanOnTheDestinationRoadDoesNotRemoveARightTurn() {
        val notice = AmapNotificationParser.parseNotice(listOf("300米后右转进入人民路（禁止掉头）"), true)
        assertEquals(2, notice.cue?.maneuver)
        assertEquals("人民路", notice.cue?.nextRoad)
        assertEquals("右转进入人民路", notice.cue?.instruction)
        assertEquals(setOf(AmapTurnRestriction(4, 300, "人民路")), notice.restrictions)
        assertNull(AmapNotificationParser.parse(listOf("300米后掉头进入人民路（禁止掉头）"), true))
    }
    @Test fun chineseWarningAtADifferentDistanceDoesNotSuppressCurrentTurn() {
        val right = "300米后右转"
        for (warning in listOf("900米后禁止右转", "900米后道路封闭", "900米后右转进入临时封闭道路")) {
            val cue = AmapNotificationParser.parse(listOf(right, warning), true)
            assertEquals(warning, 2, cue?.maneuver)
            assertEquals(warning, 300L, cue?.distanceMeters)
            assertEquals(warning, cue, AmapNotificationParser.parse(listOf(warning, right), true))
        }
        for (warning in listOf("300米后禁止右转", "300米后道路封闭", "请勿右转")) {
            assertNull(warning, AmapNotificationParser.parse(listOf(right, warning), true))
        }
    }

    @Test fun unopenedOrTemporarilyClosedRoadIsNotATurnDestination() {
        for (line in listOf("300米后右转进入人民路（暂未开放）", "300米后右转进入临时封闭道路",
            "300米后左转进入人民路（道路尚未开放）")) {
            assertNull(line, AmapNotificationParser.parse(listOf(line), true))
        }
        assertEquals(2, AmapNotificationParser.parse(listOf("300米后右转进入人民路"), true)?.maneuver)
    }
    @Test fun chineseRoadSuffixCannotTurnAConditionOrPromotionIntoGuidance() {
        for (line in listOf("300米后右转进入人民路前请确认是否开放",
            "300米后右转进入收费站查看优惠", "300米后右转进入人民路往返优惠",
            "300米后右转进入人民路（仅限公交车通行）")) {
            assertNull(line, AmapNotificationParser.parse(listOf(line), true))
        }
    }

    @Test fun explicitChineseDistanceVariantsStillParticipateInConflictChecks() {
        assertEquals(3, AmapNotificationParser.parse(listOf("请在前方50米处直行"), true)?.maneuver)
        assertNull(AmapNotificationParser.parse(listOf("300米后右转", "请在前方50米处直行"), true))
        assertEquals(0, AmapNotificationParser.parse(listOf("300米后右转", "已结束导航"), true)?.state)
    }
    @Test fun separateChineseRestrictionsSuppressOnlyTheApplicableTurn() {
        val right = "300米后右转"
        for (warning in listOf("请勿右转", "300米后禁止右转，请直行", "前方道路封闭")) {
            assertNull(warning, AmapNotificationParser.parse(listOf(right, warning), true))
            assertNull(warning, AmapNotificationParser.parse(listOf(warning, right), true))
        }
        assertEquals(2, AmapNotificationParser.parse(listOf(right, "禁止左转"), true)?.maneuver)
        assertEquals(2, AmapNotificationParser.parse(listOf(right, "附近道路封闭资讯"), true)?.maneuver)
    }

    @Test fun alternateChineseClosurePhrasesCannotBecomePartOfTheRoadName() {
        for (line in listOf("300米后右转进入人民路（此路不通）", "300米后右转进入人民路禁止车辆通行",
            "300米后右转进入人民路（请勿右转）")) {
            assertNull(line, AmapNotificationParser.parse(listOf(line), true))
        }
    }

    @Test fun chineseLifecyclePhrasesOverrideTheOldArrowEvenWithStatusContext() {
        for ((line, state) in listOf("已偏航，正在重新规划路线" to 5, "路线重新规划中，请稍候" to 5,
            "本次导航已结束" to 0)) {
            val cue = AmapNotificationParser.parse(listOf("300米后右转", line), true)
            assertEquals(line, state, cue?.state)
            assertNull(cue?.maneuver)
        }
        assertEquals(2, AmapNotificationParser.parse(listOf("300米后右转", "查看路线重新规划中常见问题"), true)?.maneuver)
    }

    @Test fun chineseRoadWarningsCannotBeUsedAsTurnDestinations() {
        for (line in listOf("300米后右转进入辅路后禁止通行", "300米后右转进入人民路（道路封闭）",
            "300米后左转进入前方道路临时管制", "300米后右转进入辅路\n禁止通行")) {
            assertNull(line, AmapNotificationParser.parse(listOf(line), true))
        }
        assertEquals(2, AmapNotificationParser.parse(listOf("300米后右转进入人民路"), true)?.maneuver)
    }

    @Test fun chineseNotificationFieldsAreCheckedTogetherBeforeSendingAnArrow() {
        val right = "300米后右转"
        for (fields in listOf(listOf(right, "50米后直行"), listOf(right, "120米后右转"),
            listOf("300米后右转进入人民路", "300米后右转进入解放路"),
            listOf(right, "右转车道封闭，请直行"))) {
            assertNull(AmapNotificationParser.parse(fields, true))
            assertNull(AmapNotificationParser.parse(fields.reversed(), true))
        }
        assertEquals(5, AmapNotificationParser.parse(listOf(right, "正在重新规划路线"), true)?.state)
        assertEquals(2, AmapNotificationParser.parse(listOf(right, "已到达目的地"), true)?.state)
        assertEquals(2, AmapNotificationParser.parse(listOf(right, "300米后右转进入人民路"), true)?.maneuver)
    }

    @Test fun longChineseNotificationCannotBecomeAGuidanceInstructionByTruncation() {
        val longWarning = "300米后右转进入人民路" + "东".repeat(120) + "，道路封闭"
        assertNull(AmapNotificationParser.parse(listOf(longWarning), true))
        assertNull(AmapNotificationParser.parse(listOf("300米后右转", longWarning), true))
        assertEquals(1, AmapNotificationParser.parse(listOf("30米后左转", "导航中" + "。".repeat(130)), true)?.maneuver)
    }

    @Test fun laneWarningsDoNotPublishTurnsOrHideAnotherValidNotificationLine() {
        val closure = "300米后右转车道封闭，请直行"
        assertNull(AmapNotificationParser.parse(listOf(closure), true))
        assertNull(AmapNotificationParser.parse(listOf("300米后右转优惠券"), true))
        assertEquals(3, AmapNotificationParser.parse(listOf(closure, "50米后直行。"), true)?.maneuver)
        assertEquals(1, AmapNotificationParser.parse(listOf("30米后左转，进入人民路"), true)?.maneuver)
    }
    @Test fun englishNotificationsPreservePublishedWordsAndIdentifyOnlyExplicitGuidance() {
        val cue = AmapNotificationParser.parse(listOf("In 1.25 km, Turn left onto 人民路"), true)
        assertNotNull(cue)
        assertEquals(1250L, cue!!.distanceMeters)
        assertEquals(1, cue.maneuver)
        assertEquals("Turn left onto 人民路", cue.instruction)
        assertEquals("人民路", cue.nextRoad)
        assertEquals(2, AmapNotificationParser.parse(listOf("300 m turn right"), true)?.maneuver)
        val actionFirst = AmapNotificationParser.parse(listOf("Turn right onto Main St. in 150 metres"), true)
        assertEquals(150L, actionFirst?.distanceMeters)
        assertEquals("Turn right onto Main St.", actionFirst?.instruction)
        assertEquals("Main St.", actionFirst?.nextRoad)
        assertEquals(5, AmapNotificationParser.parse(listOf("Recalculating route…"), true)?.state)
        assertEquals(2, AmapNotificationParser.parse(listOf("You have arrived at your destination."), true)?.state)
        for (text in listOf("300 m remaining", "300 m turn leftwards?", "In 300 m, turn leftover",
            "In 3000 miles, turn right", "You have arrived at your destination store sale")) {
            assertNull(text, AmapNotificationParser.parse(listOf(text), true))
        }
        assertNull(AmapNotificationParser.parse(listOf("In 100 m, turn left"), false))
    }

    @Test fun imperialUnitsConvertToNearestMetreWithoutMatchingMetresOrAmbiguousUnits() {
        for ((text, expected) in listOf("In 0.2 mi, turn left" to 322L, "turn right in 1 mile" to 1609L,
            "In 1.5 miles, bear right" to 2414L, "100 ft turn left" to 30L,
            "Turn right in 150 feet" to 46L, "1 foot turn left" to 0L, "100 m turn left" to 100L)) {
            assertEquals(text, expected, AmapNotificationParser.parse(listOf(text), true)?.distanceMeters)
        }
        for (text in listOf("In 0.2 minutes, turn right", "In 0.2 mi, drive safely", "Turn right in 900 miles",
            "In 999999999999999999999999999999999 ft, turn left", "In -0.2 mi, turn right")) {
            assertNull(text, AmapNotificationParser.parse(listOf(text), true))
        }
    }

    @Test fun explicitTurnAndUnitConversion() {
        val cue = AmapNotificationParser.parse(listOf("300米后右转进入测试路"), true)!!
        assertEquals(300L, cue.distanceMeters); assertEquals(2, cue.maneuver)
        assertEquals("右转进入测试路", cue.instruction)
        val slight = AmapNotificationParser.parse(listOf("1.25公里后向左前方行驶"), true)!!
        assertEquals(1250L, slight.distanceMeters); assertEquals(49, slight.maneuver)
    }
    @Test fun genericAndAmbiguousNotificationsAreIgnored() {
        listOf("导航中", "剩余12公里，预计20分钟", "右转优惠券", "300米后到达附近商店", "999999999999公里后右转")
            .forEach { assertNull(it, AmapNotificationParser.parse(listOf(it), true)) }
        assertNull(AmapNotificationParser.parse(listOf("300米后右转"), false))
    }
    @Test fun arrivalAndRerouteHaveNoInventedTurn() {
        val cue = AmapNotificationParser.parse(listOf("已到达目的地"), true)!!
        assertEquals(2, cue.state); assertNull(cue.maneuver); assertNull(cue.distanceMeters)
        assertEquals(5, AmapNotificationParser.parse(listOf("正在重新规划路线"), true)!!.state)
    }
    @Test fun rejectsInvalidWireValues() {
        assertThrows(IllegalArgumentException::class.java) { NavigationCue("right", 256, 1) }
        assertThrows(IllegalArgumentException::class.java) { NavigationCue("right", 2, -1) }
        assertThrows(IllegalArgumentException::class.java) { NavigationCue("x\u0000", 1, 1) }
    }
}
