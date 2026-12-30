package io.github.hypercar.carui

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.service.notification.StatusBarNotification
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal fun NowPlaying.songLabel() = if (artist.isBlank()) title else "$title · $artist"

internal fun CoverLayout.trackLines(title: String, artist: String, lyric: MusicLyric?, music: NowPlaying): Pair<String, String> {
    if (!wantsLyrics || lyric == null || lyric.interlude || music.title.isBlank()) return title to artist
    val line = lyric.forPlayer(music)?.takeIf { it.isNotBlank() } ?: return title to artist
    return if (trackLayout == "lyrics_title") line to music.songLabel() else music.songLabel() to line
}

/** Only the trusted host can access a player. Reject pending artwork and retired lyric revisions. */
internal class DesktopMedia(val track: NowPlaying) {
    val cover get() = track.albumArt?.takeUnless { it.isRecycled || track.artworkPending }
    val progress get() = if (track.durationMs > 0)
        (track.positionMs.toFloat() / track.durationMs).coerceIn(0f, 1f) else 0f
    fun line(lyric: MusicLyric?) = lyric?.takeIf { it.forPlayer(track) != null }
}

@Composable
internal fun DesktopLyricSubscription(music: NowPlaying) {
    if (music.packageName == QISHUI_PACKAGE) {
        LifecycleStartEffect(Unit) {
            val stop = MusicBridge.watchQishuiLyrics()
            onStopOrDispose { stop() }
        }
    } else if (music.packageName == NETEASE_PACKAGE) {
        LifecycleStartEffect(music.mediaDetails.sessionRevision) {
            val stop = MusicBridge.watchNeteaseLyrics(music.mediaDetails.sessionRevision)
            onStopOrDispose { stop() }
        }
    }
}

internal object DesktopWeather {
    private val providers = setOf("com.miui.weather2", "com.huawei.android.totemweather", "com.coloros.weather2",
        "com.vivo.weather", "com.samsung.android.weather", "com.meizu.flyme.weather", "com.moji.mjweather")
    private val reading = Regex("""(?<![0-9.])(-?[0-9]{1,2})\s*(?:℃|°\s*[Cc])""")
    data class Sample(val key: String, val posted: Long, val temperature: Int)
    val current = MutableStateFlow<Sample?>(null)

    fun temperature(text: String): Int? = reading.findAll(text.take(160)).take(2).toList()
        .singleOrNull()?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -80..65 }

    fun clear() { current.value = null }
    fun snapshot(items: Array<StatusBarNotification>) {
        clear()
        items.forEach { notice(it, false) }
    }

    fun notice(item: StatusBarNotification, removed: Boolean) {
        if (item.packageName !in providers) return
        val previous = current.value
        if (previous != null && item.postTime < previous.posted) return
        if (removed) {
            if (item.key == previous?.key && item.postTime == previous.posted) clear()
            return
        }
        val degrees = runCatching {
            val extras = item.notification.extras
            listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT).firstNotNullOfOrNull { key ->
                extras.getCharSequence(key)?.toString()?.let(::temperature)
            }
        }.getOrNull()
        if (degrees != null) current.value = Sample(item.key, item.postTime, degrees)
        else if (previous?.key == item.key) clear()
    }
}

internal object DesktopAlbum {
    const val MAX_IMAGES = 8
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private const val PREF = "desktop_album"
    val images = MutableStateFlow<List<Uri>>(emptyList())
    private const val ORDERED = "images_ordered"

    internal fun encode(items: List<String>) = JSONArray(items).toString()

    internal fun decode(json: String?, legacy: Set<String>): List<String> {
        if (json == null) return legacy.take(MAX_IMAGES)
        return runCatching {
            val list = JSONArray(json)
            List(minOf(MAX_IMAGES, list.length())) { list.get(it) as String }.distinct()
        }.getOrDefault(emptyList())
    }

