package io.github.hypercar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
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
        obj.put("api", maxOf(2, obj.getInt("api"))).put("wallpaper", wall)
        val key = ThemeFormat.hash(obj.toString().toByteArray()).take(20)
        val prefix = if (theme.pack.classicSplit) "photo_classic_split_" else "photo_"
        obj.put("id", prefix + key).put("version", 1)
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
        require(entries.values.count { it.name == JSON } == 1)
        // Validate the complete allocation budget before opening any member.
        // ZipInputStream stops at a non-entry signature, even before the real directory.
        var cursor = 0
        for ((local, entry) in entries) {
            require(local == cursor && u16(local + 8) == entry.method)
            val limit = if (entry.name == JSON) ThemeFormat.MAX_PACK else MAX_IMAGE
            require(entry.size in 1L..limit.toLong() && entry.compressedSize in 1L..MAX_FILE.toLong())
            // ZipInputStream consumes size for STORED entries, while directory
            // offsets use compressedSize. Both must end at the same byte.
            if (entry.method == ZipEntry.STORED) require(entry.compressedSize == entry.size)
            cursor = local + 30 + u16(local + 26) + u16(local + 28) + entry.compressedSize.toInt()
            if (u16(local + 6) and 8 != 0) {
                require(cursor <= start - 12)
                cursor += if (buffer.getInt(cursor) == 0x08074b50) 16 else 12 // data descriptor
            }
        }
        require(cursor == start)
        return entries.values.toList()
    }

    fun unpack(bytes: ByteArray, forImport: Boolean = false, validate: (ThemePicture, ByteArray) -> Unit): InstalledTheme {
        // Only store in memory. Never resolve an archive member name as a filesystem path.
        val expected = directory(bytes)
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            for (listed in expected) {
                val entry = requireNotNull(zip.nextEntry)
                require(entry.name == listed.name && !entry.isDirectory && entry.name !in entries)
                require(entry.method == listed.method)
                // The directory size has been capped. Read once into that bounded
                // buffer, and still require the stream to end exactly there.
                val data = ByteArray(listed.size.toInt())
                java.io.DataInputStream(zip).readFully(data)
                require(zip.read() == -1)
                entries[entry.name] = data
                zip.closeEntry()
                require(entry.crc == listed.crc && entry.size == listed.size && entry.compressedSize == listed.compressedSize)
            }
            require(zip.nextEntry == null)
        }
        val data = requireNotNull(entries.remove(JSON))
        val pack = ThemeFormat.parse(data)
        val pictures = pack.pictures
        require(entries.keys == pictures.map { it.name }.toSet())
        for (ref in pictures) checkPicture(ref, entries.getValue(ref.name))
        // The store rejects legacy packages. Check their integrity but never
        // allocate a decoded wallpaper just to tell the user to update.
        if (forImport && pack.legacy) throw LegacyThemeFormat()
        for (ref in pictures) validate(ref, entries.getValue(ref.name))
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

    fun decode(data: ByteArray, maxSide: Int, ref: ThemePicture? = null): Bitmap {
        val limit = if (ref == null) ThemeImages.PHOTO_BYTES else MAX_IMAGE
        require(data.size in 1..limit)
        val mime = ThemeImages.checkStillContainer(data)
        return decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(data)), maxSide, ref?.name, mime)
    }

    fun decodePhoto(file: File): Bitmap {
        require(file.length() in 1L..ThemeImages.PHOTO_BYTES.toLong())
        return decodeImage(ImageDecoder.createSource(file), ThemeImages.MAX_SIDE, file.name, "image/jpeg")
    }

    private fun decodeImage(source: ImageDecoder.Source, maxSide: Int, name: String?, mime: String): Bitmap {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            require(info.mimeType == mime)
            val (w, h) = ThemeImages.target(info.mimeType, info.isAnimated, info.size.width, info.size.height,
                maxSide, name)
            decoder.setTargetSize(w, h)
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        // An Ultra HDR gainmap is a separate allocation excluded from the
        // bitmap's byte count. Only the SDR image is used for the desktop.
        if (Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap()) bitmap.setGainmap(null)
        if (bitmap.width !in 1..maxSide || bitmap.height !in 1..maxSide ||
            bitmap.allocationByteCount !in 1..(maxSide * maxSide * 4)) {
            bitmap.recycle()
            throw IllegalArgumentException("Decoded image exceeds bitmap budget")
        }
        return bitmap
    }

    private fun folder(context: Context) = File(context.noBackupFilesDir, "theme-assets")
    private val imageName = Regex("[0-9a-f]{64}")

    // Content-addressed pictures may also belong to another theme, or to the
    // previous version still rendering on the connected car.
    fun prune(dir: File, pending: Set<String>, shelf: ThemeShelf, selected: DesktopPack?, active: DesktopPack?): Set<String> {
        val owned = shelf.installed.values.flatMap { it.pack.pictures }.mapTo(hashSetOf()) { it.sha256 }
        val live = listOfNotNull(selected, active).flatMap { it.pictures }.mapTo(hashSetOf()) { it.sha256 }
        return pending.filterTo(mutableSetOf()) { hash ->
            if (!imageName.matches(hash) || hash in owned) return@filterTo false
            val file = File(dir, hash)
            hash in live || (file.isFile && !file.delete())
        }
    }

    fun prune(context: Context, pending: Set<String>, shelf: ThemeShelf, selected: DesktopPack?, active: DesktopPack?) =
        prune(folder(context), pending, shelf, selected, active)

    fun read(context: Context, ref: ThemePicture): ByteArray =
        File(folder(context), ref.sha256).inputStream().use { it.readThemeBytes(MAX_IMAGE) }
            .also { checkPicture(ref, it) }

    // Immutable content names keep the previous connection's snapshot valid across updates.
    fun install(dir: File, theme: InstalledTheme, keepOnFailure: (String) -> Boolean = { false }, commit: () -> Unit) {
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
            // A missing file may have just been repaired for a different theme
            // or the still-connected car. Only roll back unreferenced files.
            added.forEach { if (!keepOnFailure(it.name)) it.delete() }
            throw e
        }
    }

    fun install(context: Context, theme: InstalledTheme, keepOnFailure: (String) -> Boolean, commit: () -> Unit = {}) =
        install(folder(context), theme, keepOnFailure, commit)
}
