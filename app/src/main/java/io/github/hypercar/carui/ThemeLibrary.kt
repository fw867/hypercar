package io.github.hypercar.carui

import android.content.Context
import io.github.hypercar.net.InternetRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.InputStream

private val bundledIds = setOf("liquid", "crystal", "minimal", "aurora", "gt", "gt_vertical", "lagoon")

internal data class InstalledTheme(val pack: DesktopPack, val json: String,
    val assets: Map<String, ByteArray> = emptyMap()) {
    val size = json.toByteArray().size + pack.pictures.sumOf { it.bytes }
}

internal data class ThemeOffer(
    val installed: InstalledTheme?,
    val listing: ThemeListing?,
    val previewInstalled: Boolean = false,
) {
    val download = listing?.takeUnless { previewInstalled && installed != null }
    val shareable = installed?.takeIf { download == null }
    val pack = download?.pack ?: requireNotNull(installed).pack
    val size get() = download?.size ?: requireNotNull(installed).size

    fun matches(query: String, title: String) = query.isBlank() ||
        title.contains(query, true) || pack.name.contains(query, true) ||
        pack.author.contains(query, true) || pack.id.contains(query, true)
}

internal data class ThemeShelf(
    val installed: Map<String, InstalledTheme> = emptyMap(),
    val online: List<ThemeListing> = emptyList(),
) {
    // Show the latest usable preview once, even for adaptive or newly updated themes.
    fun offers(): List<ThemeOffer> {
        val listings = online.associateBy { it.pack.id }
        val ids = linkedSetOf("liquid", "crystal", "minimal")
        ids.addAll(installed.keys)
        ids.addAll(listings.keys)
        return ids.mapNotNull { id ->
            val local = installed[id]
            val download = listings[id]?.takeIf { it.pack.version > (local?.pack?.version ?: 0) }
            if (local == null && download == null) null else ThemeOffer(local, download)
        }
    }

    fun update(id: String) = online.firstOrNull {
        it.pack.id == id && it.pack.version > (installed[id]?.pack?.version ?: 0)
    }

    // Offline links prove integrity, not authorship. Never let them replace a
    // known id unless the exact bytes are covered by the current store listing.
    fun acceptImport(theme: InstalledTheme): ThemeShelf {
        val id = theme.pack.id
        val existing = installed[id]
        if (existing?.pack == theme.pack) return this
        val listing = online.firstOrNull { it.pack.id == id }
        if (existing != null || id in bundledIds || listing != null) {
            require(listing != null && update(id) == listing && listing.verify(theme.json.toByteArray()) == theme.pack)
        }
        return withLocal(theme)
    }

    fun withLocal(theme: InstalledTheme): ThemeShelf {
        val id = theme.pack.id
        if ((installed[id]?.pack?.version ?: 0) >= theme.pack.version) return this
        return copy(installed = installed + (id to theme))
    }

    fun mergeLocal(local: ThemeShelf) = if (installed.isEmpty()) copy(installed = local.installed)
        else local.installed.values.fold(this, ThemeShelf::withLocal)
}

internal fun InputStream.readThemeBytes(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        require(count <= limit - output.size())
        output.write(buffer, 0, count)
    }
}

// The starter and all consumers await the same application-owned work. Closing a
// gallery cancels only that waiter. A failed disk read can retry on next access.
internal class ThemeInitialization {
    private var ready: Deferred<Unit>? = null

    @Synchronized fun start(read: suspend () -> Unit): Deferred<Unit> {
        ready?.takeUnless { it.isCancelled }?.let { return it }
        return CoroutineScope(Dispatchers.IO).async { read() }.also { ready = it }
    }
}

internal object ThemeLibrary {
    private const val BASE = "https://raw.githubusercontent.com/fw867/hypercar/main/themes/"
    private const val PREFS = "desktop_theme_downloads"
    private val lock = Mutex()
    private val refreshLock = Mutex()
    private val content = MutableStateFlow(ThemeShelf())
    val shelf = content.asStateFlow()
    private val initialization = ThemeInitialization()

    fun load(context: Context) {
        initialize(context.applicationContext)
    }

    private fun initialize(context: Context) = initialization.start {
        var local = ThemeShelf()
        fun add(bytes: ByteArray, expectedId: String? = null) {
            val pack = ThemeFormat.parse(bytes)
            require(expectedId == null || pack.id == expectedId)
            local = local.withLocal(InstalledTheme(pack, bytes.decodeToString()))
        }
        val files = context.assets.list("desktops").orEmpty()
        for (file in files) runCatching {
            context.assets.open("desktops/$file").use { add(it.readThemeBytes(ThemeFormat.MAX_PACK)) }
        }
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        for ((key, raw) in saved.all) if (raw is String) runCatching {
            add(raw.toByteArray(), key)
        }
        lock.withLock {
            content.value = content.value.mergeLocal(local)
        }
    }

    private fun fetch(context: Context, path: String, limit: Int): ByteArray {
        val connection = InternetRoute.open(context, BASE + path)
        return try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            if (connection.responseCode == 404) throw java.io.FileNotFoundException(path)
            require(connection.responseCode == 200 && connection.contentLengthLong <= limit)
            connection.inputStream.use { it.readThemeBytes(limit) }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        refreshLock.withLock {
            val index = ThemeFormat.catalog(try {
                fetch(context, "catalog-v2.json", ThemeFormat.MAX_INDEX)
            } catch (_: java.io.FileNotFoundException) {
                fetch(context, "catalog.json", ThemeFormat.MAX_INDEX)
            })
            lock.withLock {
                ensureActive()
                content.value = content.value.copy(online = index)
            }
        }
    }

    private fun persist(context: Context, installed: InstalledTheme, next: ThemeShelf) {
        if (content.value === next) {
            if (installed.assets.isNotEmpty()) ThemeArchive.install(context, installed)
            return
        }
        val id = installed.pack.id
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        require(prefs.contains(id) || prefs.all.size < 128)
        val previous = prefs.getString(id, null)
        ThemeArchive.install(context, installed) {
            if (!prefs.edit().putString(id, installed.json).commit()) {
                prefs.edit().putString(id, previous).apply()
                error("Could not save theme")
            }
        }
        content.value = if (installed.assets.isEmpty()) next else
            next.copy(installed = next.installed + (id to installed.copy(assets = emptyMap())))
    }

    suspend fun importTheme(context: Context, theme: InstalledTheme) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        lock.withLock {
            val next = content.value.acceptImport(theme)
            ensureActive()
            persist(context, theme, next)
        }
    }

    // Install and apply are separate. Late network completion cannot replace a newer user selection.
    suspend fun download(context: Context, listing: ThemeListing) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        val id = listing.pack.id
        require(content.value.update(id) == listing)
        val path = if (id in bundledIds) "builtin/desktops" else "community"
        val bytes = fetch(context, "$path/$id.json", listing.size)
        val installed = InstalledTheme(listing.verify(bytes), bytes.decodeToString())
        lock.withLock {
            require(content.value.update(id) == listing)
            ensureActive()
            persist(context, installed, content.value.withLocal(installed))
        }
    }
}
