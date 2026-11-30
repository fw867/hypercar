package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class CarWithMapBindingTest {
    private fun wire(id: String = "12", unique: String = "virtual:carlink,17", name: String = "com.xiaomi.ucar.minimap",
                     owner: String = "com.miui.carlink", type: String = "5") =
        arrayOf(id, unique, name, "10234", owner, type, "1280", "720")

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

    @Test fun sameDisplayAfterServiceRestartGetsANewGeneration() {
        val state = CarWithMapBindingState<Any>()
        val source = CarWithMapIdentity.parse(wire())!!
        val before = state.update(source, Any())!!
        val after = state.update(source, Any())!!
        assertFalse(state.isCurrent(before))
        assertNotEquals(before.generation, after.generation)
    }
}
