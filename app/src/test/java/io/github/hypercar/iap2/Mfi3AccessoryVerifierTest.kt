package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

class Mfi3AccessoryVerifierTest {
    @Test fun repeatedBlockIsReportedAtBrokenTimeAndNeverRepaired() {
        val data = mfi3SignedDataFixture()
        assertFalse("repeatedBlockBytes" in MfiCertificateDiagnostics(data).structure())
        data.copyInto(data, 256, 384, 512)
        val before = data.copyOf()
        val failure = assertThrows(IOException::class.java) { fallback(data) }
        val fields = Mfi3AccessoryVerifier.failureFields(failure, "unknown")
        assertTrue(fields, "derField=notAfter derOffset=256" in fields)
        assertTrue(fields, "repeatedBlockBytes=128 blockOffsets=256,384" in fields)
        assertTrue(before.contentEquals(data))
        data[256] = '9'.code.toByte()
        assertFalse("repeatedBlockBytes" in MfiCertificateDiagnostics(data).structure())
    }

    private fun fallback(bytes: ByteArray) = Mfi3AccessoryVerifier.verifiedKey(bytes) { _, _ ->
        throw java.security.cert.CertificateException("platform rejected")
    }

    @Test fun fallbackStillChecksApplePathAndChallenge() {
        val envelope = mfi3SignedDataFixture()
        val raw = envelope.copyOfRange(45, 603)
        for (data in listOf(envelope, raw, mfi3SignedDataFixture(true),
                javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi2-leaf.der")!!.readBytes())) {
            val key = fallback(data)
            assertTrue(Mfi3AccessoryVerifier.verifiedKey(data).encoded.contentEquals(key.encoded))
            val challenge = ByteArray(Mfi3AccessoryVerifier.challengeSize(key))
            val mismatch = ByteArray(Mfi3AccessoryVerifier.signatureSize(key)!!) { 1 }
            val rejection = assertThrows(IOException::class.java) {
                Mfi3AccessoryVerifier.verifyDigest(key, challenge, mismatch)
            }
            val fields = Mfi3AccessoryVerifier.failureFields(rejection, "challenge_signature")
            assertTrue(fields, "reason=mismatch" in fields)
        }
        val bad = envelope.copyOf().apply { this[602] = (this[602].toInt() xor 1).toByte() }
        val failure = assertThrows(IOException::class.java) { fallback(bad) }
        val fields = Mfi3AccessoryVerifier.failureFields(failure, "unknown")
        assertTrue(fields, "stage=certificate_chain" in fields && "parser=bc" in fields)
    }

    @Test fun fallbackNeedsExactContainerAndDoesNotRetryPolicyFailures() {
        val data = mfi3SignedDataFixture()
        for (bad in listOf(data + 0, data.copyOf(606), data.copyOf().apply { this[40] = 2 },
                data.copyOf().apply { this[49] = 0 })) {
            assertThrows(IOException::class.java) { fallback(bad) }
        }
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.verifiedKey(data) { _, _ -> emptyList() } }
        val broken = MfiCertificateDiagnostics(data.copyOf().apply { this[49] = 0 }).structure()
        assertEquals("derField=tbs derOffset=49", broken)
        val summary = MfiCertificateDiagnostics(data).structure()
        assertTrue(summary, "ecdsaRPadding=" in summary && "ecdsaSPadding=" in summary)
        assertTrue(summary, "derField=framed" in summary && "serialBytes=" in summary && "extensions=" in summary)
    }

