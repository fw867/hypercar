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
