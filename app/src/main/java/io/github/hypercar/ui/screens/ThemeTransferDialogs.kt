package io.github.hypercar.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.compose.runtime.saveable.rememberSaveable
import io.github.hypercar.R
import io.github.hypercar.carui.*
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.sqrt

class ThemeQrProvider : FileProvider()

private fun Context.readImport(uri: Uri, image: Boolean): InstalledTheme {
    require(uri.scheme == "content")
    val bytes = requireNotNull(contentResolver.openInputStream(uri)).use {
        it.readThemeBytes(if (image) ThemeImages.QR_BYTES else ThemeArchive.MAX_FILE)
    }
    if (!image) return ThemeTransfer.fromFile(bytes)
    val bitmap = ThemeArchive.decode(bytes, ThemeImages.MAX_SIDE)
    val source = try {
        ThemeImages.qrSource(bitmap.width, bitmap.height) { y, row ->
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
        }
    } finally {
        bitmap.recycle()
    }
    return ThemeTransfer.fromImage(source)
}

@Composable
internal fun ImportThemeDialog(close: () -> Unit, preview: (InstalledTheme) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    fun load(read: () -> InstalledTheme) {
        if (busy) return
        busy = true
        message = 0
        scope.launch {
            try {
                val theme = withContext(ThemeImages.transfers) { read() }
                if (theme.pack.legacy) throw LegacyThemeFormat()
                preview(theme)
            } catch (_: LegacyThemeFormat) {
                message = R.string.theme_legacy_hint
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = R.string.theme_import_failed
            } finally {
                busy = false
            }
        }
    }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load { context.readImport(uri, false) }
    }
    val image = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load { context.readImport(uri, true) }
    }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.theme_import_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { file.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.theme_import_file))
                }
                OutlinedButton(onClick = { image.launch(arrayOf("image/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.theme_import_image))
                }
                OutlinedTextField(link, {
                    message = if (it.length > ThemeTransfer.MAX_LINK) R.string.theme_import_failed else 0
                    link = if (message != 0) "" else it
                }, enabled = !busy, maxLines = 3, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.theme_import_link)) })
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message != 0) Text(stringResource(message), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && link.isNotBlank(), onClick = {
                val input = link.trim()
                load { ThemeTransfer.fromLink(input) }
            }) { Text(stringResource(R.string.theme_preview_action)) }
        }, dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.theme_cancel_action)) } })
}

private class ShareData(val link: String, val qr: Bitmap?)

private fun shareData(theme: InstalledTheme): ShareData {
    val link = ThemeTransfer.link(theme)
    val pixels = ThemeTransfer.qr(link) ?: return ShareData(link, null)
    val side = sqrt(pixels.size.toDouble()).toInt()
    val small = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
    val size = (1024 / side) * side
    val scaled = try {
        Bitmap.createScaledBitmap(small, size, size, false)
    } catch (failure: Throwable) {
        small.recycle()
        throw failure
    }
    if (scaled !== small) small.recycle()
    return ShareData(link, scaled)
}

