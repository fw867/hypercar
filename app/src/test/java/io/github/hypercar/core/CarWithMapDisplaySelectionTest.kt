package io.github.hypercar.core

import io.github.hypercar.spike.activeCarWithMapDisplay
import io.github.hypercar.spike.carWithMapIdentity
import io.github.hypercar.spike.carWithForeground
import io.github.hypercar.spike.carPlusMapWindow
import io.github.hypercar.spike.CarPlusCombinedQuery
import io.github.hypercar.spike.carPlusCaptureProof
import io.github.hypercar.spike.completeCarPlusDump
import io.github.hypercar.spike.carPlusWriteProof
import io.github.hypercar.spike.carPlusProofDump
import io.github.hypercar.spike.windowDumpTimedOut
import io.github.hypercar.session.CarWithSourceProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithMapDisplaySelectionTest {
    private val colorOsMap = CarWithMapIdentity(10248, "virtual:map", "Map", 1000, "", 5, 1510, 754)
    private val colorOsMain = colorOsMap.copy(id = 10247, uniqueId = "virtual:car", name = "Car", width = 2662, height = 812)

    @Test fun carPlusFastCaptureTracksDensityAndBothWindowIdentities() {
        val info = DisplayInfo(null, colorOsMain).apply { logicalDensityDpi = 280 }
        val display = requireNotNull(carWithMapIdentity(colorOsMain.id, info, true))
        assertEquals(280, display.carPlusDpi)
        assertFalse(display.fastAmapCapture)
        val bound = display.copy(windowToken = "123", carPlusHostToken = "abc")
        assertTrue(bound.fastAmapCapture)
        assertEquals(bound, CarWithMapObservation.parse(bound.wire() + "focused", CarWithSourceProvider.Oppo.packageName).source)
        assertEquals(display, requireNotNull(CarWithMapIdentity.parse(bound.wire())).displayOnly())
        assertNull(CarWithMapIdentity.parse(bound.copy(id = 0).wire()))
        assertNull(CarWithMapIdentity.parse(bound.copy(carPlusHostToken = null).wire()))
        assertNull(CarWithMapIdentity.parse(bound.copy(carPlusDpi = 0).wire()))
        assertNull(CarWithMapIdentity.parse(bound.copy(carPlusDpi = 961).wire()))
        val service = Any()
        val state = CarWithMapBindingState<Any>()
        val first = state.update(bound, service)
        assertFalse(state.clearAfterCapture(first, 7, 8))
        assertSame(first, state.current)
        val resized = state.update(bound.copy(carPlusDpi = 300), service)
        assertFalse(state.clearAfterCapture(first, 8, 8))
        assertSame(resized, state.current)
        assertTrue(state.clearAfterCapture(resized, 9, 9))
    }

    @Test fun carPlusRecoveryBoundsRetryAndRejectsTimedOutWindowSnapshots() {
        assertEquals(250L, carPlusProbeDelay(0))
        assertEquals(250L, carPlusProbeDelay(1999))
        assertEquals(1000L, carPlusProbeDelay(2000))
        assertFalse(completeCarPlusDump(listOf("")))
        assertFalse(completeCarPlusDump(listOf("Window #0", "DUMP TIMEOUT: window")))
        assertTrue(completeCarPlusDump(listOf("Window #0")))
    }

    @Test fun xiaomiInventoryIsBoundedAndDoesNotAuthorizeAnonymousOrPhysicalDisplays() {
        val inventory = mutableListOf<String>()
        assertNull(carWithMapIdentity(0, DisplayInfo(null, colorOsMap), diagnostic = inventory))
        assertTrue(inventory.isEmpty())
        repeat(8) {
            assertNull(carWithMapIdentity(colorOsMap.id, DisplayInfo(null, colorOsMap), diagnostic = inventory))
        }
        assertEquals(6, inventory.size)
        assertTrue(inventory.all { it == "10248/none/system/t5/1510x754" })
        inventory.clear()
        carWithMapIdentity(colorOsMain.id, DisplayInfo(CarWithSourceProvider.Xiaomi.packageName, colorOsMain),
            diagnostic = inventory)
        assertEquals(listOf("10247/carwith/system/t5/2662x812"), inventory)
    }

    @Test fun colorOsSystemScreensAreCandidatesOnlyForCarPlusAndNeedAWindowToCrossBinder() {
        val inventory = mutableListOf<String>()
        for (screen in listOf(colorOsMain, colorOsMap)) {
            val info = DisplayInfo(null, screen)
            assertEquals(screen, carWithMapIdentity(screen.id, info, true, inventory))
            assertEquals(screen, carWithMapIdentity(screen.id, DisplayInfo("", screen), true))
            assertNull(carWithMapIdentity(screen.id, info))
            assertNull(CarWithMapIdentity.parse(screen.wire()))
            val bound = screen.copy(windowToken = "abc123", carPlusHostToken = "abcd")
            assertEquals(bound, CarWithMapIdentity.parse(bound.wire()))
            assertEquals(screen, bound.displayOnly())
            assertNull(CarWithMapIdentity.parse(bound.wire().copyOfRange(0, 9)))
            assertNull(CarWithMapIdentity.parse(bound.copy(carPlusHostToken = "abc123").wire()))
            assertNull(CarWithMapIdentity.parse(bound.copy(carPlusHostToken = "bad-token").wire()))
            assertNull(CarWithMapIdentity.parse(bound.copy(ownerPackage = "android").wire()))
            val reply = bound.wire() + "focused"
            assertEquals(bound, CarWithMapObservation.parse(reply, CarWithSourceProvider.Oppo.packageName).source)
            assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
            assertNull(CarWithMapObservation.parse(reply, "com.baidu.carlife.vivo").source)
            assertNotEquals(screen, carWithMapIdentity(screen.id, DisplayInfo("android", screen), true))
        }
        assertEquals(listOf("10247/none/system/t5/2662x812", "10248/none/system/t5/1510x754"), inventory)
    }

    @Test fun missingOwnerNeverAdmitsThePhonePhysicalDisplaysOrOtherUids() {
        for (invalid in listOf(colorOsMap.copy(id = 0), colorOsMap.copy(type = 1),
            colorOsMap.copy(ownerUid = 10001), colorOsMap.copy(ownerUid = 0),
            colorOsMap.copy(uniqueId = ""), colorOsMap.copy(width = 0))) {
            assertNull(carWithMapIdentity(invalid.id, DisplayInfo(null, invalid), true))
            assertNull(CarWithMapIdentity.parse(invalid.copy(windowToken = "abc123", carPlusHostToken = "abcd").wire()))
        }
    }

    private val colorOsCarWindow = """
        Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
          mDisplayId=10248 mSession=Session{a}
          mOwnerUid=10124 showForAllUsers=false package=com.oplus.ocar appop=NONE
          mHasSurface=true isReadyForDisplay()=true
          isOnScreen=true
          isVisible=true
    """.trimIndent()
    private fun colorOsUcar(id: Int) = visibleMapWindow(id).replace("a123", "abc$id")
        .replace("mHasSurface=", "mOwnerUid=10314 package=com.autonavi.minimap appop=NONE\n  mHasSurface=")

    private fun colorOsSelect(car: String = colorOsCarWindow, map: String = colorOsUcar(10248),
        focus: String = display(10248, true), main: String = display(10247, false), reject: (String) -> Unit = {}) =
        carPlusMapWindow(listOf(colorOsMain, colorOsMap),
            listOf(display(0, true), main, focus).joinToString("\n").lines(),
            listOf(car, map).joinToString("\n").lines(), 10124, { 10314 }, reject = reject)?.first

    private val cardFocus = display(10248, false).replace("abc10248 u0 com.miui.carlink/com.carwith.launcher.MainActivity",
        "1234 u0 com.oplus.ocar/.Launcher")

    private fun combinedCarPlusDump(host: String = colorOsCarWindow, map: String = colorOsUcar(10248),
        ime: Boolean = false) = listOf("WINDOW MANAGER DISPLAY CONTENTS", display(0, true), display(10247, false),
            display(10248, true, ime), host, map, "mGlobalConfiguration={}").joinToString("\n").lines()

    private fun selectCombined(displays: List<String>, windows: List<String>) =
        carPlusMapWindow(listOf(colorOsMain, colorOsMap), displays, windows, 10124, { 10314 })

    @Test fun carPlusCombinedSnapshotsAreIndependentForCaptureAndWrite() {
        val source = requireNotNull(colorOsSelect())
        val reader = CarPlusCombinedQuery()
        var calls = 0
        fun read(lines: List<String>) = reader.read(source, 240, { 10L }, {
            assertEquals("visible", it)
            calls++
            lines
        }, ::selectCombined)?.first
        assertEquals(source, read(combinedCarPlusDump()))
        assertEquals(source, read(combinedCarPlusDump()))
        val replaced = read(combinedCarPlusDump(host = colorOsCarWindow.replace("1234", "bbbb")))
        assertEquals("bbbb", replaced?.carPlusHostToken)
        assertNotEquals(source, replaced)
        assertEquals(3, calls)
        assertNull(reader.read(source.copy(id = 0), 240, { 10L }, { error("phone display") }, ::selectCombined))
    }

    @Test fun carPlusCombinedProofRejectsIncompleteAmbiguousOrExpiredScenes() {
        val source = requireNotNull(colorOsSelect())
        val windowsOnly = combinedCarPlusDump().dropWhile { "Window #1 Window{" !in it }
        for ((invalid, delay) in listOf(windowsOnly to 30_000L, combinedCarPlusDump().dropLast(1) to 2_000L,
                (combinedCarPlusDump() + "DUMP TIMEOUT") to 2_000L,
                combinedCarPlusDump(ime = true) to 250L, combinedCarPlusDump(host = "") to 250L,
                combinedCarPlusDump(map = colorOsUcar(0)) to 250L,
                combinedCarPlusDump(map = colorOsUcar(10248) + "\n" + colorOsUcar(10247)) to 250L)) {
            val reader = CarPlusCombinedQuery()
            assertNull(reader.read(source, 240, { 0L }, { invalid }, ::selectCombined))
            assertNull(reader.read(source, delay + 120, { delay - 1 }, { throw AssertionError("use full sections") }, ::selectCombined))
            assertEquals(source, reader.read(source, delay + 120, { delay }, { combinedCarPlusDump() }, ::selectCombined)?.first)
        }
        var now = 0L
        val reader = CarPlusCombinedQuery()
        assertNull(reader.read(source, 120, { now }, { now = 120; combinedCarPlusDump() },
            { _, _ -> error("late dump") }))
        val replacement = source.copy(carPlusHostToken = "bbbb")
        assertEquals(replacement, reader.read(replacement, 240, { now },
            { combinedCarPlusDump(host = colorOsCarWindow.replace("1234", "bbbb")) }, ::selectCombined)?.first)
        now = 2000
        assertNull(reader.read(source, 2240, { now }, { combinedCarPlusDump() }, { displays, windows ->
            now = 2240
            selectCombined(displays, windows)
        }))
    }

    @Test fun carPlusCaptureUsesOneDeadlineAndOnlyRetiresOnFreshWindowEvidence() {
        val source = requireNotNull(colorOsSelect())
        for (expireAt in 1..4) {
            var stage = 0
            assertNull(carPlusCaptureProof(source, { stage < expireAt },
                combined = { stage++; null }, query = { stage++; listOf("section") },
                select = { _, _ -> stage++; null }, onWindowLost = { error("timeout cannot retire a window") }))
            assertEquals(expireAt, stage)
        }
        var lost = 0
        val displays = listOf(display(0, true), display(10247, false), display(10248, true)).joinToString("\n").lines()
        val windows = listOf(colorOsCarWindow, colorOsUcar(10248)).joinToString("\n").lines()
        assertNotNull(carPlusCaptureProof(source, { true }, { null },
            { if (it == "displays") displays else windows }, ::selectCombined, { lost++ }))
        val replacement = windows.map { it.replace("1234", "bbbb") }
        assertNull(carPlusCaptureProof(source, { true }, { null },
            { if (it == "displays") displays else replacement }, ::selectCombined, { lost++ }))
        assertEquals(1, lost)
    }

    @Test fun carPlusWriteMustRecheckBothWindowsAndIgnoreLateResultsAfterRebinding() {
        val service = Any()
        val state = CarWithMapBindingState<Any>()
        val card = requireNotNull(colorOsSelect())
        val first = state.update(card, service)
        val replacement = requireNotNull(colorOsSelect(car = colorOsCarWindow.replace("1234", "bbbb")))
        val displays = listOf(display(0, true), display(10247, false), display(10248, true)).joinToString("\n").lines()
        val windows = (colorOsCarWindow + "\n" + colorOsUcar(10248)).lines()
        fun verify(lines: List<String> = windows, finish: () -> Boolean = { true }) =
            state.verifyWindow(first) { src ->
                carPlusWriteProof(src, { true }, { if (it == "displays") displays else lines },
                    { d, w -> carPlusMapWindow(listOf(colorOsMain, colorOsMap), d, w, 10124, { 10314 })?.first }, finish)
            }
        assertTrue(verify())
        assertFalse(verify(windows.map { it.replace("1234", "bbbb") }))
        assertFalse(verify(windows + colorOsUcar(10247).lines()))
        assertFalse(verify(windows + "DUMP TIMEOUT"))
        assertFalse(verify { false })
        assertSame(first, state.current)
        assertTrue(verify())
        assertFalse(verify { state.update(replacement, service); true })
        assertFalse(state.clearAfterCapture(first, 5, 5))
        assertEquals(0L, state.acquireWrite(first))
        assertEquals(replacement, state.current?.source)
    }

    @Test fun carPlusSlowShellCannotHoldTheWritePermitOrQueueAnotherDump() {
        val proof = io.github.hypercar.spike.CarPlusShellProof()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocker = java.util.concurrent.FutureTask {
            proof.read(5000, { 0L }) {
                entered.countDown()
                release.await()
                listOf("first")
            }
        }
        Thread(blocker).start()
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(proof.read(240, { 0L }) { error("busy") })
        } finally { release.countDown() }
        assertEquals(listOf("first"), blocker.get(2, java.util.concurrent.TimeUnit.SECONDS))
        assertNull(proof.read(240, { 240L }) { error("expired") })
        assertNull(proof.read(10, { 0L }) { Thread.sleep(1000); listOf("late") })
    }

    @Test fun interruptedProofReleasesAPipeThatIgnoresWorkerInterrupts() {
        val proof = io.github.hypercar.spike.CarPlusShellProof()
        val started = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val unblock = java.util.concurrent.CompletableFuture<Unit>()
        val caller = Thread {
            proof.read(5000, { 0L }) { cancel ->
                cancel.register { stopped.countDown(); unblock.complete(Unit) }
                started.countDown()
                unblock.join()
                listOf("stale")
            }
        }
        caller.start()
        try {
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
            caller.interrupt()
            assertTrue(stopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            unblock.complete(Unit)
            caller.join(2000)
        }
        assertFalse(caller.isAlive)
    }

    @Test fun timedOutWindowDumpKillsOnlyItsOwnWriterEvenWhenProcessStartIsLate() {
        val first = io.github.hypercar.spike.WindowDumpCancellation()
        val next = io.github.hypercar.spike.WindowDumpCancellation()
        val late = io.github.hypercar.spike.WindowDumpCancellation()
        val stopped = mutableListOf<String>()
        first.register { stopped.add("first") }
        next.register { stopped.add("next") }
        first.cancel()
        first.cancel()
        late.cancel()
        late.register { stopped.add("late") }
        next.release()
        next.cancel()
        assertEquals(listOf("first", "late"), stopped)
    }

    @Test fun shellTerminationOnlyImpliesTimeoutWhenTheWrapperBudgetElapsed() {
        assertTrue(windowDumpTimedOut(124, 1900, emptyList()))
        assertTrue(windowDumpTimedOut(143, 2000, emptyList()))
        assertFalse(windowDumpTimedOut(143, 1999, emptyList()))
        assertFalse(windowDumpTimedOut(143, null, emptyList()))
        assertFalse(windowDumpTimedOut(1, 2100, emptyList()))
        assertTrue(windowDumpTimedOut(1, 1010, listOf("DUMP TIMEOUT")))
    }

    @Test fun failedProofPreservesTimeoutOnlyWhenFallbackCannotProveAWindow() {
        var timeouts = 0
        fun query(direct: List<String>?, fallback: List<String>?) =
            carPlusProofDump({ true }, { direct }, { fallback }, { timeouts++ })
        val partial = listOf("Window #1", "DUMP TIMEOUT")
        assertEquals(listOf("new"), query(partial, listOf("new")))
        assertNull(query(null, emptyList()))
        assertEquals(0, timeouts)
        assertNull(query(partial, null))
        assertNull(query(null, partial))
        assertNull(query(partial, partial))
        assertEquals(3, timeouts)
    }

    @Test fun oversizedProofCanUseAFreshShellDumpButOnlyInsideTheSameDeadline() {
        var live = true
        var attempts = 0
        assertNull(carPlusProofDump({ true }, { throw IllegalStateException() }, { attempts++; listOf("DUMP TIMEOUT") }))
        assertEquals(1, attempts)
        assertEquals(listOf("new"), carPlusProofDump({ live }, { null }, { listOf("new") }))
        assertEquals(listOf("fast"), carPlusProofDump({ live }, { listOf("fast") }, { error("duplicate") }))
        assertNull(carPlusProofDump({ live }, { null }, { live = false; listOf("late") }))
        live = true
        assertNull(carPlusProofDump({ live }, { live = false; null }, { error("expired") }))
    }

    @Test fun carPlusTimeoutDoesNotAuthorizeAStaleFrameOrRetireTheCurrentWindow() {
        val card = requireNotNull(colorOsSelect())
        for (expireAt in 1..4) {
            var stage = 0
            val accepted = carPlusWriteProof(card, { stage < expireAt },
                { stage++; listOf("snapshot") }, { _, _ -> stage++; card }, { stage++; true })
            assertFalse(accepted)
            assertEquals(expireAt, stage)
        }
        assertFalse(carPlusWriteProof(card.copy(id = 0), { true }, { error("physical screen") },
            { _, _ -> card }, { true }))
        assertFalse(carPlusWriteProof(card, { true }, { listOf("snapshot") },
            { _, _ -> card.copy(carPlusDpi = 300) }, { true }))
    }

    @Test fun colorOsSkipsTheOldCardWhenFocusMovesBeforeVisibleWindows() {
        assertEquals(10248, colorOsSelect(focus = cardFocus)?.id)
        var reason = ""
        assertNull(colorOsSelect(focus = cardFocus, main = display(10247, true)) { reason = it })
        assertEquals("competing_amap_focus", reason)
        assertNull(colorOsSelect(focus = cardFocus.replace("1234", "bbbb")))
        assertNull(colorOsSelect(focus = cardFocus.replace("com.oplus.ocar", "other.app")))
        assertNull(colorOsSelect(focus = display(10248, false)))
        assertNull(colorOsSelect(focus = cardFocus.replace("u0 ", "u1 ")))
    }

    @Test fun colorOsUnfocusedCardIgnoresPhoneFocusAndKeepsTheSameHostAcrossWindowReordering() {
        val unfocused = "Display: mDisplayId=10248\nmCurrentFocus=null\nmImeWindow=null"
        val overlay = colorOsCarWindow.replace("1234", "abcd").replace(".Launcher", ".Overlay")
        val first = requireNotNull(colorOsSelect(car = colorOsCarWindow + "\n" + overlay, focus = unfocused))
        assertEquals(first, colorOsSelect(car = overlay + "\n" + colorOsCarWindow, focus = unfocused))
        assertEquals(first, colorOsSelect(car = overlay + "\n" + colorOsCarWindow, focus = cardFocus))
        assertNull(colorOsSelect(focus = unfocused, main = display(10247, true)))
    }

    @Test fun colorOsChangingOnlyTheCarPlusHostRetiresTheOldSample() {
        val before = requireNotNull(colorOsSelect())
        val after = requireNotNull(colorOsSelect(car = colorOsCarWindow.replace("1234", "5678")))
        assertNotEquals(before, after)
        assertEquals(before.displayOnly(), after.displayOnly())
        assertEquals(before.windowToken, after.windowToken)
        assertEquals("5678", after.carPlusHostToken)
        val service = Any()
        val state = CarWithMapBindingState<Any>()
        val old = state.update(before, service)
        val current = state.update(after, service)
        assertFalse(state.isCurrent(old))
        assertEquals(0L, state.acquireWrite(old))
        assertFalse(state.clearIfCurrent(old))
        assertTrue(state.isCurrent(current))
    }

    @Test fun colorOsCardToFullAndBackCannotReuseAnOldSampleOrClearTheNewBinding() {
        val service = Any()
        val state = CarWithMapBindingState<Any>()
        val car = colorOsCarWindow + "\n" + colorOsCarWindow.replace("10248", "10247").replace("1234", "abcd")
        val phone = colorOsUcar(0) + "\n"
        val card = requireNotNull(colorOsSelect(car, phone + colorOsUcar(10248), cardFocus))
        val old = state.update(card, service)
        val both = phone + colorOsUcar(10248) + "\n" + colorOsUcar(10247)
        assertNull(colorOsSelect(car, both, cardFocus, display(10247, true)))
        val full = requireNotNull(colorOsSelect(car, phone + colorOsUcar(10247), cardFocus, display(10247, true)))
        assertEquals(10247, full.id)
        val middle = state.update(full, service)
        val back = state.update(requireNotNull(colorOsSelect(car, phone + colorOsUcar(10248), cardFocus)), service)
        assertEquals(10248, back.source.id)
        for (previous in listOf(old, middle)) {
            assertNotEquals(previous.generation, back.generation)
            assertEquals(0L, state.acquireWrite(previous))
            assertFalse(state.clearIfCurrent(previous))
        }
        assertTrue(state.isCurrent(back))
    }

    @Test fun carPlusHiddenHostIsDiagnosedWithoutAcceptingTheMapUntilItReturns() {
        for ((window, expected) in listOf(
            colorOsCarWindow.replace("mHasSurface=true", "mHasSurface=false") to "carplus_surface_unready",
            colorOsCarWindow.replace("isVisible=true", "isVisible=false") to "carplus_host_hidden",
            colorOsCarWindow.replace("isOnScreen=true", "isOnScreen=false") to "carplus_host_offscreen",
            (colorOsCarWindow + "\n  mObscured=true") to "carplus_host_obscured",
        )) {
            var reason = ""
            assertNull(colorOsSelect(car = window) { reason = it })
            assertEquals(expected, reason)
            assertEquals(10248, colorOsSelect()?.id)
        }
    }

    @Test fun splitCarPlusHudRequiresTwoVerifiedWindowsAndNeverCreatesACaptureIdentity() {
        val host = colorOsCarWindow.replace("10248", "10247")
        val focus = cardFocus.replace("10248", "10247")
        val card = colorOsUcar(10248)
        fun split(car: String = host, map: String = card, main: String = focus,
                  mobile: String = display(10248, true), hosts: List<CarWithMapIdentity> = listOf(colorOsMain, colorOsMap)): CarPlusHudPair? {
            var pair: CarPlusHudPair? = null
            assertNull(carPlusMapWindow(hosts, listOf(display(0, true), main, mobile).joinToString("\n").lines(),
                (car + "\n" + map).lines(), 10124, { 10314 }, splitHud = { pair = it }))
            return pair
        }
        val pair = requireNotNull(split())
        val fields = pair.wire()
        val observed = CarWithMapObservation.parse(fields, CarWithSourceProvider.Oppo.packageName)
        assertEquals(pair, observed.splitHud)
        assertNull(observed.source)
        assertNull(CarWithMapIdentity.parse(fields))
        assertNull(CarWithMapObservation.parse(fields).splitHud)
        assertNull(CarWithMapObservation.parse(fields, "com.baidu.carlife.vivo").splitHud)
        assertNull(CarPlusHudPair.parse(fields.copyOfRange(0, fields.size - 1)))
        assertNull(CarPlusHudPair.parse(pair.copy(card = pair.card.copy(id = 0)).wire()))
        assertNull(CarPlusHudPair.parse(pair.copy(host = pair.card).wire()))
        assertNull(CarPlusHudPair.parse(pair.copy(hostWindow = pair.mapWindow).wire()))
        val resized = pair.copy(card = pair.card.copy(carPlusDpi = 280), host = pair.host.copy(carPlusDpi = 320))
        assertEquals(resized, CarPlusHudPair.parse(resized.wire()))
        assertNull(CarPlusHudPair.parse(resized.copy(card = pair.card.copy(carPlusDpi = 0)).wire()))
        assertNull(CarPlusHudPair.parse(resized.copy(host = pair.host.copy(carPlusDpi = 961)).wire()))
        assertNull(split(car = host.replace("10247", "0")))
        assertNull(split(car = host.replace("10124", "10125")))
        assertNull(split(car = host.replace("isVisible=true", "isVisible=false")))
        assertNull(split(car = host + "\n  mObscured=true"))
        assertNull(split(car = host + "\n  mDestroying=true"))
        assertNull(split(map = card + "\n  mAnimatingExit=true"))
        val competing = card.replace("abc10248", "bb").replace("com.autonavi.minimap", "com.baidu.BaiduMap")
            .replace("com.autonavi.map.activity.UcarMapActivity", ".MainActivity")
        assertNull(split(map = card + "\n" + competing))
        assertNull(split(car = host + "\n" + competing.replace("10248", "10247")))
        val similarName = competing.replace("com.baidu.BaiduMap", "com.oplus.ocar.other")
        assertNull(split(map = card + "\n" + similarName))
        assertNull(split(car = host + "\n" + similarName.replace("10248", "10247")))
        assertEquals(pair, split(map = card + "\n" + competing.replace("10248", "0")))
        assertNull(split(map = card.replace("10314", "10315")))
        assertNull(split(map = card + "\n" + colorOsUcar(10247)))
        assertNull(split(main = display(10247, false)))
        assertNull(split(main = focus.replace("visible=false", "visible=true")))
        assertNull(split(mobile = display(10248, false)))
        assertNull(split(hosts = listOf(colorOsMain, colorOsMap, colorOsMap.copy(id = 10249))))
    }

    @Test fun carPlusSplitVideoIsAnExplicitCardProofAndNeverPromotesTheOldHudReply() {
        val pair = CarPlusHudPair(colorOsMap.copy(carPlusDpi = 280), colorOsMain.copy(carPlusDpi = 320), "ef34", "ab12")
        val video = requireNotNull(pair.videoSource())
        val wire = video.wire()
        val owner = CarWithSourceProvider.Oppo.packageName
        val observation = CarWithMapObservation.parse(wire + "away", owner)
        assertEquals(video, observation.source)
        assertNull(observation.splitHud)
        assertFalse(observation.focused!!)
        assertNull(observation.parentId)
        assertEquals(video, CarWithMapIdentity.parse(wire))
        assertEquals(pair.card, video.displayOnly())
        assertEquals(pair.host, video.carPlusSplitHost)
        assertTrue(video.requiresWindowProof && video.boundCarPlusAmap && video.fastAmapCapture)
        assertTrue(pair.matchesVideo(video))
        assertNull(CarPlusHudPair.parse(wire))
        assertNull(CarWithMapIdentity.parse(pair.wire()))
        assertNull(CarWithMapObservation.parse(pair.wire() + "away", owner).source)
        assertNull(CarWithMapObservation.parse(wire + "focused", owner).source)
        assertNull(CarWithMapObservation.parse(wire, owner).source)
        assertNull(CarWithMapObservation.parse(wire + "away", CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(wire + "away", "com.baidu.carlife.vivo").source)
        for ((field, invalid) in listOf(1 to "ab12", 2 to "EF34", 3 to "0", 8 to "1", 11 to "0",
            12 to pair.card.uniqueId, 14 to "10001", 15 to "android", 16 to "1", 19 to "71", 20 to "961",
            21 to "1.0000", 22 to "not-a-surface")) {
            val bad = wire.copyOf().also { it[field] = invalid }
            assertNull(CarWithMapIdentity.parse(bad))
            assertNull(CarWithMapObservation.parse(bad + "away", owner).source)
        }
        assertNull(CarWithMapIdentity.parse(wire.copyOfRange(0, wire.lastIndex)))
        assertNull(CarWithMapIdentity.parse(wire + "extra"))
    }

    @Test fun eitherSplitWindowChangingRevokesTheOldCaptureAndHudProofOnTheSameMapId() {
        val pair = CarPlusHudPair(colorOsMap, colorOsMain, "ef34", "ab12")
        val first = requireNotNull(pair.videoSource())
        for (changed in listOf(pair.copy(mapWindow = "c1"), pair.copy(hostWindow = "c2"),
            pair.copy(host = pair.host.copy(carPlusDpi = 280)),
            pair.copy(host = pair.host.copy(uniqueId = "virtual:replacement")))) {
            val state = CarWithMapBindingState<Any>()
            val service = Any()
            val old = state.update(first, service)
            val replacement = requireNotNull(changed.videoSource())
            assertFalse(pair.matchesVideo(replacement))
            assertFalse(state.verifyWindow(old) {
                state.update(replacement, service)
                true
            })
            val latest = requireNotNull(state.current)
            assertNotEquals(old.generation, latest.generation)
            assertEquals(0L, state.acquireWrite(old))
            assertFalse(state.clearAfterCapture(old, 1L, 1L))
            assertTrue(state.verifyWindow(latest) { changed.matchesVideo(it) })
            val rebound = state.update(replacement, Any())
            assertFalse(state.isCurrent(latest))
            assertTrue(state.isCurrent(rebound))
        }
    }

    @Test fun colorOsRequiresACarPlusWindowOnTheExactDisplayAndTheOwnerOfTheExactMapToken() {
        val bound = colorOsMap.copy(windowToken = "abc10248", carPlusHostToken = "1234")
        assertEquals(bound, colorOsSelect())
        assertNull(colorOsSelect(map = colorOsUcar(10248) + "\n  mRemoveOnExit=true"))
        assertNull(colorOsSelect(car = colorOsCarWindow + "\n  mAnimatingExit=true"))
        assertEquals(bound, colorOsSelect(map = colorOsUcar(0) + "\n" + colorOsUcar(10248)))
        assertNull(colorOsSelect(map = colorOsUcar(0)))
        assertNull(colorOsSelect(map = colorOsUcar(10247) + "\n" + colorOsUcar(10248)))
        val absent = "no_same_display_carplus_window"
        for ((car, expected) in listOf(
            "" to absent,
            colorOsCarWindow.replace("10248", "0") to absent,
            colorOsCarWindow.replace("10248", "10247") to "carplus_host_other_display",
            colorOsCarWindow.replace("10124", "10125") to "carplus_host_identity_mismatch",
            colorOsCarWindow.replace("u0 ", "u1 ") to absent,
            colorOsCarWindow.replace("com.oplus.ocar", "com.oplus.ocar.other") to "carplus_host_identity_mismatch")) {
            var reason = ""
            assertNull(colorOsSelect(car = car) { reason = it })
            assertEquals(expected, reason)
        }
        val ucar = colorOsUcar(10248)
        for (map in listOf(ucar.replace("10314", "10124"), ucar.replace("package=com.autonavi.minimap", "package=other"),
            ucar.replace("mOwnerUid=", "unknown=") + "\n" + ucar.replace("abc10248", "bb").replace("isVisible=true", "isVisible=false"))) {
            var reason = ""
            assertNull(colorOsSelect(map = map) { reason = it })
            assertEquals("unverified_amap_owner", reason)
        }
        assertNull(colorOsSelect(focus = display(10248, true, ime = true)))
        assertNull(colorOsSelect(map = ucar.replace("abc10248", "def")))
        assertNull(colorOsSelect(map = ucar + "\nDUMP TIMEOUT"))
    }

    @Test fun colorOsLosingCarPlusOrChangingTheWindowDuringCaptureDiscardsTheFrame() {
        for (changed in listOf(colorOsSelect(car = ""), colorOsSelect(
            map = colorOsUcar(10248).replace("abc10248", "def"), focus = display(10248, true).replace("abc10248", "def")))) {
            val bound = requireNotNull(colorOsSelect())
            var captured = false
            var released = false
            val result = io.github.hypercar.carui.readInstrumentMap(10314, 0, window = {
                val current = if (captured) changed else bound
                current?.windowToken?.let { io.github.hypercar.carui.InstrumentMapWindow(it, 0) }
            }, captureUid = { uid -> assertEquals(10314, uid); captured = true; "frame" },
                publish = { error("stale frame") }, release = { released = true })
            assertNull(result)
            assertTrue(released)
        }
    }

    @Test fun carPlusInventorySkipsPhoneAndDoesNotLogRawNamesOrUniqueIds() {
        val inventory = mutableListOf<String>()
        val screen = full.copy(ownerPackage = "com.oplus.test", name = "private name", uniqueId = "secret")
        val info = DisplayInfo(screen.ownerPackage, screen)
        assertNull(carWithMapIdentity(0, info, true, inventory))
        assertNull(carWithMapIdentity(screen.id, info))
        assertEquals(screen, carWithMapIdentity(screen.id, info, true, inventory))
        assertEquals(listOf("13/vendor/app/t5/800x480"), inventory)
        assertNull(CarWithMapIdentity.parse(screen.wire()))
    }

    @Test fun carPlusDelegatedDisplayRequiresSameScreenOwnerAndUniqueWindowToken() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val proxy = full.copy(ownerPackage = "android", ownerUid = 1000, name = "external")
        val car = """
            Window #1 Window{1234 u0 com.oplus.ocar/.Launcher}:
              mDisplayId=13 mSession=Session{a}
              mOwnerUid=10456 showForAllUsers=false package=com.oplus.ocar appop=NONE
              mHasSurface=true isReadyForDisplay()=true
              isOnScreen=true
              isVisible=true
        """.trimIndent()
        val map = visibleMapWindow(13).replace("a123", "abc13")
        fun select(screen: CarWithMapIdentity = proxy, anchor: String = car, visible: String = map) =
            carPlusMapWindow(listOf(screen), display(13, true).lines(), (anchor + "\n" + visible).lines(), 10456)?.first
        val bound = proxy.copy(windowToken = "abc13")
        assertEquals(bound, select())
        assertNull(select(anchor = car.replace("Id=13", "Id=0")))
        assertNull(select(anchor = car.replace("Uid=10456", "Uid=10457")))
        assertNull(select(anchor = car.replace("isVisible=true", "isVisible=false")))
        assertNull(select(anchor = car.replace("isOnScreen=true", "isOnScreen=false")))
        assertNull(select(anchor = car.replace("package=com.oplus.ocar", "package=com.oplus.ocar.other")))
        assertNull(select(visible = map.replace("abc13", "bad")))
        assertNull(select(visible = map + "\n" + visibleMapWindow(13)))
        assertNull(select(visible = visibleMapWindow(0)))
        assertNull(select(proxy.copy(id = 0)))
        assertNull(select(proxy.copy(type = 1)))
        assertNull(CarWithMapIdentity.parse(proxy.wire()))
        val reply = bound.wire() + "focused"
        assertEquals(bound, CarWithMapObservation.parse(reply, owner).source)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(reply, "com.baidu.carlife.vivo").source)
        assertNull(CarWithMapObservation.parse(bound.copy(ownerPackage = "unrelated.app").wire() + "focused", owner).source)
    }

    @Test fun carPlusDirectScreenSwitchRequiresUniqueVisibleWindowAndRetiresOldTicket() {
        val owner = CarWithSourceProvider.Oppo.packageName
        val first = full.copy(ownerPackage = owner)
        val other = first.copy(id = 14, uniqueId = "virtual:other")
        val displays = (display(13, true) + "\n" + display(14, false) + "\n" + display(0, true)).lines()
        val windows = visibleMapWindow(13).replace("a123", "abc13")
        fun select(visible: String) = carPlusMapWindow(listOf(first, other), displays, visible.lines(), first.ownerUid)?.first
        assertNull(select(visibleMapWindow(0)))
        assertNull(select(windows + "\n" + visibleMapWindow(14)))
        val selected = requireNotNull(select(windows))
        assertEquals("abc13", selected.windowToken)
        assertNull(CarWithMapObservation.parse(first.wire() + "focused", owner).source)
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val old = state.update(selected, service)
        val current = state.update(requireNotNull(select(visibleMapWindow(14))), service)
        assertEquals(0L, state.acquireWrite(old))
        assertFalse(state.clearIfCurrent(old))
        assertTrue(state.isCurrent(current))
    }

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

    @Test fun systemCarLifeRequiresASingleVisibleAmapWindowForTheDisplayUser() {
        val system = full.copy(name = "external", ownerPackage = "com.baidu.carlife.vivo")
        assertEquals(system, carWithMapIdentity(system.id, DisplayInfo(system.ownerPackage, system)))
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        assertEquals(system.copy(windowToken = "abc13"), activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()))
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visibleMapWindow(13).lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.lines()) { visible.replace("isVisible=true", "isVisible=false").lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), windows.replace("u0 ", "u1 ").lines()) { visible.lines() })
        assertNull(activeCarWithMapDisplay(listOf(system), display(13, true, ime = true).lines()) { visible.lines() })
        val second = system.copy(id = 14, uniqueId = "other")
        val displays = (windows + "\n" + display(14, false)).lines()
        val other = visibleMapWindow(14)
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) { (visible + "\n" + other).lines() })
        assertEquals(second.copy(windowToken = "a123"), activeCarWithMapDisplay(listOf(system, second), displays) { other.lines() })
        // Ambiguity on the first display must not turn the second into a unique match.
        assertNull(activeCarWithMapDisplay(listOf(system, second), displays) {
            listOf(visible, visibleMapWindow(13), other).flatMap { it.lines() }
        })
    }

    @Test fun carPlusAcceptsOnlyItsOwnVirtualDisplayWithAnUnambiguousUcarWindow() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "external map", ownerPackage = provider.packageName)
        val displayInfo = DisplayInfo(provider.packageName, source)
        assertEquals(source, carWithMapIdentity(source.id, displayInfo))
        assertNull(carWithMapIdentity(0, displayInfo))
        assertNull(carWithMapIdentity(source.id, DisplayInfo("other.app", source)))
        assertNull(CarWithMapIdentity.parse(source.copy(type = 1).wire()))
        assertNull(CarWithMapIdentity.parse(source.copy(ownerUid = 1000).wire()))
        assertFalse(source.copy(name = full.name).xiaomiParent)
        val windows = display(13, true)
        val visible = visibleMapWindow(13).replace("a123", "abc13")
        fun select(dump: String, maps: String = visible) =
            carPlusMapWindow(listOf(source), dump.lines(), maps.lines(), source.ownerUid)?.first
        assertEquals(source.copy(windowToken = "abc13"), select(windows))
        assertNull(select(windows.replace("u0 ", "u1 ")))
        assertNull(select(display(13, true, true)))
        assertNull(select(display(13, false), ""))
        assertEquals(source.copy(windowToken = "abc13"), select(display(13, false)))
        val card = source.copy(id = 12, uniqueId = "card")
        assertNull(carPlusMapWindow(listOf(source, card), (windows + "\n" + display(12, true)).lines(),
            (visible + "\n" + visibleMapWindow(12)).lines(), source.ownerUid))
    }

    @Test fun delayedObservationsCannotSwitchProviderOrClaimAnotherProvidersFocus() {
        val provider = CarWithSourceProvider.Oppo
        val source = full.copy(name = "map", ownerPackage = provider.packageName)
        val reply = source.wire() + "abc13" + "focused"
        val current = CarWithMapObservation.parse(reply, provider.packageName)
        assertEquals(source.copy(windowToken = "abc13"), current.source)
        assertTrue(current.focused == true)
        assertEquals(source.uniqueId, current.parentId)
        assertNull(CarWithMapObservation.parse(reply, CarWithSourceProvider.Xiaomi.packageName).source)
        assertNull(CarWithMapObservation.parse(full.wire() + "focused", provider.packageName).source)
        assertNull(CarWithMapObservation.parse(arrayOf("focused", full.uniqueId), provider.packageName).focused)
        assertEquals(false, CarWithMapObservation.parse(arrayOf("away", "no_unique_amap_window"), provider.packageName).focused)
    }

    @Test fun mainContextRequiresFocusOnTheParentDisplay() {
        val windows = (display(12, true) + "\n" + display(13, false)).lines()
        assertEquals(false, carWithForeground(listOf(mini, full), windows))
        assertEquals(true, carWithForeground(listOf(full), display(13, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true, true).lines()))
        assertNull(carWithForeground(listOf(full), display(13, true).replace("u0 ", "u1 ").lines()))
        assertNull(carWithForeground(listOf(full), listOf("DUMP TIMEOUT")))
    }

    @Test fun foregroundEntrySurvivesUncertainSamplesAndRearmsAfterLeaving() {
        val focus = CarWithForegroundEntry()
        focus.observe(true, full.uniqueId)
        val first = focus.current
        assertTrue(first > 0L)
        focus.observe(null, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertEquals(first, focus.current)
        focus.observe(false, null)
        assertEquals(0L, focus.current)
        focus.observe(true, full.uniqueId)
        assertTrue(focus.current > first)
    }

    @Test fun twoFocusedMapsKeepParentContextWithoutSelectingPixels() {
        val displays = (display(12, true) + "\n" + display(13, true)).lines()
        val candidates = listOf(mini, full)
        val pixels = activeCarWithMapDisplay(candidates, displays)
        assertNull(pixels)
        assertEquals(true, carWithForeground(candidates, displays))
        val observation = CarWithMapObservation.parse(arrayOf("focused", full.uniqueId))
        assertNull(observation.source)
        val entry = CarWithForegroundEntry()
        entry.observe(observation.focused, observation.parentId)
        assertTrue(entry.current > 0)
        val legacy = CarWithMapObservation.parse(mini.wire())
        assertEquals(mini, legacy.source)
        assertNull(legacy.focused)
    }

    internal class DisplayInfo(@JvmField val ownerPackageName: String?, source: CarWithMapIdentity) {
        @JvmField var logicalDensityDpi = 0
        @JvmField var state = 2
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
