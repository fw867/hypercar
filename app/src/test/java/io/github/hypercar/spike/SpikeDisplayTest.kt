package io.github.hypercar.spike

import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpikeDisplayTest {
    @Test fun neverRetryAnAdmittedLaunchWithoutAnExit() = runTest {
        var launches = 0
        val result = SpikeDisplay.launchWithRetry("am start", { true }, true) {
            launches++
            ExecResult(-1, "", "timeout", unconfirmed = true)
        }
        assertFalse(result.ok)
        assertTrue(result.unconfirmed)
        assertEquals(1, launches)
    }

    @Test fun definiteRejectionKeepsOneRetryUnlessDisplayIsRetired() = runTest {
        for (retired in listOf(false, true)) {
            var launches = 0
            val result = SpikeDisplay.launchWithRetry("am start", { !retired || launches == 0 }, true) {
                if (++launches == 1) ExecResult(-1, "", "s0 was cancelled") else ExecResult(0, "", "")
            }
            assertEquals(!retired, result.ok)
            assertFalse(result.unconfirmed)
            assertEquals(if (retired) 1 else 2, launches)
        }
    }
    @Test fun homeKeepsAnAcceptedIndependentDisplayGroup() {
        assertTrue(SpikeShell.hasHomeDisplayIsolation("OK id=211 flags=0x5c4b package=com.android.shell"))
        assertTrue(SpikeShell.hasHomeDisplayIsolation("OK id=212 flags=0x4c4b package=com.android.shell"))
    }

    @Test fun aRejectedOrMerelyTrustedGroupDoesNotBlockPrivateHome() {
        assertFalse(SpikeShell.hasHomeDisplayIsolation("OK id=213 flags=0x444b package=com.android.shell rejected=[0x5c4b=denied]"))
        assertFalse(SpikeShell.hasHomeDisplayIsolation("OK id=4063 flags=0x404b rejected=[0x5c4b=denied]"))
        assertFalse(SpikeShell.hasHomeDisplayIsolation("ERR flags=0x5c4b"))
    }
    @Test fun projectionLaunchUsesTheDesktopActionAndCategory() {
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n 'com.example.reader/.LaunchAlias' --display 8",
            SpikeDisplay.launcherCommand(8, "com.example.reader/.LaunchAlias"),
        )
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n 'com.example.reader/.LaunchAlias' --display 8 --windowingMode 5",
            SpikeDisplay.launcherCommand(8, "com.example.reader/.LaunchAlias", freeform = true),
        )
    }
}
