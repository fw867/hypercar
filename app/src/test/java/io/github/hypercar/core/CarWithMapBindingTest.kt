package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class CarWithMapBindingTest {
    private fun wire(id: String = "12", unique: String = "virtual:carlink,17", name: String = "com.xiaomi.ucar.minimap",
                     owner: String = "com.miui.carlink", type: String = "5") =
        arrayOf(id, unique, name, "10234", owner, type, "1280", "720")

    @Test fun timedOutObserverLeavesRoomForRecoveryAndCannotReleaseTheReplacement() {
        val probes = CarWithMapProbes()
        assertTrue(probes.start(1))
        assertFalse(probes.start(2))
        probes.retire(1)
        assertTrue(probes.start(2))
        probes.retire(1)
        probes.finish(1)
        assertFalse(probes.available())
        probes.retire()
        assertTrue(probes.start(3))
        probes.retire(3)
        assertFalse(probes.start(4)) // Both workers are still in Binder calls.
        probes.finish(2)
        assertTrue(probes.start(4))
        probes.finish(3)
        assertFalse(probes.available())
        probes.finish(4)
        assertTrue(probes.available())
    }

    @Test fun carWithHandoffDiagnosticsCannotProvideAPhoneDisplayOrParentAsMap() {
        for (fields in listOf(arrayOf("away", "no_unique_amap_window"), arrayOf("focused", "virtual:parent"),
                wire(id = "0") + "focused")) assertNull(CarWithMapObservation.parse(fields).source)
        assertEquals(12, CarWithMapObservation.parse(wire() + "away").source?.id)
    }

    @Test fun hudDemandExpiresAndRepeatedReadsCannotKeepAnOldWindowProofAlive() {
        val demand = CarWithHudMapDemand()
        assertFalse(demand.active(0))
        demand.request(100)
        assertTrue(demand.active(5099))
        assertFalse(demand.active(5100))
        demand.request(5200)
        assertFalse(demand.verified(100, 5200))
        demand.request(7699)
        assertTrue(demand.active(7700))
        assertTrue(demand.verified(5200, 7699))
        assertFalse(demand.verified(5200, 7700))
        assertFalse(demand.verified(7701, 7700))
        demand.clear()
        assertFalse(demand.active(7701))
    }

    @Test fun stalledConfirmationCannotRenewThePreviousHudRouteEvenWhileVideoContinues() {
        val demand = CarWithHudMapDemand()
        val state = CarWithMapBindingState<Any>()
        val owner = "com.oplus.ocar"
        val source = requireNotNull(CarWithMapObservation.parse(
            wire(name = "Car+ navigation", owner = owner) + "aa12" + "focused", owner).source)
        val service = Any()
        val video = state.update(source, service)
        val first = requireNotNull(demand.confirm(null, 1, 100, 110))
        assertSame(first, demand.confirm(first, 2, 1100, 2599))
        // The callback comes back exactly as the previous proof expires.
        val next = requireNotNull(demand.confirm(first, 3, 2100, 3600))
        assertNotEquals(first.generation, next.generation)
        assertFalse(demand.verified(first.sampledAt, 3600))
        assertTrue(demand.verified(next.sampledAt, 3600))
        assertSame(video, state.update(source, service))
        val encoder = requireNotNull(state.forEncoder(video))
        assertEquals(video.generation, encoder.generation)
        assertSame(next, demand.confirm(next, 4, 3800, 3900))
        assertFalse(state.isCurrent(video))
        assertTrue(state.isCurrent(encoder))
    }

    @Test fun expiredOrOutOfOrderObservationCannotReviveTheSameWindowOrExtendItsLease() {
        val demand = CarWithHudMapDemand()
        val fresh = requireNotNull(demand.confirm(null, 3, 5000, 5100))
        assertNull(demand.confirm(fresh, 2, 4900, 5200))
        assertNull(demand.confirm(fresh, 4, 5300, 7800))
        assertEquals(5000L, fresh.sampledAt)
        val afterGap = requireNotNull(demand.confirm(fresh, 5, 7900, 8000))
        assertNotEquals(fresh.generation, afterGap.generation)
        // An authorization change or missing window discards the preceding proof.
        val reattached = requireNotNull(demand.confirm(null, 6, 8100, 8200))
        assertNotEquals(afterGap.generation, reattached.generation)
    }

    @Test fun linkHudRequiresTheCurrentProvidersVerifiedAmapWindow() {
        val owner = "com.oplus.ocar"
        val direct = wire(name = "Car+ navigation", owner = owner)
        fun plus(fields: Array<String>) = CarWithMapObservation.parse(fields, owner).source
        val full = requireNotNull(plus(direct + "carplus:320:aa12" + "focused"))
        assertTrue(full.boundCarPlusAmap)
        assertTrue(full.boundLinkAmap)
        assertFalse(full.boundXiaomiAmap)
        assertFalse(full.displayOnly().boundLinkAmap)
        assertNull(plus(direct + "focused"))
        assertNull(plus(direct + "aa12" + "bad-focus"))
        assertNull(plus(direct + "amap:aa12:c.10234.320.42.ab" + "focused"))
        assertNull(plus(direct.copyOf().apply { this[0] = "0" } + "aa12" + "focused"))
        val anonymous = direct.copyOf().apply { this[3] = "1000"; this[4] = "" }
        assertNull(plus(anonymous + "aa12" + "focused"))
        assertNull(plus(anonymous + "aa12" + "aa12" + "focused"))
        assertTrue(requireNotNull(plus(anonymous + "aa12" + "bb13" + "away")).boundCarPlusAmap)
        val xiaomi = wire(unique = "virtual:com.miui.carlink,10234,com.xiaomi.ucar.minimap,1") +
            "amap:aa12:c.10271.320.42.ab" + "away"
        assertNull(plus(xiaomi))
        val mini = requireNotNull(CarWithMapObservation.parse(xiaomi).source)
        assertTrue(mini.boundXiaomiAmap)
        assertFalse(mini.boundCarPlusAmap)
        assertTrue(mini.boundLinkAmap)
        val system = "com.baidu.carlife.vivo"
        val systemMap = CarWithMapObservation.parse(wire(owner = system) + "aa12" + "focused", system)
        assertFalse(requireNotNull(systemMap.source).boundLinkAmap)
    }

    @Test fun carPlusHudKeepsTheWindowGenerationUntilUcarOrHostIsReplaced() {
        val owner = "com.oplus.ocar"
        val host = wire(name = "Car+ navigation", owner = "").apply { this[3] = "1000" }
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        fun observe(window: String, anchor: String) = state.update(requireNotNull(
            CarWithMapObservation.parse(host + window + anchor + "focused", owner).source), service)
        val first = observe("aa12", "bb13")
        assertSame(first, observe("aa12", "bb13"))
        val switched = observe("aa12", "cc14")
        assertNotEquals(first.generation, switched.generation)
        assertFalse(state.isCurrent(first))
        val replaced = observe("dd15", "cc14")
        assertNotEquals(switched.generation, replaced.generation)
        assertFalse(state.isCurrent(switched))
        state.clear()
        assertNotEquals(replaced.generation, observe("dd15", "cc14").generation)
    }

    @Test fun rejectsMainPhysicalUnknownOrMalformedDisplays() {
        assertNull(CarWithMapIdentity.parse(wire(id = "0")))
        assertNull(CarWithMapIdentity.parse(wire(type = "1")))
        assertNull(CarWithMapIdentity.parse(wire(owner = "other.app")))
        assertNull(CarWithMapIdentity.parse(wire(name = "CarWith whole screen")))
        assertNull(CarWithMapIdentity.parse(wire(unique = "")))
        assertNull(CarWithMapIdentity.parse(wire().also { it[3] = "1000" }))
        assertNull(CarWithMapIdentity.parse(wire().also { it[6] = "0" }))
        assertNull(CarWithMapIdentity.parse(wire().also { it[7] = "16385" }))
        assertNull(CarWithMapIdentity.parse(arrayOf("12")))
        assertNotNull(CarWithMapIdentity.parse(wire()))
    }

    @Test fun systemCarLifeAcceptsOnlyRecognizedVirtualDisplayOwners() {
        for (pkg in listOf("com.baidu.carlife.vivo", "com.baidu.carlife.xiaomi", "com.baidu.carlife.honor")) {
            val display = wire(name = "navigation", owner = pkg)
            assertEquals(pkg, CarWithMapIdentity.parse(display)?.ownerPackage)
            assertNull(CarWithMapObservation.parse(display + "focused", pkg).source)
            val observed = CarWithMapObservation.parse(display + "abc" + "focused", pkg)
            assertEquals(pkg, observed.source?.ownerPackage)
            assertEquals(true, observed.focused)
            assertNull(CarWithMapObservation.parse(display + "focused", "com.baidu.carlife").source)
            assertNull(CarWithMapObservation.parse(display + "focused").source)
            assertNull(CarWithMapIdentity.parse(wire(owner = pkg, name = "")))
            assertNull(CarWithMapIdentity.parse(wire(owner = pkg, type = "1")))
            assertNull(CarWithMapIdentity.parse(wire(owner = "$pkg.clone")))
        }
    }

    @Test fun carLifeWindowChangeOnReusedDisplayCannotPublishAnOldSample() {
        val owner = "com.baidu.carlife.vivo"
        val source = wire(owner = owner, name = "navigation")
        fun observe(token: String) = CarWithMapObservation.parse(source + token + "focused", owner).source
        assertNull(observe(""))
        assertNull(observe("invalid-token"))
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val first = state.update(requireNotNull(observe("aa12")), service)
        val second = state.update(requireNotNull(observe("bb13")), service)
        assertEquals(second.source, CarWithMapIdentity.parse(second.source.wire()))
        assertNotEquals(first.generation, second.generation)
        assertEquals(0L, state.acquireWrite(first))
        val again = state.update(requireNotNull(observe("aa12")), service)
        assertFalse(state.isCurrent(first))
        assertFalse(state.isCurrent(second))
        assertFalse(state.clearIfCurrent(first))
        assertFalse(state.clearIfCurrent(second))
        assertTrue(state.isCurrent(again))
        assertTrue(state.clearIfCurrent(again))
        assertFalse(state.clearIfCurrent(again))
        assertEquals(0L, state.acquireWrite(again))
    }

    @Test fun resizeAndNumericDisplayReuseRetireTheOldBinding() {
        val state = CarWithMapBindingState<Any>()
        val service = Any()
        val first = state.update(CarWithMapIdentity.parse(wire())!!, service)!!
        assertSame(first, state.update(CarWithMapIdentity.parse(wire())!!, service))
        val reused = state.update(CarWithMapIdentity.parse(wire(unique = "virtual:carlink,18"))!!, service)!!
        assertNotEquals(first.generation, reused.generation)
        assertFalse(state.isCurrent(first))
        assertEquals(0L, state.acquireWrite(first))
        val stamp = state.acquireWrite(reused)
        assertNotEquals(0L, stamp)
        state.releaseWrite(stamp)
        val resized = state.update(reused.source.copy(width = 960), service)
        assertNotEquals(reused.generation, resized.generation)
        assertFalse(state.isCurrent(reused))
        state.clear()
        assertNull(state.current)
        assertFalse(state.isCurrent(reused))
    }

    @Test fun stopShowOnSameWindowRetiresOldCaptureAndWriteCallbacks() {
        val state = CarWithMapBindingState<Any>()
        val source = requireNotNull(CarWithMapIdentity.parse(wire()))
        val service = Any()
        val access = Any()
        val observed = state.update(source, service, access)
        val old = requireNotNull(state.forEncoder(observed))
        val next = requireNotNull(state.forEncoder(old))
        assertEquals(old.generation, next.generation)
        assertNull(state.forEncoder(old))
        assertFalse(state.clearIfCurrent(old))
        assertEquals(0L, state.acquireWrite(old))
        assertSame(next, state.update(source, service, access))
        val stamp = state.acquireWrite(next)
        assertNotEquals(0L, stamp)
        state.releaseWrite(stamp)
    }

    @Test fun sameShellAfterReauthorizationCannotWriteThePreviousSample() {
        val state = CarWithMapBindingState<Any>()
        val source = CarWithMapIdentity.parse(wire())!!
        val service = Any()
        val first = state.update(source, service, Any())
        val grant = Any()
        val restored = state.update(source, service, grant)
        assertSame(restored, state.update(source, service, grant))
        assertNotEquals(first.generation, restored.generation)
        assertFalse(state.isCurrent(first))
        assertEquals(0L, state.acquireWrite(first))
    }

    @Test fun sameDisplayAfterServiceRestartGetsANewGeneration() {
        val state = CarWithMapBindingState<Any>()
        val source = CarWithMapIdentity.parse(wire())!!
        val before = state.update(source, Any())!!
        val after = state.update(source, Any())!!
        assertFalse(state.isCurrent(before))
        assertNotEquals(before.generation, after.generation)
    }
}
