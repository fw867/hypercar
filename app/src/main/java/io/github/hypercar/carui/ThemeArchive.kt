package io.github.hypercar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

internal val DesktopPack.pictures get() = wallpaper?.pictures.orEmpty()

internal object ThemeArchive {
    const val MAX_IMAGE = 4 * 1024 * 1024
    const val MAX_FILE = 2 * MAX_IMAGE + 128 * 1024
    private const val JSON = "theme.json"

    // Only pictures explicitly selected in the export dialog enter this copy. Do not
    // read the private desktop photo, persist a content URI or copy EXIF metadata.
    fun withPictures(theme: InstalledTheme, jpeg: List<ByteArray>): InstalledTheme {
        require(jpeg.size in 1..2)
        val obj = readThemeJson(theme.json.toByteArray())
        val wall = JSONObject()
        val assets = mutableMapOf<String, ByteArray>()
        for ((index, data) in jpeg.withIndex()) {
            require(data.size in 1..MAX_IMAGE)
            val mode = if (index == 0) "day" else "night"
            val file = "$mode.jpg"
            wall.put(mode, JSONObject().put("image", file).put("sha256", ThemeFormat.hash(data)).put("bytes", data.size))
            assets[file] = data
        }
        obj.put("api", 2).put("wallpaper", wall)
        val key = ThemeFormat.hash(obj.toString().toByteArray()).take(20)
        obj.put("id", "photo_$key").put("version", 1)
        val name = theme.pack.name.take(27).dropLastWhile { it.isHighSurrogate() }
        obj.put("name", "$name · 📷")
        val json = obj.toString()
        return InstalledTheme(ThemeFormat.parse(json.toByteArray()), json, assets)
    }

    // ZipInputStream validates the local entries but never reads the central directory.
    // A theme is a small single-disk ZIP without a comment or ZIP64 records.
    private fun directory(bytes: ByteArray): List<ZipEntry> {
        require(bytes.size in 22..MAX_FILE)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(at: Int) = buffer.getShort(at).toInt() and 0xffff
        val end = bytes.size - 22
        require(buffer.getInt(end) == 0x06054b50 && buffer.getInt(end + 4) == 0 && u16(end + 20) == 0)
        val count = u16(end + 10)
        require(count in 1..3 && u16(end + 8) == count)
        val start = buffer.getInt(end + 16)
        require(start in 1 until end && buffer.getInt(end + 12) == end - start)
        var pos = start
        val entries = sortedMapOf<Int, ZipEntry>()
        repeat(count) {
            require(pos <= end - 46 && buffer.getInt(pos) == 0x02014b50 && u16(pos + 34) == 0)
            val length = u16(pos + 28)
            val next = pos + 46 + length + u16(pos + 30) + u16(pos + 32)
            require(length in 1..64 && next <= end)
            val local = buffer.getInt(pos + 42)
            require(local in 0..(start - 30 - length) && buffer.getInt(local) == 0x04034b50)
            require(u16(local + 26) == length && u16(local + 6) == u16(pos + 8))
            require((0 until length).all { bytes[local + 30 + it] == bytes[pos + 46 + it] })
            val name = bytes.decodeToString(pos + 46, pos + 46 + length, throwOnInvalidSequence = true)
            entries[local] = ZipEntry(name).apply {
                method = u16(pos + 10)
                crc = buffer.getInt(pos + 16).toLong() and 0xffffffffL
                compressedSize = buffer.getInt(pos + 20).toLong()
                size = buffer.getInt(pos + 24).toLong()
            }
            pos = next
        }
        require(pos == end && entries.size == count && entries.firstKey() == 0)
        return entries.values.toList()
    }

    fun unpack(bytes: ByteArray, validate: (ThemePicture, ByteArray) -> Unit): InstalledTheme {
        // Only store in memory. Never resolve an archive member name as a filesystem path.
        val expected = directory(bytes)
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            for (listed in expected) {
                val entry = requireNotNull(zip.nextEntry)
                require(entry.name == listed.name && !entry.isDirectory && entry.name !in entries)
                val limit = if (entry.name == JSON) ThemeFormat.MAX_PACK else MAX_IMAGE
                require(entry.method == listed.method && listed.size in 1L..limit.toLong())
                entries[entry.name] = zip.readThemeBytes(limit)
                zip.closeEntry()
                require(entry.crc == listed.crc && entry.size == listed.size && entry.compressedSize == listed.compressedSize)
            }
            require(zip.nextEntry == null)
        }
        val data = requireNotNull(entries.remove(JSON))
        val pack = ThemeFormat.parse(data)
        require(entries.keys == pack.pictures.map { it.name }.toSet())
        for (ref in pack.pictures) {
            val asset = entries.getValue(ref.name)
            checkPicture(ref, asset)
            validate(ref, asset)
        }
        return InstalledTheme(pack, data.decodeToString(), entries)
    }

    fun encode(theme: InstalledTheme, read: (ThemePicture) -> ByteArray): ByteArray {
        require(ThemeFormat.parse(theme.json.toByteArray()) == theme.pack)
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            entry(JSON, theme.json.toByteArray())
            for (ref in theme.pack.pictures) {
                val data = read(ref)
                checkPicture(ref, data)
                entry(ref.name, data)
            }
        }
        require(buffer.size() <= MAX_FILE)
        return buffer.toByteArray()
    }

    private fun checkPicture(ref: ThemePicture, bytes: ByteArray) {
        require(ref.bytes == bytes.size && ThemeFormat.hash(bytes) == ref.sha256)
    }

    fun decode(data: ByteArray, maxSide: Int, ref: ThemePicture? = null): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
            val type = when (info.mimeType) {
                "image/jpeg" -> setOf("jpg", "jpeg")
                "image/png" -> setOf("png")
                "image/webp" -> setOf("webp")
                else -> error("Unsupported image")
            }
            require(!info.isAnimated && (ref == null || ref.name.substringAfterLast('.') in type))
            val w = info.size.width
            val h = info.size.height
            require(w in 1..8192 && h in 1..8192 && w.toLong() * h <= 32_000_000L)
            val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h))
            decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    private fun folder(context: Context) = File(context.noBackupFilesDir, "theme-assets")
    fun read(context: Context, ref: ThemePicture): ByteArray =
        File(folder(context), ref.sha256).inputStream().use { it.readThemeBytes(MAX_IMAGE) }
            .also { checkPicture(ref, it) }

    // Immutable content names keep the previous connection's snapshot valid across updates.
    fun install(dir: File, theme: InstalledTheme, commit: () -> Unit) {
        if (theme.pack.pictures.isEmpty()) return commit()
        dir.mkdirs()
        var used = dir.listFiles().orEmpty().sumOf { it.length() }
        val added = mutableListOf<File>()
        try {
            for (ref in theme.pack.pictures) {
                val file = File(dir, ref.sha256)
                val existing = file.isFile
                if (existing && file.length() == ref.bytes.toLong() &&
                    runCatching { checkPicture(ref, file.readBytes()) }.isSuccess) continue
                val data = theme.assets.getValue(ref.name)
                checkPicture(ref, data)
                used += data.size - file.length()
                require(used <= 128L * 1024 * 1024)
                val temp = File.createTempFile("img-", ".tmp", dir)
                try {
                    temp.writeBytes(data)
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    if (!existing) added.add(file)
                } finally {
                    temp.delete()
                }
            }
            commit()
        } catch (e: Exception) {
            added.forEach { it.delete() }
            throw e
        }
    }

    fun install(context: Context, theme: InstalledTheme, commit: () -> Unit = {}) =
        install(folder(context), theme, commit)
}
