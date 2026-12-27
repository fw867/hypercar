package io.github.hypercar.carui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitAmapStartTest {
    private val rejected = "ERR map activity exit=-1 Error: activity not found"
    private val missing = "ERR map activity result missing"

    @Test fun retiredPhoneAdmissionDiscardsOnlyTheEmptyColdDisplay() = runBlocking {
        val created = MapPreview.ProjectionDisplay(1, 7)
        var current = created
        var releases = 0
        val result = finishSplitAmapStart(rejected, { true },
            confirmTask = { error("Explicit rejection") },
            preparePhone = { AmapEntry.PHONE_LAUNCHER },
            startPhone = { _, _ -> "SKIP map activity request retired" })
        assertEquals(SplitAmapStart.RETIRED, result)
        suspend fun discard() = created.discardEmptyLaunch({ current }, false,
            tasks = { error("No activity was admitted") }) {
            releases++
            current = MapPreview.ProjectionDisplay(1, -1)
        }
        assertTrue(discard())
        assertEquals(-1, current.id)
        assertFalse(discard())
        current = MapPreview.ProjectionDisplay(2, 7)
        assertFalse(discard())
        assertEquals(1, releases)
    }

    @Test fun lostReplyChecksForAnyExistingTaskAndRechecksDisplayAfterLookup() = runBlocking {
        val created = MapPreview.ProjectionDisplay(1, 7)
        var current = created
        var releases = 0
        suspend fun discard(tasks: suspend () -> List<MediaTaskWindow.Task>?) =
            created.discardEmptyLaunch({ current }, true, tasks) { releases++ }
        val task = MediaTaskWindow.Task(2, "", MapProvider.AMAP_AUTO.packageName, 7, 1, false)
        assertFalse(discard { null })
        assertTrue(created.needsLaunchCheck)
        assertFalse(discard { listOf(task) })
        assertFalse(created.needsLaunchCheck)
        assertFalse(discard {
            current = MapPreview.ProjectionDisplay(1, 7) // Same ID and ticket, different instance.
            emptyList()
        })
        assertEquals(0, releases)
        current = created
        assertFalse(discard { null })
        assertTrue(discard { emptyList() })
        assertFalse(created.needsLaunchCheck)
        assertEquals(1, releases)
    }

    @Test fun losingPaneOwnershipCannotTurnAnAlreadyStartedTaskIntoAnEmptyDisplay() = runBlocking {
        var live = false
        suspend fun finish(reply: String) = finishSplitAmapStart(reply, { live },
            confirmTask = { error("Explicit reply") },
            preparePhone = {
                live = false
                null // The snapshot already found a visible map task.
            },
            startPhone = { _, _ -> error("Duplicate launch") })
        assertEquals(SplitAmapStart.UCAR, finish("OK"))
        live = true
        assertEquals(SplitAmapStart.PHONE, finish(rejected))
    }

    @Test fun dividerChangeBeforeAndDuringFallbackKeepsOneLaunchAndRetiresOldOutput() = runBlocking {
        val cards = MapCardTargets<Any>(InstrumentMapSource())
        val session = MapApps.launchSession
        val old = cards.show(Any(), 800, 400, false, session)!!
        assertTrue(cards.install(old))
        old.frames.record(10L) { 0L }
        val canPublish = cards.outputVisibility(MapPresentation.CARD)
        fun ownsLaunch() = cards.ownsSplitLaunch(old, session)
        cards.hide(old.texture)
        val resized = cards.show(Any(), 960, 400, false, session)!!
        var starts = 0
        val result = finishSplitAmapStart(rejected, ::ownsLaunch,
            confirmTask = { error("Explicit reply") },
            preparePhone = {
                assertFalse(canPublish())
                cards.hide(resized.texture)
                AmapEntry.PHONE_SPLASH
            },
            startPhone = { entry, admitted ->
                assertEquals(AmapEntry.PHONE_SPLASH, entry)
                assertTrue(admitted())
                cards.show(Any(), 800, 400, false, session)!!
                assertTrue(admitted())
                assertFalse(canPublish())
                assertFalse(cards.readyForTouch(old.texture, 800, 400))
                starts++
                "OK"
            })
        assertEquals(SplitAmapStart.PHONE, result)
        assertEquals(1, starts)
        assertFalse(cards.install(resized))
        assertTrue(cards.install(cards.visible!!))
        assertFalse(ownsLaunch())
        assertFalse(canPublish())
        assertFalse(cards.retire(old.texture))
    }

    @Test fun liveOrUncertainUcarNeverChangesCompatibilityOrStartsPhone() = runBlocking {
        suspend fun finish(reply: String, confirmed: Boolean) = finishSplitAmapStart(reply, { true },
            confirmTask = { confirmed },
            preparePhone = { error("Compatibility changes kill the app") },
            startPhone = { _, _ -> error("Duplicate launch") })
        assertEquals(SplitAmapStart.UCAR, finish("OK", false))
        assertEquals(SplitAmapStart.UCAR, finish(missing, true))
        assertEquals(SplitAmapStart.UNCONFIRMED, finish(missing, false))
        assertEquals(SplitAmapStart.UNCONFIRMED, finish("ERR DeadObjectException", false))
        assertEquals(SplitAmapStart.RETIRED, finish("SKIP map activity request retired", false))
    }

    @Test fun retirementDuringCompatibilityChangePreventsPhoneLaunch() = runBlocking {
        var owns = true
        val result = finishSplitAmapStart(rejected, { owns },
            confirmTask = { error("Explicit rejection") },
            preparePhone = {
                owns = false
                AmapEntry.PHONE_SPLASH
            },
            startPhone = { _, _ -> error("Retired launch") })
        assertEquals(SplitAmapStart.RETIRED, result)
    }

    @Test fun failedLookupAndExpiredSessionCannotAuthorizeAnotherLaunch() = runBlocking {
        var owns = true
        suspend fun finish(lookup: suspend () -> Boolean) = finishSplitAmapStart(missing, { owns }, lookup,
            preparePhone = { error("Unconfirmed launch") },
            startPhone = { _, _ -> error("Duplicate launch") })
        assertEquals(SplitAmapStart.UNCONFIRMED, finish { error("Task lookup unavailable") })
        assertEquals(SplitAmapStart.RETIRED, finish {
            owns = false
            true
        })
    }

    @Test fun phoneReplyLossChecksTheExistingTaskOnceWithoutRelaunch() = runBlocking {
        suspend fun finish(reply: String, confirmed: Boolean): SplitAmapStart {
            var starts = 0
            val result = finishSplitAmapStart(rejected, { true },
                confirmTask = { confirmed },
                preparePhone = { AmapEntry.PHONE_LAUNCHER },
                startPhone = { _, _ ->
                    starts++
                    reply
                })
            assertEquals(1, starts)
            return result
        }
        assertEquals(SplitAmapStart.PHONE, finish(missing, true))
        assertEquals(SplitAmapStart.UNCONFIRMED, finish(missing, false))
        assertEquals(SplitAmapStart.REJECTED, finish(rejected, false))
    }

    @Test fun existingNavigationAvoidsClearTaskAndVisibleMapAvoidsAnotherLaunch() = runBlocking {
        val provider = MapProvider.AMAP
        val task = MediaTaskWindow.Task(2, "", provider.packageName, 7, 1, true,
            topPackageName = provider.packageName)
        val result = finishSplitAmapStart(rejected, { true },
            confirmTask = { error("Explicit rejection") },
            preparePhone = { splitAmapPhoneEntry(provider, 7, listOf(task), false) },
            startPhone = { _, _ -> error("Map already visible") })
        assertEquals(SplitAmapStart.PHONE, result)
        assertEquals(AmapEntry.PHONE_LAUNCHER, splitAmapPhoneEntry(provider, 8, listOf(task), false))
        assertEquals(AmapEntry.PHONE_LAUNCHER, splitAmapPhoneEntry(provider, 7, null, false))
        assertEquals(AmapEntry.PHONE_LAUNCHER, splitAmapPhoneEntry(provider, 7, emptyList(), true))
        assertEquals(AmapEntry.PHONE_LAUNCHER, splitAmapPhoneEntry(MapProvider.AMAP_AUTO, 7, emptyList(), false))
        assertEquals(AmapEntry.PHONE_SPLASH, splitAmapPhoneEntry(provider, 7, emptyList(), false))
    }
}
