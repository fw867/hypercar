package io.github.hypercar.spike

import io.github.hypercar.carui.readInstrumentMap
import io.github.hypercar.core.CarPlusHudHandoff
import io.github.hypercar.core.CarPlusHudPair
import io.github.hypercar.core.CarWithHudMapDemand
import io.github.hypercar.core.CarWithMapBindingState
import io.github.hypercar.core.CarWithMapIdentity
import org.junit.Assert.*
import org.junit.Test

class CarPlusSplitWindowTest {
    private val host = CarWithMapIdentity(10000, "virtual:host", "Car+", 1000, "", 5, 2736, 800, carPlusDpi = 280)
    private val card = host.copy(id = 10001, uniqueId = "virtual:card", name = "Map", width = 2087, height = 745)
    private val candidates = listOf(host, card)
    private val launcher = "Window{ab12 u0 com.oplus.ocar/.Launcher}"
    private val ucar = "Window{ef34 u0 com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity}"
    private fun display(id: Int, title: String) =
        listOf("Display: mDisplayId=$id", "mCurrentFocus=$title", "mImeWindow=null")

    private fun window(id: Int, title: String, uid: Int, pkg: String) = listOf(
        "Window #1 $title:", "  mDisplayId=$id", "  mOwnerUid=$uid package=$pkg",
        "  mHasSurface=true isReadyForDisplay()=true", "  isOnScreen=true", "  isVisible=true",
        "  mDrawState=HAS_DRAWN")

    private val hostFocus = display(host.id, launcher)
    private val cardFocus = display(card.id, ucar)
    private val focus = hostFocus + cardFocus
    private val desktop = window(host.id, launcher, 10124, "com.oplus.ocar")
    private fun map(id: Int = card.id) = window(id, ucar, 10314, "com.autonavi.minimap")
    private val details = desktop + map()
    private fun layers(hostId: String, mapId: String) = desktop + "mSurfaceController=Surface(name=host#3)/@0x$hostId" +
        map() + "mSurface=Surface(name=map#42)/@0x$mapId"

    private fun select(displays: List<String> = focus, windows: List<String> = details,
        screens: List<CarWithMapIdentity> = candidates, hud: ((CarPlusHudPair) -> Unit)? = null) =
        carPlusMapWindow(screens, displays, windows, 10124, { 10314 }, splitHud = hud, splitVideo = true)

    @Test fun onlyTheSmallerVisibleUcarDisplayCanProvidePixels() {
        val src = requireNotNull(select(hud = { error("not HUD-only") })).first
        assertEquals(card, src.displayOnly())
        assertEquals(host, src.carPlusSplitHost)
        assertEquals("ef34", src.windowToken)
        assertEquals("ab12", src.carPlusHostToken)
        assertEquals(src, select(hostFocus + display(card.id, "null"), map() + desktop, candidates.reversed())?.first)
        assertEquals(src, select(focus + display(0, ucar), details + map(0))?.first)
        val titled = "Window{ab12 u0 CarDesktop}"
        assertEquals(src, select(display(host.id, titled) + cardFocus,
            window(host.id, titled, 10124, "com.oplus.ocar") + map())?.first)
        assertNull(select(hostFocus + display(0, ucar), desktop + map(0)))
        assertNull(select(windows = desktop + map() + map(host.id)))
        assertNull(select(windows = desktop))
        assertNull(select(windows = map()))
        assertNull(select(windows = details + "DUMP TIMEOUT"))
        assertNull(select(screens = candidates + card.copy(id = 201)))
        for (bad in listOf(host.copy(id = 0), host.copy(type = 1), host.copy(ownerUid = 10001),
                host.copy(uniqueId = card.uniqueId), host.copy(width = card.width, height = card.height),
                host.copy(height = card.height - 1))) {
            assertNull(select(screens = listOf(card, bad)))
        }
        assertNull(select(screens = listOf(host, card.copy(type = 1))))
    }

    @Test fun invalidSplitPairsDoNotPublishHudOrMaskTheHostMismatch() {
        fun reject(candidate: CarWithMapIdentity, hostToken: String = "ab12") {
            var reason = ""
            assertNull(carPlusMapWindow(listOf(candidate, card),
                focus.map { it.replace("ab12", hostToken) },
                details.map { it.replace("ab12", hostToken) }, 10124, { 10314 },
                splitHud = { error("invalid pair reached HUD fallback") }, splitVideo = true,
                reject = { reason = it }))
            assertEquals("carplus_host_other_display", reason)
        }
        reject(host.copy(width = card.width, height = card.height))
        reject(host.copy(width = card.width - 1))
        reject(host.copy(uniqueId = card.uniqueId))
        reject(host, "ef34")
    }

