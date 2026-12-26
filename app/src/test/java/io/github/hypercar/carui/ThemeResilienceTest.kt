package io.github.hypercar.carui

import io.github.hypercar.ui.screens.cachedThemeQr
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ThemeResilienceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun locationUsesOnlyAvailableProvidersAndDoesNotRequestGpsForCoarsePermission() = runBlocking {
        val calls = mutableListOf<String>()
        suspend fun locate(fine: Boolean, network: Boolean, response: () -> String?) =
            weatherFix(fine, { it != "network" || network }) { provider ->
                calls.add(provider)
                if (provider == "network") response() else "satellite"
            }
        assertNull(locate(false, false) { error("disabled") })
        assertTrue(calls.isEmpty())
        assertEquals("satellite", locate(true, false) { error("disabled") })
        assertEquals(listOf("gps"), calls)
        calls.clear()
        assertEquals("city", locate(true, true) { "city" })
        assertEquals(listOf("network"), calls)
        calls.clear()
        assertEquals("satellite", locate(true, true) { null })
        assertEquals("satellite", locate(true, true) { throw IllegalArgumentException() })
        assertEquals(listOf("network", "gps", "network", "gps"), calls)
        calls.clear()
        assertTrue(runCatching { locate(true, true) { throw CancellationException() } }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("network"), calls)
    }

    @Test fun noFixRetriesSoonButDoesNotKeepRequestingGpsAtShortIntervals() {
        val cooldown = WeatherCooldown()
        assertEquals(0L, cooldown.remaining(100))
        cooldown.finish(100, true)
        assertEquals(1L, cooldown.remaining(45_099))
        assertEquals(0L, cooldown.remaining(45_100))
        cooldown.finish(45_100, true)
        assertEquals(45_000L, cooldown.remaining(45_100))
        cooldown.finish(90_100, true)
        assertEquals(600_000L, cooldown.remaining(90_100))
        cooldown.finish(110_100, false)
        assertEquals(600_000L, cooldown.remaining(110_100))
        cooldown.finish(710_100, true)
        assertEquals(45_000L, cooldown.remaining(710_100))
    }

    @Test fun aStuckLegacyGeocoderCannotHoldTheCallerOrAccumulateLookups() = runBlocking {
        val worker = LegacyCityLookup()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        try {
            val first = async {
                worker.lookup(400) {
                    entered.complete(Unit)
                    while (release.count > 0) {
                        try { release.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                    }
                    "late"
                }
            }
            withTimeout(3000) {
                entered.await()
                assertNull(first.await())
                assertNull(worker.lookup(1000) { calls.incrementAndGet() })
                assertEquals(0, calls.get())
            }
        } finally { release.countDown() }
    }

    @Test fun albumKeepsSelectionOrderAndMigratesTheLegacySetOnce() {
        val uris = listOf("content://photo/z", "content://photo/a?title=x%20y", "content://photo/b")
        val encoded = DesktopAlbum.encode(uris)
        assertEquals(uris, DesktopAlbum.decode(encoded, setOf("old")))
        assertEquals(uris, DesktopAlbum.decode(null, uris.toSet()))
        assertTrue(DesktopAlbum.decode("[]", setOf("old")).isEmpty())
        assertTrue(DesktopAlbum.decode("bad", emptySet()).isEmpty())
    }

    @Test fun albumSkipsUnreadablePhotosEvenAtWrapAndStopsAfterOneFailedPass() {
        val reads = mutableListOf<Int>()
        val slide = nextAlbumPhoto(4, 3) { i ->
            reads.add(i)
            if (i == 1) "photo" else null
        }
        assertEquals(1 to "photo", slide)
        assertEquals(listOf(3, 0, 1), reads)
        reads.clear()
        assertNull(nextAlbumPhoto<String>(3, 1) { reads.add(it); null })
        assertEquals(listOf(1, 2, 0), reads)
    }

    @Test fun simultaneousThemeUsersShareTheLoadAndCancellationOfOneWaiterIsSafe() = runBlocking {
        val start = ThemeInitialization()
        val release = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        val jobs = List(32) {
            async(Dispatchers.Default) { start.start { count.incrementAndGet(); release.await() } }
        }.awaitAll()
        assertTrue(jobs.all { it === jobs.first() })
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { jobs.first().await() }
        waiter.cancelAndJoin()
        release.complete(Unit)
        jobs.first().await()
        start.start { error("already loaded") }.await()
        assertEquals(1, count.get())
        val retry = ThemeInitialization()
        assertTrue(runCatching { retry.start { error("disk") }.await() }.isFailure)
        retry.start { }.await()
    }

    @Test fun mergingDiskLibraryPreservesTheCatalogAndNewerLocalImports() {
        val root = listOf(File("../themes"), File("themes")).first { it.resolve("catalog.json").exists() }
        val catalog = ThemeFormat.catalog(root.resolve("catalog.json").readBytes())
        val old = ThemeTransfer.fromFile(root.resolve("community/coast.json").readBytes())
        val newer = old.copy(pack = old.pack.copy(version = old.pack.version + 1))
        val bundled = ThemeTransfer.fromFile(root.resolve("builtin/desktops/gt.json").readBytes())
        val result = ThemeShelf(online = catalog).withLocal(newer)
            .mergeLocal(ThemeShelf().withLocal(old).withLocal(bundled))
        assertSame(newer, result.installed[old.pack.id])
        assertSame(bundled, result.installed[bundled.pack.id])
        assertSame(catalog, result.online)
    }

    @Test fun qrCacheKeepsTheCurrentFileAndSevenOthersAndCleansFailedWrites() {
        val dir = temp.newFolder()
        val files = List(8) { i -> cachedThemeQr(dir, "link$i") { it.write(i) }.apply { setLastModified(1000L + i * 2000L) } }
        assertEquals(files[0], cachedThemeQr(dir, "link0") { error("cache hit") })
        val latest = cachedThemeQr(dir, "new") { it.write(42) }
        assertTrue(latest.isFile)
        assertTrue(files[0].isFile)
        assertFalse(files[1].exists())
        assertThrows(IllegalStateException::class.java) { cachedThemeQr(dir, "broken") { error("disk") } }
        assertEquals(8, dir.listFiles()!!.size)
    }
}
