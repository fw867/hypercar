package io.github.hypercar.session

import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HonorStartupDiagnosticsTest {
    @Test fun initializerAndSubsequentLinkageFailuresStayLocalButCancellationPropagates() = runTest {
        val failures = mutableListOf<Throwable>()
        val first = ExceptionInInitializerError("pattern")
        val retry = NoClassDefFoundError("observer")
        for (failure in listOf(first, retry)) {
            guardHonorStartup({ failures.add(it) }) { throw failure }
        }
        assertEquals(listOf(first, retry), failures)
        val cancelled = CancellationException("retired")
        try {
            guardHonorStartup({ fail("unexpected report") }) { throw cancelled }
            fail("cancellation swallowed")
        } catch (error: CancellationException) {
            assertSame(cancelled, error)
        }
    }

    private val probe = HonorStartupDiagnostics
    private val engine = HonorCarLifeShortcut.ENGINE
    private val host = honorCarLifePage.packageName
    private val splash = """
        before 10123 223
        mDisplayId=42
        mIsEnabled=true
        mIsInTransition=false
        mHasContent=true
        mBaseDisplayInfo=DisplayInfo{displayId 42, state ON, type VIRTUAL, uniqueId "virtual:test", owner $host (uid 10444)}
        Display: mDisplayId=0
        mCurrentFocus=Window{beef u0 $engine/.SplashActivity}
        Display: mDisplayId=42
        mCurrentFocus=Window{ab u0 $host/.SplashActivity}
        mFocusedApp=ActivityRecord{cd u0 $host/.SplashActivity t107}
        mObscuringWindow=Window{ab u0 $host/.SplashActivity}
        after 10123 223
    """.trimIndent()
    private fun parse(text: String) = probe.parse(ExecResult(0, text, ""), 10123, 10444)

    @Test fun onlyAnOwnedActiveDisplayReportsItsSizeWithoutChangingSplashDetection() {
        val sized = splash.replace("state ON,", "state ON, real 1910 x 834,")
        val sizes = mutableListOf<Pair<Int, Int>>()
        fun sample(input: String) = probe.parse(ExecResult(0, input, ""), 10123, 10444,
            onSize = { w, h -> sizes.add(w to h) })
        assertNull(sample(sized.replace("SplashActivity", "MainActivity")))
        assertNull(sample(sized.replace("42", "0")))
        assertNull(sample(sized.replace("10444", "10001")))
        assertNull(sample(sized.replace("after 10123 223", "after 10123 225")))
        assertEquals(parse(splash), sample(sized.replace("1910 x 834", "unknown")))
        assertEquals(listOf(1910 to 834), sizes)
    }

    @Test fun opaqueWindowNeedsItsLiteralClosingBrace() {
        val opaque = "mObscuringWindow=Window{ab u0 $host/.SplashActivity}"
        assertNotNull(parse(splash))
        assertNull(parse(splash.replace(opaque, opaque.dropLast(1))))
        assertNull(parse(splash.replace(opaque, opaque + " extra")))
    }

    @Test fun onlyExplicitStartupOnTheEngineDisplayCounts() {
        assertNotNull(parse(splash))
        assertNotNull(parse(splash.replace("$host/.SplashActivity}", "Splash Screen $host}")
            .replace("SplashActivity", "MainActivity")))
        assertNotNull(parse(splash.replace("$host (uid 10444)", "$engine (uid 10123)")))
        for (invalid in listOf(
            splash.replace("SplashActivity", "MainActivity"),
            splash.replace("SplashActivity", "MapSplashActivity"),
            splash.replace("$host/.SplashActivity", "com.autonavi.minimap/.SplashActivity"),
            splash.replace("42", "0"), splash.replace("10444", "10123"),
            splash.replace("after 10123 223", "after 10123 224"),
            splash.replace("10123 223", "10444 223"),
            splash.replace("Transition=false", "Transition=true"),
            splash.replace("mHasContent=true", "mHasContent=false\nmHasContent=true"),
            splash.replace("mFocusedApp=ActivityRecord", "mFocusedApp=UnrelatedRecord"),
            splash.replace("t107}", "t107"),
            splash.replace("t107}", "t107} extra"),
            splash.replace("cd u0", "cd u10"),
            splash.replace("$host/.SplashActivity", "$host/com.autonavi.minimap.SplashActivity"),
            splash.replace("mCurrentFocus=Window{ab u0 $host/.SplashActivity}", "mCurrentFocus=Window{be u0 com.autonavi.minimap/.Map}"),
            splash + "\nDUMP TIMEOUT", splash + "\n" + splash.substringAfter("before 10123 223").substringBefore("Display:"),
        )) assertNull(invalid, parse(invalid))
    }

    @Test fun unknownWindowsExposeOnlyTheHonorActivityClassForDiagnosis() {
        val messages = mutableListOf<String>()
        fun reason(input: String): String {
            messages.clear()
            assertNull(probe.parse(ExecResult(0, input, ""), 10123, 10444) { messages.add(it) })
            return messages.single()
        }
        val map = splash.replace("SplashActivity", "MapActivity")
        assertEquals("desktop activity=MapActivity", reason(map))
        assertFalse(reason(map.replace("$host/.MapActivity", "other.app/.PrivateName")).contains("PrivateName"))
        assertEquals("socket_changed", reason(splash.replace("after 10123 223", "after 10123 224")))
        assertEquals("ambiguous_display", reason(splash.replace("type VIRTUAL", "type INTERNAL")))
    }

    private val connected = SessionSnapshot(connectionAttemptId = 8, link = LinkState.Connected("Car", 0),
        pipeline = PipelineDiagnostics(generation = 3, active = true, recordAccepted = true,
            videoChannelReady = true, screenOwned = true, writtenFrames = 1))
    private val waiting = connected.copy(pipeline = connected.pipeline.copy(writtenFrames = 0))

    @Test fun firstPictureAfterLocalChannelRetryStillGetsThreeWindowChecks() = runTest {
        val snapshots = MutableStateFlow(waiting.copy(link = LinkState.Negotiating("SETUP"),
            pipeline = waiting.pipeline.copy(recordAccepted = false, screenOwned = false)))
        launch {
            delay(1_000)
            snapshots.value = waiting
            delay(25_000)
            snapshots.value = connected
        }
        val start = requireNotNull(probe.firstOwnedVideo(8, snapshots))
        assertSame(connected, start)
        val reads = mutableListOf<Long>()
        var retries = 0
        probe.monitor(start, 7, { snapshots.value }, { true }, { request ->
            if (request != 0L) { assertEquals(7L, request); retries++ }
            7L
        }, {}) {
            reads.add(testScheduler.currentTime)
            parse(splash)
        }
        assertEquals(listOf(27_000L, 30_000L, 33_000L), reads)
        assertEquals(1, retries)
    }

    @Test fun firstVideoWaitIsBoundedEvenWithNoSource() = runTest {
        assertNull(probe.firstOwnedVideo(8, MutableStateFlow(waiting)))
        assertEquals(45_000L, testScheduler.currentTime)
    }

    @Test fun waitingCannotSkipLostOwnershipOrSwitchToAnotherSession() = runTest {
        for (changed in listOf(
            waiting.copy(pipeline = waiting.pipeline.copy(screenOwned = false)),
            connected.copy(pipeline = connected.pipeline.copy(screenOwned = null)),
            connected.copy(pipeline = connected.pipeline.copy(rebuilds = 1)),
            connected.copy(pipeline = connected.pipeline.copy(generation = 4)),
            connected.copy(link = LinkState.Connected("Car", 0)),
            connected.copy(connectionAttemptId = 9),
        )) {
            val snapshots = MutableStateFlow(waiting)
            val update = launch {
                delay(1)
                snapshots.value = changed
                delay(1)
                snapshots.value = connected
            }
            assertNull(probe.firstOwnedVideo(8, snapshots))
            update.join()
        }
    }

    @Test fun packageLookupsCannotRebindTheInitialSnapshotOrSocketRound() = runTest {
        for ((now, round) in listOf(
            connected to 9L,
            connected.copy(link = LinkState.Connected("Car", 0)) to 7L,
            connected.copy(pipeline = connected.pipeline.copy(generation = 4)) to 7L,
            connected.copy(pipeline = connected.pipeline.copy(rebuilds = 1)) to 7L,
        )) {
            probe.monitor(connected, 7, { now }, { true }, { assertEquals(0L, it); round }, {}) {
                error("stale startup queried the window")
            }
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun requireSameWindowAndSocketThroughFinalReadEvenIfVideoIsStill() = runTest {
        for (change in listOf("none", "display", "map", "socket", "window", "activity", "screen", "grant", "round", "link")) {
            var snapshot = connected
            var ticket = 7L
            var current = true
            var attempts = 0
            var reads = 0
            probe.monitor(connected, ticket, { snapshot }, { current }, { request ->
                if (request != 0L) { assertEquals(7L, request); attempts++ }
                ticket
            }, {}) {
                if (++reads < 3) parse(splash) else {
                    when (change) {
                        "screen" -> snapshot = connected.copy(pipeline = connected.pipeline.copy(screenOwned = false))
                        "grant" -> current = false
                        "round" -> ticket++
                        "link" -> snapshot = connected.copy(link = LinkState.Connected("Car", 0))
                    }
                    parse(when (change) {
                        "display" -> splash.replace("virtual:test", "virtual:new")
                        "map" -> splash.replace("SplashActivity", "MapActivity")
                        "socket" -> splash.replace("223", "224")
                        "window" -> splash.replace("{ab ", "{bc ")
                        "activity" -> splash.replace("{cd ", "{ef ")
                        else -> splash
                    })
                }
            }
            assertEquals(change, 3, reads)
            assertEquals(change, if (change == "none") 1 else 0, attempts)
        }
    }

    @Test fun aSingleStaticMapFrameNeverRearmsRecovery() = runTest {
        var reads = 0
        probe.monitor(connected, 7, { connected }, { true }, { assertEquals(0L, it); 7L }, {}) {
            reads++
            parse(splash.replace("SplashActivity", "MapActivity"))
        }
        assertEquals(1, reads)
    }
}