@Synchronized
internal fun cachedThemeQr(dir: File, link: String, encode: (java.io.OutputStream) -> Unit): File {
    dir.mkdirs()
    val file = File(dir, ThemeFormat.hash(link.toByteArray()) + ".png")
    if (!file.exists()) {
        val temp = File.createTempFile("qr-", ".tmp", dir)
        try {
            temp.outputStream().use(encode)
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
    }
    file.setLastModified(System.currentTimeMillis())
    // Keep the current share plus the seven most recently shared PNGs, even if timestamps tie.
    val others = dir.listFiles().orEmpty().filter { it.isFile && it != file }
    others.filter { it.extension == "png" }.sortedByDescending { it.lastModified() }.drop(7).forEach { it.delete() }
    others.filter { it.name.startsWith("qr") && it.extension == "tmp" }.forEach { it.delete() }
    return file
}

private fun Context.qrUri(data: ShareData): Uri {
    val file = cachedThemeQr(File(cacheDir, "theme-qr"), data.link) {
        check(requireNotNull(data.qr).compress(Bitmap.CompressFormat.PNG, 100, it))
    }
    return FileProvider.getUriForFile(this, "$packageName.themeqr", file)
}

@Composable
internal fun ShareThemeDialog(theme: InstalledTheme, source: ThemeSource, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember(theme) { mutableStateOf<ShareData?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun message(res: Int) = Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
    suspend fun attempt(action: suspend () -> Unit) {
        failed = false
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val packed = theme.pack.pictures.isNotEmpty()
    val legacy = theme.pack.legacy
    LaunchedEffect(theme) {
        if (!legacy && !packed) attempt { result = withContext(Dispatchers.Default) { shareData(theme) } }
    }
    fun save(uri: Uri?, encode: () -> ByteArray) {
        if (uri == null || saving) return
        saving = true
        scope.launch {
            try {
                attempt {
                    withContext(ThemeImages.transfers) {
                        require(uri.scheme == "content")
                        val bytes = encode()
                        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                    }
                    message(R.string.theme_export_ok)
                }
            } finally {
                saving = false
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val link = result?.link
        save(uri) {
            if (packed) ThemeArchive.encode(theme) { ThemeArchive.read(context, it) }
            else (link ?: ThemeTransfer.link(theme)).toByteArray()
        }
    }
    val json = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        save(uri) { theme.json.toByteArray() }
    }
    var pictures by rememberSaveable { mutableStateOf<List<Uri>>(emptyList()) }
    val copy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val selected = pictures
        pictures = emptyList()
        save(uri) {
            val snapshot = ThemeArchive.withPictures(theme, selected.map { photo ->
                require(photo.scheme == "content")
                val bytes = requireNotNull(context.contentResolver.openInputStream(photo)).use { it.readThemeBytes(ThemeImages.PHOTO_BYTES) }
                val bitmap = ThemeArchive.decode(bytes, ThemeImages.MAX_SIDE)
                try {
                    val out = java.io.ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out))
                    require(out.size() in 1..ThemeArchive.MAX_IMAGE)
                    out.toByteArray()
                } finally { bitmap.recycle() }
            })
            ThemeArchive.encode(snapshot) { snapshot.assets.getValue(it.name) }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.size in 1..2) {
            pictures = uris.toList()
            copy.launch(theme.pack.id + "-wallpaper.hctheme")
        } else if (uris.isNotEmpty()) message(R.string.theme_picture_limit)
    }
    val title = stringResource(R.string.theme_share)
    AlertDialog(onDismissRequest = close, title = { Text(theme.pack.storeTitle(source) + " · v" + theme.pack.version) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val data = result
                if (failed) Text(stringResource(R.string.theme_share_failed), color = MaterialTheme.colorScheme.error)
                if (legacy) {
                    // A picture manifest alone cannot be opened by Studio. Preserve the
                    // existing assets only, without creating a new legacy share.
                    Text(stringResource(R.string.theme_legacy_export))
                    if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton(enabled = !saving, onClick = {
                        if (packed) export.launch(theme.pack.id + ".hctheme")
                        else json.launch(theme.pack.id + ".json")
                    }) {
                        Text(stringResource(if (packed) R.string.theme_export_file else R.string.theme_export_json))
                    }
                    return@Column
                }
                if (packed) Text(stringResource(R.string.theme_packed_tip))
                else if (data == null && !failed) CircularProgressIndicator()
                if (data != null) {
                    if (data.qr != null) {
                        val qr = remember(data.qr) { data.qr.asImageBitmap() }
                        Image(qr, title, Modifier.fillMaxWidth().aspectRatio(1f), filterQuality = FilterQuality.None)
                        Button(modifier = Modifier.fillMaxWidth(), onClick = {
                            scope.launch {
                                attempt {
                                    val uri = withContext(Dispatchers.IO) { context.qrUri(data) }
                                    val send = Intent(Intent.ACTION_SEND).setType("image/png")
                                        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    context.startActivity(Intent.createChooser(send, title))
                                }
                            }
                        }) { Text(stringResource(R.string.theme_share_code)) }
                    } else Text(stringResource(R.string.theme_share_large))
                    Text(stringResource(R.string.theme_share_tip), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp), onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText(title, data.link))
                            message(R.string.theme_copied)
                        }) { Text(stringResource(R.string.theme_copy_link)) }
                        OutlinedButton(modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp), onClick = {
                            scope.launch {
                                attempt {
                                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, data.link)
                                    context.startActivity(Intent.createChooser(send, title))
                                }
                            }
                        }) { Text(stringResource(R.string.theme_share_link)) }
                    }
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp),
                        enabled = !saving && (packed || data != null), onClick = { export.launch(theme.pack.id + ".hctheme") }) {
                        Text(stringResource(R.string.theme_export_file))
                    }
                    if (!packed) OutlinedButton(modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp),
                        enabled = !saving, onClick = { json.launch(theme.pack.id + ".json") }) {
                        Text(stringResource(R.string.theme_export_json))
                    }
                }
                HorizontalDivider()
                Text(stringResource(R.string.theme_picture_tip), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !saving, onClick = { pick.launch(arrayOf("image/jpeg", "image/png", "image/webp")) }) {
                    Text(stringResource(R.string.theme_picture_export))
                }
            }
        }, confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.car_close)) } })
}
