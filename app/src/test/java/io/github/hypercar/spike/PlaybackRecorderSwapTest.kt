package io.github.hypercar.spike

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PlaybackRecorderSwapTest {
    private class Fixture {
        val retired = mutableListOf<String>()
        val swap = PlaybackRecorderSwap("old", retired::add)
        var built = 0
        var prepared = 0
        fun attempt(prepare: () -> Int? = { 3840 }): Int? = swap.replace(
            create = { built++; "new" }, prepare = { prepared++; prepare() },
        )
    }

    @Test fun retiredAdmissionIsConsumedWithoutOpeningARecorder() {
        val f = Fixture()
        var current = true
        assertTrue(f.swap.request { current })
        assertFalse(f.swap.request { true })
        current = false
        assertNull(f.attempt())
        assertEquals(0, f.built)
        assertEquals("old", f.swap.current())
        assertNull(f.attempt())
    }

    @Test fun lateInvalidationAndFailedFirstReadBothKeepOriginal() {
        val f = Fixture()
        var current = true
        assertTrue(f.swap.request { current })
        assertNull(f.attempt { current = false; 3840 })
        assertTrue(f.swap.request { true })
        assertNull(f.attempt { null })
        assertTrue(f.swap.request { true })
        assertThrows(IllegalStateException::class.java) { f.attempt { error("start rejected") } }
        assertEquals(listOf("new", "new", "new"), f.retired)
        assertEquals("old", f.swap.current())
    }

    @Test fun successfulReadSwitchesOnceAndCloseDuringPreparationCannotResurrectCapture() {
        val f = Fixture()
        assertTrue(f.swap.request { true })
        assertEquals(3840, f.attempt())
        assertEquals(listOf("old"), f.retired)
        assertEquals("new", f.swap.current())
        assertNull(f.attempt())

        val stopped = Fixture()
        assertTrue(stopped.swap.request { true })
        assertNull(stopped.attempt {
            stopped.swap.close()
            assertEquals(listOf("new", "old"), stopped.retired)
            3840
        })
        assertNull(stopped.swap.current())
        assertEquals(listOf("new", "old"), stopped.retired)
        assertFalse(stopped.swap.request { true })
    }

    @Test fun closeWhileCreatingCandidateRetiresItWithoutStarting() {
        val f = Fixture()
        assertTrue(f.swap.request { true })
        assertNull(f.swap.replace(
            create = { f.swap.close(); "new" },
            prepare = { error("candidate started after closing capture") },
        ))
        assertNull(f.swap.current())
        assertEquals(listOf("old", "new"), f.retired)
    }

    @Test fun failedCandidateDoesNotRetryOrRetireOriginal() {
        val f = Fixture()
        assertTrue(f.swap.request { true })
        assertNull(f.attempt { null })
        assertNull(f.attempt())
        assertEquals(1, f.built)
        assertEquals(listOf("new"), f.retired)
        assertEquals("old", f.swap.current())
    }

    @Test fun reconnectWaitsUntilInFlightRouteRegistrationHasBeenReleased() {
        val f = Fixture()
        val registered = CountDownLatch(1)
        val finishOpening = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            assertTrue(f.swap.request { true })
            val replacement = executor.submit<Int?> {
                f.swap.replace(create = {
                    registered.countDown()
                    check(finishOpening.await(3, TimeUnit.SECONDS))
                    "new"
                }, prepare = { null })
            }
            assertTrue(registered.await(3, TimeUnit.SECONDS))
            val reconnect = executor.submit<Boolean> {
                closing.countDown()
                f.swap.close()
                "new" in f.retired
            }
            assertTrue(closing.await(3, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                reconnect.get(100, TimeUnit.MILLISECONDS)
            }
            finishOpening.countDown()
            assertTrue(reconnect.get(3, TimeUnit.SECONDS))
            assertNull(replacement.get(3, TimeUnit.SECONDS))
            assertEquals(listOf("new", "old"), f.retired)
        } finally {
            finishOpening.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun mediaSwapReleasesItsOldPolicyOnlyAfterTheNewInputIsRunning() {
        val events = mutableListOf<String>()
        fun lane(name: String): PlaybackCaptureInput<String> {
            val cleanup = PlaybackCaptureCleanup()
            cleanup.own { events += "unregister $name" }
            cleanup.own { events += "release $name recorder" }
            return PlaybackCaptureInput(name, cleanup::close)
        }
        val navigation = lane("navigation")
        val media = PlaybackRecorderSwap(lane("old media")) { it.close() }
        assertTrue(media.request { true })
        assertEquals(3840, media.replace(
            create = { events += "register new media"; lane("new media") },
            prepare = { events += "start ${it.record} recorder"; 3840 },
        ))
        assertNull(media.replace(create = { error("repeated media route rebuild") }, prepare = { error("repeated start") }))
        assertEquals("new media", media.current()?.record)
        assertEquals(listOf("register new media", "start new media recorder", "release old media recorder", "unregister old media"), events)
        media.close()
        assertEquals(listOf("release new media recorder", "unregister new media"), events.takeLast(2))
        navigation.close()
        assertEquals(listOf("release navigation recorder", "unregister navigation"), events.takeLast(2))
    }

    @Test fun staleMediaRouteCandidateIsReleasedWithoutClosingTheCurrentPolicy() {
        val closed = mutableListOf<String>()
        fun lane(name: String) = PlaybackCaptureInput(name) { closed += name }
        val media = PlaybackRecorderSwap(lane("old media")) { it.close() }
        var current = true
        assertTrue(media.request { current })
        assertNull(media.replace(create = { lane("new media") }, prepare = { current = false; 3840 }))
        assertEquals(listOf("new media"), closed)
        assertEquals("old media", media.current()?.record)
        media.close()
    }
}
