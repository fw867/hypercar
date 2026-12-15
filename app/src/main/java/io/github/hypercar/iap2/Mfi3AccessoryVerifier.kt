package io.github.hypercar.iap2

import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertPathValidatorException.BasicReason
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXCertPathChecker
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey

internal object Mfi3AccessoryVerifier {
    private const val CAPABILITIES = "1.2.840.113635.100.6.36"

    private class CertificateFailure(val stage: String, message: String, cause: Exception, bytes: ByteArray, parser: String) :
        IOException(message, cause) {
        init {
            // Diagnostics must never replace the original verification failure.
            runCatching { MfiCertificateExports.current.record(stage, bytes) }
        }
        val detail = MfiCertificateDiagnostics(bytes).run {
            " parser=$parser " + structure() + if (stage == "certificate_parse") innerParseFields() else ""
        }
    }
    private class SignatureFailure(val reason: String, message: String, cause: Exception? = null) : IOException(message, cause)

    fun failureFields(error: IOException, fallbackStage: String): String = when (error) {
        is CertificateFailure -> "stage=${error.stage} reason=${error.cause?.javaClass?.simpleName ?: "unknown"}${error.detail}"
        is SignatureFailure -> "stage=$fallbackStage reason=${error.reason}"
        else -> "stage=$fallbackStage reason=${error.javaClass.simpleName}"
    }

