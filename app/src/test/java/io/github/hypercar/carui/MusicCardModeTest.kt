package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShellDispatchCancelled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class MusicCardModeTest {
    @Test fun settingsReuseHomeEntriesAndRefreshWithoutDuplicateOrMapApps() {
        val video = MusicApps.Entry("example.video", "Video", null)
        val map = MusicApps.Entry(MapProvider.entries.first().packageName, "Map", null)
        val list = musicCardCandidates(listOf(player), listOf(video), listOf(map, custom, player.copy(label = "Duplicate")))
        assertEquals(listOf(player, custom, video), list)
        assertSame(player, list.first())
        assertEquals(listOf(video), musicCardCandidates(emptyList(), listOf(video), emptyList()))
    }

    private val player = MusicApps.Entry("com.tencent.qqmusic", "QQ", null)
    private val custom = MusicApps.Entry("example.reader", "Reader", null)
    private val pkg = player.packageName
    private val task = MediaTaskWindow.Task(25, "[0,0][1280,720]", pkg, 0, 25, true, "fullscreen", pkg)

    private fun target(
        mode: MusicCardMode = MusicCardMode.PROJECTION,
        fixed: String = "",
        current: String = pkg,
        limits: UiLimits = UiLimits(),
    ) = musicCardTarget(mode, fixed, current, listOf(player), emptyList(),
        listOf(custom, MusicApps.Entry(MapProvider.AMAP.packageName, "Map", null)), limits, null)

    @Test fun existingInstallAndUnknownPreferencesKeepTheNativeCard() {
        for (raw in listOf(null, "", "INFO", "unknown")) {
            val mode = MusicCardMode.fromPreference(raw)
            assertEquals(MusicCardMode.INFO, mode)
            assertNull(target(mode, custom.packageName))
        }
        assertEquals(player, target(MusicCardMode.fromPreference("PROJECTION")))
    }

    @Test fun followingAPlayerNeverOpensUnapprovedOrObsoletePackages() {
        assertNull(target(current = "unknown"))
        assertNull(target(current = custom.packageName))
        assertNull(target(fixed = "removed"))
        assertNull(target(fixed = MapProvider.AMAP.packageName))
        assertEquals(custom, target(fixed = custom.packageName))
        assertEquals(player, target())
    }

    @Test fun carRestrictionsAlsoCoverAutomaticCards() {
        for (element in listOf("musicLists", "softKeyboard", "nonMusicLists")) {
            val limits = UiLimits(true, setOf(element))
            assertNull(target(limits = limits))
            assertNull(target(fixed = custom.packageName, limits = limits))
        }
        assertEquals(player, target(limits = UiLimits(true, setOf("softPhoneKeypad"))))
    }

    private fun reusable(vararg tasks: MediaTaskWindow.Task) =
        MediaTaskWindow.reusableMusicTask(tasks.toList(), pkg, destination = 8, idleDisplay = 6)

    @Test fun onlyAnExclusivePlayerRootOnPhoneOrOurIdleDisplayIsMovable() {
        assertEquals(task, reusable(task))
        val idle = task.copy(displayId = 6, visible = false)
        assertEquals(idle, reusable(idle))
        assertNull(reusable(task.copy(displayId = 7)))
        assertNull(reusable(task.copy(displayId = 8)))
        assertNull(reusable(task.copy(topPackageName = null)))
        assertNull(reusable(task.copy(topPackageName = "other")))
        assertNull(reusable(task.copy(packageName = "other")))
        assertNull(reusable(task, task.copy(id = 42, rootId = 42)))
        assertNull(reusable(task, task.copy(id = 42, packageName = "other", topPackageName = "other")))
    }

    @Test fun changedRootDisplayOrTopActivityCancelsTheMove() {
        assertTrue(MediaTaskWindow.sameMusicTask(task, task.copy(visible = false)))
        assertFalse(MediaTaskWindow.sameMusicTask(task, null))
        for (changed in listOf(task.copy(id = 11), task.copy(rootId = 12), task.copy(displayId = 6),
                task.copy(topPackageName = "other"))) {
            assertFalse(MediaTaskWindow.sameMusicTask(task, changed))
        }
        val foreign = task.copy(displayId = 8, topPackageName = "other")
        assertTrue(MediaTaskWindow.releaseCommands(listOf(task), listOf(foreign), 8, pkg).isEmpty())
    }

    @Test fun reusedPlayerReturnsToItsOwnDisplayWithoutTaskRemoval() {
        for (origin in listOf(0, 6)) {
            val before = task.copy(displayId = origin)
            val projected = task.copy(displayId = 8, rootId = 91)
            assertEquals(listOf("am display move-stack 91 $origin"),
                MediaTaskWindow.releaseCommands(listOf(before), listOf(projected), 8, pkg, keepNewTasksOnDisplay = true))
        }
    }

    @Test fun openingTheSamePlayerFromDockKeepsOneProjectionAcrossModeChanges() {
        val auto = mediaProjectionKey(null, player)
        val manual = mediaProjectionKey(MediaProjectionLaunch(player.copy(label = "QQ Music")), null)
        assertEquals(auto, manual)
        assertNotEquals(auto, mediaProjectionKey(null, player.copy(packageName = "com.luna.music")))
        assertNull(mediaProjectionKey(null, null))
        assertNotEquals(mediaProjectionKey(MediaProjectionLaunch(custom), null), mediaProjectionKey(null, custom))
    }

    @Test fun manualPlayerSwitchSupersedesDelayedAutoPlayWithoutCancellingSamePlayerResume() {
        assertTrue(supersedesMusicResume(pkg, "com.luna.music", false))
        assertTrue(supersedesMusicResume(pkg, null, true))
        assertFalse(supersedesMusicResume(pkg, pkg, false))
        assertFalse(supersedesMusicResume(pkg, null, false))
    }

    @Test fun switchingViewsNeverPausesOrRemovesPlayerTasks() {
        for (closing in listOf(false, true)) {
            val policy = MediaReleasePolicy(player = true, closeMusicCard = closing)
            assertFalse(policy.finishCardTasks)
            assertTrue(policy.keepNewTasks)
            val projected = task.copy(displayId = 8)
            assertTrue(MediaTaskWindow.releaseCommands(emptyList(), listOf(projected), 8, pkg,
                keepNewTasksOnDisplay = policy.keepNewTasks).isEmpty())
            assertEquals(listOf("am display move-stack 25 0"),
                MediaTaskWindow.releaseCommands(listOf(task), listOf(projected), 8, pkg,
                    keepNewTasksOnDisplay = policy.keepNewTasks))
        }
        assertTrue(MediaReleasePolicy(player = false, closeMusicCard = true).finishCardTasks)
    }

    @Test fun phoneLaunchYieldsToOwnerDuringCreationAndDelayedTaskRestoration() = runTest {
        val handoffs = MediaCardHandoffs()
        assertFalse(handoffs.owns(pkg))
        val old = checkNotNull(handoffs.tryAcquire(pkg))
        assertTrue(handoffs.owns(pkg))
        assertFalse(handoffs.owns("com.luna.music"))
        old.ownerAlive = { true }
        assertFalse(handoffs.cleanUp(pkg, old) {
            assertTrue(handoffs.owns(pkg))
            assertNull(handoffs.tryAcquire(pkg))
            false
        })
        assertTrue(handoffs.owns(pkg))
        assertTrue(handoffs.cleanUp(pkg, old) { true })
        assertFalse(handoffs.owns(pkg))
        val next = checkNotNull(handoffs.tryAcquire(pkg))
        handoffs.finish(pkg, old)
        assertTrue(handoffs.owns(pkg))
        next.ownerAlive = { false }
        assertFalse(handoffs.owns(pkg))
    }

    @Test fun timedOutStartPreventsAQueuedSecondColdLaunchButLeavesOtherPlayersAvailable() = runTest {
        val first = "com.spotify.music"
        val dispatched = CompletableDeferred<Unit>()
        val timeout = CompletableDeferred<Unit>()
        var starts = 0
        val auto = launch {
            MusicApps.withLaunchLock(first) {
                musicStartResult(first) {
                    starts++
                    dispatched.complete(Unit)
                    timeout.await()
                    ExecResult(-1, "", "timeout", unconfirmed = true)
                }
            }
        }
        dispatched.await()
        val card = launch {
            MusicApps.withLaunchLock(first) {
                if (MusicApps.canColdStart(first)) starts++
            }
        }
        yield()
        timeout.complete(Unit)
        auto.join()
        card.join()
        assertEquals(1, starts)
        MusicApps.withLaunchLock("com.luna.music") { assertTrue(MusicApps.canColdStart("com.luna.music")) }
    }

    @Test fun repeatedChecksCannotExtendTheColdStartDeadline() = runTest {
        val player = "ru.yandex.music"
        MusicApps.withLaunchLock(player) {
            MusicApps.noteUnconfirmedLaunch(player, 1_000L)
            assertFalse(MusicApps.canColdStart(player, 1_000L))
            assertFalse(MusicApps.canColdStart(player, 3_000_000_999L))
            assertTrue(MusicApps.canColdStart(player, 3_000_001_000L))
        }
    }

    @Test fun onlyCancellationAfterDispatchBlocksAnotherStartAndPreservesTheOriginalCancellation() = runTest {
        val player = "cmccwm.mobilemusic"
        val cancelled = CancellationException("caller left")
        MusicApps.withLaunchLock(player) {
            for (sent in listOf(false, true)) {
                val thrown = runCatching {
                    musicStartResult(player) { throw if (sent) ShellDispatchCancelled(cancelled) else cancelled }
                }.exceptionOrNull()
                assertSame(cancelled, thrown)
                assertEquals(!sent, MusicApps.canColdStart(player))
            }
        }
    }

    @Test fun autoPlayAndCardCannotSimultaneouslyColdStartTheSamePlayer() = runTest {
        val started = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        launch {
            MusicApps.withLaunchLock(pkg) {
                started.complete(Unit)
                ready.await()
                events.add("launched")
            }
        }
        started.await()
        val card = launch { MusicApps.withLaunchLock(pkg) { events.add("checked") } }
        yield()
        assertTrue(events.isEmpty())
        ready.complete(Unit)
        card.join()
        assertEquals(listOf("launched", "checked"), events)
    }
}
