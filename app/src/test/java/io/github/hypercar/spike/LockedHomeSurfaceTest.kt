package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class LockedHomeSurfaceTest {
    @Test fun retirementCannotFinishAReattachedDisplayOrOneBelongingToAnotherProvider() {
        fun admitted(id: Int = 18, name: String = "hypercar-map-amap", retiring: Boolean = true,
                     attached: Boolean = false, finish: Boolean = true, current: Boolean = true) =
            admitAmapDisplayRemoval(id, name, retiring, attached, finish, current)
        assertTrue(admitted())
        assertFalse(admitted(id = 0))
        assertFalse(admitted(name = "hypercar-map-amap_auto"))
        assertFalse(admitted(attached = true))
        assertFalse(admitted(retiring = false))
        assertTrue(admitted(retiring = false, attached = true, finish = false))
        assertFalse(admitted(retiring = false, attached = true, finish = false, current = false))
    }

    @Test fun powerAdmissionSeparatesMediaFromHomeMapsAndIdleMusic() {
        val media = "hypercar-media-card"
        assertTrue(projectionPowerTarget(18, media, media = true))
        assertFalse(projectionPowerTarget(18, media, media = false))
        for (id in listOf(-1, 0)) assertFalse(projectionPowerTarget(id, media, media = true))
        for (name in listOf("hypercar-map-amap", "hypercar-d1")) {
            assertTrue(projectionPowerTarget(6, name, media = false))
            assertFalse(projectionPowerTarget(6, name, media = true))
        }
        for (name in listOf("hypercar-music", "hypercar-media-card-old", "Built-in Screen", "")) {
            assertFalse(projectionPowerTarget(18, name, media = true))
        }
    }

    private class Display {
        private val lock = Any()
        var attached: String? = "old"
        var registered = true
        var previousValid = true
        var ownerCurrent = true
        var current: () -> Boolean = { true }
        var onAttach: (String?) -> Unit = {}
        val order = mutableListOf<String?>()
        val output = LockedProjectionOutput(lock, "old",
            attached = { expected -> Thread.holdsLock(lock) && registered && attached === expected },
            previousValid = { previousValid },
            ownerCurrent = { ownerCurrent },
            current = { current() },
            attach = {
                assertTrue(Thread.holdsLock(lock))
                order.add(it)
                onAttach(it)
                attached = it
            })

        fun reconnect(id: Int = 41, name: String = "hypercar-d1", flags: Int = 0xb88,
                      wait: () -> Boolean = { true }) =
            output.reconnectHome(id, name, flags, "same", "temp") {
                assertFalse(Thread.holdsLock(lock))
                wait()
            }
    }

    @Test fun amapRedrawIsExclusiveToTheCurrentSecondaryUcarOutput() {
        val d = Display()
        fun retry(id: Int, name: String, wait: () -> Boolean = { true }) =
            d.output.reconnectAmap(id, name, "same", "temp", wait)
        assertFalse(retry(0, "hypercar-map-amap"))
        assertFalse(retry(41, "hypercar-d1"))
        assertFalse(retry(41, "hypercar-map-amap_auto"))
        assertTrue(d.order.isEmpty())
        assertFalse(retry(41, "hypercar-map-amap") { d.current = { false }; true })
        assertEquals("old", d.attached)
        d.current = { true }
        assertFalse(retry(41, "hypercar-map-amap") { d.attached = "new"; true })
        assertEquals("new", d.attached)
        d.attached = "old"
        assertTrue(retry(41, "hypercar-map-amap"))
        assertEquals("same", d.attached)
    }

    @Test fun repairRequiresExactHostUidAndPrivilegedService() {
        for (service in listOf(2000, 0)) {
            assertTrue(lockedProjectionCaller(112_345, 112_345, service))
            assertFalse(lockedProjectionCaller(112_345, 12_345, service))
            assertFalse(lockedProjectionCaller(112_345, 112_346, service))
        }
        assertFalse(lockedProjectionCaller(12_345, 12_345, 12_345))
    }

    @Test fun rejectPhoneMapNonIsolatedAndStaleDisplaysBeforeDetaching() {
        val d = Display()
        assertFalse(d.reconnect(id = 0))
        assertFalse(d.reconnect(name = "hypercar-map-amap"))
        assertFalse(d.reconnect(name = "other"))
        assertFalse(d.reconnect(flags = 0xa88))
        d.current = { false }
        assertFalse(d.reconnect())
        assertTrue(d.order.isEmpty())
    }

    @Test fun refreshChecksDisplayRoleAndRechecksOutputAfterAdmission() {
        assertFalse(lockedProjectionTarget(0, "hypercar-d1", map = false))
        assertFalse(lockedProjectionTarget(41, "hypercar-map-amap", map = false))
        assertFalse(lockedProjectionTarget(41, "hypercar-d1", map = true))
        assertTrue(lockedProjectionTarget(41, "hypercar-map-amap", map = true))
        val d = Display()
        d.current = { false }
        assertFalse(d.output.refresh("same"))
        d.current = { d.attached = "fullscreen"; true }
        assertFalse(d.output.refresh("same"))
        assertEquals("fullscreen", d.attached)
        assertTrue(d.order.isEmpty())
        assertTrue(Display().output.refresh("same"))
    }

    @Test fun pageSwitchOrReconnectionDuringFenceMustKeepTheNewOutput() {
        for (next in listOf("new session", null)) for (locked in listOf(true, false)) {
            val d = Display()
            assertFalse(d.reconnect {
                d.attached = next
                d.current = { locked }
                true
            })
            assertEquals(next, d.attached)
            assertEquals(listOf("temp"), d.order)
        }
    }

    @Test fun ownerDeathAndInvalidPreviousSurfaceCannotLeaveReaderAttached() {
        for (frame in listOf(true, false)) for (ownerAlive in listOf(true, false)) {
            val d = Display()
            assertFalse(d.reconnect {
                d.previousValid = false
                d.ownerCurrent = ownerAlive
                frame
            })
            assertNull(d.attached)
            assertEquals(listOf("temp", null), d.order)
        }
        val dead = Display()
        assertFalse(dead.reconnect { dead.ownerCurrent = false; true })
        assertEquals(listOf("temp", "old"), dead.order)
        assertEquals("old", dead.attached)
    }

    @Test fun losingTheLeaseDuringReentrantAdmissionCannotInstallAReplacement() {
        val d = Display()
        assertFalse(d.reconnect {
            d.current = { d.ownerCurrent = false; true }
            true
        })
        assertEquals(listOf("temp", "old"), d.order)
    }

    @Test fun reusedDisplayIdOrNewOutputCannotBeDetachedByStaleCleanup() {
        for (reuse in listOf(true, false)) {
            val d = Display()
            assertFalse(d.reconnect {
                if (reuse) d.registered = false else d.attached = "replacement"
                d.previousValid = false
                d.ownerCurrent = false
                true
            })
            assertEquals(listOf("temp"), d.order)
        }
    }

    @Test fun rejectedRestorationDetachesOnlyIfTheReaderIsStillAttached() {
        for (replaced in listOf(true, false)) {
            val d = Display()
            d.onAttach = {
                if (it == "old") {
                    if (replaced) d.attached = "new"
                    error("old producer disappeared")
                }
            }
            assertThrows(IllegalStateException::class.java) { d.reconnect { false } }
            assertEquals(if (replaced) "new" else null, d.attached)
            if (!replaced) assertEquals(listOf("temp", "old", null), d.order)
        }
    }

    @Test fun reconnectOnceAndRestorePreviousOutputOnAttachmentError() {
        val d = Display()
        assertTrue(d.reconnect { d.order.add("frame") })
        assertEquals(listOf("temp", "frame", "same"), d.order)
        for (failed in listOf("temp", "same")) {
            val broken = Display()
            broken.onAttach = { if (it == failed) error("display rejected binder") }
            assertThrows(IllegalStateException::class.java) { broken.reconnect() }
            assertEquals("old", broken.attached)
            assertEquals(if (failed == "temp") listOf("temp") else listOf("temp", "same", "old"), broken.order)
        }
    }

    @Test fun unlockTimeoutOrLostBufferRestoresOnlyOurOwnTemporaryOutput() {
        val unlock = Display()
        assertFalse(unlock.reconnect { unlock.current = { false }; true })
        val timeout = Display()
        assertFalse(timeout.reconnect { false })
        val failed = Display()
        assertThrows(IllegalStateException::class.java) { failed.reconnect { error("reader unavailable") } }
        for (d in listOf(unlock, timeout, failed)) assertEquals(listOf("temp", "old"), d.order)
    }

    @Test fun temporaryAttachmentThatTakesEffectBeforeThrowingStillGetsRolledBack() {
        val d = Display()
        val failure = IllegalStateException("attachment failed after changing output")
        d.onAttach = {
            if (it == "temp") {
                d.attached = it
                throw failure
            }
        }
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            d.reconnect { throw AssertionError("must not wait after failed attachment") }
        })
        assertEquals("old", d.attached)
        assertEquals(listOf("temp", "old"), d.order)
    }

    @Test fun admissionBinderDeathAfterTheFenceRestoresOnlyAValidPreviousSurface() {
        for (valid in listOf(true, false)) {
            val d = Display()
            val failure = java.io.IOException("admission binder died")
            assertSame(failure, assertThrows(java.io.IOException::class.java) {
                d.reconnect {
                    d.current = {
                        d.ownerCurrent = false
                        d.previousValid = valid
                        throw failure
                    }
                    true
                }
            })
            val expected = if (valid) "old" else null
            assertEquals(expected, d.attached)
            assertEquals(listOf("temp", expected), d.order)
        }
    }

    @Test fun reentrantAdmissionThatSwitchesOutputSurvivesBothSuccessAndException() {
        for (throwAfterRebind in listOf(true, false)) {
            val d = Display()
            fun reconnect() = d.reconnect {
                d.current = {
                    d.attached = "new session"
                    if (throwAfterRebind) error("admission interrupted after rebind")
                    true
                }
                true
            }
            if (throwAfterRebind) assertThrows(IllegalStateException::class.java) { reconnect() }
            else assertFalse(reconnect())
            assertEquals("new session", d.attached)
            assertEquals(listOf("temp"), d.order)
        }
    }
}
