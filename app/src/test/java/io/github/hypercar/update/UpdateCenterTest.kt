package io.github.hypercar.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