    fun certificateFields(bytes: ByteArray?): String {
        if (bytes == null) return "certificateBytes=unknown certificateFp=unknown"
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes).take(8)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "certificateBytes=${bytes.size} certificateFp=$fingerprint ${MfiCertificateDiagnostics(bytes).fields()}"
    }

    // Public production CAs _v3ca and _root_AACA2 from apple-oss-distributions/Security,
    // db15acbe6a7f257a859ad9a3bb86097bfe0679d9, tests/TrustTests/EvaluationTests/iAPTests_data.h.
    private val ecAnchors by lazy { anchors("mfi3-accessory-ca.pem") }
    // _iAP1CA and _iAP2CA from the same Apple source. Pin the dedicated issuing keys directly.
    private val rsaAnchors by lazy { anchors("mfi2-accessory-ca.pem") }

    private fun anchors(file: String): Set<TrustAnchor> {
        val stream = javaClass.getResourceAsStream("/io/github/hypercar/iap2/$file")
            ?: throw IOException("缺少内置 MFi 配件 CA")
        return stream.use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input)
                .map { TrustAnchor(it as X509Certificate, null) }.toSet()
        }
    }

    private fun parameter(body: ByteArray): ByteArray {
        val field = Iap2Csm.parseParams(body).singleOrNull()
        if (field == null || field.id != 0 || field.value.isEmpty() || field.value.size + 4 != body.size)
            throw IOException("MFi 参数 0 不完整或重复")
        return field.value
    }

    fun verifyHardwareCertificate(body: ByteArray): PublicKey = verifiedKey(parameter(body))

    fun proof(body: ByteArray): MfiAccessoryProof {
        fun value(parameters: ByteArray) = Iap2Csm.nonEmptyParameter(parameters, 0)?.value
            ?: throw IOException("MFi 参数 0 不完整或重复")
        val key = verifiedKey(value(body))
        return MfiAccessoryProof(challengeSize(key), signatureSize(key), signatureAlgorithm(key), key) { challenge, response ->
            verifyDigest(key, challenge, value(response))
        }
    }

    fun challengeSize(key: PublicKey): Int = if (key is RSAPublicKey) 20 else 32

    fun signatureSize(key: PublicKey): Int? = when (key) {
        is RSAPublicKey -> (key.modulus.bitLength() + 7) / 8
        is ECPublicKey -> 64
        else -> null
    }

    fun signatureAlgorithm(key: PublicKey): String = when (key) {
        is RSAPublicKey -> "RSA-PKCS1-SHA1"
        is ECPublicKey -> "ECDSA-P256-SHA256"
        else -> "unknown"
    }

    fun responseFields(body: ByteArray, expectedBytes: Int?): String =
        "signatureBytes=${Iap2Csm.nonEmptyParameter(body, 0)?.value?.size ?: "invalid_parameter"} " +
            "expectedSignatureBytes=${expectedBytes ?: "unknown"}"

    fun verifySap(certificate: ByteArray, transcript: ByteArray, signature: ByteArray,
                  log: (String) -> Unit = {}): Boolean {
        if (transcript.size != 64) {
            log("AUTH-SETUP: stage=session_signature result=rejected reason=transcript_length transcriptBytes=${transcript.size} expectedTranscriptBytes=64")
            return false
        }
        val certificateFields = certificateFields(certificate)
        val key = try {
            verifiedKey(certificate)
        } catch (error: IOException) {
            log("AUTH-SETUP: ${failureFields(error, "certificate_chain")} result=rejected $certificateFields")
            return false
        }
        val signatureFields = "algorithm=${signatureAlgorithm(key)} transcriptBytes=${transcript.size} " +
            "signatureBytes=${signature.size} expectedSignatureBytes=${signatureSize(key) ?: "unknown"}"
        log("AUTH-SETUP: stage=certificate_chain result=verified $certificateFields algorithm=${signatureAlgorithm(key)}")
        return try {
            verifySapSignature(key, transcript, signature)
            log("AUTH-SETUP: stage=session_signature result=verified $signatureFields")
            true
        } catch (error: IOException) {
            log("AUTH-SETUP: ${failureFields(error, "session_signature")} result=rejected $signatureFields")
            false
        }
    }

    internal fun verifySapSignature(key: PublicKey, transcript: ByteArray, signature: ByteArray) {
        if (transcript.size != 64) throw IOException("MFi-SAP 公钥长度错误")
        val algorithm = if (key is ECPublicKey) "SHA-256" else "SHA-1"
        verifyDigest(key, MessageDigest.getInstance(algorithm).digest(transcript), signature)
    }

    internal fun verifiedKey(
        bytes: ByteArray,
        parse: (CertificateFactory, InputStream) -> Collection<Certificate> = { factory, input ->
            factory.generateCertificates(input)
        },
    ): PublicKey {
        var stage = "certificate_parse"
        var parser = "system"
        try {
            val input = bytes.inputStream()
            val system = CertificateFactory.getInstance("X.509")
            var factory = system
            val certificates = try {
                parse(system, input).filterIsInstance<X509Certificate>()
            } catch (original: CertificateException) {
                val der = MfiCertificateDiagnostics(bytes).fallbackLeaf() ?: throw original
                parser = "bc"
                factory = MfiBcFactory()
                val parsed = factory.generateCertificate(der.inputStream()) as X509Certificate
                if (!parsed.encoded.contentEquals(der)) throw CertificateException("MFi DER changed during parsing")
                listOf(parsed)
            }
            val leaf = certificates.singleOrNull { it.basicConstraints < 0 }
                ?: throw CertificateException("需要唯一配件叶证书")
            if (factory === system && input.available() != 0) throw CertificateException("证书后存在多余数据")
            stage = "certificate_policy"
            // SecPolicyCreateiAP specifies the IPA_ subject CN and this issuance cutoff.
            if (!leaf.subjectX500Principal.name.startsWith("CN=IPA_") || leaf.notBefore.time < 1_149_033_600_000L)
                throw CertificateException("非 Apple iAP 配件叶证书")
            val key = leaf.publicKey
            if (leaf.keyUsage?.firstOrNull() == false) throw CertificateException("公钥不允许数字签名")
            when (key) {
                is ECPublicKey -> {
                    if (key.params.order.bitLength() != 256) throw CertificateException("MFi 3 公钥长度错误")
                }
                is RSAPublicKey -> {
                    if (key.modulus.bitLength() < 1024) throw CertificateException("MFi 2 公钥长度错误")
                }
                else -> throw CertificateException("不支持的配件公钥")
            }
            stage = "certificate_chain"
            val anchors = if (key is ECPublicKey) ecAnchors else rsaAnchors
            val issuers = anchors.filter { it.trustedCert.subjectX500Principal == leaf.issuerX500Principal }.toSet()
            if (issuers.isEmpty()) throw CertificateException("未收录的配件 CA: ${leaf.issuerX500Principal.name}")
            val params = PKIXParameters(issuers).apply {
                isRevocationEnabled = false // Offline accessory link, no online revocation service.
                // Apple's hardware iAP policy checks the issuance cutoff but not the phone clock.
                // Use the issuance date for a legacy RSA leaf under a pinned iAP issuer.
                // PKIX still verifies the certificate signature and other constraints.
                if (key is RSAPublicKey) date = leaf.notBefore
            }
            validatePath(factory, leaf, params)
            return key
        } catch (error: GeneralSecurityException) {
            throw CertificateFailure(stage, "MFi 证书链校验失败: ${error.message}", error, bytes, parser)
        } catch (error: IOException) {
            throw CertificateFailure(stage, "MFi 证书校验失败", error, bytes, parser)
        } catch (error: RuntimeException) {
            // ASN.1 and key accessors can reject malformed fields lazily.
            throw CertificateFailure(stage, "MFi 证书字段无效", error, bytes, parser)
        }
    }

    internal fun validatePath(factory: CertificateFactory, leaf: X509Certificate, params: PKIXParameters) {
        if (leaf.publicKey is ECPublicKey) params.addCertPathChecker(CapabilitiesChecker())
        fun validate(candidate: X509Certificate) {
            CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(listOf(candidate)), params)
        }
        try {
            validate(leaf)
        } catch (failure: CertPathValidatorException) {
            if (failure.reason != BasicReason.INVALID_SIGNATURE && failure.reason != BasicReason.UNSPECIFIED)
                throw failure
            val issuer = params.trustAnchors.singleOrNull()?.trustedCert?.publicKey as? ECPublicKey ?: throw failure
            if (Mfi3CertificateEncoding.capabilities(leaf.getExtensionValue(CAPABILITIES)) == null) throw failure
            val corrected = Mfi3CertificateEncoding.correctedLeaf(leaf, issuer, factory) ?: throw failure
            if (failure.reason == BasicReason.UNSPECIFIED) {
                val retry = isSignatureFailure(failure.cause,
                    verifyOriginal = { leaf.verify(issuer) },
                    verifyCorrected = { corrected.verify(issuer) })
                if (!retry) throw failure
            }
            validate(corrected) // exactly one more full path with the same trust anchor and policy
        }
    }

    internal inline fun isSignatureFailure(
        cause: Throwable?,
        verifyOriginal: () -> Unit,
        verifyCorrected: () -> Unit,
    ): Boolean {
        // Do not look through policy errors or interpret a nested rejection as a signature error.
        if (cause == null || cause.cause != null) return false
        if (cause is SignatureException) return true
        if (cause is CertPathValidatorException) return cause.reason == BasicReason.INVALID_SIGNATURE

        // BC can wrap Conscrypt X509_verify in a plain CertificateException. Require
        // the same failure type on the original and success after changing only the
        // sign padding. Provider error text is diagnostic and may be absent.
        if (cause.javaClass != CertificateException::class.java) return false
        try {
            verifyOriginal()
            return false
        } catch (error: GeneralSecurityException) {
            if (error.javaClass != CertificateException::class.java || error.cause != null) return false
        }
        return try {
            verifyCorrected()
            true
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    // Check the critical Apple extension inside PKIX, including the original hardware encoding.
    private class CapabilitiesChecker : PKIXCertPathChecker() {
        override fun init(forward: Boolean) = Unit
        override fun isForwardCheckingSupported() = false
        override fun getSupportedExtensions() = setOf(CAPABILITIES)
        override fun check(cert: Certificate, unresolved: MutableCollection<String>) {
            val value = (cert as X509Certificate).getExtensionValue(CAPABILITIES)
            if (Mfi3CertificateEncoding.capabilities(value) == null)
                throw CertPathValidatorException("MFi 3 能力扩展缺失或格式错误")
            unresolved.remove(CAPABILITIES)
        }
    }

    fun verifyResponse(key: PublicKey, challenge: ByteArray, body: ByteArray) {
        verifyDigest(key, challenge, parameter(body))
    }

    internal fun verifyDigest(key: PublicKey, challenge: ByteArray, raw: ByteArray) {
        if (key is RSAPublicKey) {
            if (challenge.size != 20 || raw.size != signatureSize(key))
                throw SignatureFailure("length", "MFi 2 挑战或签名长度错误")
            // PKCS#1 v1.5 SHA-1 DigestInfo. The coprocessor is given an already hashed challenge.
            val prefix = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
            try {
                val verifier = Signature.getInstance("NONEwithRSA")
                verifier.initVerify(key)
                verifier.update(prefix + challenge)
                if (!verifier.verify(raw)) throw SignatureFailure("mismatch", "MFi 2 签名与本轮挑战不匹配")
            } catch (error: GeneralSecurityException) {
                throw SignatureFailure("provider", "MFi 2 挑战签名校验失败", error)
            }
            return
        }
        if (key !is ECPublicKey) throw IOException("不支持的配件公钥")
        if (challenge.size != 32 || raw.size != signatureSize(key))
            throw SignatureFailure("length", "MFi 3 挑战或签名长度错误")
        // iAP2 supplies the 32-byte challenge digest to the coprocessor. AA03 carries fixed-width r || s.
        fun integer(offset: Int): ByteArray {
            val n = BigInteger(1, raw.copyOfRange(offset, offset + 32))
            if (n.signum() == 0 || n >= key.params.order) throw SignatureFailure("scalar", "MFi 3 签名标量越界")
            val value = n.toByteArray()
            return byteArrayOf(2, value.size.toByte()) + value
        }
        val pair = integer(0) + integer(32)
        val der = byteArrayOf(0x30, pair.size.toByte()) + pair
        try {
            val verifier = Signature.getInstance("NONEwithECDSA")
            verifier.initVerify(key)
            verifier.update(challenge)
            if (!verifier.verify(der)) throw SignatureFailure("mismatch", "MFi 3 签名与本轮挑战不匹配")
        } catch (error: GeneralSecurityException) {
            throw SignatureFailure("provider", "MFi 3 挑战签名校验失败: ${error.message}", error)
        }
    }
}
