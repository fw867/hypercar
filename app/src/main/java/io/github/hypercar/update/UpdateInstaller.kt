package io.github.hypercar.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import io.github.hypercar.net.InternetRoute
import kotlinx.coroutines.delay
import java.io.IOException
import java.io.EOFException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import java.net.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.security.MessageDigest

class UpdateFileProvider : FileProvider()

internal sealed interface InstallState {
    val info: ReleaseInfo
    data class Downloading(
        override val info: ReleaseInfo,
        val percent: Int = 0,
        val cancelAction: String = java.util.UUID.randomUUID().toString(),
        val waiting: Boolean = false,
    ) : InstallState
    data class Ready(override val info: ReleaseInfo, val apk: File) : InstallState
    data class Failed(override val info: ReleaseInfo, val verification: Boolean) : InstallState
}

internal object UpdateInstaller {
    private val fileLock = Mutex()
    private val activeParts = mutableSetOf<File>()
    private val status = MutableStateFlow<InstallState?>(null)
    val state = status.asStateFlow()

    // All transitions run on the main thread. Closing a dialog never owns the transfer.
    fun close(context: Context) {
        if (status.value is InstallState.Downloading) return
        UpdateDownloadService.clearResult(context)
        saved(context).edit().clear().apply()
        status.value = null
    }

    fun canStart(current: InstallState?, info: ReleaseInfo) =
        current !is InstallState.Downloading && info.apkUrl != null

    fun download(context: Context, info: ReleaseInfo) {
        if (!canStart(status.value, info)) return
        close(context)
        status.value = InstallState.Downloading(info)
        try {
            context.startForegroundService(Intent(context, UpdateDownloadService::class.java))
        } catch (_: RuntimeException) {
            status.value = InstallState.Failed(info, false)
        }
    }

    private fun saved(context: Context) = context.getSharedPreferences("update_result", Context.MODE_PRIVATE)

    fun saveResult(context: Context, result: InstallState) {
        val info = result.info
        saved(context).edit().putString("tag", info.tag).putLong("size", info.apkSize)
            .putString("sha", info.sha256).putBoolean("failed", result is InstallState.Failed)
            .putBoolean("invalid", (result as? InstallState.Failed)?.verification == true).apply()
    }

