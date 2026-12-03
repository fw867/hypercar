package io.github.hypercar.iap2

import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertPathValidator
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
        return MfiAccessoryProof(challengeSize(key)) { challenge, response ->
            verifyDigest(key, challenge, value(response))
        }
    }

    fun challengeSize(key: PublicKey): Int = if (key is RSAPublicKey) 20 else 32

    fun verifySap(certificate: ByteArray, transcript: ByteArray, signature: ByteArray): Boolean {
        if (transcript.size != 64) return false
        return try {
            val key = verifiedKey(certificate)
            verifySapSignature(key, transcript, signature)
            true
        } catch (_: IOException) {
            false
        }
    }

    internal fun verifySapSignature(key: PublicKey, transcript: ByteArray, signature: ByteArray) {
        if (transcript.size != 64) throw IOException("MFi-SAP 公钥长度错误")
        val algorithm = if (key is ECPublicKey) "SHA-256" else "SHA-1"
        verifyDigest(key, MessageDigest.getInstance(algorithm).digest(transcript), signature)
    }

    private fun verifiedKey(bytes: ByteArray): PublicKey {
        try {
            val factory = CertificateFactory.getInstance("X.509")
            val input = bytes.inputStream()
            val certificates = factory.generateCertificates(input).filterIsInstance<X509Certificate>()
            val leaf = certificates.singleOrNull { it.basicConstraints < 0 }
                ?: throw CertificateException("需要唯一配件叶证书")
            if (input.available() != 0) throw CertificateException("证书后存在多余数据")
            // SecPolicyCreateiAP specifies the IPA_ subject CN and this issuance cutoff.
            if (!leaf.subjectX500Principal.name.startsWith("CN=IPA_") || leaf.notBefore.time < 1_149_033_600_000L)
                throw CertificateException("非 Apple iAP 配件叶证书")
            val key = leaf.publicKey
            if (leaf.keyUsage?.firstOrNull() == false) throw CertificateException("公钥不允许数字签名")
            val anchors = when (key) {
                is ECPublicKey -> {
                    if (key.params.order.bitLength() != 256) throw CertificateException("MFi 3 公钥长度错误")
                    ecAnchors
                }
                is RSAPublicKey -> {
                    if (key.modulus.bitLength() < 1024) throw CertificateException("MFi 2 公钥长度错误")
                    rsaAnchors
                }
                else -> throw CertificateException("不支持的配件公钥")
            }
            val issuers = anchors.filter { it.trustedCert.subjectX500Principal == leaf.issuerX500Principal }.toSet()
            if (issuers.isEmpty()) throw CertificateException("未收录的配件 CA: ${leaf.issuerX500Principal.name}")
            val params = PKIXParameters(issuers).apply {
                isRevocationEnabled = false // Offline accessory link, no online revocation service.
                if (key is ECPublicKey) addCertPathChecker(CapabilitiesChecker())
                // Apple's hardware iAP policy checks the issuance cutoff but not the phone clock.
                // Use the issuance date for a legacy RSA leaf under a pinned iAP issuer.
                // PKIX still verifies the certificate signature and other constraints.
                if (key is RSAPublicKey) date = leaf.notBefore
            }
            CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(listOf(leaf)), params)
            return key
        } catch (error: GeneralSecurityException) {
            throw IOException("MFi 证书链校验失败: ${error.message}", error)
        }
    }

    // The critical Apple extension is an ASN.1 OCTET STRING containing a 32-byte capability mask.
    private class CapabilitiesChecker : PKIXCertPathChecker() {
        override fun init(forward: Boolean) = Unit
        override fun isForwardCheckingSupported() = false
        override fun getSupportedExtensions() = setOf(CAPABILITIES)
        override fun check(cert: Certificate, unresolved: MutableCollection<String>) {
            val value = (cert as X509Certificate).getExtensionValue(CAPABILITIES)
            if (value == null || value.size != 36 || value[0] != 4.toByte() || value[1] != 34.toByte() ||
                value[2] != 4.toByte() || value[3] != 32.toByte())
                throw java.security.cert.CertPathValidatorException("MFi 3 能力扩展缺失或格式错误")
            unresolved.remove(CAPABILITIES)
        }
    }

    fun verifyResponse(key: PublicKey, challenge: ByteArray, body: ByteArray) {
        verifyDigest(key, challenge, parameter(body))
    }

    internal fun verifyDigest(key: PublicKey, challenge: ByteArray, raw: ByteArray) {
        if (key is RSAPublicKey) {
            if (challenge.size != 20 || raw.size != (key.modulus.bitLength() + 7) / 8)
                throw IOException("MFi 2 挑战或签名长度错误")
            // PKCS#1 v1.5 SHA-1 DigestInfo. The coprocessor is given an already hashed challenge.
            val prefix = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
            try {
                val verifier = Signature.getInstance("NONEwithRSA")
                verifier.initVerify(key)
                verifier.update(prefix + challenge)
                if (!verifier.verify(raw)) throw IOException("MFi 2 签名与本轮挑战不匹配")
            } catch (error: GeneralSecurityException) {
                throw IOException("MFi 2 挑战签名校验失败", error)
            }
            return
        }
        if (key !is ECPublicKey) throw IOException("不支持的配件公钥")
        if (challenge.size != 32 || raw.size != 64) throw IOException("MFi 3 挑战或签名长度错误")
        // iAP2 supplies the 32-byte challenge digest to the coprocessor. AA03 carries fixed-width r || s.
        fun integer(offset: Int): ByteArray {
            val n = BigInteger(1, raw.copyOfRange(offset, offset + 32))
            if (n.signum() == 0 || n >= key.params.order) throw IOException("MFi 3 签名标量越界")
            val value = n.toByteArray()
            return byteArrayOf(2, value.size.toByte()) + value
        }
        val pair = integer(0) + integer(32)
        val der = byteArrayOf(0x30, pair.size.toByte()) + pair
        try {
            val verifier = Signature.getInstance("NONEwithECDSA")
            verifier.initVerify(key)
            verifier.update(challenge)
            if (!verifier.verify(der)) throw IOException("MFi 3 签名与本轮挑战不匹配")
        } catch (error: GeneralSecurityException) {
            throw IOException("MFi 3 挑战签名校验失败: ${error.message}", error)
        }
    }
}
