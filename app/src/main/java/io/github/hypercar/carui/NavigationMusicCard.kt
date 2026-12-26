package io.github.hypercar.carui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import io.github.hypercar.navigation.AmapAutoNavigation
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.isGuiding
import io.github.hypercar.navigation.BaiduNavigation
import io.github.hypercar.navigation.GoogleNavigation
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Read only the projected provider's live guidance. Do not require a HUD subscription
// for AMap, start a window sampler, or refresh the desktop on every distance change.
@Composable
internal fun activeDesktopGuidance(): MapLaunchSession? {
    val provider by MapPreview.projectedProvider.collectAsStateWithLifecycle()
    val session by MapApps.launchSessions.collectAsStateWithLifecycle()
    val source = provider ?: return null
    if (source == MapProvider.YANDEX) return null
    return key(session, source) {
        val active by produceState(false) {
            while (true) {
                value = withContext(Dispatchers.Default) {
                    when (source) {
                        MapProvider.AMAP_AUTO -> AmapAutoNavigation.snapshot().isGuiding()
                        MapProvider.AMAP -> HyperCarRepo.mapNavigationAllowed &&
                            AmapLinkNavigation.desktopGuidanceActive(android.os.SystemClock.elapsedRealtime())
                        MapProvider.BAIDU -> BaiduNavigation.snapshot().isGuiding()
                        MapProvider.GOOGLE -> HyperCarRepo.googleHudNavigationAllowed && GoogleNavigation.snapshot().isGuiding()
                        MapProvider.YANDEX -> false
                    }
                }
                delay(500)
            }
        }
        session.takeIf { active }
    }
}

// One instance per period of active guidance. A pause or a track change may hide the
// badge, but must never slide the large pane back over the map or undo a user action.
internal class GuidanceFold {
    private var automatic by mutableStateOf(false)
    private var overridden = false

    fun onPlayback() {
        if (!overridden) automatic = true
    }

    fun onUserAction() {
        overridden = true
        automatic = false
    }

    fun collapsed(manual: Boolean, nativeCard: Boolean) = manual || (automatic && nativeCard)
}

internal fun NowPlaying.hasNavigationTrack() =
    available && playing && packageName.isNotBlank() && title.isNotBlank()

internal fun NowPlaying.showMusicBadge(enabled: Boolean, mapVisible: Boolean, folded: Boolean,
                                       projectedPackage: String?): Boolean =
    enabled && mapVisible && folded && hasNavigationTrack() &&
        (projectedPackage == null || projectedPackage == packageName && MusicApps.isKnownPlayer(packageName))

// Fractions of the available travel keep the whole card inside a resized safe area.
internal class NavigationCardTravel(val x: Int, val y: Int, private val inset: Int) {
    fun restore(saved: MapButtonPosition?): Offset = if (saved != null && saved.x.isFinite() && saved.y.isFinite())
        Offset(saved.x.coerceIn(0f, 1f) * x, saved.y.coerceIn(0f, 1f) * y)
    else Offset((x - inset).coerceAtLeast(0).toFloat(), y.toFloat())

    fun move(start: Offset, delta: Offset) = Offset(
        (start.x + delta.x).coerceIn(0f, x.toFloat()),
        (start.y + delta.y).coerceIn(0f, y.toFloat()),
    )

    fun save(offset: Offset, previous: MapButtonPosition?) = MapButtonPosition(
        if (x > 0) offset.x / x else previous?.x ?: 1f,
        if (y > 0) offset.y / y else previous?.y ?: 1f,
    )
}

@Composable
internal fun NavigationMusicCard(music: NowPlaying, modifier: Modifier, session: Long,
                                close: () -> Unit, expand: () -> Unit) {
    BoxWithConstraints(modifier, contentAlignment = AbsoluteAlignment.TopLeft) {
        val width = (maxWidth * .36f).coerceIn(180.dp, 300.dp).coerceAtMost(maxWidth)
        val height = 64.dp.coerceAtMost(maxHeight)
        val density = LocalDensity.current
        val travel = remember(constraints, density) {
            with(density) {
                NavigationCardTravel(
                    (constraints.maxWidth - width.roundToPx()).coerceAtLeast(0),
                    (constraints.maxHeight - height.roundToPx()).coerceAtLeast(0),
                    56.dp.roundToPx(),
                )
            }
        }
        var saved by remember(session) { mutableStateOf(CarUiSettings.navigationMusicPosition()) }
        var drag by remember(session, travel) { mutableStateOf<Offset?>(null) }
        val movable = Modifier.size(width, height)
            .absoluteOffset { (drag ?: travel.restore(saved)).round() }
            .pointerInput(session, travel) {
                detectDragGestures(
                    onDragCancel = { drag = null },
                    onDragEnd = {
                        val end = drag
                        drag = null
                        if (end != null && CarReceiverUi.state.value.session == session && CarUiSettings.navigationMusicCard) {
                            val position = travel.save(end, saved)
                            saved = position
                            CarUiSettings.saveNavigationMusicPosition(position)
                        }
                    },
                ) { change, delta ->
                    change.consume()
                    drag = travel.move(drag ?: travel.restore(saved), delta)
                }
            }
        NavigationTrack(music, movable, width >= 216.dp, expand, close)
    }
}

@Composable
private fun NavigationTrack(music: NowPlaying, modifier: Modifier, showArtwork: Boolean, expand: () -> Unit, close: () -> Unit) {
    Row(
        modifier.carGlass(18.dp, CarGlass.MapBadge)
            .clickable(onClickLabel = carString(R.string.car_restore_window), onClick = expand)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showArtwork) {
            val cover = music.albumArt
            val artwork = Modifier.size(46.dp).clip(RoundedCornerShape(12.dp))
            if (cover != null && !cover.isRecycled && !music.artworkPending) {
                key(music.artworkGeneration) {
                    val image = remember(cover) { cover.asImageBitmap() }
                    Image(image, null, artwork, contentScale = ContentScale.Crop)
                }
            } else {
                Icon(Icons.Rounded.MusicNote, null, artwork.padding(6.dp), tint = CarAccent)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(music.title, color = CarInk, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                lineHeight = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val artist = music.artist.ifBlank { music.appLabel }
            if (artist.isNotBlank()) Text(artist, color = CarMuted, fontSize = 14.sp,
                lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = close), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Close, carString(R.string.car_close), Modifier.size(21.dp), tint = CarInk)
        }
    }
}
