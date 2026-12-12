package io.github.hypercar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentLogTest {
    @Test fun duplicateLinesAndFoldedBatchesKeepDistinctIds() {
        val initial = SessionSnapshot().appendLogs(listOf("same", "same"))
        val updated = initial.appendLogs(listOf("folded", "next"))
        assertEquals(2L, initial.lastLogId)
        assertEquals(initial.lastLogId, updated.lastLogId - 2)
        assertEquals(listOf("same", "same", "folded", "next"), updated.recentLogs)
    }

    @Test fun readingHistoryAcrossRingEvictionPreservesTheRowId() {
        val full = SessionSnapshot().appendLogs(List(1600) { "log-$it" })
        val updated = full.appendLogs(listOf("new", "new"))
        assertEquals(1600, updated.recentLogs.size)
        assertEquals("log-2", updated.recentLogs.first())
        val anchor = full.lastLogId - 100
        val newIndex = (updated.lastLogId - anchor).toInt()
        assertEquals(102, newIndex)
        assertEquals(full.recentLogs[full.recentLogs.lastIndex - 100],
            updated.recentLogs[updated.recentLogs.lastIndex - newIndex])
    }

    @Test fun clearingAndRestoringNeverReusePreviousIds() {
        val old = SessionSnapshot().appendLogs(listOf("ENV", "old"))
        val cleared = old.copy(recentLogs = emptyList()).appendLogs(listOf("ENV"))
        val restored = cleared.appendLogs(listOf("header", "a", "b"))
        assertTrue(cleared.lastLogId > old.lastLogId)
        assertEquals(cleared.lastLogId + 3, restored.lastLogId)
        assertEquals(listOf("ENV", "header", "a", "b"), restored.recentLogs)
    }
}