    @Test fun hiddenReplacingOrCompetingWindowsNeverAuthorizeVideo() {
        for ((from, to) in listOf("10124" to "10125", "10314" to "10315", "u0 " to "u1 ",
            "package=com.oplus.ocar" to "package=com.oplus.ocar.other",
            "package=com.autonavi.minimap" to "package=other", "HAS_DRAWN" to "DRAW_PENDING",
            "isOnScreen=true" to "isOnScreen=false", "isVisible=true" to "isVisible=false")) {
            assertNull(select(windows = details.map { it.replace(from, to) }))
        }
        for (flag in listOf("mObscured=true", "mAnimatingExit=true", "mRemoveOnExit=true", "mLastHidden=true",
            "mSurfaceController=null", "mSurface=Surface(name=gone#20)/@0x0", "mDisplayId=0", "mOwnerUid=10314 package=other")) {
            assertNull(select(windows = details + flag))
            assertNull(select(windows = desktop + flag + map()))
        }
        for (id in listOf(card.id, host.id)) {
            assertNull(select(windows = details + window(id, "Window{ff u0 org.example/.Main}", 10999, "org.example")))
        }
        assertNull(select(windows = details + window(card.id, "Window{fff u0 Overlay}", 10314, "com.autonavi.minimap")))
        assertNull(select(displays = focus + "type=ime visible=true"))
        assertNull(select(displays = hostFocus + "type=ime visible=true" + cardFocus))
        assertNull(select(displays = display(host.id, "null") + cardFocus))
        assertNull(select(displays = hostFocus + display(card.id, launcher)))
        var fallback: CarPlusHudPair? = null
        assertNull(select(displays = focus + "mTopFullscreenOpaqueWindowState=$launcher", hud = { fallback = it }))
        assertEquals(CarPlusHudPair(card, host, "ef34", "ab12"), fallback)
        assertNull(select(displays = hostFocus + "mTopFullscreenOpaqueWindowState=$ucar" + cardFocus))
    }

    @Test fun sameWindowsWithRecreatedSurfacesKeepHudButInvalidateVideo() {
        val both = layers("a12", "b34")
        val first = requireNotNull(select(windows = both)).first
        val hud = CarPlusHudPair(card, host, "ef34", "ab12")
        assertEquals(first, CarWithMapIdentity.parse(first.wire()))
        for (windows in listOf(layers("a13", "b34"), layers("a12", "b35"), details)) {
            val next = requireNotNull(select(windows = windows)).first
            assertNotEquals(first, next)
            assertTrue(first.sameSplitWindows(next))
            assertTrue(hud.matchesVideo(next))
            assertFalse(carPlusWriteProof(first, { true }, { if (it == "displays") focus else windows },
                { d, w -> select(d, w)?.first }, { true }))
        }
        assertNull(select(windows = both + "mSurfaceController=Surface(name=map#42)/@0xb35"))
        assertNull(select(windows = layers("000", "b34")))
    }

    @Test fun captureFirstRetiresPixelsButRediscoveryCanConfirmTheSameHudGeneration() {
        val state = CarWithMapBindingState<Any>()
        val handoff = CarPlusHudHandoff()
        val demand = CarWithHudMapDemand()
        val service = Any()
        val access = Any()
        val first = requireNotNull(select()).first
        val old = state.update(first, service, access)
        val proof = requireNotNull(demand.confirm(null, 1, 100, 110))
        val replaced = requireNotNull(select(windows = details + "mSurface=Surface(name=map#42)/@0xb35"))
        assertNotEquals(first, replaced.first)
        assertNull(carPlusCaptureProof(first, { true }, { replaced }, { error("no fallback") },
            { _, _ -> error("no fallback") }) {
            assertTrue(state.clearAfterCapture(old, 2, 2))
            handoff.retire(old, proof)
        })
        assertNull(state.current)
        assertEquals(0L, state.acquireWrite(old))
        val recovered = handoff.take(service, access, replaced.first, null)
        val fresh = requireNotNull(demand.confirm(recovered, 3, 500, 510))
        assertEquals(proof.generation, fresh.generation)
        assertEquals(100L, proof.sampledAt)
        assertNull(handoff.take(service, access, replaced.first, null))
        val next = state.update(replaced.first, service, access)
        assertNotEquals(old.generation, next.generation)
        assertFalse(state.clearAfterCapture(old, 2, 3))
        assertTrue(state.isCurrent(next))

        val pair = CarPlusHudPair(card, host, "ef34", "ab12")
        handoff.retire(next, fresh)
        val hud = handoff.take(service, access, null, pair)
        assertEquals(fresh.generation, demand.confirm(hud, 4, 600, 610)?.generation)
        handoff.retire(next, fresh)
        val expired = handoff.take(service, access, first, null)
        assertEquals(5L, demand.confirm(expired, 5, 2200, 3000)?.generation)
    }

