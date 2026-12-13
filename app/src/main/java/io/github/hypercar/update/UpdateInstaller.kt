package io.github.hypercar.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import io.github.hypercar.net.InternetRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.security.MessageDigest

class UpdateFileProvider : FileProvider()

internal sealed interface InstallState {
    val info: ReleaseInfo
    data class Downloading(override val info: ReleaseInfo, val percent: Int = 0) : InstallState
    data class Ready(override val info: ReleaseInfo, val apk: File) : InstallState
    data class Failed(override val info: ReleaseInfo, val verification: Boolean) : InstallState
}

internal object UpdateInstaller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fileLock = Mutex()
    private val activeParts = mutableSetOf<File>()
    private var job: Job? = null
    private val status = MutableStateFlow<InstallState?>(null)
    val state = status.asStateFlow()

    fun close() {
        job?.cancel()
        job = null
        status.value = null
    }

    fun download(context: Context, info: ReleaseInfo) {
        if (status.value is InstallState.Downloading || info.apkUrl == null) return
        val app = context.applicationContext
        status.value = InstallState.Downloading(info)
        job = scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    fetch(File(app.cacheDir, "updates"), info,
                        open = { InternetRoute.open(app, info.apkUrl, readTimeoutMs = 20_000) },
                        matches = { matchesPackage(app, it, info) }) { percent ->
                        withContext(Dispatchers.Main.immediate) {
                            ensureActive()
                            status.value = InstallState.Downloading(info, percent)
                        }
                    }
                }
                status.value = InstallState.Ready(info, apk)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                status.value = InstallState.Failed(info, error is InvalidApk)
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
                               matches: (File) -> Boolean, progress: suspend (Int) -> Unit): File {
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
            // Some ROMs keep read() blocked even after disconnect. Never hold the
            // publication lock across network I/O or share a partial file with a retry.
            val verified = coroutineScope {
                val conn = open()
                val disconnect = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { conn.disconnect() }
                }
                try {
                    ensureActive()
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    check(conn.responseCode == 200 && conn.url.protocol == "https")
                    ensureActive()
                    conn.inputStream.use { input ->
                        partial.outputStream().use { output -> verifyAndCopy(input, output, info, progress) }
                    }
                } finally {
                    disconnect.cancel()
                }
            }
            currentCoroutineContext().ensureActive()
            if (!verified || !matches(partial)) throw InvalidApk()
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

    private class InvalidApk : Exception()

    internal suspend fun verifyAndCopy(input: InputStream, output: OutputStream?, info: ReleaseInfo,
                                       progress: suspend (Int) -> Unit): Boolean {
        if (info.apkSize !in 1L..128L * 1024 * 1024) return false
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        var last = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            currentCoroutineContext().ensureActive()
            if (count < 0) break
            total += count
            if (total > info.apkSize) return false
            output?.write(buffer, 0, count)
            hash.update(buffer, 0, count)
            val percent = (total * 100 / info.apkSize).toInt()
            if (percent != last) {
                last = percent
                progress(percent)
            }
        }
        if (total != info.apkSize) return false
        val expected = info.sha256 ?: return true
        return hash.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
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