    @Test fun singleCertificateSignedDataUsesTheSameVerifiedKeyAndRejectsATamperedLeaf() {
        val envelope = mfi3SignedDataFixture()
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        val rawKey = Mfi3AccessoryVerifier.verifyHardwareCertificate(Iap2Csm.param(0, leaf))
        assertEquals(rawKey, Mfi3AccessoryVerifier.verifyHardwareCertificate(Iap2Csm.param(0, envelope)))
        assertEquals(32, Mfi3AccessoryVerifier.proof(Iap2Csm.param(0, envelope)).challengeSize)
        val changed = envelope.copyOf().apply { this[lastIndex - 4] = (this[lastIndex - 4].toInt() xor 1).toByte() }
        val error = assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.proof(Iap2Csm.param(0, changed)) }
        assertTrue(Mfi3AccessoryVerifier.failureFields(error, "certificate_parameter").contains("stage=certificate_chain"))
        val raw = Mfi3AccessoryVerifier.certificateFields(leaf)
        assertTrue(raw, "certificateFormat=x509" in raw && "derBytes=558" in raw && "derBoundary=exact" in raw)
        val wrapped = Mfi3AccessoryVerifier.certificateFields(envelope)
        assertTrue(wrapped, "certificateFormat=pkcs7_signed_data" in wrapped && "derBytes=607" in wrapped)
        assertTrue(wrapped, "derBoundary=exact" in wrapped && "innerCertBytes=558" in wrapped)
    }

    @Test fun diagnosticDistinguishesTruncationFromTrailingDataWithoutLoggingTheBytes() {
        val envelope = mfi3SignedDataFixture()
        val short = Mfi3AccessoryVerifier.certificateFields(envelope.copyOf(606))
        assertTrue(short, "certificateBytes=606" in short && "derBytes=607" in short && "derBoundary=truncated" in short)
        for ((extra, kind) in listOf(ByteArray(4) to "zero", ByteArray(4) { -1 } to "ff",
            byteArrayOf(0x45, 0x67, 0x12, 0x22) to "other")) {
            val fields = Mfi3AccessoryVerifier.certificateFields(envelope + extra)
            assertTrue(fields, "derBoundary=trailing" in fields && "derTailBytes=4" in fields && "derTail=$kind" in fields)
            assertFalse("45671222" in fields || "2a864886f70d" in fields)
        }
    }

    @Test fun diagnosticDoesNotConfuseAMalformedCertificateSetWithAnIntactEnvelope() {
        val broken = mfi3SignedDataFixture().apply { this[44] = 0x2f } // set extends into the next field
        val fields = Mfi3AccessoryVerifier.certificateFields(broken)
        assertTrue(fields, "certificateFormat=pkcs7_signed_data" in fields && "derBoundary=exact" in fields)
        assertTrue(fields, "innerCertBytes=unknown" in fields)
        for (bad in listOf(byteArrayOf(), byteArrayOf(0x30), byteArrayOf(0x30, 0x82.toByte(), 1),
                byteArrayOf(0x30, 0x84.toByte(), -1, -1, -1, -1), byteArrayOf(0x30, 0x80.toByte()),
                byteArrayOf(0x30, 0x81.toByte(), 1, 0))) {
            val summary = Mfi3AccessoryVerifier.certificateFields(bad)
            assertTrue(summary, "derBoundary=invalid" in summary)
            assertFalse("innerCertBytes=558" in summary)
        }
    }

    @Test fun unrelatedSequenceIsNotReportedAsAnX509Certificate() {
        val fields = Mfi3AccessoryVerifier.certificateFields(byteArrayOf(0x30, 2, 0x30, 0))
        assertTrue(fields, "certificateFormat=unknown" in fields && "derBoundary=exact" in fields)
    }

    @Test fun sapReportsInnerParseSeparatelyButNeverUsesItToAcceptTheContainer() {
        val envelope = mfi3SignedDataFixture()
        val brokenLeaf = envelope.copyOf().apply { this[49] = 0 } // invalid TBSCertificate tag
        for ((input, result) in listOf((envelope + ByteArray(4)) to "parsed", brokenLeaf to "rejected")) {
            val logs = mutableListOf<String>()
            assertFalse(Mfi3AccessoryVerifier.verifySap(input, ByteArray(64), ByteArray(64), logs::add))
            val failure = logs.single()
            assertTrue(failure, "stage=certificate_parse" in failure && "result=rejected" in failure)
            assertTrue(failure, "innerX509=$result" in failure && "innerCertBytes=558" in failure)
        }
    }

    @Test fun legacyHardwareProofStillValidatesTheSignatureOfAnExpiredLeaf() {
        // Apple's public Security iAPTests_data.h, _leaf0, expires in 2015.
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi2-leaf.der")!!.use { it.readBytes() }
        org.junit.Assert.assertEquals(20, Mfi3AccessoryVerifier.proof(Iap2Csm.param(0, leaf)).challengeSize)
        leaf[leaf.lastIndex] = (leaf.last().toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.proof(Iap2Csm.param(0, leaf)) }
    }

    @Test fun alteredCertificateCannotChainToPinnedIssuer() {
        val bytes = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        Mfi3AccessoryVerifier.verifyHardwareCertificate(Iap2Csm.param(0, bytes))
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.verifyHardwareCertificate(Iap2Csm.param(0, bytes)) }
    }

    @Test fun compatibleCertificateAcceptsOneIntactParameterAndRejectsDuplicates() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        val certificate = Iap2Csm.param(0, leaf)
        val optional = Iap2Csm.param(1, byteArrayOf(42))
        org.junit.Assert.assertEquals(32, Mfi3AccessoryVerifier.proof(optional + certificate).challengeSize)
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.proof(certificate + certificate) }
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.proof(certificate + byteArrayOf(0)) }
    }

    @Test fun sapSignaturesBindReceiverThenClientKeysForEachHardwareGeneration() {
        val transcript = ByteArray(64) { (it + 1).toByte() }
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-leaf.der")!!.use { it.readBytes() }
        for ((pair, algorithm) in listOf(rsa to "SHA1withRSA", ec to "SHA256withECDSAinP1363Format")) {
            val signature = Signature.getInstance(algorithm).run {
                initSign(pair.private)
                update(transcript)
                sign()
            }
            Mfi3AccessoryVerifier.verifySapSignature(pair.public, transcript, signature)
            val swapped = transcript.copyOfRange(32, 64) + transcript.copyOfRange(0, 32)
            val mismatch = assertThrows(IOException::class.java) {
                Mfi3AccessoryVerifier.verifySapSignature(pair.public, swapped, signature)
            }
            org.junit.Assert.assertEquals("stage=session_signature reason=mismatch",
                Mfi3AccessoryVerifier.failureFields(mismatch, "session_signature"))
            assertFalse(Mfi3AccessoryVerifier.verifySap(leaf, transcript, signature))
            assertFalse(Mfi3AccessoryVerifier.verifySap(pair.public.encoded, transcript, signature))
        }
    }

    @Test fun sapDiagnosticsSeparateMalformedCertificateChainFailureAndSignatureLength() {
        val leaf = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi2-leaf.der")!!.use { it.readBytes() }
        val changed = leaf.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val transcript = ByteArray(64) { 0x42 }
        val signature = ByteArray(3) { 0x17 }
        val logs = mutableListOf<String>()
        assertFalse(Mfi3AccessoryVerifier.verifySap(byteArrayOf(1, 2, 3), transcript, signature) { logs += it })
        assertTrue(logs.single().contains("stage=certificate_parse"))
        logs.clear()
        assertFalse(Mfi3AccessoryVerifier.verifySap(changed, transcript, signature) { logs += it })
        assertTrue(logs.single().contains("stage=certificate_chain"))
        logs.clear()
        assertFalse(Mfi3AccessoryVerifier.verifySap(leaf, transcript, signature) { logs += it })
        assertTrue(logs[0].contains("stage=certificate_chain result=verified"))
        assertTrue(logs[1].contains("stage=session_signature reason=length"))
        assertTrue(logs[1].contains("transcriptBytes=64 signatureBytes=3 expectedSignatureBytes=128"))
        assertFalse(logs.any { "42424242" in it || "171717" in it })
    }

    @Test fun signatureMustMatchBothCurrentChallengeAndLeafKey() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pair = keys.generateKeyPair()
        val challenge = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
        val signature = Signature.getInstance("NONEwithECDSAinP1363Format").run {
            initSign(pair.private)
            update(challenge)
            Iap2Csm.param(0, sign())
        }
        val pub = pair.public as ECPublicKey
        Mfi3AccessoryVerifier.verifyResponse(pub, challenge, signature)
        assertThrows(IOException::class.java) {
            Mfi3AccessoryVerifier.verifyResponse(keys.generateKeyPair().public as ECPublicKey, challenge, signature)
        }
        challenge[0] = (challenge[0].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { Mfi3AccessoryVerifier.verifyResponse(pub, challenge, signature) }
    }
}

