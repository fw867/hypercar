package io.github.hypercar.iap2

import java.io.IOException
import java.security.InvalidKeyException
import java.security.SignatureException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertPathValidatorException.BasicReason
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.CertificateParsingException
import java.security.cert.PKIXCertPathChecker
import java.security.cert.PKIXParameters
import java.security.cert.PKIXReason
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import org.junit.Assert.*
import org.junit.Test

class Mfi3LegacyCertificateTest {
    // Apple Security db15acbe6a7f257a859ad9a3bb86097bfe0679d9, tests/TrustTests/EvaluationTests/
    // iAPTests_data.h: _malformedV3Leaf and _leaf_NegativeIntInSig are the same public certificate.
    private val original = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-legacy-leaf.der")!!
        .use { it.readBytes() }
    private val factory = CertificateFactory.getInstance("X.509")
    private val leaf = factory.generateCertificate(original.inputStream()) as X509Certificate
    private val ca = javaClass.getResourceAsStream("/io/github/hypercar/iap2/mfi3-accessory-ca.pem")!!.use { stream ->
        factory.generateCertificates(stream).filterIsInstance<X509Certificate>()
            .single { it.subjectX500Principal == leaf.issuerX500Principal }
    }
    private val issuer = ca.publicKey as ECPublicKey

    // SunEC may accept the unsigned original. Exercise strict-provider failures inside
    // the actual PKIX path without changing the JVM's security providers for other tests.
    private fun validateWithCheck(onCheck: (X509Certificate) -> Unit) {
        val params = PKIXParameters(setOf(TrustAnchor(ca, null))).apply {
            isRevocationEnabled = false
            addCertPathChecker(object : PKIXCertPathChecker() {
                override fun init(forward: Boolean) = Unit
                override fun isForwardCheckingSupported() = false
                override fun getSupportedExtensions() = emptySet<String>()
                override fun check(cert: Certificate, unresolved: MutableCollection<String>) {
                    onCheck(cert as X509Certificate)
                }
            })
        }
        Mfi3AccessoryVerifier.validatePath(factory, leaf, params)
    }

    @Test fun explicitPolicyAndValidityFailuresNeverTriggerSignatureRepair() {
        for (reason in listOf(PKIXReason.INVALID_POLICY, BasicReason.EXPIRED, BasicReason.REVOKED)) {
            var checks = 0
            val failure = assertThrows(CertPathValidatorException::class.java) {
                validateWithCheck {
                    checks++
                    throw CertPathValidatorException("policy", null, null, -1, reason)
                }
            }
            assertEquals(reason, failure.reason)
            assertEquals(1, checks)
        }
    }

    @Test fun unspecifiedFailureCannotClearAnUnrelatedRejectionByRetrying() {
        val policy = CertPathValidatorException("policy", null, null, -1, PKIXReason.INVALID_POLICY)
        val revoked = CertPathValidatorException("revoked", null, null, -1, BasicReason.REVOKED)
        for (cause in listOf(null, CertificateException(), CertificateException("NEGATIVE_NUMBER"),
                CertificateExpiredException(), CertificateNotYetValidException(), CertificateParsingException(),
                policy, CertificateException(revoked), SignatureException(policy), SignatureException(CertificateExpiredException()),
                CertPathValidatorException("wrapped", SignatureException(), null, -1, PKIXReason.NO_TRUST_ANCHOR))) {
            var checks = 0
            val failure = assertThrows("cause=$cause", CertPathValidatorException::class.java) {
                validateWithCheck {
                    // A second attempt would succeed and hide the original policy failure.
                    if (++checks == 1) throw CertPathValidatorException("rejected", cause)
                }
            }
            assertEquals(BasicReason.UNSPECIFIED, failure.reason)
            assertEquals(1, checks)
        }
    }

    @Test fun plainCertificateFailureNeedsASignatureFixedByPaddingRegardlessOfProviderText() {
        val corrected = requireNotNull(Mfi3CertificateEncoding.correctedLeaf(leaf, issuer, factory))
        for ((first, repeated) in listOf("PKIX" to "native", null to "native", "PKIX" to null, "" to "")) {
            // Simulate Conscrypt rejecting the original unsigned INTEGER. SunEC accepts it.
            var probes = 0
            assertTrue(Mfi3AccessoryVerifier.isSignatureFailure(CertificateException(first),
                verifyOriginal = {
                    assertEquals(0, probes++)
                    throw CertificateException(repeated)
                },
                verifyCorrected = {
                    assertEquals(1, probes++)
                    corrected.verify(issuer)
                }))
            assertEquals(2, probes)
        }
    }

