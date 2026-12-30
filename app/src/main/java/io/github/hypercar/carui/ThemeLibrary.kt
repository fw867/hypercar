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

internal val bundledIds = setOf("liquid", "crystal", "minimal", "aurora", "gt", "gt_vertical", "lagoon", "classic_split")

internal enum class ThemeSource { BUNDLED, STORE, IMPORTED, UNKNOWN }

internal data class InstalledTheme(val pack: DesktopPack, val json: String,
    val assets: Map<String, ByteArray> = emptyMap(), val source: ThemeSource = ThemeSource.IMPORTED) {
    val size = json.toByteArray().size + pack.pictures.sumOf { it.bytes }
    // A bundled id may have a downloaded update or a legacy source record.
    val removable get() = source != ThemeSource.BUNDLED && pack.id !in bundledIds

    // Keep provenance local. Older versions can still read and replace the raw JSON,
    // so a source record applies only to the exact bytes saved alongside it.
    fun sourceRecord(): String {
        val channel = when (source) {
            ThemeSource.STORE -> "store"
            ThemeSource.IMPORTED -> "import"
            else -> error("Only downloads and imports are persisted")
        }
        return "$channel:${ThemeFormat.hash(json.toByteArray())}"
    }

    companion object {
        fun bundled(bytes: ByteArray) =
            InstalledTheme(ThemeFormat.parse(bytes), bytes.decodeToString(), source = ThemeSource.BUNDLED)

        fun downloaded(listing: ThemeListing, bytes: ByteArray) =
            InstalledTheme(listing.verify(bytes), bytes.decodeToString(), source = ThemeSource.STORE)

        fun restore(id: String, json: String, record: String?): InstalledTheme {
            val bytes = json.toByteArray()
            val pack = ThemeFormat.parse(bytes)
            require(pack.id == id)
            val source = if (record == null) ThemeSource.UNKNOWN else {
                val digest = ThemeFormat.hash(bytes)
                when (record) {
                    "store:$digest" -> ThemeSource.STORE
                    "import:$digest" -> ThemeSource.IMPORTED
                    else -> ThemeSource.UNKNOWN
                }
            }
            return InstalledTheme(pack, json, source = source)
        }
    }
}

internal data class ThemeOffer(
    val installed: InstalledTheme?,
    val listing: ThemeListing?,
    val previewInstalled: Boolean = false,
) {
    val download = listing?.takeUnless { previewInstalled && installed != null }
    val shareable = installed?.takeIf { download == null }
    val removable = shareable?.takeIf { it.removable }
    val pack = download?.pack ?: requireNotNull(installed).pack
    val source = if (download != null) ThemeSource.STORE else requireNotNull(installed).source
    val size get() = download?.size ?: requireNotNull(installed).size

    fun matches(query: String, title: String) = query.isBlank() ||
        title.contains(query, true) || pack.name.contains(query, true) ||
        pack.author.contains(query, true) || pack.id.contains(query, true)
}

