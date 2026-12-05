package io.github.hypercar.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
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
    fun expiredPbapDoesNotAuthorizeAQueuedWriteOrSuppressClassicFlags() {
        var now = 19L
        val updates = subscribed { generation ->
            val pbap = Iap2PbapProfileSample(generation, expiresAt = 20)
            Iap2BluetoothProfiles(hfp = true, a2dp = false, pbap = pbap.isConnected(generation, now))
        }
        val guarded = updates.guard(updates.drain().single())
        assertTrue(guarded.liveSourceAllowsFirstWrite?.invoke() == true)

        now = 20
        assertFalse(guarded.liveSourceAllowsFirstWrite?.invoke() == true)
        guarded.onDiscarded?.invoke()
        assertArrayEquals(request + byteArrayOf(0, 8, 0, 1, 0, 4, 0, 0), updates.drain().single().body)
    }

    @Test
    fun pbapSampleCannotBeReusedAfterSubscriptionRestart() {
        val sample = Iap2PbapProfileSample(generation = 7, expiresAt = 150)
        assertTrue(sample.isConnected(expected = 7, nowNanos = 100))
        assertFalse(sample.isConnected(expected = 8, nowNanos = 100))
    }

    private fun subscribed(profiles: (Long) -> Iap2BluetoothProfiles) =
        Iap2BluetoothConnectionUpdates(receiver, profiles, requireConfirmedProfiles = true).apply {
            identify(supported = true, components = mapOf(9 to receiver))
            assertTrue(start(request))
        }
}