    @Test fun sameErrorTextDoesNotAuthorizeARetryWithABadSignatureOrUnrelatedFailure() {
        val damaged = original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val bad = factory.generateCertificate(damaged.inputStream()) as X509Certificate
        val corrected = requireNotNull(Mfi3CertificateEncoding.correctedLeaf(bad, issuer, factory))
        assertFalse(Mfi3AccessoryVerifier.isSignatureFailure(CertificateException("same"),
            verifyOriginal = { throw CertificateException("same") },
            verifyCorrected = { corrected.verify(issuer) }))

        for (error in listOf(null, InvalidKeyException(), CertificateExpiredException(),
                CertificateParsingException(), CertificateException(CertificateNotYetValidException()))) {
            assertFalse(Mfi3AccessoryVerifier.isSignatureFailure(CertificateException("same"),
                verifyOriginal = { if (error != null) throw error },
                verifyCorrected = { fail("The original did not reproduce the provider failure") }))
        }
    }

    @Test fun strictSignatureFailureRetriesOnceAndTheSecondPathMustStillPassPolicy() {
        val invalidSignature = CertPathValidatorException("signature", null, null, -1, BasicReason.INVALID_SIGNATURE)
        for (error in listOf(
            invalidSignature,
            CertPathValidatorException("strict verifier", SignatureException()),
            CertPathValidatorException("wrapped", invalidSignature),
        )) {
            var checks = 0
            fun verify(rejectCorrected: Boolean) = validateWithCheck { candidate ->
                checks++
                assertArrayEquals(leaf.tbsCertificate, candidate.tbsCertificate)
                if (candidate.signature.contentEquals(leaf.signature)) throw error
                if (rejectCorrected)
                    throw CertPathValidatorException("policy", null, null, -1, PKIXReason.INVALID_POLICY)
            }
            verify(false)
            assertEquals(2, checks)
            checks = 0
            val failure = assertThrows(CertPathValidatorException::class.java) { verify(true) }
            assertEquals(PKIXReason.INVALID_POLICY, failure.reason)
            assertEquals(2, checks)
        }
    }

    @Test fun unspecifiedSignatureFailureOnTheSecondPathIsFinal() {
        var checks = 0
        assertThrows(CertPathValidatorException::class.java) {
            validateWithCheck { candidate ->
                checks++
                assertEquals(checks == 1, candidate.signature.contentEquals(leaf.signature))
                throw CertPathValidatorException("signature", SignatureException())
            }
        }
        assertEquals(2, checks)
    }

    @Test fun capabilitiesAreDecodedAtTheCorrectOffsetAndNeverRepairedInsideSignedData() {
        val old = leaf.getExtensionValue("1.2.840.113635.100.6.36")
        val mask = ByteArray(32).also { it[31] = 4 }
        assertArrayEquals(mask, Mfi3CertificateEncoding.capabilities(old))
        assertArrayEquals(mask, Mfi3CertificateEncoding.capabilities(byteArrayOf(4, 34, 4, 32) + mask))
        for (bad in listOf(null, old.copyOf(35), old + byteArrayOf(0), old.copyOf().apply { this[1] = 33 },
                old.copyOf().apply { this[34] = 1 }, old.copyOf().apply { this[35] = 1 },
                old.copyOf().apply { this[2] = 4; this[3] = 31 }, // malformed OCTET, even with zero tail
                old.copyOf().apply { this[3] = 33 }, old.copyOf().apply { this[3] = 0x80.toByte() })) {
            assertNull(Mfi3CertificateEncoding.capabilities(bad))
        }
    }

    @Test fun legacyMaskWithHighTagRequiresACompleteAndBoundedFirstItem() {
        fun extension(vararg tag: Byte) = leaf.getExtensionValue("1.2.840.113635.100.6.36").apply {
            this[2] = 0x1f
            tag.copyInto(this, 3)
        }
        val valid = extension(0x1f, 0)
        assertArrayEquals(valid.copyOfRange(2, 34), Mfi3CertificateEncoding.capabilities(valid))
        assertNull(Mfi3CertificateEncoding.capabilities(extension(0x1e, 0)))
        assertNull(Mfi3CertificateEncoding.capabilities(extension(0x80.toByte(), 0x1f, 0)))
        assertNull(Mfi3CertificateEncoding.capabilities(extension(0x81.toByte(), 0, 31)))
        assertNull(Mfi3CertificateEncoding.capabilities(extension(*ByteArray(12) { 0x81.toByte() })))
    }