    @Test fun handoffIsOneShotAndCannotCrossARebindScreenChangeOrReset() {
        val state = CarWithMapBindingState<Any>()
        val handoff = CarPlusHudHandoff()
        val source = requireNotNull(select()).first
        val service = Any()
        val access = Any()
        val ticket = state.update(source, service, access)
        val proof = CarWithHudMapDemand.Proof(1, 100)
        fun reject(next: CarWithMapIdentity?, binder: Any = service, grant: Any = access) {
            handoff.retire(ticket, proof)
            assertNull(handoff.take(binder, grant, next, null))
            assertNull(handoff.take(service, access, source, null))
        }
        reject(null)
        reject(source, binder = Any())
        reject(source, grant = Any())
        reject(source.copy(id = 0))
        reject(source.copy(windowToken = "aaa"))
        reject(source.copy(carPlusHostToken = "aaa"))
        reject(source.copy(carPlusDpi = 320))
        reject(source.copy(carPlusSplitHost = host.copy(uniqueId = "virtual:new")))
        reject(source.copy(carPlusSplitHost = null))
        handoff.retire(ticket, proof)
        handoff.clear()
        assertNull(handoff.take(service, access, source, null))
    }

    @Test fun switchingEitherSurfaceDuringCaptureOrBeforeWriteRetiresOnlyTheOldImage() {
        val src = requireNotNull(select()).first
        val changedHost = candidates.map { if (it == host) it.copy(carPlusDpi = 300) else it }
        var checks = 0
        var lost = 0
        var released = 0
        val stale = readInstrumentMap<Int, Int>(10314, 0, window = {
            carPlusCaptureProof(src, { true }, {
                select(screens = if (checks++ == 0) candidates else changedHost)
            }, { error("fresh complete snapshot") }, { _, _ -> error("no fallback") }, { lost++ })
        }, captureUid = { it }, publish = { error("stale post-capture sample") }, release = { released++ })
        assertNull(stale)
        assertEquals(2, checks)
        assertEquals(1, lost)
        assertEquals(1, released)
        fun canWrite(displays: List<String> = focus, windows: List<String> = details,
            screens: List<CarWithMapIdentity> = candidates) = carPlusWriteProof(src, { true },
            { if (it == "displays") displays else windows }, { d, w -> select(d, w, screens)?.first }, { true })
        assertTrue(canWrite())
        assertFalse(canWrite(screens = changedHost))
        assertFalse(canWrite(screens = listOf(host.copy(uniqueId = "new"), card)))
        assertFalse(canWrite(screens = listOf(host, card.copy(width = 2000))))
        for (old in listOf("ab12", "ef34")) {
            assertFalse(canWrite(focus.map { it.replace(old, "4321") }, details.map { it.replace(old, "4321") }))
        }
        assertFalse(canWrite(display(host.id, ucar) + display(card.id, "null"), desktop + map(host.id)))
        assertTrue(canWrite())
    }

    @Test fun discoveryCaptureAndWriteUseIndependentCombinedSnapshots() {
        val reader = CarPlusCombinedQuery()
        val src = requireNotNull(select()).first
        var queries = 0
        fun sample(source: CarWithMapIdentity?, windows: List<String>) = reader.read(source, 120L, { 1L }, {
            assertEquals("visible", it)
            queries++
            listOf("WINDOW MANAGER DISPLAY CONTENTS") + focus + windows + "mGlobalConfiguration={}"
        }) { d, w -> select(d, w) }?.first
        assertEquals(src, sample(null, details))
        assertEquals(src, sample(src, details))
        assertEquals(src, sample(src, details))
        assertNull(sample(src, desktop))
        assertEquals(4, queries)
        assertTrue(ShellInstrumentMap.earlyMirrorRetry(src))
        assertFalse(ShellInstrumentMap.earlyMirrorRetry(null))
        assertFalse(ShellInstrumentMap.earlyMirrorRetry(card))
        val full = host.copy(windowToken = "ef34", carPlusHostToken = "ab12")
        val fullFocus = display(host.id, ucar) + display(card.id, "null")
        val fullWindows = desktop + map(host.id)
        assertEquals(listOf(host), carPlusProofCandidates(full, fullFocus, fullWindows) { error("single focused map") })
        assertEquals(candidates, carPlusProofCandidates(full, fullFocus, fullWindows + map()) { candidates })
        assertEquals(candidates, carPlusProofCandidates(src, focus, details) { candidates })
    }