    // A notification may reopen a cold process. Never trust an intent path or an unchecked cached file.
    suspend fun restore(context: Context) {
        if (status.value != null) return
        val prefs = saved(context)
        val tag = prefs.getString("tag", null) ?: return
        val info = UpdateCenter.releaseAsset(tag, prefs.getLong("size", 0), prefs.getString("sha", null))
        if (info == null || !UpdateCenter.isNewer(info.version, UpdateCenter.currentVersion)) {
            close(context)
            return
        }
        if (prefs.getBoolean("failed", false)) {
            publish(InstallState.Failed(info, prefs.getBoolean("invalid", false)))
            return
        }
        val apk = File(context.cacheDir, "updates/HyperCar-${info.version}.apk")
        val valid = withContext(Dispatchers.IO) {
            try {
                apk.isFile && apk.length() == info.apkSize &&
                    apk.inputStream().use { verifyAndCopy(it, null, info) {} } && matchesPackage(context, apk, info)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
        if (status.value == null && prefs.getString("tag", null) == tag)
            publish(if (valid) InstallState.Ready(info, apk) else InstallState.Failed(info, true))
    }

    fun publish(result: InstallState?) {
        status.value = result
    }

    suspend fun transfer(app: Context, info: ReleaseInfo, progress: suspend (Int, Boolean) -> Unit): InstallState =
        withContext(Dispatchers.IO) {
            try {
                val apk = fetch(File(app.cacheDir, "updates"), info,
                    open = { InternetRoute.open(app, requireNotNull(info.apkUrl), readTimeoutMs = 20_000) },
                    matches = { matchesPackage(app, it, info) },
                    waiting = { progress(it, true) }, progress = { progress(it, false) })
                InstallState.Ready(info, apk)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                InstallState.Failed(info, error is InvalidApk)
            }
        }

    // Only remote I/O can retry indefinitely. Storage, TLS trust and verification failures are terminal.
    private class InterruptedDownload(cause: IOException) : Exception(cause)

    private inline fun <T> remote(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        if (e is SSLHandshakeException || e is SSLPeerUnverifiedException || e is ProtocolException) throw e
        throw InterruptedDownload(e)
    }

    private suspend fun retryNetwork(waiting: suspend () -> Unit, attempt: suspend () -> Unit) {
        var backoff = 2_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return attempt()
            } catch (_: InterruptedDownload) {
                currentCoroutineContext().ensureActive()
                waiting()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    fun installIntent(context: Context, ready: InstallState.Ready): Intent {
        check(ready.apk.isFile && ready.apk.length() == ready.info.apkSize)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", ready.apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    internal suspend fun fetch(dir: File, info: ReleaseInfo, open: () -> HttpURLConnection,
                               matches: (File) -> Boolean, waiting: suspend (Int) -> Unit = {},
                               progress: suspend (Int) -> Unit): File {
        val apk = File(dir, "HyperCar-${info.version}.apk")
        val partial = fileLock.withLock {
            dir.mkdirs()
            dir.listFiles()?.filter { it != apk && it !in activeParts }?.forEach { it.delete() }
            if (apk.isFile && apk.length() == info.apkSize && info.sha256 != null &&
                apk.inputStream().use { verifyAndCopy(it, null, info) {} } && matches(apk)) return apk
            currentCoroutineContext().ensureActive()
            apk.delete()
            File.createTempFile("download-", ".part.apk", dir).also { activeParts.add(it) }
        }
        try {
            // Only retries within this job share a file. A cancelled read may still be blocked.
            if (info.apkSize !in 1L..MAX_APK_BYTES) throw InvalidApk()
            var validator: String? = null
            retryNetwork(waiting = { waiting((partial.length() * 100 / info.apkSize).toInt()) }) {
                val length = partial.length()
                val offset = if (length in 1 until info.apkSize && (validator != null || info.sha256 != null))
                    length else 0L
                val accepted = downloadPart(open, partial, info, offset, validator, { validator = it }, progress)
                if (!accepted) {
                    // A rejected or inconsistent range must never be appended, even on the last retry.
                    downloadPart(open, partial, info, 0, null, { validator = it }, progress)
                }
            }
            currentCoroutineContext().ensureActive()
            if (!partial.inputStream().use { verifyAndCopy(it, null, info) {} } || !matches(partial)) throw InvalidApk()
            fileLock.withLock {
                currentCoroutineContext().ensureActive()
                check(partial.renameTo(apk))
            }
            return apk
        } finally {
            withContext(NonCancellable) {
                fileLock.withLock {
                    activeParts.remove(partial)
                    partial.delete()
                }
            }
        }
    }

    private suspend fun downloadPart(
        open: () -> HttpURLConnection, partial: File, info: ReleaseInfo, offset: Long,
        validator: String?, onValidator: (String?) -> Unit, progress: suspend (Int) -> Unit,
    ): Boolean = coroutineScope {
        val conn = remote { open() }
        val disconnect = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { conn.disconnect() }
        }
        try {
            ensureActive()
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) {
                conn.setRequestProperty("Range", "bytes=$offset-")
                if (validator != null) conn.setRequestProperty("If-Range", validator)
            }
            val code = remote { conn.responseCode }
            if (code in listOf(408, 429, 500, 502, 503, 504)) throw InterruptedDownload(IOException("HTTP $code"))
            check(conn.url.protocol == "https")
            val etag = conn.getHeaderField("ETag")?.takeIf {
                it.length >= 2 && it.startsWith('"') && it.endsWith('"')
            }
            val append = code == 206 && offset > 0
            if (append) {
                val expected = "bytes $offset-${info.apkSize - 1}/${info.apkSize}"
                if (conn.getHeaderField("Content-Range") != expected ||
                    (validator != null && etag != validator)) return@coroutineScope false
            } else if (offset > 0 && code == 416) {
                return@coroutineScope false
            } else {
                check(code == 200)
            }
            ensureActive()
            remote { conn.inputStream }.use { input ->
                val restarting = !append && partial.length() > 0
                FileOutputStream(partial, append).use { output ->
                    onValidator(etag)
                    if (restarting) progress(0)
                    val start = if (append) offset else 0L
                    val total = copyBytes(output, info.apkSize, start, null, progress) { buffer ->
                        remote {
                            try {
                                input.read(buffer)
                            } catch (e: ProtocolException) {
                                // Android's HTTP/1 reader throws instead of returning EOF
                                // for truncated fixed-length and chunked response bodies.
                                if (e.message == "unexpected end of stream" && partial.length() < info.apkSize)
                                    throw InterruptedDownload(e)
                                throw e
                            }
                        }
                    }
                    if (total < info.apkSize) throw InterruptedDownload(EOFException("Incomplete release download"))
                    if (total > info.apkSize) throw InvalidApk()
                }
            }
            true
        } finally {
            disconnect.cancel()
        }
    }

    private const val MAX_APK_BYTES = 128L * 1024 * 1024
    private class InvalidApk : Exception()

    internal suspend fun verifyAndCopy(input: InputStream, output: OutputStream?, info: ReleaseInfo,
                                       progress: suspend (Int) -> Unit): Boolean {
        if (info.apkSize !in 1L..MAX_APK_BYTES) return false
        val hash = MessageDigest.getInstance("SHA-256")
        val total = copyBytes(output, info.apkSize, 0, hash, progress) { input.read(it) }
        if (total != info.apkSize) return false
        val expected = info.sha256 ?: return true
        return hash.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
    }

    private suspend fun copyBytes(
        output: OutputStream?, size: Long, start: Long,
        hash: MessageDigest?, progress: suspend (Int) -> Unit, read: (ByteArray) -> Int,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = start
        var last = (start * 100 / size).toInt()
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = read(buffer)
            currentCoroutineContext().ensureActive()
            if (count < 0) break
            total += count
            if (total > size) return total
            output?.write(buffer, 0, count)
            hash?.update(buffer, 0, count)
            val percent = (total * 100 / size).toInt()
            if (percent != last) {
                last = percent
                progress(percent)
            }
        }
        return total
    }

    @Suppress("DEPRECATION")
    private fun matchesPackage(app: Context, apk: File, info: ReleaseInfo): Boolean {
        val pm = app.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val current = pm.getPackageInfo(app.packageName, flags)
        val update = pm.getPackageArchiveInfo(apk.path, flags) ?: return false
        return canUpgrade(info, current.packageName, current.longVersionCode, current.signingInfo?.apkContentsSigners?.toSet(),
            update.packageName, update.versionName, update.longVersionCode, update.signingInfo?.apkContentsSigners?.toSet())
    }

    internal fun <T> canUpgrade(info: ReleaseInfo, installed: String, code: Long, signers: Set<T>?,
                                candidate: String, version: String?, newCode: Long, newSigners: Set<T>?) =
        candidate == installed && version == info.version && newCode > code &&
            !signers.isNullOrEmpty() && newSigners == signers
}
