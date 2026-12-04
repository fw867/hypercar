package io.github.hypercar.iap2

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

// Transport-only tests supply their own accessory at the certificate verification boundary.
// Real-certificate, signature rejection and SAP tests use the production verifier.
internal fun fixtureProof(certificate: ByteArray): MfiAccessoryProof {
    val field = Iap2Csm.nonEmptyParameter(certificate, 0) ?: throw IOException("invalid fixture certificate")
    return MfiAccessoryProof(if (field.value.size > 640) 20 else 32) { _, response ->
        if (!Iap2Csm.hasNonEmptyParameter(response, 0)) throw IOException("missing fixture response")
    }
}
