package io.github.hypercar.iap2

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** Bounded DER framing. Only an exact, single certificate may enter the fallback parser. */
internal class MfiCertificateDiagnostics(private val bytes: ByteArray) {
    private data class Element(val content: Int, val end: Int)

    // Only the outer length may extend past the input, so a short read can be distinguished from bad DER.
    private val outer = element(0, 0x30, Int.MAX_VALUE)
    private val signedData = outer != null && outer.end - outer.content >= SIGNED_DATA.size &&
        outer.content <= bytes.size - SIGNED_DATA.size &&
        SIGNED_DATA.indices.all { bytes[outer.content + it] == SIGNED_DATA[it] }

    // Only a complete certificate envelope can be included in a manual export.
    // Never export a truncated frame, trailing data or an arbitrary parameter.
    fun exportFormat(): String? {
        val root = outer ?: return null
        if (root.end != bytes.size) return null
        return when {
            signedData && singleCertificate(certificatesOnly = true) != null -> "PKCS7"
            looksLikeCertificate(root) -> "CERTIFICATE"
            else -> null
        }
    }

    fun fallbackLeaf(): ByteArray? {
        val root = outer ?: return null
        if (root.end != bytes.size || bytes.size > 65535) return null
        if (!signedData) return bytes.takeIf { looksLikeCertificate(root) }
        val set = singleCertificate(certificatesOnly = true) ?: return null
        return bytes.copyOfRange(set.content, set.end)
    }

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

