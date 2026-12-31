package io.github.hypercar.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the actual framework parcel format without registering a network callback. */
class RawWpaRequestTest {
    @Test fun frameworkCanRoundTripExactAndSsidOnlyRawRequests() {
        val key = "0123456789aBcDeF".repeat(4)
        for (security in listOf(2, 3)) {
            assertTrue(WifiJoiner.canRequestHotspot("fixture", key, security))
            assertTrue(WifiJoiner.canRequestHotspot("fixture", key, security, "12:34:56:78:9a:bc"))
        }
        for (security in listOf(null, 0, 1, 4, 99))
            assertFalse(WifiJoiner.canRequestHotspot("fixture", key, security))
        assertTrue(WifiJoiner.canRequestHotspot("fixture", key.take(63), 2))
        assertFalse(WifiJoiner.canRequestHotspot("fixture", key.dropLast(1) + "g", 2))
    }
}
