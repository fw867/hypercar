package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class RawWpaKeyTest {
    private val key = "0123456789abcdef0123456789ABCDEF".repeat(2)

    /** Layout of Parcel.writeString: length, UTF-16LE text, terminator, padding to four bytes. */
    private fun string(text: String): ByteArray {
        val body = text.toByteArray(Charsets.UTF_16LE)
        val size = (body.size + 2 + 3) and 3.inv()
        return int(text.length) + body.copyOf(size)
    }
    private fun int(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }
    private fun request(vararg passphrases: String) =
        string("fixture-ap") + int(5) + passphrases.fold(ByteArray(0)) { all, it -> all + string("\"$it\"") } + int(7)

    @Test fun onlySixtyFourHexDigitsAreARawKey() {
        assertTrue(RawWpaKey.matches(key))
        for (other in listOf("", "password", key.dropLast(1), key + "0", key.dropLast(1) + "g", key.dropLast(1) + " "))
            assertFalse(RawWpaKey.matches(other))
        for (invalid in listOf("Ａ", "１", "\n", "\u0000", "f0"))
            assertFalse(RawWpaKey.matches(key.dropLast(1) + invalid))
        assertEquals("Ordinary", RawWpaKey.canonical("Ordinary"))
        assertEquals(key.lowercase(), RawWpaKey.canonical(key))
    }

    @Test fun onlyAnIdenticalRawKeyCanIgnoreCase() {
        val request = CarWifiRequestIdentity("car", key, 2)
        assertFalse(request.requiresCredentialUpdate("car", key.uppercase(), 3))
        assertTrue(request.requiresCredentialUpdate("car", key.lowercase(), 4))
        assertTrue(request.requiresCredentialUpdate("car", key.dropLast(1) + "0", 2))
        assertTrue(CarWifiRequestIdentity("car", key.take(63), 2)
            .requiresCredentialUpdate("car", key.take(63).uppercase(), 2))
        assertFalse(RawWpaKey.same(key, null))
    }

    @Test fun exceptionMessagesNeverReachTheFailureReason() {
        val message = WifiJoiner.requestFailure(IllegalArgumentException("ssid=private-ap key=$key"))
        assertTrue("IllegalArgumentException" in message)
        assertFalse(key in message || "private-ap" in message)
    }

    @Test fun placeholderIsAValidPassphraseWithTheParcelledLengthOfARawKey() {
        assertTrue(RawWpaKey.PLACEHOLDER.length in 8..63)
        assertTrue(RawWpaKey.PLACEHOLDER.all { it.code in 32..126 })
        assertEquals(key.length, "\"${RawWpaKey.PLACEHOLDER}\"".length)
    }

    @Test fun rawKeyReplacesTheQuotedPlaceholderAndNothingElse() {
        val before = request(RawWpaKey.PLACEHOLDER)
        val patched = checkNotNull(RawWpaKey.replacePlaceholder(before, key))
        assertArrayEquals(string("fixture-ap") + int(5) + string(key) + int(7), patched)
        assertTrue(RawWpaKey.carriesOnly(patched, key))
        assertFalse(RawWpaKey.carriesOnly(before, key))
    }

    @Test fun anUnexpectedParcelOrKeyNeverProducesARequest() {
        val field = string("\"${RawWpaKey.PLACEHOLDER}\"")
        assertNull(RawWpaKey.replacePlaceholder(byteArrayOf(1) + field, key))
        assertNull(RawWpaKey.replacePlaceholder(field.copyOf(field.size - 1), key))
        for (at in listOf(0, 1, field.size - 4, field.lastIndex)) {
            assertNull(RawWpaKey.replacePlaceholder(field.copyOf().also { it[at] = 1 }, key))
        }
        assertFalse(RawWpaKey.carriesOnly(request(key), key))
        assertFalse(RawWpaKey.carriesOnly(string(key) + field, key))
        assertFalse(RawWpaKey.carriesOnly(string(key) + string(key), key))
        assertFalse(RawWpaKey.carriesOnly(string("x$key"), key))
        assertNull(RawWpaKey.replacePlaceholder(request("another-pass"), key))
        assertNull(RawWpaKey.replacePlaceholder(request(RawWpaKey.PLACEHOLDER, RawWpaKey.PLACEHOLDER), key))
        assertNull(RawWpaKey.replacePlaceholder(ByteArray(0), key))
        assertNull(RawWpaKey.replacePlaceholder(request(RawWpaKey.PLACEHOLDER), "password"))
    }
}
