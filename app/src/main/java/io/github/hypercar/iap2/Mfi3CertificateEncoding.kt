package io.github.hypercar.iap2

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey

/** Encoding compatibility for iAuth v3. Trust decisions stay in the PKIX validator. */
internal object Mfi3CertificateEncoding {
    // Apple Security, SecCertificateCopyiAPAuthCapabilities.
    fun capabilities(extension: ByteArray?): ByteArray? {
        // X509Certificate.getExtensionValue includes the outer OCTET STRING header.
        if (extension == null || extension.size != 36 || extension[0] != 4.toByte() || extension[1] != 34.toByte())
            return null
        if (extension[2] == 4.toByte())
            return if (extension[3] == 32.toByte()) extension.copyOfRange(4, 36) else null

        // Older ICs put the mask first, followed by two zero bytes. Apple still requires
        // a decodable first DER item with a non-OCTET tag. Never rewrite the signed extension.
        if (extension[34] != 0.toByte() || extension[35] != 0.toByte()) return null
        var pos = 3
        if (extension[2].toInt() and 0x1f == 0x1f) {
            if (extension[pos] == 0x80.toByte()) return null
            var tag = 0L
            do {
                // A 64-bit DER tag reserves three bits for class and constructed flags.
                if (pos >= extension.size || tag ushr (64 - 3 - 7) != 0L) return null
                val octet = extension[pos++].toInt()
                tag = (tag shl 7) or (octet and 0x7f).toLong()
            } while (octet < 0)
            if (tag < 31) return null
        }
        // Only short-form lengths can fit in the 34-byte DER value.
        if (pos >= extension.size || (extension[pos].toInt() and 0xff) > extension.size - pos - 1) return null
        return extension.copyOfRange(2, 34)
    }

    // A few accessories encoded unsigned ECDSA scalars without the DER sign byte.
    // Accept only an exact pair in range, with no other encoding defects.
    fun correctedSignature(signature: ByteArray, order: BigInteger): ByteArray? {
        if (order.bitLength() != 256 || signature.size !in 8..72 ||
            signature[0] != 0x30.toByte() || signature[1].toInt() != signature.size - 2) return null
        var pos = 2
        fun integer(): ByteArray? {
            if (pos + 2 > signature.size || signature[pos++] != 2.toByte()) return null
            val length = signature[pos++].toInt()
            if (length !in 1..33 || pos + length > signature.size) return null
            if (signature[pos] == 0.toByte() && (length == 1 || signature[pos + 1] >= 0)) return null
            val scalar = BigInteger(1, signature.copyOfRange(pos, pos + length))
            if (scalar >= order) return null
            pos += length
            val bytes = scalar.toByteArray()
            return byteArrayOf(2, bytes.size.toByte()) + bytes
        }
        val r = integer() ?: return null
        val s = integer() ?: return null
        if (pos != signature.size || r.size + s.size + 2 <= signature.size) return null
        return byteArrayOf(0x30, (r.size + s.size).toByte()) + r + s
    }

    fun correctedLeaf(leaf: X509Certificate, issuer: ECPublicKey, factory: CertificateFactory): X509Certificate? {
        if (leaf.sigAlgOID != "1.2.840.10045.4.3.2" || leaf.publicKey !is ECPublicKey) return null
        val signature = leaf.signature
        val corrected = correctedSignature(signature, issuer.params.order) ?: return null

        // Work only on the parsed X.509 leaf. Keep the original TBS and algorithm bytes,
        // replacing the final BIT STRING payload and adjusting its two enclosing lengths.
        val der = leaf.encoded
        val offset = der.size - signature.size
        val newLength = offset + corrected.size - 4
        if (der.size < 260 || newLength > 0xffff || der[0] != 0x30.toByte() || der[1] != 0x82.toByte() ||
            (ByteBuffer.wrap(der).getShort(2).toInt() and 0xffff) != der.size - 4 ||
            der[offset - 3] != 3.toByte() || der[offset - 2].toInt() != signature.size + 1 ||
            der[offset - 1] != 0.toByte() || !der.copyOfRange(offset, der.size).contentEquals(signature)) return null
        val copy = der.copyOf(offset + corrected.size)
        ByteBuffer.wrap(copy).putShort(2, newLength.toShort())
        copy[offset - 2] = (corrected.size + 1).toByte()
        corrected.copyInto(copy, offset)
        val input = copy.inputStream()
        val candidate = factory.generateCertificate(input) as? X509Certificate ?: return null
        return candidate.takeIf {
            input.available() == 0 && it.tbsCertificate.contentEquals(leaf.tbsCertificate) &&
                it.sigAlgOID == leaf.sigAlgOID && it.signature.contentEquals(corrected)
        }
    }
}