// Public test leaf in the observed certificates-only PKCS#7 layout, including the empty CRL set.
internal fun mfi3SignedDataFixture(legacy: Boolean = false): ByteArray {
    val header = if (legacy) "3082025c06092a864886f70d010702a082024d308202490201013100300b06092a864886f70d010701a082022f"
        else "3082025b06092a864886f70d010702a082024c308202480201013100300b06092a864886f70d010701a082022e"
    val prefix = header.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val file = if (legacy) "mfi3-legacy-leaf.der" else "mfi3-leaf.der"
    val leaf = Mfi3AccessoryVerifierTest::class.java.getResourceAsStream("/io/github/hypercar/iap2/$file")!!
        .use { it.readBytes() }
    return prefix + leaf + byteArrayOf(0xa1.toByte(), 0, 0x31, 0)
}

// Transport-only tests supply their own accessory at the certificate verification boundary.
// Real-certificate, signature rejection and SAP tests use the production verifier.
internal fun fixtureProof(certificate: ByteArray): MfiAccessoryProof {
    val field = Iap2Csm.nonEmptyParameter(certificate, 0) ?: throw IOException("invalid fixture certificate")
    return MfiAccessoryProof(if (field.value.size > 640) 20 else 32) { _, response ->
        if (!Iap2Csm.hasNonEmptyParameter(response, 0)) throw IOException("missing fixture response")
    }
}