    @Test fun reencodingAddsOnlyTheMissingIntegerSignByteAndKeepsTheSignedCertificateIntact() {
        val corrected = requireNotNull(Mfi3CertificateEncoding.correctedLeaf(leaf, issuer, factory))
        assertArrayEquals(leaf.tbsCertificate, corrected.tbsCertificate)
        assertEquals(leaf.sigAlgOID, corrected.sigAlgOID)
        assertArrayEquals(leaf.sigAlgParams, corrected.sigAlgParams)
        assertArrayEquals(byteArrayOf(0x30, 70, 2, 33, 0) + leaf.signature.drop(4), corrected.signature)
        corrected.verify(issuer)
        assertNull(Mfi3CertificateEncoding.correctedLeaf(corrected, issuer, factory))
        assertArrayEquals(original, leaf.encoded)
    }

    @Test fun onlyMissingSignBytesInAnExactPairOfNonzeroP256IntegersAreEligible() {
        fun integer(bytes: ByteArray) = byteArrayOf(2, bytes.size.toByte()) + bytes
        fun sequence(pair: ByteArray) = byteArrayOf(0x30, pair.size.toByte()) + pair
        val high = ByteArray(32) { 0x81.toByte() }
        val padded = integer(byteArrayOf(0) + high)
        val missing = integer(high)
        val one = integer(byteArrayOf(1))
        val order = issuer.params.order
        assertArrayEquals(sequence(one + padded), Mfi3CertificateEncoding.correctedSignature(sequence(one + missing), order))
        assertArrayEquals(sequence(padded + padded), Mfi3CertificateEncoding.correctedSignature(sequence(missing + missing), order))
        for (bad in listOf(byteArrayOf(), sequence(one + one), sequence(missing), sequence(missing + one + one),
                sequence(missing + one) + byteArrayOf(0), sequence(missing + integer(byteArrayOf(0))),
                sequence(missing + integer(byteArrayOf(0, 1))), sequence(missing + integer(order.toByteArray())),
                sequence(integer(ByteArray(33) { -1 }) + one), sequence(missing + byteArrayOf(2, 2, 1)))) {
            assertNull(Mfi3CertificateEncoding.correctedSignature(bad, order))
        }
    }

    @Test fun appleLegacyLeafWorksRawAndInSignedDataWithoutChangingTheInput() {
        for (bytes in listOf(original, mfi3SignedDataFixture(legacy = true))) {
            val body = Iap2Csm.param(0, bytes)
            val copy = body.copyOf()
            assertEquals(leaf.publicKey, Mfi3AccessoryVerifier.verifyHardwareCertificate(body))
            val proof = Mfi3AccessoryVerifier.proof(body)
            assertEquals(32, proof.challengeSize)
            assertEquals(64, proof.signatureSize)
            assertArrayEquals(copy, body)
        }
    }

    @Test fun changesToTheSignedMaskOrTheSignatureStillFailTheChain() {
        // The last three bytes of the signed TBS contain the final mask byte and its two padding bytes.
        val maskIndex = 4 + leaf.tbsCertificate.size - 3
        assertEquals(4, original[maskIndex].toInt())
        for (index in listOf(maskIndex, maskIndex + 1, original.lastIndex)) {
            val changed = original.copyOf().apply { this[index] = (this[index].toInt() xor 1).toByte() }
            val failure = assertThrows(IOException::class.java) {
                Mfi3AccessoryVerifier.verifyHardwareCertificate(Iap2Csm.param(0, changed))
            }
            assertTrue("stage=certificate_chain" in Mfi3AccessoryVerifier.failureFields(failure, "certificate_parameter"))
        }
    }

    @Test fun sapValidatesTheLegacyLeafButRejectsAnUnrelatedSessionSignature() {
        val logs = mutableListOf<String>()
        assertFalse(Mfi3AccessoryVerifier.verifySap(original, ByteArray(64), ByteArray(64) { 1 }, logs::add))
        assertTrue(logs.any { "stage=certificate_chain result=verified" in it })
        assertTrue(logs.any { "stage=session_signature" in it && "result=rejected" in it })
    }
}
