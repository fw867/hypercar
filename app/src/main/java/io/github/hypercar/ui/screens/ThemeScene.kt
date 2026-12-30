package io.github.hypercar.ui.screens

import android.graphics.Paint
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import io.github.hypercar.R
import io.github.hypercar.carui.*

internal enum class ThemeScene(val label: Int) {
    HOME(R.string.phone_home), LYRICS(R.string.car_show_lyrics), MENU(R.string.car_settings)
}

private fun DrawScope.caption(value: String, ink: Color, x: Float, y: Float, max: Float, font: Float, center: Boolean = true) {
    if (max <= 0f) return
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink.toArgb()
        textSize = font
        textAlign = if (center) Paint.Align.CENTER else Paint.Align.LEFT
    }
    val count = paint.breakText(value, true, max, null)
    drawContext.canvas.nativeCanvas.drawText(value.take(count), x, y - (paint.ascent() + paint.descent()) / 2, paint)
}

// Synthetic details only. Use the same normalized safe-area layout as the receiver.
internal fun DrawScope.previewMenu(pack: DesktopPack, night: Boolean, width: Int, height: Int): Boolean {
    val w = if (height > width) 540 else 1280
    val h = if (height > width) 960 else 480
    val layout = pack.sideDockLayout(w, h, 1f) ?: return false
    val colors = pack.palette(night)
    fun panel(rect: DisplayRect, look: WidgetBox, sidebar: Boolean) {
        translate(rect.x.toFloat(), rect.y.toFloat()) {
            val area = Size(rect.width.toFloat(), rect.height.toFloat())
            val fallback = !sidebar && (layout.menuLook == null || !look.readablePage(night))
            val corner = CornerRadius(minOf(if (fallback) 22f else look.radius.toFloat(), area.minDimension / 2))
            val shape = Path().apply { addRoundRect(RoundRect(Rect(Offset.Zero, area), corner)) }
            clipPath(shape) {
                val paint = if (fallback) null else look.material?.let { PanelPaint(it, area, night, look.radius, 1f) }
                if (paint == null) drawRoundRect(if (fallback) colors.background else look.panelTint(night),
                    size = area, cornerRadius = corner)
                else paint.behind(this)
                if (sidebar) {
                    val button = look.buttonSize.toFloat()
                    val step = button + (look.dockOptions.iconSpacing ?: 0)
                    val room = (area.height - 120 - step * 5).coerceAtLeast(0f)
                    val offset = when (look.dockOptions.alignment) {
                        "end" -> room
                        "center" -> room / 2
                        else -> 0f
                    }
                    caption("09:41", colors.ink, area.width / 2, offset + 35, area.width, 20f)
                    repeat(5) { i ->
                        val y = if (look.dockOptions.alignment == "evenly") 100 + (area.height - 100) * (i + .5f) / 5
                            else offset + 110 + i * step + button / 2
                        if (y + button / 2 <= area.height) drawCircle(colors.accent, button * .34f, Offset(area.width / 2, y))
                    }
                } else {
                    repeat(4) { i ->
                        drawRoundRect(colors.accent.copy(if (i == 0) .12f else .05f),
                            Offset(area.width * .02f, area.height * (.14f + .19f * i)),
                            Size(area.width * .23f, area.height * .15f), CornerRadius(14f))
                        drawRoundRect(colors.accent.copy(.06f), Offset(area.width * .28f, area.height * (.04f + .24f * i)),
                            Size(area.width * .69f, area.height * .20f), CornerRadius(16f))
                        drawLine(colors.ink.copy(.65f), Offset(area.width * .31f, area.height * (.12f + i * .24f)),
                            Offset(area.width * .49f, area.height * (.12f + i * .24f)), 5f)
                    }
                }
                if (paint != null) paint.rim(this)
                else if (!fallback && look.border > 0) drawRoundRect(colors.accent.copy(alpha = .46f),
                    size = area, cornerRadius = corner, style = Stroke(look.border * 2f))
            }
        }
    }
    scale(width.toFloat() / w, height.toFloat() / h, pivot = Offset.Zero) {
        panel(layout.rail, layout.appearance, true)
        panel(layout.menu, layout.menuLook ?: layout.appearance, false)
    }
    return true
}

