package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class NotificationTripTest {
    @Test fun googleKeepsRestrictionsAcrossNotificationFields() {
        val summary = "14 min · 2.1 km · 10:45"
        val direction = "300米 · 右转进入测试路"
        assertNull(GoogleNotificationParser.parse(listOf(direction, "请勿右转", summary), 1_800_000_000L))
        assertEquals(2, GoogleNotificationParser.parse(listOf(direction, "请勿掉头", summary), 1_800_000_000L)?.maneuver)
    }
    private val turn = "300米后右转进入测试路"
    private val posted = 1_800_000_000L

    @Test fun amapUsesOnlyUnambiguousTripFieldsFromTheSameNotice() {
        fun cue(vararg fields: String) = AmapNotificationParser.parseNotice(
            listOf(turn) + fields, true, posted).cue!!

        val complete = cue("剩余12公里，预计20分钟")
        assertEquals(300L, complete.distanceMeters)
        assertEquals(12000L, complete.remainingDistanceMeters)
        assertEquals(posted + 1200, complete.estimatedArrivalEpochSeconds)
        assertNull(cue("剩余12公里，预计20分钟", "剩余15公里，预计20分钟").estimatedArrivalEpochSeconds)
        assertNull(cue("预计20分钟").remainingDistanceMeters)
        assertNull(cue("剩余200米，预计20分钟").remainingDistanceMeters)
    }

    @Test fun googleTripSummaryIsDistinctFromTheTurnAndDoesNotSurviveAnIncompleteUpdate() {
        val turn = "140 m · Turn right onto Main Street"
        val complete = GoogleNotificationParser.parse(listOf(turn, "14 min · 2.1 km · 10:45"), posted)!!
        assertEquals("Google Maps", complete.sourceName)
        assertEquals(140L, complete.distanceMeters)
        assertEquals(2100L, complete.remainingDistanceMeters)
        assertEquals(posted + 840, complete.estimatedArrivalEpochSeconds)
        assertNull(GoogleNotificationParser.parse(listOf(turn, "Arrive 10:45"), posted)!!.estimatedArrivalEpochSeconds)
        assertNull(GoogleNotificationParser.parse(listOf("14 min · 2.1 km · 10:45"), posted))
    }
}
