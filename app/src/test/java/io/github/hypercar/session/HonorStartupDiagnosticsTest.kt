package io.github.hypercar.session

import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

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

    @Test fun requireSameWindowAndSocketThroughFinalReadEvenIfVideoIsStill() = runTest {
        for (change in listOf("none", "display", "map", "socket", "window", "activity", "screen", "grant", "round", "link")) {
            var snapshot = connected
            var ticket = 7L
            var current = true
            var attempts = 0
            var reads = 0
            probe.monitor(8, { snapshot }, { current }, { request ->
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
        probe.monitor(8, { connected }, { true }, { assertEquals(0L, it); 7L }, {}) {
            reads++
            parse(splash.replace("SplashActivity", "MapActivity"))
        }
        assertEquals(1, reads)
    }
}