    @Synchronized fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val json = prefs.getString(ORDERED, null)
        val items = decode(json, prefs.getStringSet("images", emptySet()).orEmpty())
        if (json == null && items.isNotEmpty()) {
            prefs.edit().putString(ORDERED, encode(items)).remove("images").apply()
        }
        images.value = items.map(Uri::parse)
    }

    @Synchronized fun select(context: Context, uris: List<Uri>): Boolean {
        val resolver = context.contentResolver
        val next = uris.distinct().take(MAX_IMAGES).filter {
            it.scheme == "content" && runCatching { resolver.takePersistableUriPermission(it, READ) }.isSuccess
        }
        if (uris.isNotEmpty() && next.isEmpty()) return false
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(ORDERED, encode(next.map(Uri::toString))).remove("images").apply()
        val previous = images.value
        images.value = next
        for (uri in previous - next.toSet()) runCatching { resolver.releasePersistableUriPermission(uri, READ) }
        return true
    }
}

// One bounded pass per slide. Skip unreadable items before publishing anything to Compose.
internal inline fun <T : Any> nextAlbumPhoto(count: Int, start: Int, read: (Int) -> T?): Pair<Int, T>? {
    repeat(count) {
        val index = (start + it) % count
        read(index)?.let { photo -> return index to photo }
    }
    return null
}

@Composable
private fun AlbumPhoto() {
    val context = LocalContext.current
    val images by DesktopAlbum.images.collectAsStateWithLifecycle()
    key(images) {
        val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null) {
            if (images.isEmpty()) return@produceState
            var index = 0
            do {
                val photo = withContext(Dispatchers.IO) {
                    nextAlbumPhoto(images.size, index) { position ->
                        ensureActive()
                        runCatching {
                            val source = ImageDecoder.createSource(context.contentResolver, images[position])
                            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                                decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
                                val size = info.size
                                val max = maxOf(size.width, size.height)
                                if (max > 768) decoder.setTargetSize(
                                    (size.width * 768L / max).toInt().coerceAtLeast(1),
                                    (size.height * 768L / max).toInt().coerceAtLeast(1))
                            }.asImageBitmap()
                        }.getOrNull()
                    }
                }
                value = photo?.second
                if (photo == null || images.size == 1) break
                delay(30_000)
                index = (photo.first + 1) % images.size
            } while (true)
        }
        image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Text(carString(R.string.theme_album), color = CarMuted, fontSize = 13.sp)
    }
}

@Composable
internal fun DesktopWidgets(host: DesktopHost, music: NowPlaying, limits: UiLimits, safe: DisplayRect) {
    val night = CarDark
    for (art in host.pack.illustrations) {
        val paths = rememberDrawing(art)
        Canvas(Modifier.inSlot(art.panel.rect(safe.width, safe.height)).widgetSurface(art.panel)) {
            drawIllustration(art, paths, night)
        }
    }
    if (DesktopSlot.SPEED in host.slots || DesktopSlot.COMPASS in host.slots) MotionWidgets(host)
    for (slot in listOf(DesktopSlot.CLOCK, DesktopSlot.WEATHER, DesktopSlot.ALBUM, DesktopSlot.LYRICS)) {
        val rect = host.slots[slot] ?: continue
        if (slot == DesktopSlot.ALBUM && (limits.enabled || limits.elements.isNotEmpty())) continue
        if (slot == DesktopSlot.LYRICS && (limits.musicLists || limits.nonMusicLists)) continue
        key(slot) {
            val look = host.look(slot)
            BoxWithConstraints(Modifier.inSlot(rect).widgetSurface(look).shieldMap(), contentAlignment = Alignment.Center) {
                val font = minOf(maxHeight.value * .46f, maxWidth.value / 3.6f, 54f) * look.font / 100
                when (slot) {
                    DesktopSlot.CLOCK -> {
                        val time by produceState("") {
                            val format = DateTimeFormatter.ofPattern("HH:mm")
                            while (true) {
                                value = LocalTime.now().format(format)
                                delay(60_000L - System.currentTimeMillis() % 60_000L)
                            }
                        }
                        Text(time, color = CarInk, fontSize = font.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    DesktopSlot.WEATHER -> {
                        ForecastWidget(look)
                    }
                    DesktopSlot.ALBUM -> AlbumPhoto()
                    DesktopSlot.LYRICS -> {
                        DesktopLyricSubscription(music)
                        val lyric by MusicBridge.lyric.collectAsStateWithLifecycle()
                        Text(DesktopMedia(music).line(lyric)?.text ?: music.title, modifier = Modifier.padding(horizontal = 8.dp),
                            color = CarInk, fontSize = minOf(font, 20f * look.font / 100).sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    else -> Unit
                }
            }
        }
    }
}

internal fun Modifier.shieldMap() = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent() }
}