internal fun DrawScope.previewTrack(pack: DesktopPack, widget: WidgetBox, night: Boolean, w: Float, h: Float, lyrics: Boolean) {
    val colors = pack.palette(night)
    val layout = widget.coverLayout
    val unit = if (pack.supportsPortrait) 1f / 3 else 400f / 1280
    val heightDp = (if (pack.supportsPortrait) widget.rect(540, 960) else widget.rect(1280, 480)).height.toFloat()
    val pad = MusicCardSpace.padding(MusicCardSpace.compact(heightDp)) * unit
    val top = pad + MusicCardSpace.APP_ROW * unit
    val available = MusicCardSpace.available(heightDp)
    val free = available * unit
    val bottom = top + free
    val contentWidth = (w - 2 * pad).coerceAtLeast(unit)
    val song = "Midnight Drive · Neon Valley"
    val line = "风从远方吹来"
    if (!pack.insetCover) {
        drawRect(colors.accent.copy(alpha = .16f), size = Size(w, h))
        drawCircle(colors.accent.copy(alpha = .12f), minOf(w, h) * .46f, Offset(w / 2, h * .50f))
    }
    val header = layout.showHeader(available)
    if (lyrics) {
        if (header) caption(song, colors.ink, w / 2, top + unit * 9, contentWidth, unit * 14)
        val start = top + if (header) unit * 22 else 0f
        val step = (bottom - start) / 5
        listOf("沿着路灯", "掠过海岸", line, "穿过静静的夜", "向前走").forEachIndexed { i, label ->
            caption(label, if (i == 2) colors.accent else colors.muted, w / 2,
                start + (i + .5f) * step, contentWidth, minOf(step * .9f, unit * if (i == 2) 20 else 14))
        }
    } else {
        val inline = pack.insetCover && layout.inline(available)
        val side = minOf(if (inline) contentWidth * .4f else contentWidth,
            if (inline) free else (free - 68 * unit).coerceAtLeast(1f),
            if (layout.size > 0) unit * layout.size else if (inline) (free * .82f).coerceIn(unit * 46, unit * 108) else free)
        val left = if (inline) pad + side + 8 * unit else pad
        val rowHeight = maxOf(side, unit * 48)
        val centerY = if (inline) when (layout.vertical) {
            "top" -> top + rowHeight / 2
            "bottom" -> bottom - rowHeight / 2
            else -> top + free / 2
        } else bottom - 24 * unit
        if (pack.insetCover) {
            val x = if (inline) pad else (w - side) / 2
            val y = if (inline) centerY - side / 2 else top + (free - 48 * unit - side) / 2
            drawRoundRect(Color(0xFFD77864), Offset(x, y), Size(side, side), CornerRadius(3f))
            drawCircle(Color.White.copy(.6f), side * .18f, Offset(x + side / 2, y + side / 2))
        }

        val pair = when (layout.trackLayout) {
            "title_lyrics" -> song to line
            "lyrics_title" -> line to song
            else -> "Midnight Drive" to "Neon Valley"
        }
        val width = w - left - pad - 44 * unit
        val centered = layout.centered(pack.insetCover)
        val x = left + if (centered) width / 2 else 0f
        caption(pair.first, colors.ink, x, centerY - unit * 10, width, 20 * unit, centered)
        caption(pair.second, colors.muted, x, centerY + unit * 12, width, 13 * unit, centered)
        caption("♡", colors.accent, w - pad - 22 * unit, centerY, 42 * unit, 24 * unit)
    }
    val progressY = bottom + 18 * unit
    drawLine(colors.accent, Offset(pad, progressY), Offset(w - pad, progressY), 4 * unit)
    repeat(3) { drawCircle(colors.ink, 8 * unit, Offset((it + 1) * w / 4, h - pad - MusicCardSpace.CONTROLS * unit / 2)) }
}

internal fun DrawScope.previewDock(pack: DesktopPack, widget: WidgetBox, night: Boolean, w: Float, h: Float) {
    val colors = pack.palette(night)
    val o = widget.dockOptions
    val dp = if (pack.supportsPortrait) 1f / 3 else 400f / 1280
    val button = minOf(h, widget.buttonSize * dp)
    val padding = o.horizontalPadding * dp
    val status = maxOf(204, o.statusWidth) * dp
    val divider = (2 * o.dividerSpacing + 1) * dp
    val end = w - padding - button - divider
    fun separator(x: Float) {
        val dy = minOf(h, o.dividerHeight * dp) / 2
        if (dy > 0) drawLine(colors.ink.copy(.28f), Offset(x, h / 2 - dy), Offset(x, h / 2 + dy), .6f)
    }
    clipRect(padding, 0f, end.coerceAtLeast(padding), h) {
        caption("09:41   5G   86%", colors.ink, padding, h / 2, status, 16 * dp, false)
        separator(padding + status + divider / 2)
        repeat(4) { i ->
            val x = padding + status + divider + button / 2 + i * (button + (o.iconSpacing ?: 10) * dp)
            drawCircle(colors.accent, button * .32f, Offset(x, h / 2))
        }
    }
    separator(end + divider / 2)
    drawCircle(colors.ink, button * .32f, Offset(w - padding - button / 2, h / 2))
}