internal data class ThemeShelf(
    val installed: Map<String, InstalledTheme> = emptyMap(),
    val online: List<ThemeListing> = emptyList(),
    // StateFlow/Compose may skip the intermediate empty shelf on a fast
    // reinstall. Refresh actions even if every byte of the new copy matches.
    private val removalRevision: Long = 0,
) {
    // An active snapshot can outlive both a store update and the APK it came from.
    fun sourceOf(pack: DesktopPack) =
        installed[pack.id]?.takeIf { it.pack == pack }?.source ?: ThemeSource.UNKNOWN

    // A restored share retains the actual file. Neither a matching ID nor a
    // semantically equivalent preview establishes where those bytes came from.
    fun sourceOf(snapshot: InstalledTheme) =
        installed[snapshot.pack.id]?.takeIf { it.json == snapshot.json }?.source ?: ThemeSource.UNKNOWN

    // Show the latest usable preview once, even for adaptive or newly updated themes.
    private fun newer(candidate: DesktopPack, local: InstalledTheme?): Boolean =
        local == null || (!candidate.legacy && local.pack.legacy) ||
            (candidate.legacy == local.pack.legacy && candidate.version > local.pack.version)

    fun offers(): List<ThemeOffer> {
        val listings = online.associateBy { it.pack.id }
        val ids = linkedSetOf("liquid", "crystal", "minimal")
        ids.addAll(installed.keys)
        ids.addAll(listings.keys)
        return ids.mapNotNull { id ->
            val local = installed[id]
            val download = listings[id]?.takeIf { newer(it.pack, local) }
            if (local == null && download == null) null else ThemeOffer(local, download)
        }
    }

    fun update(id: String) = online.firstOrNull {
        it.pack.id == id && newer(it.pack, installed[id])
    }

    // Offline links prove integrity, not authorship. Never let them replace a
    // known id unless the exact bytes are covered by the current store listing.
    fun acceptImport(theme: InstalledTheme): ThemeShelf {
        require(theme.source == ThemeSource.IMPORTED)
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
        if (!newer(theme.pack, installed[id])) return this
        return copy(installed = installed + (id to theme))
    }

    fun withoutLocal(theme: InstalledTheme): ThemeShelf {
        // Only the exact installation the user confirmed, even after a same-version reinstall.
        require(theme.removable && installed[theme.pack.id] === theme)
        return copy(installed = installed - theme.pack.id, removalRevision = removalRevision + 1)
    }

    // A later APK may bundle a release the user already installed. Restore the recorded
    // channel only for that exact file. A stale record must never relabel another version.
    fun restoreSaved(theme: InstalledTheme): ThemeShelf {
        val id = theme.pack.id
        val bundled = installed[id]
        if (bundled?.source == ThemeSource.BUNDLED && bundled.json == theme.json &&
            (theme.source == ThemeSource.IMPORTED || theme.source == ThemeSource.STORE)) {
            return copy(installed = installed + (id to theme))
        }
        return withLocal(theme)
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
        // A provider returning zero for a non-empty read would spin forever
        // and prevent all following image and theme transfers from starting.
        require(count > 0 && count <= limit - output.size())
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
    private const val SOURCE_PREFIX = "source:" // ':' is never valid in a theme ID.
    private const val PENDING_IMAGES = "source::removed-images"
    private const val LAST_REMOVAL = "source::last-removal"

    internal fun committedRemoval(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LAST_REMOVAL, null)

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
        val files = context.assets.list("desktops").orEmpty()
        for (file in files) runCatching {
            val bytes = context.assets.open("desktops/$file").use { it.readThemeBytes(ThemeFormat.MAX_PACK) }
            local = local.withLocal(InstalledTheme.bundled(bytes))
        }
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        for ((id, raw) in saved) if (raw is String && !id.startsWith(SOURCE_PREFIX)) runCatching {
            local = local.restoreSaved(InstalledTheme.restore(id, raw, saved[SOURCE_PREFIX + id] as? String))
        }
        lock.withLock {
            content.value = content.value.mergeLocal(local)
            pruneLocked(context)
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
            val index = ThemeFormat.catalog(fetch(context, "catalog-v3.json", ThemeFormat.MAX_INDEX))
            require(index.none { it.pack.legacy })

            lock.withLock {
                ensureActive()
                content.value = content.value.copy(online = index)
            }
        }
    }

    private fun pictureInUse(hash: String): Boolean {
        fun DesktopPack.usesPicture() = pictures.any { it.sha256 == hash }
        return content.value.installed.values.any { it.pack.usesPicture() } || synchronized(CarUiSettings) {
            CarUiSettings.desktopPack?.usesPicture() == true || CarUiCaster.activeDesktop.pack?.usesPicture() == true
        }
    }

    private fun persist(context: Context, installed: InstalledTheme, next: ThemeShelf) {
        if (content.value === next) {
            if (installed.assets.isNotEmpty()) ThemeArchive.install(context, installed, ::pictureInUse)
            return
        }
        val id = installed.pack.id
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        require(prefs.contains(id) || prefs.all.keys.count { !it.startsWith(SOURCE_PREFIX) } < 128)
        val sourceKey = SOURCE_PREFIX + id
        val previous = prefs.getString(id, null)
        val previousSource = prefs.getString(sourceKey, null)
        ThemeArchive.install(context, installed, ::pictureInUse) {
            if (!prefs.edit().putString(id, installed.json).putString(sourceKey, installed.sourceRecord()).commit()) {
                prefs.edit().putString(id, previous).putString(sourceKey, previousSource).apply()
                error("Could not save theme")
            }
        }
        content.value = if (installed.assets.isEmpty()) next else
            next.copy(installed = next.installed + (id to installed.copy(assets = emptyMap())))
    }

    suspend fun importTheme(context: Context, theme: InstalledTheme) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        lock.withLock {
            require(!theme.pack.legacy)
            val next = content.value.acceptImport(theme)
            ensureActive()
            persist(context, theme, next)
        }
    }

    suspend fun remove(context: Context, theme: InstalledTheme) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        lock.withLock {
            val next = content.value.withoutLocal(theme)
            val id = theme.pack.id
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val sourceKey = SOURCE_PREFIX + id
            require(prefs.getString(id, null) == theme.json)
            val source = prefs.getString(sourceKey, null)
            val previous = prefs.getStringSet(PENDING_IMAGES, null)
            val previousRemoval = prefs.getString(LAST_REMOVAL, null)
            val images = previous.orEmpty() + theme.pack.pictures.map { it.sha256 }
            ensureActive()
            val token = CarUiSettings.prepareThemeRemoval(id)
            if (!prefs.edit().remove(id).remove(sourceKey).putString(LAST_REMOVAL, token)
                    .putStringSet(PENDING_IMAGES, images.takeIf { it.isNotEmpty() }).commit()) {
                // A failed commit may still have changed the in-memory preference map.
                prefs.edit().putString(id, theme.json).putString(sourceKey, source).putString(LAST_REMOVAL, previousRemoval)
                    .putStringSet(PENDING_IMAGES, previous).apply()
                error("Could not remove theme")
            }
            // Finish publication even if the gallery closed during the disk write.
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                synchronized(CarUiSettings) {
                    content.value = next
                    CarUiSettings.finishThemeRemoval(token)
                }
            }
            pruneLocked(context)
        }
    }

    private fun pruneLocked(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = prefs.getStringSet(PENDING_IMAGES, null) ?: return
        val shelf = content.value
        val (selected, active) = synchronized(CarUiSettings) {
            CarUiSettings.desktopPack to CarUiCaster.activeDesktop.pack
        }
        val deferred = ThemeArchive.prune(context, pending, shelf, selected, active)
        if (deferred.isEmpty() || deferred != pending) {
            prefs.edit().putStringSet(PENDING_IMAGES, deferred.takeIf { it.isNotEmpty() }).apply()
        }
    }

    suspend fun prune(context: Context) = withContext(Dispatchers.IO) {
        // Startup performs the first sweep once all installed themes have been read.
        if (content.value.installed.isEmpty()) return@withContext
        lock.withLock { pruneLocked(context) }
    }

    // Install and apply are separate. Late network completion cannot replace a newer user selection.
    suspend fun download(context: Context, listing: ThemeListing) = withContext(Dispatchers.IO) {
        initialize(context.applicationContext).await()
        val id = listing.pack.id
        val before = content.value
        require(before.update(id) == listing)
        val path = if (id in bundledIds) "v3/builtin/desktops" else "v3/community"

        val bytes = fetch(context, "$path/$id.json", listing.size)
        val installed = InstalledTheme.downloaded(listing, bytes)
        lock.withLock {
            require(content.value.update(id) == listing && content.value.installed[id] === before.installed[id])
            ensureActive()
            persist(context, installed, content.value.withLocal(installed))
        }
    }
}
