package io.github.hypercar.webcast

import org.junit.Assert.*
import org.junit.Test

class BrowserAccessTest {
    @Test fun tokensAreBoundToOneRunAndExactOrigin() {
        val gate = BrowserAccess("192.168.1.3", 8443)
        val token = "cast." + gate.authenticate(gate.pin)
        val origin = "https://" + gate.authority
        assertTrue(gate.accepts(origin, token))
        assertFalse(gate.accepts(origin, gate.pin))
        assertFalse(gate.accepts(null, token))
        assertFalse(gate.accepts("http://" + gate.authority, token))
        assertFalse(gate.accepts(origin + ".example.org", token))
        assertFalse(BrowserAccess(gate.host, gate.port).accepts(origin, token))
    }

    @Test fun wrongPinsAreThrottledEvenAcrossSockets() {
        var time = 0L
        val gate = BrowserAccess("127.0.0.1", 8443) { time }
        repeat(5) { assertNull(gate.authenticate("wrong")) }
        time = 29999
        assertNull(gate.authenticate(gate.pin))
        time++
        assertNotNull(gate.authenticate(gate.pin))
    }

    @Test fun noPlaintextListenerOutsideLoopback() {
        val gate = BrowserAccess("192.168.1.3", 8443)
        assertThrows(IllegalArgumentException::class.java) {
            WebCastServer(port = gate.port, assets = { null }, access = gate)
        }
    }

    @Test fun certificateIsUniquePerSession() {
        val first = BrowserTls.create("127.0.0.1")
        assertEquals(32, first.fingerprint.split(':').size)
        assertNotEquals(first.fingerprint, BrowserTls.create("127.0.0.1").fingerprint)
    }
}
