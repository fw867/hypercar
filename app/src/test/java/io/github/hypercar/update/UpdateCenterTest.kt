package io.github.hypercar.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UpdateCenterTest {
    private val tag = "v0.1.0.690"
    private val name = "HyperCar-0.1.0.690-release.apk"
    private val url = "https://github.com/fw867/hypercar/releases/download/$tag/$name"
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val asset = JSONObject().put("name", name).put("browser_download_url", url)
        .put("size", 3).put("digest", "sha256:$hash")
    private val release = JSONObject().put("tag_name", tag)
        .put("assets", JSONArray().put(JSONObject().put("name", "debug.apk")).put(asset))
    private val info = checkNotNull(UpdateCenter.parseRelease(release))

    @Test fun backgroundTransferHasOneCancelActionPerAttemptAndRejectsDuplicateStarts() {
        val first = InstallState.Downloading(info)
        assertTrue(UpdateInstaller.canStart(null, info))
        assertFalse(UpdateInstaller.canStart(first, info))
        assertFalse(UpdateInstaller.canStart(null, info.copy(apkUrl = null)))
        assertEquals(first.cancelAction, first.copy(percent = 90).cancelAction)
        assertTrue(UpdateInstaller.canStart(InstallState.Failed(info, false), info))
        assertFalse(first.cancelAction == InstallState.Downloading(info).cancelAction)
    }

    @Test fun coldNotificationReconstructsOfficialAssetOnly() {
        assertEquals(info, UpdateCenter.releaseAsset(tag, 3, hash))
        assertNull(UpdateCenter.releaseAsset("../other.apk", 3, hash))
    }

    private class Response(
        url: String, val code: Int, val data: String,
        val range: String? = null, val etag: String? = "\"v1\"",
        val bodyFailure: ProtocolException? = null,
    ) : HttpURLConnection(URL(url)) {
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = Unit
        override fun getResponseCode() = code
        override fun getInputStream(): InputStream = object : java.io.FilterInputStream(data.byteInputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                if (count < 0 && bodyFailure != null) throw bodyFailure
                return count
            }
        }
        override fun getHeaderField(name: String) = when (name) {
            "ETag" -> etag
            "Content-Range" -> range
            else -> null
        }
    }

    private suspend fun download(vararg responses: Response, release: ReleaseInfo = info): List<Int> {
        val dir = Files.createTempDirectory("update-interrupted").toFile()
        val progress = mutableListOf<Int>()
        var attempts = 0
        try {
            val apk = UpdateInstaller.fetch(dir, release, { responses[attempts++] },
                { it.readText() == "abc" }) { progress.add(it) }
            assertEquals(responses.size, attempts)
            assertEquals("abc", apk.readText())
            assertEquals(listOf(apk), dir.listFiles()?.toList())
            return progress
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun retriesResumeFromWrittenBytesAndReportCumulativeProgress() = runTest {
        val second = Response(url, 206, "b", "bytes 1-2/3")
        val third = Response(url, 206, "c", "bytes 2-2/3")
        assertEquals(listOf(33, 66, 100), download(Response(url, 200, "a"), second, third))
        assertEquals("bytes=1-", second.getRequestProperty("Range"))
        assertEquals("bytes=2-", third.getRequestProperty("Range"))
        assertEquals("\"v1\"", third.getRequestProperty("If-Range"))
    }

    @Test fun androidPrematureEofResumesFullAndPartialResponsesOnly() = runTest {
        val first = Response(url, 200, "a", bodyFailure = ProtocolException("unexpected end of stream"))
        val second = Response(url, 206, "b", "bytes 1-2/3", bodyFailure = ProtocolException("unexpected end of stream"))
        val third = Response(url, 206, "c", "bytes 2-2/3")
        assertEquals(listOf(33, 66, 100), download(first, second, third))
        assertEquals("bytes=1-", second.getRequestProperty("Range"))
        assertEquals("bytes=2-", third.getRequestProperty("Range"))
        assertEquals("\"v1\"", third.getRequestProperty("If-Range"))
        val invalid = ProtocolException("invalid chunk size")
        val error = runCatching { download(Response(url, 200, "a", bodyFailure = invalid)) }.exceptionOrNull()
        assertTrue(error is ProtocolException)
        assertEquals(invalid.message, error?.message)
    }

    @Test fun ignoredRangeOverwritesOldBytesAndTransientErrorsPreserveThem() = runTest {
        val full = Response(url, 200, "abc")
        download(Response(url, 200, "xx"), Response(url, 503, ""), full)
        assertEquals("bytes=2-", full.getRequestProperty("Range"))
    }

    @Test fun inconsistentRangesAndChangedFilesFallBackToFreshRequest() = runTest {
        for (bad in listOf(Response(url, 416, ""), Response(url, 206, "c", "bytes 1-2/3"),
            Response(url, 206, "c", "bytes 2-2/4"), Response(url, 206, "c", "bytes 2-2/3", "\"v2\""))) {
            val full = Response(url, 200, "abc")
            download(Response(url, 200, "ab"), bad, full)
            assertNull(full.getRequestProperty("Range"))
            assertNull(full.getRequestProperty("If-Range"))
        }
    }

    @Test fun noStrongValidatorOrDigestForcesFullDownload() = runTest {
        val full = Response(url, 200, "abc")
        download(Response(url, 200, "a", etag = "W/\"weak\""), full, release = info.copy(sha256 = null))
        assertNull(full.getRequestProperty("Range"))
    }

    @Test fun resumedFileMustPassTheWholeDigest() = runTest {
        val failure = runCatching {
            download(Response(url, 200, "ab"), Response(url, 206, "c", "bytes 2-2/3"),
                release = info.copy(sha256 = "0".repeat(64)))
        }.exceptionOrNull()
        assertEquals("InvalidApk", failure?.javaClass?.simpleName)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun prolongedOutageRetainsOffsetAndCapsDelayWithoutCappingAttempts() = runTest {
        val dir = Files.createTempDirectory("update-backoff").toFile()
        val attempts = mutableListOf<Long>()
        val waiting = mutableListOf<Int>()
        val resumed = Response(url, 206, "bc", "bytes 1-2/3")
        try {
            val apk = UpdateInstaller.fetch(dir, info, open = {
                attempts.add(testScheduler.currentTime)
                when (attempts.size) {
                    1 -> Response(url, 200, "a")
                    2 -> throw java.net.UnknownHostException()
                    in 3..7 -> Response(url, 503, "")
                    else -> resumed
                }
            }, matches = { true }, waiting = { waiting.add(it) }) {}
            assertEquals(listOf(0L, 2000L, 6000L, 14000L, 30000L, 62000L, 122000L, 182000L), attempts)
            assertEquals(List(7) { 33 }, waiting)
            assertEquals("bytes=1-", resumed.getRequestProperty("Range"))
            assertEquals("abc", apk.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun cancellationDuringBackoffStopsRequestsAndDeletesPartial() = runTest {
        val dir = Files.createTempDirectory("update-cancel").toFile()
        val waiting = CompletableDeferred<Unit>()
        var attempts = 0
        try {
            val task = launch {
                UpdateInstaller.fetch(dir, info, open = {
                    attempts++
                    Response(url, 200, "a")
                }, matches = { true }, waiting = { waiting.complete(Unit) }) {}
            }
            waiting.await()
            task.cancelAndJoin()
            assertEquals(1, attempts)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun localWriteFailureDoesNotTriggerNetworkRetries() = runTest {
        val dir = Files.createTempDirectory("update-storage").toFile()
        try {
            val failure = runCatching {
                UpdateInstaller.fetch(dir, info, open = {
                    val part = dir.listFiles()!!.single()
                    check(part.delete() && part.mkdir())
                    Response(url, 200, "abc")
                }, matches = { true }, waiting = { throw AssertionError("unexpected retry") }) {}
            }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun permanentHttpAndCertificateFailuresDoNotLoop() = runTest {
        val dir = Files.createTempDirectory("update-terminal").toFile()
        try {
            for (code in listOf(403, 404, 501, null)) {
                var attempts = 0
                val failure = runCatching {
                    UpdateInstaller.fetch(dir, info, open = {
                        attempts++
                        if (code == null) throw javax.net.ssl.SSLHandshakeException("certificate")
                        Response(url, code, "")
                    }, matches = { true }, waiting = { throw AssertionError("unexpected retry") }) {}
                }.exceptionOrNull()
                assertTrue(failure is IllegalStateException || failure is javax.net.ssl.SSLHandshakeException)
                assertEquals(1, attempts)
                assertTrue(dir.listFiles().orEmpty().isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun retryCanFinishWhileTheCancelledReadIsStillBlocked() = runBlocking {
        val dir = Files.createTempDirectory("update-retry").toFile()
        val reading = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        fun connection(old: Boolean) = object : HttpURLConnection(URL(this@UpdateCenterTest.url)) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() { if (old) disconnected.complete(Unit) }
            override fun getResponseCode() = 200
            override fun getInputStream(): InputStream = if (!old) "abc".byteInputStream() else object : InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    check(releaseRead.await(10, TimeUnit.SECONDS))
                    return -1
                }
            }
        }
        val old = launch(Dispatchers.IO) {
            UpdateInstaller.fetch(dir, info, { connection(true) }, { error("stale verification") }) {
                error("stale progress")
            }
        }
        try {
            val apk = withTimeout(5_000) {
                reading.await()
                old.cancel()
                disconnected.await()
                UpdateInstaller.fetch(dir, info, { connection(false) }, { it.readText() == "abc" }) {}
            }
            assertFalse(old.isCompleted)
            assertEquals("abc", apk.readText())
            releaseRead.countDown()
            old.join()
            assertEquals(listOf(apk), dir.listFiles()?.toList())
            assertEquals("abc", apk.readText())
        } finally {
            releaseRead.countDown()
            old.cancel()
            old.join()
            dir.deleteRecursively()
        }
    }

    @Test fun manualCheckCannotConsumeTheNextStartupOrResetItsCooldown() {
        val checks = UpdateChecks()
        val newer = UpdateUiState.Available(info)
        assertTrue(checks.begin(startup = false))
        assertFalse(checks.finish(newer, null))
        assertEquals(newer, checks.state.value)
        assertNull(checks.pending.value)
        assertTrue(checks.begin(startup = true))
        assertFalse(checks.finish(newer, null))
        assertEquals(info, checks.pending.value)
    }

    @Test fun manualAndForegroundChecksShareOneRequestInEitherOrder() {
        for (startupFirst in listOf(true, false)) {
            val checks = UpdateChecks()
            assertTrue(checks.begin(startupFirst))
            assertFalse(checks.begin(!startupFirst))
            assertFalse(checks.finish(UpdateUiState.Available(info), null))
            assertFalse(checks.begin(startup = true))
            assertFalse(checks.take(info.copy(tag = "v0.1.0.689")))
            assertTrue(checks.take(info))
            assertFalse(checks.take(info))
            assertTrue(checks.begin(startup = true))
            assertTrue(checks.finish(UpdateUiState.Available(info), tag))
            assertNull(checks.pending.value)
        }
    }

    @Test fun pendingReminderSurvivesBackgroundAndCanBeRediscoveredAfterProcessLoss() {
        val checks = UpdateChecks()
        assertTrue(checks.begin(true))
        assertFalse(checks.finish(UpdateUiState.Available(info), null))
        assertFalse(checks.begin(true))
        assertEquals(info, checks.pending.value)
        val restarted = UpdateChecks()
        assertTrue(restarted.begin(true))
        assertFalse(restarted.finish(UpdateUiState.Available(info), null))
        assertTrue(restarted.take(info))
    }

    @Test fun manualRefreshOnlyUpdatesAnUndeliveredReminder() {
        val checks = UpdateChecks()
        val newer = info.copy(tag = "v0.1.0.691", version = "0.1.0.691")
        assertTrue(checks.begin(true))
        assertFalse(checks.finish(UpdateUiState.Available(info), null))
        assertTrue(checks.begin(false))
        assertFalse(checks.finish(UpdateUiState.Failed("offline"), null))
        assertEquals(info, checks.pending.value)
        assertTrue(checks.begin(false))
        assertFalse(checks.finish(UpdateUiState.Available(newer), null))
        assertFalse(checks.take(info))
        assertEquals(newer, checks.pending.value)
        assertTrue(checks.begin(false))
        assertFalse(checks.finish(UpdateUiState.UpToDate(info.version), null))
        assertNull(checks.pending.value)
        assertTrue(checks.begin(true))
        assertFalse(checks.finish(UpdateUiState.Available(info), null))
        assertTrue(checks.begin(false))
        assertTrue(checks.take(info))
        assertFalse(checks.finish(UpdateUiState.Available(newer), tag))
        assertNull(checks.pending.value)
    }

    @Test fun disabledOrFailedCheckDoesNotSuppressTheNextForegroundCheck() {
        val checks = UpdateChecks()
        assertTrue(checks.begin(true))
        checks.disableStartup()
        assertFalse(checks.finish(UpdateUiState.Available(info), null))
        assertNull(checks.pending.value)
        assertTrue(checks.begin(true))
        assertFalse(checks.finish(UpdateUiState.Failed("offline"), null))
        assertTrue(checks.begin(true))
        assertTrue(checks.finish(UpdateUiState.UpToDate(info.version), null))
        assertTrue(checks.begin(true))
        assertFalse(checks.finish(UpdateUiState.Available(info), null))
        checks.disableStartup()
        assertFalse(checks.take(info))
    }

    @Test fun startupRespectsSwitchIntervalAndClockRollback() {
        assertFalse(UpdateCenter.due(false, 0, 1))
        assertTrue(UpdateCenter.due(true, 0, 1))
        assertFalse(UpdateCenter.due(true, 1, 21_600_000))
        assertTrue(UpdateCenter.due(true, 1, 21_600_001))
        assertTrue(UpdateCenter.due(true, 100, 90))
    }

    @Test fun seenVersionAndLegacyLaterTagDoNotSuppressANewerVersion() {
        assertTrue(UpdateCenter.shouldOffer(info.version, null))
        for (old in listOf(tag, "V0.1.0.690", "0.1.0.690", "v0.1.0.691")) {
            assertFalse(UpdateCenter.shouldOffer(info.version, old))
        }
        assertTrue(UpdateCenter.shouldOffer("0.1.0.1000", tag))
        assertFalse(UpdateCenter.isNewer("0.1.0.690", "0.1.0.691"))
    }

    @Test fun startupShowsSubjectsOnlyAndLeavesTheAboutNotesIntact() {
        val notes = """
            ### 本次更新

            - feat: 统一 Shizuku 授权管理 ([dab26c9](https://github.com/fw867/hypercar/commit/dab26c9))
            - fix(ui): **修复地图** ([abc1234](https://github.com/fw867/hypercar/commit/abc1234))

            [完整变更](https://github.com/fw867/hypercar/compare/old...new)
            Android 单元测试已通过。
            ### APK（正式签名）
            | SHA-256 | $hash |
        """.trimIndent()
        val update = info.copy(notes = notes)
        assertEquals(listOf("统一 Shizuku 授权管理", "修复地图"), update.updateTitles())
        assertEquals(notes, update.notes)
        assertTrue(info.copy(notes = "### APK\n\n| versionCode | 1 |").updateTitles().isEmpty())
    }

    @Test fun acceptsOnlyTheOfficialReleaseAssetAndRetainsPageFallback() {
        assertEquals(url, info.apkUrl)
        assertEquals(hash, info.sha256)
        asset.put("browser_download_url", url.replace("fw867", "other"))
        val fallback = checkNotNull(UpdateCenter.parseRelease(release))
        assertNull(fallback.apkUrl)
        assertEquals("https://github.com/fw867/hypercar/releases/tag/$tag", fallback.pageUrl)
        assertNull(UpdateCenter.parseRelease(release.put("tag_name", "../other")))
    }

    @Test fun rejectsTruncatedOversizedOrCorruptedDownloads() = runTest {
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        assertTrue(UpdateInstaller.verifyAndCopy("abc".byteInputStream(), out, info) { progress.add(it) })
        assertEquals("abc", out.toString())
        assertEquals(100, progress.last())
        for (bad in listOf("ab", "abcd", "abd")) {
            assertFalse(UpdateInstaller.verifyAndCopy(bad.byteInputStream(), null, info) {})
        }
        assertFalse(UpdateInstaller.verifyAndCopy("abc".byteInputStream(), null, info.copy(apkSize = 0)) {})
    }

    @Test fun requiresMatchingPackageVersionAndSigningIdentityAndAnIncreasingCode() {
        fun accepts(pkg: String = "io.github.hypercar", version: String? = info.version, code: Long = 10786,
                    signers: Set<String>? = setOf("official")) =
            UpdateInstaller.canUpgrade(info, "io.github.hypercar", 10785, setOf("official"), pkg, version, code, signers)
        assertTrue(accepts())
        assertFalse(accepts(pkg = "other"))
        assertFalse(accepts(version = "0.1.0.689"))
        assertFalse(accepts(code = 10785))
        assertFalse(accepts(code = 10784))
        assertFalse(accepts(signers = setOf("debug")))
        assertFalse(accepts(signers = null))
    }
}
