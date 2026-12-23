package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class GitHubFeedbackTest {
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
