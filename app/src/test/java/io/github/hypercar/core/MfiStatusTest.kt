package io.github.hypercar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MfiStatusTest {
    @Test fun onlyCurrentHandshakeCanChangeTheHint() {
        val waiting = SessionSnapshot(connectionAttemptId = 8, link = LinkState.Negotiating("waiting"))
        val failed = waiting.withMfiResult(8, false)
        assertEquals(LinkState.Negotiating("waiting", mfiRejected = true), failed.homeLink)
        assertSame(failed, failed.withMfiResult(7, true))
        assertSame(waiting, waiting.withMfiResult(7, false))
        assertEquals(waiting, failed.withMfiResult(8, true))
        val connected = waiting.copy(link = LinkState.Connected("car", 0))
        assertSame(connected, connected.withMfiResult(8, false))
    }
}