    @Test fun mergedHudOnlyIsRecheckedWithFreshSectionsBeforeWithdrawingVideo() {
        val incomplete = hostFocus + cardFocus.filterNot { "mCurrentFocus=" in it }
        val complete = hostFocus + display(card.id, "null")
        var seen: CarPlusHudPair? = null
        assertNull(select(incomplete, details, hud = { seen = it }))
        assertNotNull(seen)
        val reader = CarPlusCombinedQuery()
        var now = 0L
        val queries = mutableListOf<String>()
        fun observe(quick: List<String>, full: List<String>, windows: List<String> = details,
            visible: List<String> = details): CarPlusDiscovery {
            queries.clear()
            return reader.discover({ now }, { section, _ ->
                queries.add(section)
                when (section) {
                    "visible" -> listOf("WINDOW MANAGER DISPLAY CONTENTS") + quick + visible + "mGlobalConfiguration={}"
                    "displays" -> full
                    "windows" -> windows
                    else -> error("unexpected section")
                }
            }) { d, w, hud, _ -> select(d, w, hud = hud) }
        }
        val video = observe(incomplete, complete) as CarPlusDiscovery.Video
        assertEquals(complete, video.displays)
        assertEquals(card, video.source.displayOnly())
        assertEquals(listOf("visible", "displays", "windows"), queries)
        now = 1000L
        assertTrue(observe(incomplete, complete) is CarPlusDiscovery.Video)
        assertEquals(listOf("displays", "windows"), queries)
        now = 2000L
        assertTrue(observe(incomplete, complete) is CarPlusDiscovery.Video)
        assertEquals(listOf("visible", "displays", "windows"), queries)
        now = 4000L
        assertTrue(observe(complete, incomplete, visible = layers("ab", "cd")) is CarPlusDiscovery.Video)
        assertEquals(listOf("visible"), queries)
        assertEquals(seen, (observe(incomplete, incomplete) as CarPlusDiscovery.Hud).pair)
        now = 6000L
        // A fresh contradiction invalidates even the provisional HUD-only pair.
        assertTrue(observe(incomplete, complete, desktop + map(0)) is CarPlusDiscovery.Away)
    }

    @Test fun missingLayerFieldsRequireFreshProofButAChangedLayerCannotBeRetried() {
        val original = layers("aa", "bb")
        val changed = layers("aa", "cc")
        val src = requireNotNull(select(windows = original)).first
        fun dump(windows: List<String>) = listOf("WINDOW MANAGER DISPLAY CONTENTS") + focus +
            windows + "mGlobalConfiguration={}"
        val result = CarPlusCombinedQuery().discover({ 0L }, { section, _ ->
            when (section) {
                "visible" -> dump(details)
                "displays" -> focus
                else -> original
            }
        }) { d, w, hud, _ -> select(d, w, hud = hud) }
        assertEquals(src, (result as CarPlusDiscovery.Video).source)

        fun merged(windows: List<String>) = CarPlusCombinedQuery().read(src, 120L, { 1L },
            { dump(windows) }, { d, w -> select(d, w) })
        assertNull(merged(details))
        val noHostLayer = details + "mSurface=Surface(name=map#42)/@0xbb"
        assertNull(merged(noHostLayer))
        var lost = 0
        fun capture(quick: List<String>, full: List<String>?) = carPlusCaptureProof(src, { true },
            { merged(quick) }, { section ->
                if (full == null) error("known layer conflict must veto the frame")
                if (section == "displays") focus else full
            }, { d, w -> select(d, w) }, { lost++ })
        assertNotNull(capture(noHostLayer, original))
        assertNull(capture(details, changed))
        assertEquals(1, lost)
        assertNull(capture(changed, null))
        assertEquals(2, lost)
        assertNull(capture(details, listOf("DUMP TIMEOUT")))
        assertEquals(2, lost)
        assertFalse(carPlusWriteProof(src, { true }, { if (it == "displays") focus else changed },
            { d, w -> select(d, w)?.first }, { true }))
    }

    @Test fun lateFullWindowSectionCannotRestoreEitherVideoOrAnOlderHud() {
        val incomplete = hostFocus + cardFocus.filterNot { "mCurrentFocus=" in it }
        var now = 100L
        var selections = 0
        val result = CarPlusCombinedQuery().discover({ now }, { section, deadline ->
            when (section) {
                "visible" -> listOf("WINDOW MANAGER DISPLAY CONTENTS") + incomplete + details + "mGlobalConfiguration={}"
                "displays" -> focus
                else -> { now = deadline; details }
            }
        }) { d, w, hud, _ ->
            selections++
            select(d, w, hud = hud)
        }
        assertEquals(1, selections)
        assertEquals(600L, now)
        assertEquals("dump_timeout stage=window", (result as CarPlusDiscovery.Away).reason)
    }
}
