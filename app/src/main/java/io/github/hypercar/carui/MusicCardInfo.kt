package io.github.hypercar.carui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 音乐卡片的"下半身"（标题 / 歌手 / 进度 / 播放控制），2026-12-04 抽成公共组件。
 *
 * 车机首页的音乐卡和锁屏界面共用这一份，保证两处外观与行为完全一致；
 * 差别只在配色和是否显示"喜欢"按钮。
 */
@Composable
internal fun MusicCardInfo(
    title: String,
    artist: String,
    playing: Boolean,
    available: Boolean,
    positionMs: Long,
    durationMs: Long,
    ink: Color,
    sub: Color,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    titleSize: TextUnit = 21.sp,
    artistSize: TextUnit = 13.sp,
    controlTint: Color = ink,
    showFavorite: Boolean = false,
    liked: Boolean = false,
    canLike: Boolean = false,
    onFavorite: () -> Unit = {},
    emptyHint: String? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    title.ifBlank { "听点喜欢的" },
                    color = ink, fontSize = titleSize, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    artist.ifBlank { if (available) "选择一首音乐" else "连接你的音乐" },
                    color = sub, fontSize = artistSize, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (showFavorite) {
                InfoPlayerButton(
                    if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (liked) "取消喜欢" else "喜欢", 26,
                    if (liked) Color(0xFFE65E79) else controlTint,
                    enabled = canLike, touchSize = 44, onClick = onFavorite,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        if (available) {
            val progress = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                drawRoundRect(controlTint.copy(alpha = .18f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                if (progress > 0) {
                    drawRoundRect(controlTint.copy(alpha = .85f),
                        size = androidx.compose.ui.geometry.Size(size.width * progress, size.height),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 7.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(infoFormatTime(positionMs), color = sub.copy(alpha = .7f), fontSize = 10.sp)
                Text(infoFormatTime(durationMs), color = sub.copy(alpha = .7f), fontSize = 10.sp)
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                InfoPlayerButton(Icons.Rounded.SkipPrevious, "上一首", 31, controlTint,
                    touchSize = 44, onClick = onPrevious)
                InfoPlayerButton(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    if (playing) "暂停" else "播放", 40, controlTint,
                    touchSize = 52, onClick = onPlayPause,
                )
                InfoPlayerButton(Icons.Rounded.SkipNext, "下一首", 31, controlTint,
                    touchSize = 44, onClick = onNext)
            }
        } else if (emptyHint != null) {
            Text(emptyHint, color = sub, fontSize = 12.sp)
        }
    }
}

@Composable
private fun InfoPlayerButton(
    icon: ImageVector,
    label: String,
    size: Int,
    tint: Color,
    enabled: Boolean = true,
    touchSize: Int = 58,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(touchSize.dp)) {
        Icon(icon, label, tint = if (enabled) tint else tint.copy(alpha = .3f), modifier = Modifier.size(size.dp))
    }
}

/** 毫秒 → m:ss（音乐卡片与锁屏共用）。 */
private fun infoFormatTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
