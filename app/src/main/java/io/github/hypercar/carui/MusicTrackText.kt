package io.github.hypercar.carui

import android.media.MediaMetadata

internal data class MusicTrackText(val title: String, val artist: String)

// UCarService wraps the same numeric song ID when the lyrics browser connects.
// Keep the player's original IDs for transport and queue operations.
internal fun playbackMediaId(pkg: String?, raw: String?): String? {
    if (pkg != NETEASE_PACKAGE || raw == null || !raw.startsWith("other_id__")) return raw
    val id = raw.removePrefix("other_id__")
    return if (id.isNotEmpty() && id.all { it in '0'..'9' }) id else raw
}

internal fun musicTrackText(read: (String) -> String?): MusicTrackText {
    fun first(vararg keys: String) = keys.firstNotNullOfOrNull { read(it)?.takeIf(String::isNotBlank) }.orEmpty()
    return MusicTrackText(
        title = first(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        artist = first(MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
    )
}
