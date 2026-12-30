package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class GitHubFeedbackTest {
    @Test fun recordingEnabledAfterCoreStartSurvivesTheMatchingDisconnect() {
        val snapshot = "CARUI-START: attempt=7 engine=3 stage=recording_enabled output=inactive"
        val logs = listOf(snapshot, "x".repeat(40_000), "ATTEMPT#7 source=manual outcome=STOPPED")
        fun summary(input: List<String>) = feedbackExcerpt(input).substringBefore("===== Recent log")
        assertTrue(snapshot in summary(logs))
        assertFalse(snapshot in summary(logs + "ATTEMPT#8 source=manual"))
        assertFalse(snapshot in summary(logs + "CORE-OWNER: start owner=4 attempt=7"))
        assertFalse(snapshot in summary(logs + "===== HyperCar 启动"))
    }

    @Test fun lateHomeSnapshotSurvivesTruncationOnlyWithinTheSameConnection() {
        val startup = "CARUI-START: attempt=2 engine=3 stage=recording_enabled output=inactive"
        val lines = listOf("CORE-OWNER: start owner=3 attempt=2", startup, "x".repeat(40_000))
        fun summary(input: List<String>) = feedbackExcerpt(input).substringBefore("===== Recent log")
        assertTrue(startup in summary(lines))
        assertFalse(startup in summary(lines + "CORE-OWNER: start owner=4 attempt=2"))
        assertFalse(startup in summary(lines + "ATTEMPT#3 source=manual"))
    }

    @Test fun newAttemptBeforeCoreDoesNotInheritFirstFrame() {
        val old = listOf("CORE-OWNER: start owner=1 attempt=10", "CARWITH-START: stage=tcp_written")
        fun summary(id: Int) = feedbackExcerpt(old + "ATTEMPT#$id source=manual").substringBefore("===== Recent log")
        assertTrue(summary(10).contains("tcp_written"))
        assertFalse(summary(11).contains("tcp_written"))
    }
    @Test fun retainsLatestConnectionAndEndOfOversizedLogs() {
        val log = feedbackExcerpt(listOf("CORE-OWNER: start owner=1", "CARWITH-START: stage=tcp_written old",
            "CORE-OWNER: start owner=2", "CARWITH-HS: waiting port=7240", "ACTIVATION: RECORD",
            "CARWITH-START: stage=channels_ready", "PIPELINE#2 startup=waiting_source",
            "PIPELINE#2 startup=waiting_first_write", "x".repeat(100_000), "EOF: disconnected"))
        assertFalse(log.contains("tcp_written"))
        assertTrue(log.contains("channels_ready"))
        assertTrue(log.contains("port=7240"))
        assertFalse(log.contains("waiting_source"))
        assertTrue(log.contains("waiting_first_write"))
        assertTrue(log.endsWith("EOF: disconnected\n"))
        assertTrue(log.length < 44_000)
    }
    @Test fun missingFeedbackDoesNotInventFailures() {
        assertEquals("", feedbackExcerpt(emptyList()))
        val log = feedbackExcerpt(listOf("first", "CORE-OWNER: start owner=3", "last"))
        assertTrue(log.endsWith("first\nCORE-OWNER: start owner=3\nlast\n"))
        assertFalse(log.contains("waiting_cmd"))
    }
}
