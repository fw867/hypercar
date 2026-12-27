package io.github.hypercar.carui

import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MediaTaskWindowTest {
    private val original = listOf(MediaTaskWindow.Task(31, "", "player", 2, 20, true))
    private fun stacks(display: Int) =
        "RootTask id=42 displayId=$display\n  taskId=31: player/.UI bounds=[0,0][1,1] visible=true"

    private fun appWindow(display: Int, frame: String, visible: Boolean = true) = """
        Window #0 Window{abcd u0 player/.UI}:
          mDisplayId=$display taskId=31
          mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
          Frames: parent=$frame display=$frame frame=$frame last=$frame insetsChanged=false
          isVisible=$visible
    """.trimIndent()

    private val lunaStack = "RootTask id=42 displayId=8\n  taskId=31: com.luna.music/.UI " +
        "bounds=[0,0][732,628] visible=true topActivity=ComponentInfo{com.luna.music/.UI}"
    private val cardSize = PhoneProjectionSize(732, 628, 267)
    private val narrowPlayer = ProjectionRegion(109, 0, 624, 628)

    @Test fun firstHandoffWaitsForStableInputAndOnlyFallsBackForUnobservableLiveWindows() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        for (scenario in listOf("ready", "absent", "missing", "timeout", "replaced", "retired")) {
            var reads = 0
            var fallbacks = 0
            val observed = mutableListOf<ProjectionRegion>()
            MediaTaskWindow.watchProjectedAppRegion(8, "player", cardSize, null,
                stillOpen = { reads < if (scenario == "retired") 5 else 11 },
                onChange = { observed += it; it }, previousSize = full,
                onMissingInput = { assertEquals(9, reads); fallbacks++ }) { cmd ->
                ExecResult(0, when {
                    cmd.startsWith("dumpsys window") -> when {
                        ++reads <= 4 || scenario == "absent" -> ""
                        scenario == "replaced" && reads >= 9 -> appWindow(8, "[0,0][732,628]").replace("abcd", "beef")
                        else -> appWindow(8, "[0,0][732,628]")
                    }
                    cmd.startsWith("dumpsys input") && scenario == "timeout" && reads == 9 ->
                        return@watchProjectedAppRegion ExecResult(-1, "", "timeout")
                    cmd.startsWith("dumpsys input") && scenario != "ready" -> ""
                    cmd.startsWith("dumpsys input") -> "displayId=8, frame=[0,0][512,440],"
                    else -> error(cmd)
                }, "")
            }
            assertEquals(if (scenario == "missing") 1 else 0, fallbacks)
            assertEquals(if (scenario == "ready") listOf(ProjectionRegion(0, 0, 512, 440)) else emptyList(), observed)
        }
    }

    @Test fun splashExitDuringFirstFitKeepsConfirmedFreeformAndWaitsForRealPlayerPixels() = runTest {
        for (windowGone in listOf(false, true)) {
            val state = MediaCardWindowState()
            state.notePane(true, cardSize)
            var reads = 0
            var modes = 0
            val unmeasured = state.fitPlayerCard(8, "com.luna.music", cardSize, narrowPlayer, { true }) { cmd ->
                ExecResult(0, when (cmd) {
                    "am stack list" -> if (++reads > 1 && windowGone) lunaStack.replace("visible=true", "visible=false") else lunaStack
                    "wm set-display-windowing-mode -d 8 5" -> { modes++; "" }
                    "wm get-display-windowing-mode -d 8" -> "windowing mode=freeform"
                    "dumpsys window 'com.luna.music'" -> ""
                    else -> error("unexpected command $cmd")
                }, "")
            }
            assertNull(unmeasured)
            assertTrue(state.needsFullscreenReset)
            assertEquals(1, modes)
        }
    }

    @Test fun slowActivityRecreationCannotResetTheResizedPlayerOrGuessScaledInput() = runTest {
        val state = MediaCardWindowState()
        val full = PhoneProjectionSize(2708, 800, 213)
        state.notePane(false, full)
        assertTrue(state.acceptInput(full, null))
        assertTrue(state.acceptInput(full, ProjectionRegion(0, 0, 1896, 560)))
        state.notePane(true, cardSize)
        state.needsFullscreenReset = true
        var resizes = 0
        val missing = state.fitPlayerCard(8, "com.luna.music", cardSize, null, { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> lunaStack.replace("732,628", "2708,800")
                cmd == "am task resize 31 0 0 732 628" -> { resizes++; "" }
                cmd.startsWith("dumpsys window") -> ""
                else -> error("should not change window mode on delayed input: $cmd")
            }, "")
        }
        assertEquals(1, resizes)
        assertNull(missing)
        assertTrue(state.needsFullscreenReset)
        assertFalse(state.acceptInput(cardSize, missing))
        assertTrue(state.acceptInput(cardSize, ProjectionRegion(0, 0, 512, 440)))
        assertTrue(MediaCardWindowState().acceptInput(cardSize, null))
    }

    @Test fun lateExpandedBoundsAreRepairedOnceEvenWhenOutsideTheCardAndInputIsClipped() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        val stale = "[866,166][3574,966]"
        val original = ProjectionRegion(0, 0, 512, 440)
        val updates = mutableListOf<ProjectionRegion>()
        var reads = 0
        val writes = mutableListOf<String>()
        val player = "com.luna.music"
        suspend fun shell(cmd: String) = ExecResult(0, when {
            cmd.startsWith("dumpsys window") -> {
                val frame = if (++reads in 1..3) stale else "[0,0][732,628]"
                appWindow(8, frame).replace("player", player)
            }
            cmd.startsWith("dumpsys input") -> {
                val frame = if (reads <= 3) "[690,166][732,255]" else "[0,0][512,440]"
                "displayId=8, frame=$frame, globalScale=1"
            }
            cmd == "am stack list" -> lunaStack.replace("displayId=8", "displayId=8 mWindowingMode=freeform")
                .replace("[0,0][732,628]", stale)
            else -> { writes += cmd; "" }
        }, "")
        MediaTaskWindow.watchProjectedAppRegion(8, player, cardSize, original, { reads < 7 },
            onChange = { updates += it; it }, previousSize = full,
            onRetiredBounds = { id, bounds ->
                MediaTaskWindow.restorePaneBounds(8, player, cardSize, id, bounds, { true }, ::shell)
            }, exec = ::shell)
        assertEquals(listOf("am task resize 31 0 0 732 628"), writes)
        assertEquals(listOf(original), updates)
    }

    @Test fun retiredWindowWithoutTaskIdCannotPublishClippedInputAsTheNewCard() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        val updates = mutableListOf<ProjectionRegion>()
        var reads = 0
        MediaTaskWindow.watchProjectedAppRegion(8, "player", cardSize, null, { reads < 8 },
            onChange = { updates += it; it }, previousSize = full,
            onRetiredBounds = { _, _ -> error("missing task id") }) { cmd ->
            ExecResult(0, when {
                cmd.startsWith("dumpsys window") -> appWindow(8, if (++reads < 5)
                    "[866,166][3574,966]" else "[0,0][732,628]").replace(" taskId=31", "")
                cmd.startsWith("dumpsys input") -> if (reads < 5) "displayId=8, frame=[690,166][732,255],"
                    else "displayId=8, frame=[0,0][512,440],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(listOf(ProjectionRegion(0, 0, 512, 440)), updates)
    }

    @Test fun repairedPaneCanRecoverWithoutInputMetadataOnlyAfterItsOwnWindowSettles() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        for (scenario in listOf("stable", "offset", "newToken", "clipped", "timeout")) {
            var reads = 0
            var repairs = 0
            var fallbacks = 0
            MediaTaskWindow.watchProjectedAppRegion(8, "player", cardSize, null, { reads < 17 },
                onChange = { error("no compositor region") }, previousSize = full,
                onMissingInput = { assertTrue(reads >= 13); fallbacks++ },
                onRetiredBounds = { _, _ -> repairs++; true }) { cmd ->
                ExecResult(0, when {
                    cmd.startsWith("dumpsys window") -> when (++reads) {
                        in 1..3 -> appWindow(8, "[866,166][3574,966]")
                        in 4..8 -> ""
                        else -> appWindow(8, if (scenario == "offset") "[30,0][732,628]" else "[0,0][732,628]")
                            .let { if (scenario == "newToken" && reads >= 13) it.replace("abcd", "beef") else it }
                    }
                    cmd.startsWith("dumpsys input") && scenario == "clipped" -> "displayId=8, frame=[0,0][2708,800],"
                    cmd.startsWith("dumpsys input") && scenario == "timeout" -> return@watchProjectedAppRegion ExecResult(-1, "", "timeout")
                    cmd.startsWith("dumpsys input") -> ""
                    else -> error(cmd)
                }, "")
            }
            assertEquals(1, repairs)
            assertEquals(scenario, if (scenario == "stable") 1 else 0, fallbacks)
        }
    }

    @Test fun transientCardFramesWithDifferentTokensCannotResizeFullscreenOrSetItsTouchTransform() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        var reads = 0
        val updates = mutableListOf<ProjectionRegion>()
        MediaTaskWindow.watchProjectedAppRegion(8, "player", full, null, { reads < 5 },
            onChange = { updates += it; it }, previousSize = cardSize,
            onRetiredBounds = { _, _ -> error("no stable former window") }) { cmd ->
            ExecResult(0, when {
                cmd.startsWith("dumpsys window") -> when (++reads) {
                    1 -> appWindow(8, "[0,0][732,628]")
                    2 -> appWindow(8, "[0,0][732,628]").replace("abcd", "beef")
                    else -> appWindow(8, "[0,0][2708,800]")
                }
                cmd.startsWith("dumpsys input") -> {
                    assertTrue(reads > 2)
                    "displayId=8, frame=[0,0][1896,560], globalScale=1"
                }
                else -> error(cmd)
            }, "")
        }
        assertEquals(listOf(ProjectionRegion(0, 0, 1896, 560)), updates)
    }

    @Test fun delayedBoundsCannotResizeAReplacedOrMovedTaskOrAClosedPane() = runTest {
        val live = lunaStack.replace("displayId=8", "displayId=8 mWindowingMode=freeform")
        for (stack in listOf(live.replace("displayId=8", "displayId=0"), live.replace("taskId=31", "taskId=32"),
            live.replace("freeform", "fullscreen"), live.replace("732,628", "2708,800"), live + "\n" + stacks(8),
            live.replace("ComponentInfo{com.luna.music", "ComponentInfo{other"), live)) {
            var active = true
            assertFalse(MediaTaskWindow.restorePaneBounds(8, "com.luna.music", PhoneProjectionSize(2708, 800, 213),
                31, "[0,0][732,628]", { active }) { cmd ->
                assertEquals("am stack list", cmd)
                if (stack == live) active = false
                ExecResult(0, stack, "")
            })
        }
    }

    @Test fun fullscreenWaitsForTheSameTaskAndDelayedBoundsWithoutRepeatingTheResize() = runTest {
        var reads = 0
        var resizes = 0
        var modes = 0
        assertTrue(MediaTaskWindow.expand(8, "com.luna.music", 2708, 800, { true }) { cmd ->
            ExecResult(0, when (cmd) {
                "am stack list" -> when (++reads) {
                    1, 3, 4 -> lunaStack
                    2, 5 -> lunaStack.replace("visible=true", "visible=false")
                    else -> lunaStack.replace("732,628", "2708,800")
                }
                "wm set-display-windowing-mode -d 8 5" -> { modes++; "" }
                "am task resize 31 0 0 2708 800" -> { resizes++; "" }
                "wm get-display-windowing-mode -d 8" -> "windowing mode=freeform"
                else -> error(cmd)
            }, "")
        })
        assertEquals(1, modes)
        assertEquals(1, resizes)
    }

    @Test fun fullscreenSidebarsCanBeFittedAfterTheSystemRestoresAPortraitWindow() = runTest {
        val full = PhoneProjectionSize(2708, 800, 213)
        val bars = ProjectionRegion(1026, 0, 1682, 800)
        var modes = 0
        val state = MediaCardWindowState()
        val region = state.fitPlayerCard(8, "com.luna.music", full, bars, { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> lunaStack.replace("732,628", "2708,800")
                cmd == "wm set-display-windowing-mode -d 8 5" -> { modes++; "" }
                cmd == "wm get-display-windowing-mode -d 8" -> "windowing mode=freeform"
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][2708,800]").replace("player", "com.luna.music")
                cmd.startsWith("dumpsys input") -> "displayId=8, frame=[0,0][1896,560],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(1, modes)
        assertEquals(ProjectionRegion(0, 0, 1896, 560), region)
    }

    @Test fun initialMeasurementRejectsClippedOldWindowEvenWhenItsInputMatchesTheNewAspect() = runTest {
        var reads = 0
        val result = MediaTaskWindow.projectedAppRegion(8, "player", cardSize, { true }, resizingPlayer = true,
            previousSize = PhoneProjectionSize(2708, 800, 213)) { cmd ->
            ExecResult(0, when {
                cmd.startsWith("dumpsys window") -> appWindow(8, if (++reads <= 2) "[866,166][3574,966]" else "[0,0][732,628]")
                cmd.startsWith("dumpsys input") -> if (reads <= 2) "displayId=8, frame=[0,0][732,628],"
                    else "displayId=8, frame=[0,0][512,440],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 512, 440), result)
        assertEquals(4, reads)
    }

    @Test fun rapidSwitchWaitsPastBothTheAnimationAndThePriorCardCrop() = runTest {
        val old = ProjectionRegion(0, 28, 317, 138)
        val full = PhoneProjectionSize(2708, 800, 213)
        for (size in listOf(full, PhoneProjectionSize(1108, 384, 170))) {
            val expanding = size == full
            var reads = 0
            val region = MediaTaskWindow.projectedAppRegion(8, "player", size, { true },
                resizingPlayer = true, retiredRegion = old.takeIf { expanding }) { cmd ->
                ExecResult(0, when {
                    cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][${size.width},${size.height}]")
                    cmd.startsWith("dumpsys input") -> when {
                        ++reads <= 2 -> "displayId=8, frame=[0,28][317,138],"
                        reads <= 4 || !expanding -> "displayId=8, frame=[0,0][776,269],"
                        else -> "displayId=8, frame=[0,0][1896,560],"
                    }
                    else -> error(cmd)
                }, "")
            }
            assertEquals(if (expanding) ProjectionRegion(0, 0, 1896, 560) else ProjectionRegion(0, 0, 776, 269), region)
        }
    }

    @Test fun expandingCardWaitsForFreshInputBoundsEvenIfOldBoundsLookStable() = runTest {
        val old = ProjectionRegion(0, 0, 776, 269)
        val size = PhoneProjectionSize(2708, 800, 213)
        var reads = 0
        val region = MediaTaskWindow.projectedAppRegion(8, "player", size, { true }, retiredRegion = old) { cmd ->
            ExecResult(0, when {
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][2708,800]")
                cmd.startsWith("dumpsys input") -> if (++reads <= 3) "displayId=8, frame=[0,0][776,269],"
                    else "displayId=8, frame=[0,0][1896,560],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(5, reads)
        assertEquals(ProjectionRegion(0, 0, 1896, 560), region)
        val fit = requireNotNull(MediaCardProjection.WindowViewport(size, region, false).fitRegion(2708, 800))
        assertTrue(fit.width >= 2707 && fit.height >= 799)
        assertEquals(948, requireNotNull(region).sourceX(1354f - fit.left, fit.width))
        assertEquals(280, region.sourceY(400f - fit.top, fit.height))
    }

    @Test fun interruptedExpansionDoesNotTreatPendingResetAsConfirmedFreeform() = runTest {
        val state = MediaCardWindowState().apply { needsFullscreenReset = true }
        var mode = "fullscreen"
        var changes = 0
        val result = state.fitPlayerCard(8, "com.luna.music", cardSize, null, { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> lunaStack.replace("displayId=8", "displayId=8 mWindowingMode=$mode")
                cmd == "wm set-display-windowing-mode -d 8 5" -> { changes++; mode = "freeform"; "" }
                cmd == "wm get-display-windowing-mode -d 8" -> "windowing mode=$mode"
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][732,628]").replace("player", "com.luna.music")
                cmd.startsWith("dumpsys input") -> if (mode == "freeform") "displayId=8, frame=[0,0][512,440],"
                    else "displayId=8, frame=[109,0][624,628],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(1, changes)
        assertEquals(ProjectionRegion(0, 0, 512, 440), result)
    }

    @Test fun paneChangeCannotConfirmAnAppWithAnotherPackageOnTop() = runTest {
        val other = lunaStack.replace("ComponentInfo{com.luna.music/", "ComponentInfo{other/")
        assertFalse(MediaTaskWindow.confirmLaunch(8, "com.luna.music", { true }, readStacks = { other }) {
            fail("Must not resize another app")
        })
        var stacks = lunaStack
        assertFalse(MediaTaskWindow.confirmLaunch(8, "com.luna.music", { true }, readStacks = { stacks }) {
            stacks = other
        })
    }

    @Test fun returningWhilePlayerIsStartingWaitsForExclusiveOwnership() = runTest {
        for (cancel in listOf(false, true)) {
            val state = MediaCardWindowState().apply { needsFullscreenReset = true }
            var reads = 0
            var changes = 0
            var owned = false
            val result = state.fitPlayerCard(8, "com.luna.music", cardSize, null,
                { !cancel || reads < 3 }, onOwned = { owned = true }) { cmd ->
                ExecResult(0, when {
                    cmd == "am stack list" -> when (++reads) {
                        1 -> ""
                        2 -> lunaStack.replace("visible=true", "visible=false")
                        3 -> lunaStack + "\n" + stacks(8)
                        else -> lunaStack.replace("732,628", "2718,800")
                    }
                    cmd == "am task resize 31 0 0 732 628" -> { changes++; "" }
                    cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][732,628]").replace("player", "com.luna.music")
                    cmd.startsWith("dumpsys input") -> "displayId=8, frame=[0,0][732,628], globalScale=1"
                    else -> error(cmd)
                }, "")
            }
            assertEquals(!cancel, owned)
            assertEquals(if (cancel) 0 else 1, changes)
            assertEquals(if (cancel) null else ProjectionRegion(0, 0, 732, 628), result)
        }
    }

    @Test fun shortVideoCardFitsOnlyTheAppWindowAndRestoresFullscreenMode() = runTest {
        for (pkg in ShortVideoApps.packages) {
            val state = MediaCardWindowState()
            var mode = "fullscreen"
            suspend fun shell(cmd: String) = ExecResult(0, when (cmd) {
                "am stack list" -> lunaStack.replace("com.luna.music", pkg)
                "wm set-display-windowing-mode -d 8 5" -> { mode = "freeform"; "" }
                "wm set-display-windowing-mode -d 8 1" -> { mode = "fullscreen"; "" }
                "wm get-display-windowing-mode -d 8" -> "windowing mode=$mode"
                "dumpsys window '$pkg'" -> appWindow(8, "[0,0][732,628]").replace("player", pkg)
                "dumpsys input | grep -F 'name=abcd $pkg/'" -> "displayId=8, frame=[0,0][732,628], globalScale=1"
                else -> error(cmd)
            }, "")
            assertEquals(ProjectionRegion(0, 0, 732, 628),
                state.fitPlayerCard(8, pkg, cardSize, narrowPlayer, { true }, exec = ::shell))
            assertEquals("freeform", mode)
            assertTrue(state.collapse(8, ::shell))
            assertEquals("fullscreen", mode)
            for (id in listOf(0, 8)) {
                val frame = if (id == 0) narrowPlayer else ProjectionRegion(0, 0, 732, 628)
                assertEquals(frame, state.fitPlayerCard(id, pkg, cardSize, frame, { true }) { error(it) })
            }
        }
    }

    @Test fun centeredPlayerUsesOnlyItsOwnDisplayAndRechecksRealInputBounds() = runTest {
        val state = MediaCardWindowState()
        val commands = mutableListOf<String>()
        val result = state.fitPlayerCard(8, "com.luna.music", cardSize, narrowPlayer, { true }) { cmd ->
            commands += cmd
            ExecResult(0, when {
                cmd == "am stack list" -> if (commands.size == 1) lunaStack else
                    lunaStack.replace("732,628", "2718,800")
                cmd == "am task resize 31 0 0 732 628" -> ""
                cmd == "wm set-display-windowing-mode -d 8 5" -> ""
                cmd == "wm get-display-windowing-mode -d 8" -> "windowing mode=freeform"
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][732,628]").replace("player", "com.luna.music")
                cmd.startsWith("dumpsys input") -> "displayId=8, frame=[0,0][732,628], globalScale=1"
                else -> error(cmd)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 732, 628), result)
        assertEquals(2, commands.count { it.startsWith("dumpsys input") })
        assertTrue(state.needsFullscreenReset)
        assertEquals(1, commands.count { it.startsWith("am task resize") })
    }

    @Test fun scaledFreeformPlayerUsesCompositorPixelsForDrawingAndTouch() = runTest {
        val state = MediaCardWindowState()
        var frames = 0
        val region = state.fitPlayerCard(8, "com.luna.music", cardSize, ProjectionRegion(76, 0, 437, 440), { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> lunaStack
                cmd == "wm set-display-windowing-mode -d 8 5" -> ""
                cmd == "wm get-display-windowing-mode -d 8" -> "windowing mode=freeform"
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][732,628]").replace("player", "com.luna.music")
                cmd.startsWith("dumpsys input") -> if (++frames < 4) "displayId=8, frame=[76,0][437,440], globalScale=1"
                    else "displayId=8, frame=[0,0][512,440], globalScale=1"
                else -> error(cmd)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 512, 440), region)
        val fitted = MediaCardProjection.WindowViewport(cardSize, region, true).fitRegion(732, 628)!!
        assertEquals(256, requireNotNull(region).sourceX(366f - fitted.left, fitted.width))
        assertTrue(requireNotNull(region).sourceY(314f - fitted.top, fitted.height) in 219..220)
    }

    @Test fun returningFromExpandedPlayerOnlyResizesTheOwnedTask() = runTest {
        val state = MediaCardWindowState().apply { needsFullscreenReset = true }
        assertTrue(state.reusePlayerMode(true, true, cardSize))
        assertFalse(state.reusePlayerMode(false, true, cardSize))
        assertFalse(state.reusePlayerMode(true, false, cardSize))
        val actual = state.fitPlayerCard(8, "com.luna.music", cardSize, null, { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> lunaStack.replace("732,628", "2718,800")
                cmd == "am task resize 31 0 0 732 628" -> ""
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][732,628]").replace("player", "com.luna.music")
                cmd.startsWith("dumpsys input") -> "displayId=8, frame=[0,0][732,628], globalScale=1"
                else -> error(cmd)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 732, 628), actual)
    }

    @Test fun changedTaskAfterWindowModeSwitchNeverReceivesOldResize() = runTest {
        var reads = 0
        val state = MediaCardWindowState()
        val result = state.fitPlayerCard(8, "com.luna.music", cardSize, narrowPlayer, { true }) { cmd ->
            ExecResult(0, when (cmd) {
                "am stack list" -> if (++reads == 1) lunaStack else
                    lunaStack.replace("taskId=31", "taskId=99").replace("732,628", "2718,800")
                "wm set-display-windowing-mode -d 8 5", "wm set-display-windowing-mode -d 8 1" -> ""
                "wm get-display-windowing-mode -d 8" -> if (reads == 1) "windowing mode=freeform" else "windowing mode=fullscreen"
                "dumpsys window 'com.luna.music'" -> ""
                else -> error(cmd)
            }, "")
        }
        assertEquals(narrowPlayer, result)
        assertFalse(state.needsFullscreenReset)
        assertEquals(2, reads)
    }

    @Test fun staleOrSharedPlayerCannotChangeWindowMode() = runTest {
        for (stacks in listOf(lunaStack, lunaStack.replace("displayId=8", "displayId=0"),
                lunaStack + "\n" + stacks(8))) {
            var active = true
            val result = MediaCardWindowState().fitPlayerCard(8, "com.luna.music", cardSize, narrowPlayer,
                { active }) { cmd ->
                assertEquals("am stack list", cmd)
                if (stacks == lunaStack) active = false
                ExecResult(0, stacks, "")
            }
            assertEquals(narrowPlayer, result)
        }
        assertFalse(ProjectionRegion(0, 0, 732, 628).hasPlayerSideBars(cardSize))
        assertFalse(ProjectionRegion(0, 0, 515, 628).hasPlayerSideBars(cardSize))
        assertFalse(ProjectionRegion(109, 30, 624, 598).hasPlayerSideBars(cardSize))
        assertFalse(narrowPlayer.hasPlayerSideBars(cardSize.copy(width = 515)))
    }

    @Test fun tabletTouchCanStartBeforeTheSecondPaneExists() {
        val tablet = PhoneProjectionSize(3584, 1800, 400)
        val left = appWindow(8, "[0,0][1075,1800]")
        val right = appWindow(8, "[1075,0][3584,1800]").replace("abcd", "cdef")
        val launcher = appWindow(8, "[0,0][3584,1800]")
        fun usable(windows: String) = MediaTaskWindow.hasUsableTabletWindow(windows, 8, "player", tablet)
        assertTrue(usable(launcher))
        assertTrue(usable(left))
        assertTrue(usable("$left\n$right"))
        assertFalse(usable(launcher.replace("mDisplayId=8", "mDisplayId=9")))
        assertFalse(usable(launcher.replace("isVisible=true", "isVisible=false")))
        assertFalse(usable(launcher.replace("ty=BASE_APPLICATION", "ty=APPLICATION_STARTING")))
        assertFalse(usable(appWindow(8, "[3584,0][4659,1800]")))
        assertFalse(usable(appWindow(8, "[0,0][0,1800]")))
        assertFalse(usable(appWindow(8, "[1055,0][2530,1800]")))
        assertFalse(usable(appWindow(8, "[0,0][1075,220]")))
        assertFalse(usable(appWindow(8, "[0,0][12,1800]")))
    }

    @Test fun musicCardUsesTheStableInputRegionOfItsOwnVisibleAppWindow() = runTest {
        val size = PhoneProjectionSize(450, 690, 200)
        var inputReads = 0
        val crop = MediaTaskWindow.projectedAppRegion(8, "player", size, { true }) { command ->
            ExecResult(0, when (command) {
                "dumpsys window 'player'" -> appWindow(0, "[0,0][450,690]") + "\n" +
                    appWindow(8, "[45,25][405,665]").replace("abcd", "cdef")
                "dumpsys input | grep -F 'name=cdef player/'" -> {
                    val frame = if (++inputReads == 1) "[0,0][450,690]" else "[45,25][405,665]"
                    "name=cdef player/.UI, id=41, displayId=8, frame=$frame, globalScale=1"
                }
                else -> error(command)
            }, "")
        }
        assertEquals(ProjectionRegion(45, 25, 405, 665), crop)
        assertEquals(3, inputReads)
    }

    @Test fun musicCardDiscardsBoundsWhenTheSurfaceIsRetiredDuringTheirRead() = runTest {
        var active = true
        assertNull(MediaTaskWindow.projectedAppRegion(8, "player", PhoneProjectionSize(450, 690, 200), { active }) { command ->
            assertEquals("dumpsys window 'player'", command)
            active = false
            ExecResult(0, appWindow(8, "[0,0][450,690]"), "")
        })
    }

    @Test fun attachedMusicCardAdoptsLateStableBoundsAndDropsReadFromRetiredSurface() = runTest {
        val size = PhoneProjectionSize(450, 690, 200)
        val original = ProjectionRegion(0, 0, 450, 690)
        val updated = mutableListOf<ProjectionRegion>()
        var reads = 0
        var active = true
        MediaTaskWindow.watchProjectedAppRegion(8, "player", size, original, { active }, { updated += it; it }) { command ->
            val result = when (command) {
                "dumpsys window 'player'" -> appWindow(8, "[0,0][450,690]")
                "dumpsys input | grep -F 'name=abcd player/'" -> {
                    val frame = when (++reads) {
                        1 -> "[0,0][450,690]"
                        2 -> "[25,0][425,690]"
                        3, 4 -> "[45,25][405,665]"
                        5 -> "[0,0][450,690]"
                        6 -> { active = false; "[0,0][450,690]" }
                        else -> error("read after pane was replaced")
                    }
                    "name=abcd player/.UI, id=41, displayId=8, frame=$frame, globalScale=1"
                }
                else -> error(command)
            }
            ExecResult(0, result, "")
        }
        assertEquals(listOf(ProjectionRegion(45, 25, 405, 665)), updated)
        assertEquals(6, reads)
    }

    @Test fun tabletReadinessUsesOnlyTheCurrentProjectionAndStillTimesOutWithoutAWindow() = runTest {
        val tablet = PhoneProjectionSize.WECHAT_TABLET
        val left = appWindow(8, "[0,0][1075,1800]")
        var reads = 0
        assertTrue(MediaTaskWindow.awaitUsableTabletWindow(8, "player", tablet, { true }) {
            assertEquals("dumpsys window 'player'", it)
            reads++
            ExecResult(0, left, "")
        })
        assertEquals(1, reads)

        var current = true
        assertFalse(MediaTaskWindow.awaitUsableTabletWindow(8, "player", tablet, { current }) {
            current = false
            reads++
            ExecResult(0, left, "")
        })
        assertEquals(2, reads)

        reads = 0
        assertFalse(MediaTaskWindow.awaitUsableTabletWindow(8, "player", tablet, { true }) {
            reads++
            ExecResult(0, appWindow(9, "[0,0][3584,1800]"), "")
        })
        assertEquals(6, reads)
    }

    @Test fun tabletReadinessRetriesLetterboxedCompatibilityWindowThenFallsBack() = runTest {
        val tablet = PhoneProjectionSize.WECHAT_TABLET
        val portrait = appWindow(8, "[1055,0][2530,1800]")
        val leftPane = appWindow(8, "[0,12][1075,1788]")
        var reads = 0
        assertTrue(MediaTaskWindow.awaitUsableTabletWindow(8, "player", tablet, { true }) {
            ExecResult(0, if (++reads == 1) portrait else leftPane, "")
        })
        assertEquals(2, reads)

        reads = 0
        assertFalse(MediaTaskWindow.awaitUsableTabletWindow(8, "player", tablet, { true }) {
            reads++
            ExecResult(0, portrait, "")
        })
        assertEquals(6, reads)
    }

    @Test fun expandedAppWaitsForItsRealWindowAfterResizingTheProjectionTask() = runTest {
        val commands = mutableListOf<String>()
        var windowReads = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { true }) { command ->
            commands += command
            ExecResult(0, when (command) {
                "am stack list" -> stacks(0).replace("taskId=31", "taskId=13") + "\n" + stacks(8)
                "am task resize 31 0 0 2691 800" -> ""
                "dumpsys window 'player'" -> when (++windowReads) {
                    1 -> appWindow(8, "[1018,0][1674,800]")
                    2 -> appWindow(0, "[0,0][2691,800]") + "\n" + appWindow(8, "[0,0][2691,800]", false)
                    else -> appWindow(8, "[0,0][2691,800]")
                }
                "dumpsys input | grep -F 'name=abcd player/'" -> """
                    1: name=abcd player/player.UI, id=41, displayId=0, inputConfig=0x0, alpha=1, frame=[0,0][2691,800], globalScale=1
                    2: name=abcd player/player.UI, id=42, displayId=8, inputConfig=0x0, alpha=1, frame=[0,0][1884,560], globalScale=1
                """.trimIndent()
                else -> error(command)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 1884, 560), region)
        assertEquals(1883, region?.sourceX(2690f, 2691))
        assertEquals(559, region?.sourceY(799f, 800))
        assertTrue(windowReads >= 3)
        assertEquals(listOf("am task resize 31 0 0 2691 800"), commands.filter { it.startsWith("am task resize") })
    }

    @Test fun expandedAppKeepsAStableCompatibilityCropAfterWaitingOutAnimation() = runTest {
        var reads = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "player", 2708, 800, { true }) { cmd ->
            ExecResult(0, when {
                cmd == "am stack list" -> stacks(8)
                cmd.startsWith("am task resize") -> ""
                cmd.startsWith("dumpsys window") -> appWindow(8, "[0,0][2708,800]")
                cmd.startsWith("dumpsys input") -> if (++reads <= 2) "displayId=8, frame=[0,28][317,138],"
                    else "displayId=8, frame=[400,0][2308,800],"
                else -> error(cmd)
            }, "")
        }
        assertEquals(ProjectionRegion(400, 0, 2308, 800), region)
    }

    @Test fun expandedAppToleratesSlowColdStartBeyondPreviousEightAttempts() = runTest {
        var windowReads = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "ru.yandex.yandexnavi", 1289, 540, { true }) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> stacks(8).replace("player", "ru.yandex.yandexnavi")
                "am task resize 31 0 0 1289 540" -> ""
                "dumpsys window 'ru.yandex.yandexnavi'" -> if (++windowReads < 12) "" else
                    appWindow(8, "[0,0][1289,540]").replace("player", "ru.yandex.yandexnavi")
                "dumpsys input | grep -F 'name=abcd ru.yandex.yandexnavi/'" ->
                    "name=abcd ru.yandex.yandexnavi/ru.yandex.yandexnavi.core.NavigatorActivity, id=42, displayId=8, frame=[0,0][1289,540], globalScale=1"
                else -> error(command)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 1289, 540), region)
        assertEquals(13, windowReads)
    }

    @Test fun expandedAppWaitsForTaskOnTargetDisplayBeforeResizing() = runTest {
        var reads = 0
        var resizes = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "player", 1289, 540, { true }) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> if (++reads < 4) stacks(0) else stacks(8)
                "am task resize 31 0 0 1289 540" -> { assertEquals(4, reads); resizes++; "" }
                "dumpsys window 'player'" -> appWindow(8, "[0,0][1289,540]")
                "dumpsys input | grep -F 'name=abcd player/'" ->
                    "name=abcd player/player.UI, id=42, displayId=8, frame=[0,0][1289,540], globalScale=1"
                else -> error(command)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 1289, 540), region)
        assertEquals(1, resizes)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun slowTaskAndWindowShareOneTimeoutIncludingShellTime() = runTest {
        val commands = mutableListOf<String>()
        assertNull(MediaTaskWindow.resizeExpandedApp(8, "player", 1289, 540, { true }) { command ->
            commands += command
            kotlinx.coroutines.delay(3_000)
            ExecResult(0, stacks(8).replace("[0,0][1,1]", "[0,0][1289,540]"), "")
        })
        assertEquals(listOf("am stack list", "dumpsys window 'player'"), commands)
        assertEquals(5_500L, testScheduler.currentTime)
    }

    @Test fun aRetiredProjectionNeverResizesATaskReturnedByTheOldRead() = runTest {
        var current = true
        assertNull(MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { current }) { command ->
            assertEquals("am stack list", command)
            current = false
            ExecResult(0, stacks(8), "")
        })
    }

    @Test fun expandedAppReappliesBoundsWhenTheRunningTaskReturnsToPortrait() = runTest {
        val landscape = "[0,0][2691,800]"
        val portrait = "[344,144][1552,2076]"
        var windowReads = 0
        var stackReads = 0
        var resizes = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { true }) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> {
                    val bounds = if (++stackReads == 1) landscape else portrait
                    stacks(0).replace("taskId=31", "taskId=13") + "\n" + stacks(8).replace("[0,0][1,1]", bounds)
                }
                "am task resize 31 0 0 2691 800" -> { resizes++; "" }
                "dumpsys window 'player'" -> appWindow(8, if (++windowReads == 1 || resizes > 0) landscape else portrait)
                "dumpsys input | grep -F 'name=abcd player/'" ->
                    "name=abcd player/player.UI, id=42, displayId=8, frame=[0,0][1884,560], globalScale=1"
                else -> error(command)
            }, "")
        }
        assertEquals(ProjectionRegion(0, 0, 1884, 560), region)
        assertEquals(1, resizes)
        assertEquals(2, stackReads)
    }

    @Test fun lostResizeReplyPollsWindowAndInputWithoutResubmittingColdOrWarmWrites() = runTest {
        val landscape = "[0,0][2691,800]"
        val portrait = "[344,144][1552,2076]"
        for (warm in listOf(false, true)) {
            var resizes = 0
            var reads = 0
            var inputs = 0
            val region = MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { true }) { command ->
                when (command) {
                    "am stack list" -> ExecResult(0, stacks(8).replace("[0,0][1,1]", if (warm) landscape else portrait), "")
                    "am task resize 31 0 0 2691 800" -> {
                        resizes++
                        ExecResult(if (warm) 124 else -1, "", "timeout", unconfirmed = true)
                    }
                    "dumpsys window 'player'" -> ExecResult(0, appWindow(8, if (++reads <= 5) portrait else landscape), "")
                    "dumpsys input | grep -F 'name=abcd player/'" -> {
                        inputs++
                        ExecResult(0, "name=abcd player/player.UI, id=42, displayId=8, frame=[0,0][1884,560], globalScale=1", "")
                    }
                    else -> error(command)
                }
            }
            assertEquals(ProjectionRegion(0, 0, 1884, 560), region)
            assertEquals(1, resizes)
            assertEquals(2, inputs)
        }
    }

    @Test fun expandedResizeRejectsAReplacementRootEvenIfTheTaskIdIsReused() = runTest {
        val landscape = "[0,0][2691,800]"
        var stackReads = 0
        assertNull(MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { true }) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> if (++stackReads == 1) stacks(8).replace("[0,0][1,1]", landscape)
                    else stacks(8).replace("id=42", "id=53")
                "dumpsys window 'player'" -> appWindow(8, "[344,144][1552,2076]")
                else -> error("old resize $command")
            }, "")
        })
        assertEquals(2, stackReads)
    }

    @Test fun lateModeReplyOrChangedTaskCannotResizeAReplacementPane() = runTest {
        for (retired in listOf(true, false)) {
            var active = true
            var reads = 0
            assertFalse(MediaTaskWindow.expand(8, "player", 2691, 800, { active }) { command ->
                ExecResult(0, when (command) {
                    "am stack list" -> if (++reads == 1) stacks(8) else stacks(8).replace("taskId=31", "taskId=53")
                    "wm set-display-windowing-mode -d 8 5" -> { active = !retired; "" }
                    else -> error("late write $command")
                }, "")
            })
            assertEquals(if (retired) 1 else 2, reads)
        }
    }

    @Test fun aRetiredProjectionNeverIssuesASecondResize() = runTest {
        var current = true
        var stackReads = 0
        val region = MediaTaskWindow.resizeExpandedApp(8, "player", 2691, 800, { current }) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> if (++stackReads == 1) {
                    stacks(8).replace("[0,0][1,1]", "[0,0][2691,800]")
                } else {
                    current = false
                    stacks(8)
                }
                "dumpsys window 'player'" -> appWindow(8, "[344,144][1552,2076]")
                else -> error(command)
            }, "")
        }
        assertNull(region)
        assertEquals(2, stackReads)
    }

    @Test fun retryingAnExitedAppNeverMovesAnExistingTaskOrRestartsARetiredProjection() = runTest {
        assertTrue(MediaTaskWindow.canRetryExitedApp("player", { true }) { emptyList() })
        assertFalse(MediaTaskWindow.canRetryExitedApp("player", { true }) { original })
        assertFalse(MediaTaskWindow.canRetryExitedApp("player", { true }) { null })
        var current = true
        assertFalse(MediaTaskWindow.canRetryExitedApp("player", { current }) {
            current = false
            emptyList()
        })
    }

    @Test fun customExpansionWaitsForLandscapeFullscreenOnItsOwnDisplay() = runTest {
        val portrait = stacks(8).replace("[1,1]", "[800,1200]")
        val landscape = portrait.replace("[800,1200]", "[2523,800]")
        val replies = ArrayDeque(listOf(
            landscape.replace("displayId=8", "displayId=0"),
            portrait,
            landscape.replace("displayId=8", "displayId=8\n configuration={mWindowingMode=freeform}"),
            landscape,
        ))
        assertTrue(MediaTaskWindow.awaitLandscapeFullscreen(8, "player", 2523, 800, { true }) {
            assertEquals("am stack list", it)
            ExecResult(0, replies.removeFirst(), "")
        })
        assertTrue(replies.isEmpty())
    }

    @Test fun customExpansionRejectsPortraitAndStopsPollingWhenSuperseded() = runTest {
        var attempts = 0
        assertFalse(MediaTaskWindow.awaitLandscapeFullscreen(8, "player", 2523, 800, { attempts < 2 }) {
            attempts++
            ExecResult(0, stacks(8).replace("[1,1]", "[800,1200]"), "")
        })
        assertEquals(2, attempts)
    }

    @Test fun aNarrowLandscapeTaskDoesNotCountAsTheExpandedWindow() = runTest {
        assertFalse(MediaTaskWindow.awaitLandscapeFullscreen(8, "player", 2523, 800, { true }) {
            ExecResult(0, stacks(8).replace("[1,1]", "[930,800]"), "")
        })
    }

    @Test fun handoffChecksRestoredWindowWithoutIssuingCommandsOnThePhoneDisplay() = runTest {
        val fullscreen = stacks(0).replace("displayId=0", "displayId=0\n configuration={mWindowingMode=fullscreen}")
        val portrait = fullscreen.replace("[1,1]", "[800,1200]")
        val previous = MediaTaskWindow.tasks(portrait)
        var moved = false
        val reports = mutableListOf<String>()
        assertTrue(MediaTaskWindow.restoreBeforeRelease(
            8, "player", previous, false, null, false, reportWindow = { reports += it },
        ) {
            when (it) {
                "am stack list" -> ExecResult(0, if (moved) {
                    fullscreen.replace("mWindowingMode=fullscreen", "mWindowingMode=freeform")
                } else stacks(8), "")
                "am display move-stack 42 0" -> { moved = true; ExecResult(0, "", "") }
                else -> error(it)
            }
        })
        assertTrue(reports.single().contains("fullscreen->freeform"))
    }

    @Test fun requiredStackInspectionRejectsFailedOrUnrecognizedResponses() = runBlocking {
        for (reply in listOf(ExecResult(1, "", "failed"), ExecResult(0, "", ""),
            ExecResult(0, "unsupported", ""), ExecResult(0, "RootTask id=42 displayId=8\n taskId=31: incomplete", ""))) {
            assertFalse(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false) { reply })
        }
    }

    @Test fun requiredMoveAndRemovalWaitForVisibleDeliveryEvenAfterSuccessfulExit() = runBlocking {
        for (close in listOf(false, true)) {
            for (exit in listOf(0, 1)) {
                assertFalse(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, close) {
                    if (it == "am stack list") ExecResult(0, stacks(8), "") else ExecResult(exit, "", "")
                })
            }
        }
    }

    @Test fun retriesKeepTheExpectedTaskDestinationAcrossAReadbackFailure() = runBlocking {
        val expected = mutableMapOf<Int, Int?>()
        var current = stacks(8)
        suspend fun attempt() = MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false, expected) {
            when (it) {
                "am stack list" -> ExecResult(0, current, "")
                "am display move-stack 42 2" -> { current = ""; ExecResult(0, "", "") }
                else -> error(it)
            }
        }
        assertFalse(attempt())
        current = stacks(8).replace("player/.UI", "unknown")
        assertFalse(attempt())
        // The user or system subsequently moved the task elsewhere. Cleanup may retire the
        // old display after consecutive observations there, without touching the other display.
        current = stacks(0)
        assertTrue(attempt())
    }

    @Test fun mixedRootsUseAndroidDisplayRemovalWithoutClosingAnotherApplicationsTask() = runBlocking {
        val mixed = stacks(8) + "\n taskId=44: other/.UI bounds=[0,0][1,1] visible=true"
        for (close in listOf(false, true)) {
            assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, close) {
                assertEquals("am stack list", it)
                ExecResult(0, mixed, "")
            })
        }
    }

    @Test fun anOriginallyUnnamedTaskIsStillRestoredById() {
        val previous = original.map { it.copy(packageName = "") }
        assertEquals(listOf("am display move-stack 42 2"),
            MediaTaskWindow.releaseCommands(previous, MediaTaskWindow.tasks(stacks(8)), 8, "player"))
    }

    @Test fun unsupportedWindowCommandsAllowConfirmedTaskHandoff() = runBlocking {
        var moved = false
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, true, false, false) {
            when (it) {
                "am stack list" -> ExecResult(0, stacks(if (moved) 2 else 8), "")
                "am display move-stack 42 2" -> { moved = true; ExecResult(0, "", "") }
                else -> ExecResult(1, "", "unknown wm command")
            }
        })
        assertTrue(moved)
    }

    @Test fun onlyVerifiedPhonePlayerCanRelyOnDisplayRemovalForReturn() = runTest {
        val pkg = "com.luna.music"
        for (case in listOf("phone", "explicit", "idle", "foreign", "shared")) {
            val source = if (case == "idle") 2 else 0
            fun stack(display: Int) = lunaStack.replace("displayId=8", "displayId=$display mWindowingMode=fullscreen")
            val original = MediaTaskWindow.tasks(stack(source))
            var moved = false
            val reports = mutableListOf<String>()
            assertTrue(MediaTaskWindow.restoreBeforeRelease(8, pkg, original, true, null, false,
                systemReturn = case != "explicit", keepNewTasksOnDisplay = true, reportWindow = { reports += it }) { cmd ->
                ExecResult(0, when (cmd) {
                    "wm set-display-windowing-mode -d 8 1" -> ""
                    "wm get-display-windowing-mode -d 8" -> "windowing mode=fullscreen"
                    "am stack list" -> when {
                        moved -> stack(source)
                        case == "shared" -> stack(8) + "\n" + stacks(8).replace("id=42", "id=73").replace("taskId=31", "taskId=90")
                        case == "foreign" -> stack(8).replace("ComponentInfo{com.luna.music", "ComponentInfo{other")
                        else -> stack(8)
                    }
                    "am display move-stack 42 $source" -> { moved = true; "" }
                    else -> error(cmd)
                }, "")
            })
            assertEquals(case, case == "phone", reports.any { it.startsWith("return via") })
            assertEquals(case, case !in setOf("phone", "foreign"), moved)
        }
    }

    @Test fun customFreeformTaskReturnsBeforeItsProjectionDisplayChangesMode() = runTest {
        var moved = false
        assertTrue(MediaTaskWindow.restoreBeforeRelease(
            8, "player", original, true, false, false, moveTasksBeforeReset = true,
        ) { command ->
            ExecResult(0, when (command) {
                "am stack list" -> stacks(if (moved) 2 else 8)
                "am display move-stack 42 2" -> { moved = true; "" }
                "wm get-display-windowing-mode -d 8" -> "windowing mode=fullscreen"
                "wm get-ignore-orientation-request -d 8" -> "ignoreOrientationRequest false for displayId=8"
                else -> {
                    assertTrue("The app still occupied the projection display during $command", moved)
                    ""
                }
            }, "")
        })
    }

    @Test fun samePackageMustFinishItsHandoffBeforeAnotherSnapshot() {
        val handoffs = MediaCardHandoffs()
        var alive = true
        val first = handoffs.tryAcquire("player")!!
        first.ownerAlive = { alive }
        repeat(100) { assertNull(handoffs.tryAcquire("player")) }
        assertNotNull(handoffs.tryAcquire("dialer"))
        alive = false
        val second = handoffs.tryAcquire("player")!!
        handoffs.finish("player", first)
        assertNull(handoffs.tryAcquire("player"))
        handoffs.finish("player", second)
        assertNotNull(handoffs.tryAcquire("player"))
    }

    @Test fun inFlightCleanupKeepsTheSamePackageBlockedEvenIfItsDisplayOwnerDies() = runTest {
        val handoffs = MediaCardHandoffs()
        val old = handoffs.tryAcquire("player")!!
        var alive = true
        old.ownerAlive = { alive }
        assertTrue(handoffs.cleanUp("player", old) {
            alive = false
            assertNull(handoffs.tryAcquire("player"))
            assertNotNull(handoffs.tryAcquire("map"))
            true
        })
        val reopened = handoffs.tryAcquire("player")!!
        assertTrue(handoffs.cleanUp("player", old) { error("retired cleanup ran after reopening") })
        assertNull(handoffs.tryAcquire("player"))
        handoffs.finish("player", reopened)
    }

    @Test fun restoresTasksBeforeReleasingTheirDisplay() = runTest {
        val events = mutableListOf<String>()
        val release = MediaCardRelease({ true }, {
            events += "task"
            true
        }, {
            events += "display"
            true
        })
        assertTrue(release.attempt())
        assertEquals(listOf("task", "display"), events)
    }

    @Test fun aSecondVisibleCardCanRequestHandoffFromAHiddenOwner() {
        val handoffs = MediaCardHandoffs()
        val first = handoffs.tryAcquire("dialer")!!
        var hidden = false
        first.retireIfHidden = { if (hidden) handoffs.finish("dialer", first) }
        assertNull(handoffs.tryAcquire("dialer"))
        hidden = true
        assertNull(handoffs.tryAcquire("dialer"))
        assertNotNull(handoffs.tryAcquire("dialer"))
    }

    @Test fun failedCollapseRetainsOnlyOutstandingWindowStateForDisplayCleanup() = runBlocking {
        for (failFullscreen in listOf(true, false)) {
            val window = MediaCardWindowState()
            window.needsFullscreenReset = true
            window.shortVideo = MediaTaskWindow.ExpandedShortVideo(true, false)
            assertFalse(window.collapse(8) { command ->
                if (!failFullscreen && command.contains("windowing-mode")) ExecResult(0, "windowing mode=fullscreen", "")
                else ExecResult(-1, "", "disconnected")
            })
            assertEquals(failFullscreen, window.needsFullscreenReset)
            assertEquals(false, window.shortVideo?.restoreIgnoreOrientation)
        }
    }

    @Test fun cleanupVerifiesDelayedWindowAndTaskChangesBeforeRetrying() = runTest {
        var modeWrites = 0
        var modeReads = 0
        var taskWrites = 0
        var taskReads = 0
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, true, null, false) { command ->
            when (command) {
                "wm set-display-windowing-mode -d 8 1" -> {
                    modeWrites++
                    ExecResult(-1, "", "timeout", unconfirmed = true)
                }
                "wm get-display-windowing-mode -d 8" -> {
                    val mode = if (++modeReads == 1) "freeform" else "fullscreen"
                    ExecResult(0, "display windowing mode=$mode for displayId=8", "")
                }
                "am stack list" -> ExecResult(0, stacks(if (++taskReads < 3) 8 else 2), "")
                "am display move-stack 42 2" -> {
                    taskWrites++
                    ExecResult(-1, "", "timeout", unconfirmed = true)
                }
                else -> error(command)
            }
        })
        assertEquals(1, modeWrites)
        assertEquals(2, modeReads)
        assertEquals(1, taskWrites)
        assertEquals(3, taskReads)
    }

    @Test fun cleanupRetriesOnlyReadWhileTheOriginalMoveIsPending() = runTest {
        var now = 0L
        var moved = false
        var writes = 0
        val guard = MediaTaskWindow.ReleaseGuard { now }
        val cleanup = MediaCardRelease({ true }, {
            MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false, guard = guard) { command ->
                when (command) {
                    "am stack list" -> ExecResult(0, stacks(if (moved) 2 else 8), "")
                    "am display move-stack 42 2" -> { writes++; ExecResult(-1, "", "timeout", unconfirmed = true) }
                    else -> error(command)
                }
            }
        }, { true })
        assertFalse(cleanup.attempt())
        now = 2_999L
        assertFalse(cleanup.attempt())
        moved = true
        assertTrue(cleanup.attempt())
        assertEquals(1, writes)
    }

    @Test fun unconfirmedRemovalCannotTargetReusedRootsOrBlockAnotherLease() = runTest {
        var now = 0L
        var current = stacks(8)
        var writes = 0
        val guard = MediaTaskWindow.ReleaseGuard { now }
        suspend fun attempt() = MediaTaskWindow.restoreBeforeRelease(
            8, "player", original, false, null, true, guard = guard,
        ) { command ->
            when (command) {
                "am stack list" -> ExecResult(0, current, "")
                "am stack remove 42" -> { writes++; ExecResult(124, "", "timeout", unconfirmed = true) }
                else -> error("replacement command $command")
            }
        }
        assertFalse(attempt())
        now = 3_000L
        current = stacks(8).replace("taskId=31", "taskId=77")
        assertFalse(attempt())
        assertTrue(MediaTaskWindow.ReleaseGuard { now }.mayWrite(MediaTaskWindow.tasks(current), 8))
        current = stacks(8).replace("id=42", "id=53")
        assertFalse(attempt())
        assertEquals(1, writes)
        current = stacks(8)
        assertFalse(attempt())
        assertEquals(2, writes)
    }

    @Test fun disconnectedWindowCleanupWaitsToMoveTheOriginalTaskBeforeReleasingTheDisplay() = runBlocking {
        val previous = listOf(MediaTaskWindow.Task(31, "", "player", 2, 20, true))
        var online = false
        var moved = false
        val commands = mutableListOf<String>()
        val cleanup = MediaCardRelease({ true }, {
            MediaTaskWindow.restoreBeforeRelease(8, "player", previous, true, false, false) { command ->
                commands += command
                if (!online) ExecResult(-1, "", "disconnected") else ExecResult(0, when (command) {
                    "wm get-display-windowing-mode -d 8" -> "display windowing mode=fullscreen"
                    "wm get-ignore-orientation-request -d 8" -> "ignoreOrientationRequest false for displayId=8"
                    "am stack list" -> stacks(if (moved) 2 else 8)
                    "am display move-stack 42 2" -> { moved = true; "" }
                    else -> ""
                }, "")
            }
        }, { commands += "release"; true })
        assertFalse(cleanup.attempt())
        assertEquals(listOf("wm set-display-windowing-mode -d 8 1"), commands)
        online = true
        commands.clear()
        assertTrue(cleanup.attempt())
        assertEquals(listOf(
            "wm set-display-windowing-mode -d 8 1", "wm get-display-windowing-mode -d 8",
            "wm set-ignore-orientation-request -d 8 false", "wm get-ignore-orientation-request -d 8",
            "am stack list", "am display move-stack 42 2", "am stack list", "release",
        ), commands)
    }

    @Test fun mediaDisplayCleanupSurvivesBrokerLossAndRetriesOnlyOutstandingWork() = runBlocking {
        var connected = false
        var released = false
        val events = mutableListOf<String>()
        val cleanup = MediaCardRelease(
            ownerAlive = { true },
            restore = { events += "restore"; connected },
            release = { events += "release original"; released },
        )
        assertFalse(cleanup.attempt())
        connected = true
        assertFalse(cleanup.attempt())
        released = true
        assertTrue(cleanup.attempt())
        assertEquals(listOf("restore", "restore", "release original", "release original"), events)
    }

    @Test fun deadDisplayOwnerRetiresCleanupWithoutTouchingAnotherService() = runBlocking {
        val cleanup = MediaCardRelease({ false }, { error("restored dead display") }, { error("released another display") })
        assertTrue(cleanup.attempt())
    }

    @Test fun expandedShortVideoReadsOrientationBeforeSettingItOnItsVirtualDisplay() = runBlocking {
        val commands = mutableListOf<String>()
        var ignored = false
        val prepared = MediaTaskWindow.prepareExpandedShortVideo(8) { command ->
            commands += command
            if (command == "wm set-ignore-orientation-request -d 8 true") ignored = true
            val output = when (command) {
                "wm get-ignore-orientation-request -d 8" -> "ignoreOrientationRequest $ignored for displayId=8"
                "wm get-display-windowing-mode -d 8" -> "display windowing mode=fullscreen for displayId=8"
                else -> ""
            }
            ExecResult(0, output, "")
        }
        assertTrue(prepared.ready)
        assertEquals(false, prepared.restoreIgnoreOrientation)
        assertEquals(listOf(
            "wm get-ignore-orientation-request -d 8",
            "wm set-ignore-orientation-request -d 8 true", "wm get-ignore-orientation-request -d 8",
            "wm set-display-windowing-mode -d 8 1", "wm get-display-windowing-mode -d 8",
        ), commands)
    }

    @Test fun expandedShortVideoLeavesAnExistingOrUnknownOrientationSettingAlone() = runBlocking {
        for ((readback, ready) in listOf("ignoreOrientationRequest true for displayId=8" to true, "" to false)) {
            val commands = mutableListOf<String>()
            val prepared = MediaTaskWindow.prepareExpandedShortVideo(8) {
                commands += it
                val output = if (it.startsWith("wm get-ignore")) readback else "display windowing mode=fullscreen for displayId=8"
                ExecResult(0, output, "")
            }
            assertEquals(ready, prepared.ready)
            assertNull(prepared.restoreIgnoreOrientation)
            assertFalse(commands.any { it.startsWith("wm set-ignore") })
        }
    }

    @Test fun orientationRestoreRequiresReadbackAndNeverChangesThePhoneDisplay() = runBlocking {
        assertFalse(MediaTaskWindow.setIgnoreOrientationRequest(0, false) { error("physical display") })
        assertFalse(MediaTaskWindow.setIgnoreOrientationRequest(8, false) {
            ExecResult(0, "ignoreOrientationRequest true for displayId=8", "")
        })
        assertTrue(MediaTaskWindow.setIgnoreOrientationRequest(8, false) {
            ExecResult(0, "ignoreOrientationRequest false for displayId=8", "")
        })
    }

    @Test fun launchConfirmationRejectsTaskLostDuringWindowSetup() = runBlocking {
        val taskOnProjection = """
            RootTask id=42 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=42: com.tencent.mm/.ui.LauncherUI bounds=[0,0][2523,800] userId=0 visible=true
        """.trimIndent()
        val taskOnPhone = taskOnProjection.replace("displayId=8", "displayId=0")
        var stacks = taskOnProjection
        var prepared = false
        assertFalse(MediaTaskWindow.confirmLaunch(8, "com.tencent.mm", { true }, readStacks = { stacks }) {
            prepared = true
            stacks = taskOnPhone
        })
        assertTrue(prepared)
    }

    @Test fun resizeCanCompleteThePendingLaunchOnlyOnTheOriginalTexture() {
        val handoff = ProjectionSurfaceHandoff<Any> { error("released") }
        val texture = Any()
        assertTrue(handoff.canObserve(texture, texture))
        assertFalse(handoff.canObserve(texture, Any()))
        assertFalse(handoff.canObserve(texture, null))
        handoff.prepare(texture)
        assertTrue(handoff.canObserve(texture, null))
        handoff.finish()
        assertFalse(handoff.canObserve(texture, null))
    }

    @Test fun playerPaneHandoffKeepsConfirmationOnTheOriginalDisplay() = runTest {
        val old = Any()
        val released = mutableListOf<Any>()
        val handoff = ProjectionSurfaceHandoff<Any> { released.add(it) }
        var attached = true
        val stacks = """
            RootTask id=42 bounds=[0,0][450,690] displayId=8 userId=0
              taskId=42: com.tencent.qqmusic/.Player bounds=[0,0][450,690] userId=0 visible=true
        """.trimIndent()
        assertTrue(MediaTaskWindow.confirmLaunch(8, "com.tencent.qqmusic",
            { attached || handoff.isPending(old) }, readStacks = { stacks }) {
            handoff.prepare(old)
            attached = false
            assertTrue(handoff.retainOnDestroy(old))
        })
        assertTrue(released.isEmpty())
        handoff.finish()
        assertEquals(listOf(old), released)
        assertFalse(handoff.isPending(old))
    }

    @Test fun retiringDuringExpansionDoesNotInvalidateAnAlreadyMovedTask() = runTest {
        for (pkg in listOf("com.luna.music", "com.ss.android.ugc.aweme", "example.app")) {
            val original = Any()
            val card = Any()
            val released = mutableListOf<Any>()
            val handoff = ProjectionSurfaceHandoff<Any> { released += it }
            handoff.beginUpdate(original)
            var current = original
            val stacks = lunaStack.replace("com.luna.music", pkg)
            val commands = mutableListOf<String>()
            val confirmed = MediaTaskWindow.confirmLaunch(8, pkg,
                stillOpen = { handoff.canObserve(original, current) },
                readStacks = { stacks }, player = MusicApps.isKnownPlayer(pkg)) {
                val expanded = MediaTaskWindow.expand(8, pkg, 2708, 800, { current === original }) { cmd ->
                    commands += cmd
                    if (cmd.startsWith("wm set-display-windowing-mode")) {
                        handoff.prepareIfUpdating(original)
                        assertTrue(handoff.retainOnDestroy(original))
                        current = card
                    }
                    ExecResult(0, stacks, "")
                }
                assertFalse(expanded)
            }
            assertTrue(confirmed)
            assertEquals(listOf("am stack list", "wm set-display-windowing-mode -d 8 5"), commands)
            assertTrue(released.isEmpty())
            handoff.endUpdate(original)
            handoff.finish(keep = card)
            assertEquals(listOf(original), released)
        }
    }

    @Test fun launchConfirmationAcceptsReplacementActivityOnTheSameDisplay() = runBlocking {
        var stacks = """
            RootTask id=42 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=42: com.tencent.mm/.Splash bounds=[0,0][2523,800] userId=0 visible=true
        """.trimIndent()
        assertTrue(MediaTaskWindow.confirmLaunch(8, "com.tencent.mm", { true }, readStacks = { stacks }) {
            stacks = stacks.replace(".Splash", ".ui.LauncherUI")
        })
    }

    @Test fun restoresReusedTaskToItsOriginalDisplayAndRemovesOnlyNewTasks() {
        val previous = MediaTaskWindow.tasks("""
            RootTask id=30 bounds=[0,0][1080,1920] displayId=6 userId=0
              taskId=31: com.luna.music/.Main bounds=[0,0][1080,1920] userId=0 visible=false
        """.trimIndent())
        val current = MediaTaskWindow.tasks("""
            RootTask id=40 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=31: com.luna.music/.Main bounds=[0,0][2523,800] userId=0 visible=true
            RootTask id=41 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=42: com.luna.music/.Other bounds=[0,0][2523,800] userId=0 visible=false
            RootTask id=43 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=44: com.luna.music/.Other bounds=[0,0][2523,800] userId=0 visible=false
              taskId=45: unknown bounds=[0,0][2523,800] userId=0 visible=false
        """.trimIndent())
        assertEquals(listOf("am display move-stack 40 6", "am stack remove 41"),
            MediaTaskWindow.releaseCommands(previous, current, 8, "com.luna.music"))
        assertTrue(MediaTaskWindow.releaseCommands(null, current, 8, "com.luna.music").isEmpty())
    }

    @Test fun closingShortVideoRemovesItsProjectedTaskEvenIfItStartedOnThePhone() {
        val previous = listOf(MediaTaskWindow.Task(42, "", "com.ss.android.ugc.aweme", 0, 42, true))
        val current = listOf(
            MediaTaskWindow.Task(42, "", "com.ss.android.ugc.aweme", 8, 42, true),
            MediaTaskWindow.Task(43, "", "com.ss.android.ugc.aweme", 0, 43, true),
            MediaTaskWindow.Task(44, "", "com.ss.android.ugc.aweme", 8, 44, true),
            MediaTaskWindow.Task(45, "", "com.example.other", 8, 44, false),
        )
        assertEquals(listOf("am stack remove 42"),
            MediaTaskWindow.releaseCommands(previous, current, 8, "com.ss.android.ugc.aweme", closeProjectedTasks = true))
        assertEquals(listOf("am display move-stack 42 0"),
            MediaTaskWindow.releaseCommands(previous, current, 8, "com.ss.android.ugc.aweme"))
    }

    @Test fun closingMusicCardRestoresTheOriginalTaskBeforeFinishingOnlyOnItsDisplay() = runTest {
        var moved = false
        val commands = mutableListOf<String>()
        val projected = "RootTask id=81 displayId=8\n  taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}"
        val phone = "RootTask id=19 displayId=0\n  taskId=99: player/.Other bounds=[0,0][1,1] visible=false"
        fun tasks() = listOf(stacks(if (moved) 2 else 8), projected, phone).joinToString("\n")
        val shell: suspend (String) -> ExecResult = { command ->
            commands += command
            when (command) {
                "am stack list" -> ExecResult(0, tasks(), "")
                "am display move-stack 42 2" -> { moved = true; ExecResult(0, "", "") }
                else -> error(command)
            }
        }
        assertFalse(MediaTaskWindow.canCloseDisplayTasks(8, "player", original, MediaTaskWindow.parseStacks(tasks())))
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false,
            keepNewTasksOnDisplay = true, exec = shell))
        assertTrue(MediaTaskWindow.canCloseDisplayTasks(8, "player", original, MediaTaskWindow.parseStacks(tasks())))
        assertEquals(listOf("am stack list", "am display move-stack 42 2", "am stack list"), commands)
    }

    @Test fun closingMusicCardLeavesTasksOnOtherDisplaysOutOfCleanup() = runTest {
        val phone = "${stacks(0)}\nRootTask id=19 displayId=0\n  taskId=99: player/.Other bounds=[0,0][1,1] visible=false"
        val projected = "RootTask id=81 displayId=8\n  taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}"
        val listing = "$phone\n$projected"
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false,
            keepNewTasksOnDisplay = true) { command ->
            assertEquals("am stack list", command)
            ExecResult(0, listing, "")
        })
        assertTrue(MediaTaskWindow.canCloseDisplayTasks(8, "player", original, MediaTaskWindow.parseStacks(listing)))
    }

    @Test fun returningToMusicCardLeavesANewPlayerTaskForNormalDisplayRemoval() = runTest {
        val listing = """
            RootTask id=81 displayId=8
              taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}
        """.trimIndent()
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", emptyList(), false, null, false,
            moveTasksBeforeReset = true, keepNewTasksOnDisplay = true) { command ->
            assertEquals("am stack list", command)
            ExecResult(0, listing, "")
        })
    }

    @Test fun closingMusicCardRequiresEvidenceThatTheRemainingTasksBelongToTheCard() {
        val unknown = MediaTaskWindow.Task(82, "", "", 8, 81, true)
        assertFalse(MediaTaskWindow.canCloseDisplayTasks(8, "player", original, null))
        assertFalse(MediaTaskWindow.canCloseDisplayTasks(8, "player", null, emptyList()))
        assertFalse(MediaTaskWindow.canCloseDisplayTasks(8, "player", original, listOf(unknown)))
    }

    @Test fun closingMusicCardMigratesForeignTasksAndFinishesOnlyTheProvenProjectionRoot() = runTest {
        val projected = "RootTask id=81 displayId=8\n  taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}"
        val foreign = "RootTask id=91 displayId=8\n  taskId=92: browser/.Login bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{browser/.Login}"
        val mixed = "RootTask id=101 displayId=8\n  taskId=102: player/.Other bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{browser/.Login}"
        var finished = false
        assertTrue(MediaTaskWindow.closeMusicCard(8, "player", original,
            closeOnRemoval = { error("must not destroy foreign tasks on the display") },
            releaseDisplay = { assertTrue(finished); "OK released=true" }, report = {}, exec = { command ->
                when (command) {
                    "am stack list" -> ExecResult(0,
                        listOfNotNull(stacks(2), projected.takeUnless { finished }, foreign, mixed).joinToString("\n"), "")
                    "am stack remove 81" -> { finished = true; ExecResult(0, "", "") }
                    else -> error(command)
                }
            }))
    }

    @Test fun playbackTaskIsExclusiveToTheProjectionEvenIfThePhoneTaskIsHidden() {
        val card = MediaTaskWindow.Task(82, "", "player", 8, 81, true, topPackageName = "player")
        val phone = card.copy(id = 18, displayId = 0, visible = false)
        val externalActivity = card.copy(topPackageName = "browser")
        assertEquals(card, MediaTaskWindow.exclusiveProjectedTask(listOf(card), 8, "player"))
        assertNull(MediaTaskWindow.exclusiveProjectedTask(listOf(card, phone), 8, "player"))
        assertNull(MediaTaskWindow.exclusiveProjectedTask(listOf(externalActivity), 8, "player"))
        assertNull(MediaTaskWindow.exclusiveProjectedTask(listOf(phone), 8, "player", requireVisible = false))
    }

    @Test fun unsupportedDisplayPolicyRestoresPhoneTaskAndFinishesOnlyNewCardTask() = runTest {
        var moved = false
        var removed = false
        var policyAttempts = 0
        var listingUnavailable = false
        val projected = "RootTask id=81 displayId=8\n  taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}"
        val phone = "RootTask id=19 displayId=0\n  taskId=99: player/.Other bounds=[0,0][1,1] visible=false"
        val shell: suspend (String) -> ExecResult = { command ->
            when (command) {
                "am stack list" -> if (listingUnavailable) ExecResult(1, "", "unavailable") else ExecResult(0,
                    listOfNotNull(stacks(if (moved) 2 else 8), projected.takeUnless { removed }, phone).joinToString("\n"), "")
                "am display move-stack 42 2" -> { moved = true; ExecResult(0, "", "") }
                "am stack remove 81" -> { removed = true; ExecResult(0, "", "") }
                else -> error(command)
            }
        }
        assertTrue(MediaTaskWindow.restoreBeforeRelease(8, "player", original, false, null, false,
            keepNewTasksOnDisplay = true, exec = shell))
        suspend fun finish() = MediaTaskWindow.closeMusicCard(8, "player", original,
            closeOnRemoval = { policyAttempts++; "UNSUPPORTED contentOnRemoval=unavailable" },
            releaseDisplay = { assertTrue(moved && removed); "OK released=true" }, report = {}, exec = shell)
        listingUnavailable = true
        assertFalse(finish())
        assertEquals(0, policyAttempts)
        listingUnavailable = false
        assertTrue(finish())
        assertEquals(1, policyAttempts)
    }

    @Test fun fallbackDoesNotRemoveProjectedRootThatHasMovedToThePhone() = runTest {
        var reads = 0
        assertTrue(MediaTaskWindow.closeMusicCard(8, "player", original,
            closeOnRemoval = { "UNSUPPORTED contentOnRemoval=unavailable" },
            releaseDisplay = { "OK released=true" }, report = {}, exec = { command ->
                assertEquals("am stack list", command)
                val destination = if (++reads < 3) 8 else 0
                val task = "RootTask id=81 displayId=$destination\n  taskId=82: player/.Card bounds=[0,0][1,1] visible=true topActivity=ComponentInfo{player/.Card}"
                ExecResult(0, "${stacks(2)}\n$task", "")
            }))
    }

    @Test fun fullscreenRequiresReadbackAndRetriesAnUnappliedChange() = runBlocking {
        val commands = mutableListOf<String>()
        var changes = 0
        assertTrue(MediaTaskWindow.fullscreen(8) { command ->
            commands += command
            if (command.startsWith("wm set-")) {
                changes++
                ExecResult(0, "", "")
            } else {
                val mode = if (changes == 1) "freeform" else "fullscreen"
                ExecResult(0, "display windowing mode=$mode for displayId=8", "")
            }
        })
        assertEquals(4, commands.size)
        assertFalse(MediaTaskWindow.fullscreen(8) { ExecResult(1, "", "timeout") })
    }

    @Test fun lostWindowReplyAndTimedOutReadbackDoNotRepeatAnAcceptedWrite() = runTest {
        for (lostWrite in listOf(true, false)) {
            var writes = 0
            var reads = 0
            assertTrue(MediaTaskWindow.fullscreen(8) { command ->
                if (command.startsWith("wm set-")) {
                    writes++
                    if (lostWrite) throw java.io.IOException("lost reply")
                    ExecResult(0, "", "")
                } else if (++reads == 1) ExecResult(-1, "", "timeout")
                else ExecResult(0, "display windowing mode=fullscreen for displayId=8", "")
            })
            assertEquals(1, writes)
            assertEquals(2, reads)
        }
    }

    @Test fun unknownWindowModeWriteOnlyRetriesReadbackInTheCurrentRequest() = runTest {
        for (applied in listOf(false, true)) {
            var writes = 0
            var reads = 0
            val verified = MediaTaskWindow.freeform(8) { command ->
                when (command) {
                    "wm set-display-windowing-mode -d 8 5" -> {
                        writes++
                        ExecResult(if (applied) 124 else -1, "", "timeout", unconfirmed = true)
                    }
                    "wm get-display-windowing-mode -d 8" -> {
                        val mode = if (++reads == 2 && applied) "freeform" else "fullscreen"
                        ExecResult(0, "display windowing mode=$mode for displayId=8", "")
                    }
                    else -> error(command)
                }
            }
            assertEquals(applied, verified)
            assertEquals(1, writes)
            assertEquals(2, reads)
        }
    }

    @Test fun findsVisibleAppTaskOnlyOnTheRequestedDisplay() {
        val stacks = """
            RootTask id=12 bounds=[0,0][2523,800] displayId=7 userId=0
              taskId=13: com.ss.android.ugc.aweme/.Splash bounds=[0,0][2523,800] userId=0 visible=true
            RootTask id=14 bounds=[0,0][2523,800] displayId=8 userId=0
              taskId=15: com.ss.android.ugc.aweme.lite/.Splash bounds=[0,0][2523,800] userId=0 visible=true
              taskId=16: com.ss.android.ugc.aweme/.Splash bounds=[0,0][2523,800] userId=0 visible=false
              taskId=17: com.ss.android.ugc.aweme/.Splash bounds=[0,0][2523,800] userId=0 visible=true
        """.trimIndent()
        assertEquals(17, MediaTaskWindow.visibleTask(stacks, 8, "com.ss.android.ugc.aweme")?.id)
        assertEquals("[0,0][2523,800]", MediaTaskWindow.visibleTask(stacks, 8, "com.ss.android.ugc.aweme")?.bounds)
        assertNull(MediaTaskWindow.visibleTask(stacks, 9, "com.ss.android.ugc.aweme"))
    }

    @Test fun powerLostDuringFinalVisibilityReadOnlyRechecksTheOriginalTask() = runTest {
        val stacks = """
            RootTask id=42 bounds=[0,0][450,690] displayId=18 userId=0
              taskId=42: com.luna.music/.Main bounds=[0,0][450,690] userId=0 visible=true
        """.trimIndent()
        var prepared = 0
        var restored = 0
        var off = false
        var reads = 0
        assertTrue(MediaTaskWindow.confirmLaunch(18, "com.luna.music", { true }, readStacks = {
            if (++reads == 2) {
                off = true
                null
            } else stacks
        }, recoverPower = {
            if (off) { off = false; restored++; true } else false
        }) { prepared++ })
        assertEquals(3, reads)
        assertEquals(1, restored)
        assertEquals(1, prepared)
    }

    @Test fun retiredPowerProbeCannotPrepareANewPaneOrExtendPollingIndefinitely() = runTest {
        var current = true
        assertFalse(MediaTaskWindow.confirmLaunch(18, "com.luna.music", { current },
            readStacks = { error("retired") }, recoverPower = { current = false; true }
        ) { error("prepared a retired window") })
        var reads = 0
        assertFalse(MediaTaskWindow.confirmLaunch(18, "com.luna.music", { true },
            readStacks = { reads++; null }, recoverPower = { true }
        ) { error("no visible window") })
        assertEquals(6, reads)
    }

    @Test fun slowPlayerAndSplashGapOnlyPrepareTheOriginalDisplayOnce() = runTest {
        val stacks = """
            RootTask id=42 bounds=[0,0][450,690] displayId=8 userId=0
              taskId=42: com.luna.music/.Main bounds=[0,0][450,690] userId=0 visible=true
        """.trimIndent()
        var reads = 0
        var prepared = 0
        assertTrue(MediaTaskWindow.confirmLaunch(8, "com.luna.music", { true }, readStacks = {
            when (++reads) {
                5, 8 -> stacks
                else -> stacks.replace("displayId=8", "displayId=0")
            }
        }, player = true) { prepared++ })
        assertEquals(1, prepared)
        assertEquals(8, reads)
        var active = true
        assertFalse(MediaTaskWindow.confirmLaunch(8, "com.luna.music", { active }, readStacks = {
            active = false
            stacks
        }, player = true) { error("stale player") })
    }
}
