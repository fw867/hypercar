package io.github.hypercar.iap2

import java.io.IOException
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MfiCertificateExportsTest {
    @Test fun rejectedAa01CanBeReconstructedWithoutTheControlMessageOrSignature() {
        val cache = MfiCertificateExports.current
        cache.clear()
        cache.recording = true
        try {
            val good = mfi3SignedDataFixture()
            val failed = good.copyOf().apply { this[49] = 0 }
            val logs = mutableListOf<String>()
            Mfi3AccessoryVerifier.proof(Iap2Csm.param(0, good))
            assertFalse(Mfi3AccessoryVerifier.verifySap(good, ByteArray(64), ByteArray(64), logs::add))
            assertTrue(logs.any { "stage=session_signature" in it })
            assertTrue(cache.snapshot().isEmpty())
            val body = Iap2Csm.param(1, ByteArray(32) { 42 }) + Iap2Csm.param(0, failed)
            repeat(2) {
                assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.proof(body) }
            }
            assertFalse(Mfi3AccessoryVerifier.verifySap(failed, ByteArray(64), ByteArray(64), logs::add))
            assertTrue(logs.any { "stage=certificate_parse" in it })
            val sample = cache.snapshot().single()
            val text = buildString { sample.appendTo(this) }
            assertTrue(text.contains("stage=certificate_parse bytes=607"))
            val base64 = text.substringAfter("-----BEGIN PKCS7-----").substringBefore("-----END PKCS7-----")
            assertArrayEquals(failed, Base64.getMimeDecoder().decode(base64))
            assertTrue(Mfi3AccessoryVerifier.certificateFields(failed).contains(sample.sha256.take(16)))
            assertFalse(logs.any { it.contains("BEGIN PKCS7") || it.contains(base64.trim().take(32)) })
        } finally {
            cache.recording = false
            cache.clear()
        }
    }

    @Test fun captureIsBoundedAndSkipsPausedMalformedAndTrailingInput() {
        val cache = MfiCertificateExports()
        val envelope = mfi3SignedDataFixture()
        fun add(bytes: ByteArray) = cache.record("certificate_chain", bytes)
        add(envelope)
        cache.recording = true
        add(envelope + byteArrayOf(0))
        add(envelope.copyOf(606))
        add(envelope.copyOf().apply { this[lastIndex - 1] = 0x30 })
        add(ByteArray(65535))
        add(Iap2Csm.param(0, envelope))
        assertTrue(cache.snapshot().isEmpty())
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        repeat(4) { leaf[leaf.lastIndex] = it.toByte(); add(leaf) }
        assertEquals(3, cache.snapshot().size)
        leaf.fill(0)
        val text = buildString { cache.snapshot().last().appendTo(this) }
        assertTrue(text.contains("-----BEGIN CERTIFICATE-----"))
        assertTrue(text.contains("bytes=558"))
        cache.clear()
        assertTrue(cache.snapshot().isEmpty())
    }
}
