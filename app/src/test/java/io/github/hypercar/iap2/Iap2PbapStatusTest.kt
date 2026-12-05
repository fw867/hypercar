package io.github.hypercar.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2PbapStatusTest {
    private val receiver = "02:12:34:56:78:01"
    private val request = byteArrayOf(0, 6, 0, 0, 0, 9)

    @Test
    fun connectedPbapAddsOnlyAnEmptyFieldOneToTheClassicProfileFlags() {
        var sample = Iap2BluetoothProfiles(hfp = true, a2dp = true, pbap = true)
        val updates = subscribed { sample }
        val connected = updates.drain().single()
        assertArrayEquals(
            request + byteArrayOf(0, 16, 0, 1, 0, 4, 0, 0, 0, 4, 0, 1, 0, 4, 0, 4),
            connected.body,
        )
        updates.guard(connected).onWritten?.invoke()
        assertTrue(updates.drain().isEmpty())

        sample = Iap2BluetoothProfiles(hfp = true, a2dp = true)
        assertArrayEquals(
            request + byteArrayOf(0, 12, 0, 1, 0, 4, 0, 0, 0, 4, 0, 4),
            updates.drain().single().body,
        )
    }

    @Test
    fun unknownPbapDoesNotAuthorizeAQueuedWriteOrImplyDisconnection() {
        var now = 19L
        var confirmedPbap: Boolean? = null
        val updates = subscribed { generation ->
            val pbap = Iap2PbapProfileSample(generation, expiresAt = 20, connected = true)
            Iap2BluetoothProfiles(hfp = true, a2dp = false).withConfirmedPbap(
                pbap.forGeneration(generation, now) ?: confirmedPbap)
        }
        val guarded = updates.guard(updates.drain().single())
        assertTrue(guarded.liveSourceAllowsFirstWrite?.invoke() == true)

        now = 20
        assertFalse(guarded.liveSourceAllowsFirstWrite?.invoke() == true)
        guarded.onDiscarded?.invoke()
        assertTrue(updates.drain().isEmpty())
        confirmedPbap = false
        assertArrayEquals(request + byteArrayOf(0, 8, 0, 1, 0, 4, 0, 0), updates.drain().single().body)
    }

    @Test
    fun serviceOrLinkChangeInvalidatesAPositiveSampleBeforeItExpires() {
        var current = true
        val updates = subscribed { generation ->
            val sample = Iap2PbapProfileSample(generation, expiresAt = 20, connected = true) { current }
            Iap2BluetoothProfiles(hfp = true, a2dp = false).withConfirmedPbap(sample.forGeneration(generation, 10))
        }
        val guarded = updates.guard(updates.drain().single())
        assertTrue(guarded.liveSourceAllowsFirstWrite?.invoke() == true)
        current = false
        assertFalse(guarded.liveSourceAllowsFirstWrite?.invoke() == true)
        guarded.onDiscarded?.invoke()
        assertTrue(updates.drain().isEmpty())
    }

    @Test
    fun pbapSampleCannotBeReusedAfterSubscriptionRestart() {
        for (connected in listOf(true, false)) {
            val sample = Iap2PbapProfileSample(generation = 7, expiresAt = 150, connected = connected)
            assertEquals(connected, sample.forGeneration(expected = 7, nowNanos = 100))
            assertNull(sample.forGeneration(expected = 8, nowNanos = 100))
            assertNull(sample.forGeneration(expected = 7, nowNanos = 150))
        }
    }

    private fun subscribed(profiles: (Long) -> Iap2BluetoothProfiles?) =
        Iap2BluetoothConnectionUpdates(receiver, profiles, requireConfirmedProfiles = true).apply {
            identify(supported = true, components = mapOf(9 to receiver))
            assertTrue(start(request))
        }
}
