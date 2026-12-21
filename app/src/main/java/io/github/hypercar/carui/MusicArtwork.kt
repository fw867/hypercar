package io.github.hypercar.carui

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.core.graphics.drawable.toBitmap
import io.github.hypercar.session.HyperCarRepo
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.*

// A new controller can publish the same track, and a new queue entry can share
// the title and media ID. The bridge already tracks both boundaries.
internal data class ArtworkOwner(val session: Long, val track: Long, val uris: List<String>, val embedded: Boolean)

internal class ArtworkRequests {
    private var owner: ArtworkOwner? = null
    var revision = 0L
        private set

    fun bind(next: ArtworkOwner?): Boolean {
        if (owner == next) return false
        owner = next
        revision++
        return true
    }

    fun accepts(request: Long) = owner?.embedded == false && request == revision
}

internal fun MusicTrackText.matchesArtwork(title: String?, subtitle: String?, session: Any, token: Any?): Boolean {
    if (this.title.isBlank() || this.title.trim() != title?.trim()) return false
    if (token != null && token != session) return false
    // Titles alone can match another artist's recording, including in an old notification.
    if (artist.isBlank()) return token != null
    val text = subtitle?.trim() ?: return false
    val name = artist.trim()
    return text.equals(name, ignoreCase = true) ||
        (text.startsWith(name, ignoreCase = true) && text.removeRange(0, name.length)
            .trimStart().firstOrNull()?.let { it in "-–—·|•" } == true)
}

/** Bounded, asynchronous fallback for players that publish artwork as a URI or notification icon. */
internal object MusicArtwork {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = ArtworkRequests()
    private var cached: Bitmap? = null
    private var job: Job? = null
    private var attemptedAt = -10_000L
    private var refreshRequested = false
    private var reportedSource = ""
    val isResolving: Boolean get() = job != null

    fun invalidate() { refreshRequested = true; attemptedAt = -10_000L }
    fun clear() = bind(null)
    private fun bind(owner: ArtworkOwner?) {
        if (!requests.bind(owner)) return
        cached = null
        reportedSource = ""
        job?.cancel()
        job = null
        attemptedAt = -10_000L
        refreshRequested = false
    }

    fun resolve(context: Context?, pkg: String, metadata: MediaMetadata?, track: MusicTrackText,
        token: MediaSession.Token, sessionRevision: Long, trackRevision: Long, changed: () -> Unit): Bitmap? {
        val embedded = listOf(MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON).firstNotNullOfOrNull {
            runCatching { metadata?.getBitmap(it) }.getOrNull()?.takeUnless { bitmap -> bitmap.isRecycled }
        } ?: runCatching { metadata?.description?.iconBitmap }.getOrNull()?.takeUnless { it.isRecycled }
        val uris = if (embedded != null) emptyList() else listOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI).mapNotNull { runCatching { metadata?.getString(it) }.getOrNull() }
            .plus(listOfNotNull(runCatching { metadata?.description?.iconUri?.toString() }.getOrNull())).distinct()
        bind(ArtworkOwner(sessionRevision, trackRevision, uris, embedded != null))
        if (embedded != null) {
            cached=embedded
            if (reportedSource != "metadata" && CarUiCaster.running) HyperCarRepo.log("MUSIC-ART: app=$pkg source=metadata bitmap=${embedded.width}x${embedded.height}")
            reportedSource="metadata"
            return embedded
        }
        if (context == null || isResolving) return cached
        val service = context as? NotificationListenerService
        if (service == null && uris.isEmpty()) return cached
        if (cached != null && !refreshRequested) return cached
        if (SystemClock.elapsedRealtime()-attemptedAt < 5_000) return cached
        attemptedAt = SystemClock.elapsedRealtime(); refreshRequested=false
        val request = requests.revision
        job = scope.launch {
            var source = "none"
            val image = uris.firstNotNullOfOrNull { text ->
                runCatching { loadUri(context,Uri.parse(text)) }.getOrNull()?.also { source="uri" }
            } ?: runCatching {
                service?.activeNotifications.orEmpty().filter { it.packageName == pkg }
                    .sortedByDescending { it.postTime }.asSequence().filter {
                        val extras = it.notification.extras ?: return@filter false
                        @Suppress("DEPRECATION")
                        val notificationToken = extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
                        if (notificationToken == null && extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return@filter false
                        track.matchesArtwork(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(), token, notificationToken)
                    }.firstNotNullOfOrNull { notification ->
                        notification.notification.getLargeIcon()?.loadDrawable(context)?.let { drawable ->
                            val w=drawable.intrinsicWidth.coerceAtLeast(1);val h=drawable.intrinsicHeight.coerceAtLeast(1)
                            val scale=minOf(1.0,1024.0/maxOf(w,h))
                            drawable.toBitmap((w*scale).toInt().coerceAtLeast(1),(h*scale).toInt().coerceAtLeast(1))
                        }
                    }?.also { source="notification" }
            }.getOrNull()
            main.post {
                if (!requests.accepts(request)) return@post
                job=null
                if (image == null) attemptedAt = SystemClock.elapsedRealtime()
                if (image != null || reportedSource == "notification") { cached=image; reportedSource=source }
                // 车机 UI 不在跑时静默：断连后系统仍会反复改 session，会把日志刷满（2026-10-31）
                if (CarUiCaster.running) HyperCarRepo.log("MUSIC-ART: app=$pkg source=$source bitmap=${image?.width ?: 0}x${image?.height ?: 0}")
                changed()
            }
        }
        return cached
    }

    private fun loadUri(context: Context, uri: Uri): Bitmap? {
        val connection = if (uri.scheme in listOf("https","http")) URL(uri.toString()).openConnection() as HttpURLConnection else null
        connection?.apply { connectTimeout=1500;readTimeout=2000;instanceFollowRedirects=true }
        return try {
            val input = if (connection != null) connection.inputStream
                else if (uri.scheme in listOf("content","android.resource","file")) context.contentResolver.openInputStream(uri) else null
            val bytes=input?.use { stream ->
                val out=ByteArrayOutputStream();val buffer=ByteArray(8192)
                while (true) { val n=stream.read(buffer);if(n<0)break;check(out.size()+n<=4*1024*1024){"artwork too large"};out.write(buffer,0,n) }
                out.toByteArray()
            } ?: return null
            val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
            if(options.outWidth<=0 || options.outHeight<=0)return null
            var sample=1
            while(maxOf(options.outWidth,options.outHeight)/sample>1024)sample*=2
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample })
        } finally { connection?.disconnect() }
    }
}
