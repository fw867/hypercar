package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2SynObservationTest {
    private fun header(version: Int) = byteArrayOf(version.toByte(), 4, 2, 0, 0, 0, 0, 0, 0, 0)
    private val control = byteArrayOf(10, 0, 2)
    private fun inspect(bytes: ByteArray) = Iap2SynObservation.inspect(bytes)

    @Test fun extendedLayoutSkipsAllExtensionBytesAndPreservesRawKinds() {
        val secret = "private-extension".encodeToByteArray()
        val table = byteArrayOf(2, 10, 0x80.toByte(), 2, 12, 0x81.toByte(), 1)
        val payload = header(2) + secret.size.toByte() + secret + table
        val original = payload.copyOf()
        val observation = inspect(payload)
        assertEquals("ok", observation.structure)
        assertEquals(secret.size, observation.extCount)
        assertEquals(2, observation.sessionCount)
        assertEquals(listOf(10, 12), observation.sessions.map { it.id })
        assertEquals(listOf(128, 129), observation.sessions.map { it.rawKind })
        assertEquals(listOf(0, 1), observation.sessions.map { it.kind })
        assertTrue(observation.sessions.all { it.unrel })
        assertArrayEquals(original, payload)
        assertFalse("private-extension" in observation.summary())
        assertEquals(observation.summary(), inspect(header(2) + secret.size.toByte() + ByteArray(secret.size) + table).summary())
        assertNull(Iap2LinkEngine.SynchronizationPayload.decode(payload))
    }

    @Test fun truncatedHeadersCountsAndTablesAreNeverPartiallyAdopted() {
        val prefix = header(2) + 255.toByte() + ByteArray(255)
        val payload = prefix + 2.toByte() + control + byteArrayOf(2, 1, 2)
        for (size in payload.indices) {
            val short = inspect(payload.copyOf(size))
            assertNotEquals("size=$size", "ok", short.structure)
            assertTrue(short.sessions.isEmpty())
            assertTrue(short.summary().length < 200)
        }
        assertEquals("missing_ext_count", inspect(header(2)).structure)
        assertEquals("missing_session_count", inspect(prefix).structure)
        assertEquals("short_table", inspect(prefix + 2.toByte() + control).structure)
        assertEquals("ok", inspect(payload).structure)
        assertEquals("trailing_data", inspect(payload + 0.toByte()).structure)
        assertEquals("partial_session", inspect(header(1) + control + 1.toByte()).structure)
        assertEquals("too_many_sessions", inspect(header(1) + ByteArray(257 * 3)).structure)
    }

    @Test fun previewLimitDoesNotTruncateTheTableOrHideLateFlags() {
        val aliases = byteArrayOf(0, 1, 2)
        val extras = ByteArray(253 * 3) { i ->
            when (i % 3) {
                0 -> (1 + i / 3).toByte()
                1 -> 2
                else -> 1
            }
        }
        val payload = header(1) + aliases + extras + byteArrayOf(-2, 0, 2, -1, 0x81.toByte(), 2)
        val observation = inspect(payload)
        assertEquals(256, observation.sessionCount)
        assertEquals("ok", observation.structure)
        assertTrue("255/rawKind=129/kind=1" in observation.summary())
        assertTrue(observation.summary().length < 400)
        val accepted = Iap2LinkEngine.SynchronizationPayload.decode(payload)!!
        assertEquals(255, accepted.sessions.size)
        assertEquals(129, accepted.sessions.last().kind)
    }

    @Test fun inconsistentTablesAndInvalidLinkParametersHaveSeparateDiagnostics() {
        val v1 = header(1)
        assertEquals("duplicate_id", inspect(v1 + control + byteArrayOf(10, 1, 1)).structure)
        assertEquals("reserved_control", inspect(v1 + byteArrayOf(0, 0, 1)).structure)
        assertEquals("multiple_controls", inspect(v1 + control + byteArrayOf(2, 0, 1)).structure)
        assertEquals("missing_control", inspect(v1 + byteArrayOf(2, 1, 1)).structure)
        assertEquals("invalid_window", inspect((v1 + control).apply { this[1] = 0 }).structure)
        assertEquals("invalid_packet_limit", inspect((v1 + control).apply { this[2] = 0 }).structure)
        assertEquals("ok", inspect(header(0)).structure)
        assertEquals("trailing_data", inspect(header(0) + control).structure)
        assertEquals("unknown_version", inspect(header(16) + control).structure)
    }
}