    // Fixed-depth inspection only. Never log names, serial values, keys or signature bytes.
    fun structure(): String {
        val set = if (signedData) singleCertificate() ?: return "derField=container" else null
        val out = StringBuilder()
        // Compare aligned blocks in the original parameter, including the PKCS#7 header.
        // Repetition is evidence for diagnostics only, never a reason to rewrite signed data.
        val block = 128
        for (start in 0..(bytes.size - 2 * block) step block) {
            if ((0 until block).all { bytes[start + it] == bytes[start + block + it] } &&
                (1 until block).any { bytes[start + it] != bytes[start] }) {
                out.append(" repeatedBlockBytes=$block blockOffsets=$start,${start + block}")
                break
            }
        }
        fun bad(name: String, offset: Int) = "derField=$name derOffset=$offset$out"
        fun size(name: String, item: Element) {
            out.append(" ").append(name).append("Bytes=").append(item.end - item.content)
        }
        val offset = set?.content ?: 0
        val cert = element(offset, 0x30, set?.end ?: bytes.size) ?: return bad("certificate", offset)
        val tbs = element(cert.content, 0x30, cert.end) ?: return bad("tbs", cert.content)
        size("tbs", tbs)
        val start = element(tbs.content, 0xa0, tbs.end)?.end ?: tbs.content
        val serial = element(start, 2, tbs.end) ?: return bad("serial", start)
        size("serial", serial)
        if (serial.content == serial.end) return bad("serial", start)
        out.append(" serialNegative=").append(bytes[serial.content] < 0)
        val alg = element(serial.end, 0x30, tbs.end) ?: return bad("tbsAlgorithm", serial.end)
        val issuer = element(alg.end, 0x30, tbs.end) ?: return bad("issuer", alg.end)
        val validity = element(issuer.end, 0x30, tbs.end) ?: return bad("validity", issuer.end)
        var pos = validity.content
        for (name in listOf("notBefore", "notAfter")) {
            val time = element(pos, 23, validity.end) ?: element(pos, 24, validity.end) ?: return bad(name, pos)
            size(name, time)
            // Locate the first malformed octet before advancing into the subject.
            val digits = if (bytes[pos].toInt() == 23) 12 else 14
            if (time.end - time.content != digits + 1) return bad(name, pos)
            for (i in time.content until time.end - 1) {
                if (bytes[i].toInt() !in 48..57) return bad(name, i)
            }
            if (bytes[time.end - 1].toInt() != 'Z'.code) return bad(name, time.end - 1)
            pos = time.end
        }
        if (pos != validity.end) return bad("validity", pos)
        val subject = element(validity.end, 0x30, tbs.end) ?: return bad("subject", validity.end)
        val spki = element(subject.end, 0x30, tbs.end) ?: return bad("spki", subject.end)
        val keyAlg = element(spki.content, 0x30, spki.end) ?: return bad("keyAlgorithm", spki.content)
        val key = element(keyAlg.end, 3, spki.end) ?: return bad("publicKey", keyAlg.end)
        if (key.end != spki.end || key.content == key.end || bytes[key.content].toInt() != 0)
            return bad("publicKey", keyAlg.end)
        size("publicKey", key)
        pos = spki.end
        for (tag in listOf(0x81, 0x82)) pos = element(pos, tag, tbs.end)?.end ?: pos
        if (pos < tbs.end) {
            val wrapper = element(pos, 0xa3, tbs.end) ?: return bad("extensions", pos)
            val list = element(wrapper.content, 0x30, wrapper.end) ?: return bad("extensions", wrapper.content)
            if (wrapper.end != tbs.end || list.end != wrapper.end) return bad("extensions", pos)
            pos = list.content
            var count = 0
            while (pos < list.end) {
                val ext = element(pos, 0x30, list.end) ?: return bad("extension$count", pos)
                val oid = element(ext.content, 6, ext.end) ?: return bad("extensionOid$count", ext.content)
                val value = element(oid.end, 1, ext.end)?.end ?: oid.end
                if (element(value, 4, ext.end)?.end != ext.end) return bad("extensionValue$count", value)
                pos = ext.end
                count++
            }
            out.append(" extensions=").append(count)
        }
        val outerAlg = element(tbs.end, 0x30, cert.end) ?: return bad("signatureAlgorithm", tbs.end)
        if (!bytes.copyOfRange(serial.end, alg.end).contentEquals(bytes.copyOfRange(tbs.end, outerAlg.end)))
            return bad("algorithmMismatch", tbs.end)
        val signature = element(outerAlg.end, 3, cert.end) ?: return bad("signature", outerAlg.end)
        if (signature.end != cert.end || signature.content >= signature.end || bytes[signature.content].toInt() != 0)
            return bad("signature", outerAlg.end)
        size("bitString", signature)
        val oid = element(outerAlg.content, 6, outerAlg.end) ?: return bad("signatureOid", outerAlg.content)
        if (oid.end - oid.content == ECDSA_SHA256.size &&
            ECDSA_SHA256.indices.all { bytes[oid.content + it] == ECDSA_SHA256[it] }) {
            val pair = element(signature.content + 1, 0x30, signature.end)
                ?: return bad("ecdsaPair", signature.content + 1)
            if (pair.end != signature.end) return bad("ecdsaTail", pair.end)
            pos = pair.content
            for (name in listOf("ecdsaR", "ecdsaS")) {
                val integer = element(pos, 2, pair.end) ?: return bad(name, pos)
                if (integer.content == integer.end) return bad(name, pos)
                size(name, integer)
                val first = bytes[integer.content].toInt()
                val padding = when {
                    first < 0 -> "missing"
                    first != 0 -> "none"
                    integer.content + 1 == integer.end -> "zero"
                    bytes[integer.content + 1] < 0 -> "required"
                    else -> "extra"
                }
                out.append(" ").append(name).append("Padding=").append(padding)
                pos = integer.end
            }
            if (pos != pair.end) return bad("ecdsaTail", pos)
        }
        return "derField=framed$out"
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
    private fun singleCertificate(certificatesOnly: Boolean = false): Element? {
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
        if (certificatesOnly) {
            if (version.end != version.content + 1 || bytes[version.content].toInt() != 1 ||
                content.end - content.content != DATA.size ||
                !DATA.indices.all { bytes[content.content + it] == DATA[it] }) return null
            // Do not attach encapsulated messages, CRLs or signer information.
            val oid = element(content.content, 0x06, content.end) ?: return null
            if (oid.end != content.end || digests.content != digests.end) return null
            val crls = element(certs.end, 0xa1, data.end)
            if (crls != null && crls.content != crls.end) return null
            val signers = element(crls?.end ?: certs.end, 0x31, data.end) ?: return null
            if (signers.content != signers.end || signers.end != data.end) return null
        }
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
        val ECDSA_SHA256 = byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 4, 3, 2)
        // id-signedData 1.2.840.113549.1.7.2
        val SIGNED_DATA = byteArrayOf(6, 9, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 13, 1, 7, 2)
        val DATA = SIGNED_DATA.copyOf().apply { this[lastIndex] = 1 }
    }
}
