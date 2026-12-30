package io.github.hypercar.net

import android.net.wifi.WifiNetworkSpecifier
import android.os.Parcel

/**
 * A receiver may announce its hotspot key as the raw 256-bit WPA key (64 hex digits) instead of
 * a passphrase. The system accepts both (`WifiConfiguration.preSharedKey`: a quoted passphrase,
 * or 64 hex digits without quotes), but [WifiNetworkSpecifier.Builder] always adds the quotes,
 * and a quoted passphrase must not exceed 63 characters.
 *
 * The request is therefore built with a placeholder passphrase, which is then replaced in its
 * parcelled form. Quotes included, the placeholder is exactly as long as a raw key, so nothing
 * else in the parcel moves, whatever fields an Android version or ROM adds. Any surprise ends in
 * null: a request carrying the placeholder must never be submitted.
 */
internal object RawWpaKey {
    private const val LENGTH = 64

    val PLACEHOLDER = "hypercar-raw-wpa-key-placeholder".padEnd(LENGTH - 2, '-')

    fun matches(password: String): Boolean =
        password.length == LENGTH && password.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** What the builder may take for this password; a raw key needs [applyTo] afterwards. */
    fun builderPassphrase(password: String): String = if (matches(password)) PLACEHOLDER else password

    /** The request with its placeholder replaced; other requests are returned unchanged. */
    fun applyTo(specifier: WifiNetworkSpecifier, password: String): WifiNetworkSpecifier? {
        if (!matches(password)) return specifier
        return try {
            replacePlaceholder(marshal(specifier), password)?.let(::unmarshal)
                ?.takeIf { carriesOnly(marshal(it), password) }
        } catch (_: RuntimeException) { null }
    }

    internal fun replacePlaceholder(parcel: ByteArray, key: String): ByteArray? {
        if (!matches(key)) return null
        val at = positions(parcel, parcelled(QUOTED_PLACEHOLDER)).singleOrNull() ?: return null
        return parcel.copyOf().also { parcelled(key).copyInto(it, at) }
    }

    internal fun carriesOnly(parcel: ByteArray, key: String): Boolean =
        positions(parcel, parcelled(key)).size == 1 && positions(parcel, parcelled(PLACEHOLDER)).isEmpty()

    private val QUOTED_PLACEHOLDER = "\"$PLACEHOLDER\""

    /** Parcel strings are UTF-16 in native order; every Android ABI is little-endian. */
    private fun parcelled(text: String): ByteArray = text.toByteArray(Charsets.UTF_16LE)

    private fun positions(bytes: ByteArray, wanted: ByteArray): List<Int> =
        (0..bytes.size - wanted.size).filter { start -> wanted.indices.all { bytes[start + it] == wanted[it] } }

    private fun marshal(specifier: WifiNetworkSpecifier): ByteArray {
        val parcel = Parcel.obtain()
        return try {
            specifier.writeToParcel(parcel, 0)
            parcel.marshall()
        } finally { parcel.recycle() }
    }

    private fun unmarshal(bytes: ByteArray): WifiNetworkSpecifier {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            WifiNetworkSpecifier.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }
}
