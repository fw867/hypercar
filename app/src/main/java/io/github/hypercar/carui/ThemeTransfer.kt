package io.github.hypercar.carui

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

// Android's JSONObject(String) accepts duplicate keys and trailing data. Use the
// same bounded JSON grammar for files, QR payloads, stored selections and catalogs.
internal fun readThemeJson(bytes: ByteArray, catalog: Boolean = false): JSONObject {
    val source = bytes.decodeToString(throwOnInvalidSequence = true)
    return JsonReader(source.reader()).use { reader ->
        reader.strictness = Strictness.STRICT
        // Reject dense arrays/objects before allocating a full JSON tree. The
        // public index can contain many previews, unlike an individual theme.
        val perTheme = 4096
        var remaining = if (catalog) 65536 else perTheme
        fun value(depth: Int, floor: Int = 0): Any {
            require(depth <= 16 && --remaining >= floor)
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(!has(name))
                        // Each embedded preview must also fit the standalone file budget.
                        val minLeft = if (catalog && name == "preview") maxOf(floor, remaining - perTheme) else floor
                        put(name, value(depth + 1, minLeft))
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                    reader.beginArray()
                    while (reader.hasNext()) put(value(depth + 1, floor))
                    reader.endArray()
                }
                JsonToken.NUMBER -> reader.nextString().let { raw ->
                    raw.toIntOrNull() ?: raw.toDouble().also { require(it.isFinite()) }
                }
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.STRING -> reader.nextString().also {
                    require(it.encodeToByteArray(throwOnInvalidSequence = true).isNotEmpty())
                }
                else -> error("Invalid theme value")
            }
        }
        val root = value(0) as JSONObject
        require(reader.peek() == JsonToken.END_DOCUMENT)
        root
    }
}

internal class LegacyThemeFormat : IllegalArgumentException("Unsupported legacy theme")

internal object ThemeTransfer {
    private const val PREFIX = "hypercar://theme/v1/"
    const val MAX_LINK = 45000
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    // The .hctheme file and the QR payload contain precisely the same portable link.
    // Also accept plain JSON from theme authors without a signing or registration step.
    fun fromFile(bytes: ByteArray): InstalledTheme {
        if (bytes.size >= 4 && bytes[0].toInt() == 80 && bytes[1].toInt() == 75) {
            return ThemeArchive.unpack(bytes, forImport = true) { ref, data -> ThemeArchive.decode(data, ThemeImages.MAX_SIDE, ref).recycle() }
        }
        require(bytes.size in 1..MAX_LINK)
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        return if (text.startsWith(PREFIX)) fromLink(text.trimEnd())
            else InstalledTheme(ThemeFormat.parse(bytes), text).also { require(it.pack.pictures.isEmpty()) }
    }

    fun link(theme: InstalledTheme): String {
        require(theme.pack.pictures.isEmpty())
        val bytes = theme.json.toByteArray()
        require(ThemeFormat.parse(bytes) == theme.pack)
        val output = ByteArrayOutputStream()
        DeflaterOutputStream(output).use { it.write(bytes) }
        return PREFIX + ThemeFormat.hash(bytes) + "/" + encoder.encodeToString(output.toByteArray())
    }

    fun fromLink(link: String): InstalledTheme {
        require(link.length <= MAX_LINK && link.startsWith(PREFIX))
        val separator = PREFIX.length + 64
        require(link.getOrNull(separator) == '/')
        val payload = link.substring(separator + 1)
        val compressed = Base64.getUrlDecoder().decode(payload)
        require(encoder.encodeToString(compressed) == payload)
        val bytes = inflate(compressed)
        require(ThemeFormat.hash(bytes) == link.substring(PREFIX.length, separator))
        return InstalledTheme(ThemeFormat.parse(bytes), bytes.decodeToString()).also { require(it.pack.pictures.isEmpty()) }
    }

    internal fun inflate(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val buf = ByteArray(ThemeFormat.MAX_PACK + 1)
            var size = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf, size, buf.size - size)
                require(n > 0 && size + n <= ThemeFormat.MAX_PACK)
                size += n
            }
            require(inflater.remaining == 0)
            buf.copyOf(size)
        } finally {
            inflater.end()
        }
    }

    // ASCII byte-mode capacity at QR version 40. Keep the four-module quiet zone.
    fun qr(link: String): IntArray? {
        if (link.length > 2953) return null
        val bits = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to
                if (link.length <= 2331) ErrorCorrectionLevel.M else ErrorCorrectionLevel.L))
        return IntArray(bits.width * bits.height) { if (bits[it % bits.width, it / bits.width]) -0x1000000 else -1 }
    }

    fun fromImage(pixels: IntArray, width: Int, height: Int): InstalledTheme {
        require(width in 1..ThemeImages.MAX_SIDE && height in 1..ThemeImages.MAX_SIDE && width * height == pixels.size)
        return fromImage(RGBLuminanceSource(width, height, pixels))
    }

    fun fromImage(source: LuminanceSource): InstalledTheme {
        require(source.width in 1..ThemeImages.MAX_SIDE && source.height in 1..ThemeImages.MAX_SIDE)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val reader = QRCodeReader()
        val result = try {
            reader.decode(bitmap, mapOf(DecodeHintType.TRY_HARDER to true))
        } catch (_: com.google.zxing.ReaderException) {
            reader.decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true))
        }
        return fromLink(result.text)
    }
}
