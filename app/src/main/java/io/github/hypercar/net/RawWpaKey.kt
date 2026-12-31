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
 * else in the parcel moves. This relies on the platform String16 layout. Any surprise ends in
 * null: a request carrying the placeholder must never be submitted.
 */
internal object RawWpaKey {
    private const val LENGTH = 64

    val PLACEHOLDER = "hypercar-raw-wpa-key-placeholder".padEnd(LENGTH - 2, '-')

    fun matches(password: String): Boolean =
        password.length == LENGTH && password.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    // Normalize before replay, cache and endpoint comparisons. Ordinary passwords retain case.
    fun canonical(password: String): String = if (matches(password)) password.lowercase() else password

    fun same(a: String?, b: String?): Boolean =
        a == b || (a != null && b != null && matches(a) && matches(b) && a.equals(b, ignoreCase = true))

    /** The request with its placeholder replaced; other requests are returned unchanged. */
    fun applyTo(specifier: WifiNetworkSpecifier, password: String): WifiNetworkSpecifier? {
        if (!matches(password)) return specifier
        return try {
            val patched = replacePlaceholder(marshal(specifier), password) ?: return null
            unmarshal(patched).takeIf { carriesOnly(patched, password) && marshal(it).contentEquals(patched) }
        } catch (_: RuntimeException) { null }
    }

    internal fun replacePlaceholder(parcel: ByteArray, key: String): ByteArray? {
        if (!matches(key)) return null
        val at = singleString(parcel, QUOTED_PLACEHOLDER) ?: return null
        return parcel.copyOf().also { parcelled(key).copyInto(it, at) }
    }

    internal fun carriesOnly(parcel: ByteArray, key: String): Boolean =
        matches(key) && singleString(parcel, key) != null && positions(parcel, parcelled(PLACEHOLDER)).isEmpty()

    // Require one aligned String16, including its length, terminator and padding.
    private fun singleString(bytes: ByteArray, value: String): Int? {
        val at = positions(bytes, parcelled(value)).singleOrNull() ?: return null
        val end = at + LENGTH * 2
        if (at < 4 || at % 4 != 0 || end + 4 > bytes.size ||
            bytes[at - 4] != LENGTH.toByte() || (at - 3 until at).any { bytes[it] != 0.toByte() } ||
            (end until end + 4).any { bytes[it] != 0.toByte() }) return null
        return at
    }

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
            WifiNetworkSpecifier.CREATOR.createFromParcel(parcel).also { check(parcel.dataAvail() == 0) }
        } finally { parcel.recycle() }
    }
}
