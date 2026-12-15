package io.github.hypercar.iap2

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** Structural hints only. No decoded bytes or certificate from this reader reach authentication. */
internal class MfiCertificateDiagnostics(private val bytes: ByteArray) {
    private data class Element(val content: Int, val end: Int)

    // Only the outer length may extend past the input, so a short read can be distinguished from bad DER.
    private val outer = element(0, 0x30, Int.MAX_VALUE)
    private val signedData = outer != null && outer.end - outer.content >= SIGNED_DATA.size &&
        outer.content <= bytes.size - SIGNED_DATA.size &&
        SIGNED_DATA.indices.all { bytes[outer.content + it] == SIGNED_DATA[it] }

    fun fields(): String {
        val root = outer ?: return "certificateFormat=unknown derBytes=unknown derBoundary=invalid"
        val format = when {
            signedData -> "pkcs7_signed_data"
            looksLikeCertificate(root) -> "x509"
            else -> "unknown"
        }
        val boundary = when {
            root.end > bytes.size -> "truncated"
            root.end == bytes.size -> "exact"
            else -> {
                val tail = root.end until bytes.size
                val kind = when {
                    tail.all { bytes[it] == 0.toByte() } -> "zero"
                    tail.all { bytes[it] == (-1).toByte() } -> "ff"
                    else -> "other"
                }
                "trailing derTailBytes=${bytes.size - root.end} derTail=$kind"
            }
        }
        val inner = if (signedData) " innerCertBytes=${singleCertificate()?.let { it.end - it.content } ?: "unknown"}" else ""
        return "certificateFormat=$format derBytes=${root.end} derBoundary=$boundary$inner"
    }

    private fun looksLikeCertificate(root: Element): Boolean {
        val tbs = element(root.content, 0x30, root.end) ?: return false
        val algorithm = element(tbs.end, 0x30, root.end) ?: return false
        val signature = element(algorithm.end, 0x03, root.end) ?: return false
        return tbs.content < tbs.end && algorithm.content < algorithm.end &&
            signature.content < signature.end && signature.end == root.end
    }

    /** Run only after the original input was rejected. Parsing a leaf says nothing about its trust. */
    fun innerParseFields(): String {
        val cert = singleCertificate() ?: return ""
        val input = ByteArrayInputStream(bytes, cert.content, cert.end - cert.content)
        val parsed = try {
            val leaf = CertificateFactory.getInstance("X.509").generateCertificate(input)
            leaf is X509Certificate && input.available() == 0 && leaf.encoded.size == cert.end - cert.content
        } catch (_: Exception) {
            false
        }
        return if (parsed) " innerX509=parsed" else " innerX509=rejected"
    }

    // ContentInfo -> [0] SignedData -> certificates [0] IMPLICIT. Don't scan for arbitrary embedded DER.
    private fun singleCertificate(): Element? {
        val root = outer ?: return null
        if (!signedData || root.end > bytes.size) return null
        val wrapper = element(root.content + SIGNED_DATA.size, 0xa0, root.end) ?: return null
        val data = element(wrapper.content, 0x30, wrapper.end) ?: return null
        if (wrapper.end != root.end || data.end != wrapper.end) return null
        val version = element(data.content, 0x02, data.end) ?: return null
        val digests = element(version.end, 0x31, data.end) ?: return null
        val content = element(digests.end, 0x30, data.end) ?: return null
        val certs = element(content.end, 0xa0, data.end) ?: return null
        val cert = element(certs.content, 0x30, certs.end) ?: return null
        return certs.takeIf { cert.end == it.end }
    }

    private fun element(offset: Int, tag: Int, limit: Int): Element? {
        if (offset > minOf(limit, bytes.size) - 2 || bytes[offset] != tag.toByte()) return null
        var pos = offset + 1
        val first = bytes[pos++].toInt() and 0xff
        var length = first.toLong()
        if (first >= 128) {
            val count = first and 0x7f
            if (count !in 1..4 || pos > minOf(limit, bytes.size) - count || bytes[pos] == 0.toByte()) return null
            length = 0
            repeat(count) { length = (length shl 8) or (bytes[pos++].toLong() and 0xff) }
            if (length < 128) return null
        }
        if (length > limit - pos) return null
        return Element(pos, pos + length.toInt())
    }

    private companion object {
        // id-signedData 1.2.840.113549.1.7.2
        val SIGNED_DATA = byteArrayOf(6, 9, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 13, 1, 7, 2)
    }
}
