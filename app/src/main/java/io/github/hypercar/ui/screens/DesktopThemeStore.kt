package io.github.hypercar.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import io.github.hypercar.carui.DesktopAlbum
import io.github.hypercar.carui.PersonalWallpaper
import io.github.hypercar.carui.PanelPaint
import io.github.hypercar.carui.brush
import io.github.hypercar.carui.panelTint
import io.github.hypercar.carui.previewWallpaper
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import io.github.hypercar.carui.DesktopPack
import io.github.hypercar.carui.ThemeLibrary
import io.github.hypercar.carui.ThemeSource
import io.github.hypercar.carui.forRendering
import io.github.hypercar.carui.DesktopSlot
import io.github.hypercar.carui.GtDial
import io.github.hypercar.carui.drawCompassDial
import io.github.hypercar.carui.drawIllustration
import io.github.hypercar.carui.rememberDrawing
import io.github.hypercar.carui.weatherSymbol
import io.github.hypercar.carui.PanelFinish
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.hypercar.R
import io.github.hypercar.carui.CarDisplayLayout
import io.github.hypercar.carui.CarDockEdge
import io.github.hypercar.carui.CarHomeArrangement
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.DesktopStyle
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.TextSecondary

@Composable
internal fun DesktopPack.storeTitle(source: ThemeSource): String = when {
    source != ThemeSource.BUNDLED -> name
    id == style.id -> stringResource(style.label)
    id == "classic_split" -> stringResource(R.string.theme_classic_split)
    id == "aurora" -> stringResource(R.string.theme_aurora)
    id == "lagoon" -> stringResource(R.string.theme_lagoon)
    id == "gt" -> stringResource(R.string.theme_gt)
    id == "gt_vertical" -> stringResource(R.string.theme_gt_vertical)
    else -> name
}

@Composable
internal fun DesktopThemeStore() {
    val current = CarUiSettings.desktopPack
    val style = CarUiSettings.desktopStyle
    val shelf by ThemeLibrary.shelf.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsSelectionRow(current?.storeTitle(shelf.sourceOf(current)) ?: stringResource(style.label), { open = true },
        caption = stringResource(R.string.car_theme_store)) {
        Icon(Icons.Rounded.Palette, null, tint = (current?.palette(LocalAppPalette.current.dark)
            ?: style.palette(LocalAppPalette.current.dark)).accent)
    }
    if (open) ThemeGallery(current, style) { open = false }
}

@Composable
internal fun PersonalWallpaperPicker() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val selected = CarUiSettings.nextDesktop.photo
    fun select(uri: android.net.Uri?) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                PersonalWallpaper.select(context, uri)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) select(uri)
    }
    Row {
        TextButton(enabled = !busy, onClick = { picker.launch(arrayOf("image/jpeg", "image/png", "image/webp")) }) {
            Text(stringResource(if (selected == null) R.string.theme_wallpaper_pick else R.string.theme_wallpaper_change))
        }
        if (selected != null) TextButton(enabled = !busy, onClick = { select(null) }) {
            Text(stringResource(R.string.theme_wallpaper_reset))
        }
    }
    Text(stringResource(if (failed) R.string.theme_wallpaper_error else R.string.theme_wallpaper_hint),
        style = MaterialTheme.typography.bodySmall, color = if (failed) MaterialTheme.colorScheme.error else TextSecondary)
}

@Composable
internal fun AlbumPicker() {
    val context = LocalContext.current.applicationContext
    val images by DesktopAlbum.images.collectAsState()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf(false) }
    fun select(uris: List<android.net.Uri>) {
        scope.launch { error = !withContext(Dispatchers.IO) { DesktopAlbum.select(context, uris) } }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) select(it)
    }
    Column {
        Text(stringResource(R.string.theme_album_info), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Row {
            TextButton(onClick = { picker.launch(arrayOf("image/*")) }) {
                Text(stringResource(R.string.theme_album_pick, images.size))
            }
            if (images.isNotEmpty()) TextButton(onClick = { select(emptyList()) }) { Text(stringResource(R.string.theme_album_clear)) }
        }
        if (error) Text(stringResource(R.string.theme_album_error), color = MaterialTheme.colorScheme.error)
    }
}

/** 360 x 150 logical preview. The same driving arrangement controls the actual desktop. */
internal class DesktopPreviewLayout(layout: CarHomeArrangement, split: Boolean) {
    val bottom = layout.dockEdge == CarDockEdge.BOTTOM
    val dockRight = layout.dockEdge == CarDockEdge.RIGHT
    private val left = if (bottom || dockRight) 0f else 36f
    private val right = if (dockRight) 324f else 360f
    val height = if (bottom) 118f else 150f
    val cardWidth = if (split) 360f * .25f else 98f * height / 150f
    val playerWidth = cardWidth * 150f / height
    val cardLeft = if (layout.mapOnRight) left + 7f else right - cardWidth - 7f
    val mapLeft = if (!split) left else if (layout.mapOnRight) cardLeft + cardWidth + 7f else left + 7f
    val mapRight = if (!split) right else if (layout.mapOnRight) right - 7f else cardLeft - 7f
}

// Effects may be simplified, but the home geometry stays the same. Use the
// same reference size for the scene picker and the preview itself.
internal fun DesktopPack.hasPreviewLayout(): Boolean =
    if (supportsPortrait) resolve(540, 960, 1f).isNotEmpty()
    else resolve(1280, 480, 1f).isNotEmpty()

/** Synthetic route and album. No live map, media session or extra virtual display. */
@Composable
internal fun DesktopPreview(source: DesktopPack, night: Boolean,
    pending: Map<String, ByteArray> = emptyMap(), compact: Boolean = false,
    scene: ThemeScene = ThemeScene.HOME) {
    val pack = remember(source) { source.forRendering() }
    val custom = remember(source) { source.hasPreviewLayout() }
    val style = pack.style
    val colors = pack.palette(night)
    val display by CarDisplayLayout.state.collectAsState()
    val layout = CarUiSettings.drivingMode.arrangement(display)
    val preview = remember(layout, pack.classicSplit) { DesktopPreviewLayout(layout, pack.classicSplit) }
    val drawings = if (custom) pack.illustrations.map { rememberDrawing(it) } else emptyList()
    val dial = remember(pack, night) { if (pack.widgets.values.any { it.gtDial }) GtDial(night) else null }
    val icons = listOf(colors.accent, Color(0xFF2DAA89), Color(0xFFEA6C50), Color(0xFF517DFF), colors.ink)
    val portrait = custom && pack.supportsPortrait
    val canvasW = if (portrait) 180 else if (custom) 400 else 360
    val canvasH = if (portrait) 320 else 150
    val wall = pack.wallpaper?.layer(night)
    val bitmap = previewWallpaper(wall, pending, if (compact) 256 else 480)
    val image = remember(bitmap) { bitmap?.asImageBitmap() }
    val frame = if (portrait) Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 194.dp) else Modifier
    Canvas(frame.fillMaxWidth().aspectRatio(canvasW.toFloat() / canvasH).clip(RoundedCornerShape(16.dp)).background(colors.background)) {
        scale(size.width / canvasW, size.height / canvasH, pivot = Offset.Zero) {
            val area = Size(canvasW.toFloat(), canvasH.toFloat())
            wall?.fill?.let { drawRect(it.brush(area, night), size = area) }
            if (image != null) {
                val ratio = maxOf(area.width / image.width, area.height / image.height)
                val w = (image.width * ratio).toInt()
                val h = (image.height * ratio).toInt()
                drawImage(image, dstOffset = IntOffset((canvasW - w) / 2, (canvasH - h) / 2), dstSize = IntSize(w, h))
            }
            if (wall != null && wall.fill == null) drawRect(if (night) Color.Black.copy(.22f) else Color.White.copy(.10f), size = area)
            if (custom) {
                if (scene == ThemeScene.MENU && previewMenu(pack, night, canvasW, canvasH)) return@scale
                pack.illustrations.forEachIndexed { i, art ->
                    val rect = art.panel.rect(canvasW, canvasH)
                    inset(rect.x.toFloat(), rect.y.toFloat(), size.width - rect.right, size.height - rect.bottom) {
                        val panel = art.panel
                        val corner = CornerRadius(panel.radius * .29f)
                        val material = panel.material?.let { PanelPaint(it, size, night, panel.radius, .29f) }
                        if (material != null) material.behind(this)
                        else if (panel.finish != PanelFinish.CLEAR) {
                            drawRoundRect(panel.panelTint(night), cornerRadius = corner)
                        }
                        drawIllustration(art, drawings[i], night)
                        if (material != null) material.rim(this)
                        else if (panel.border > 0) drawRoundRect(colors.accent.copy(.5f),
                            cornerRadius = corner, style = Stroke(panel.border * .5f))
                    }
                }
                previewWidgets(pack, night, dial, canvasW, canvasH, scene)
                return@scale
            }
            fun panel(x: Float, y: Float, w: Float, h: Float, color: Color, r: Float) {
                val corner = CornerRadius(r)
                drawRoundRect(color, Offset(x, y), Size(w, h), corner)
                if (style == DesktopStyle.CRYSTAL) drawRoundRect(
                    Brush.linearGradient(listOf(Color.White, Color(0xFFA4E3FF), Color(0xFFB298FF))),
                    Offset(x, y), Size(w, h), corner, style = Stroke(1.4f))
            }
            val inset = if (pack.classicSplit) 7f else 0f
            clipRect(preview.mapLeft, inset, preview.mapRight, preview.height - inset) {
                val routeCenter = (preview.mapLeft + preview.mapRight) / 2
                previewRoute(night, routeCenter, preview.height)
            }
            val radius = style.radius(22.dp).value * .45f
            val dockX = if (preview.dockRight) 342f else 18f
            if (preview.bottom) panel(6f, 120f, 348f, 26f, colors.dock, radius)
            else panel(dockX - 13, 6f, 26f, 138f, colors.dock, radius)
            icons.forEachIndexed { i, color ->
                val p = if (preview.bottom) Offset(80f + 50 * i, 133f) else Offset(dockX, 24f + i * 25f)
                drawCircle(color, 8f, p)
                drawCircle(Color.White, 3f, p, style = Stroke(1.5f))
            }
            panel(preview.cardLeft, 7f, preview.cardWidth, preview.height - 14f, colors.panel, radius)
            if (pack.classicSplit) {
                val grip = if (layout.mapOnRight) preview.mapLeft - 3.5f else preview.mapRight + 3.5f
                val mid = preview.height / 2f
                drawLine(colors.ink.copy(alpha = .62f), Offset(grip, mid - 9f), Offset(grip, mid + 9f),
                    1.8f, StrokeCap.Round)
            }
            translate(left = preview.cardLeft) {
                scale(preview.height / 150f, pivot = Offset.Zero) {
                    previewPlayer(style, night, preview.playerWidth, pack)
                }
            }
        }
    }
}

private fun DrawScope.previewPlayer(style: DesktopStyle, night: Boolean, w: Float, pack: DesktopPack? = null) {
    val colors = pack?.palette(night) ?: style.palette(night)
    val inset = pack?.insetCover ?: (style == DesktopStyle.MINIMAL)
    val center = w / 2
    val album = if (inset) 54f else w - 6f
    val y = if (inset) 17f else 10f
    val art = Offset(center - album / 2, y)
    val artSize = Size(album, if (inset) album else 62f)
    drawRoundRect(Brush.linearGradient(listOf(Color(0xFFFFAE75), Color(0xFFC75473), Color(0xFF38376D)),
        art, art + Offset(artSize.width, artSize.height)), art, artSize, CornerRadius(7f))
    drawCircle(Color(0x7FFFFFFF), 15f, Offset(center, 42f), style = Stroke(2f))
    drawCircle(Color.White, 4f, Offset(center, 42f))
    drawLine(colors.ink, Offset(12f, 83f), Offset(62f, 83f), 5f, StrokeCap.Round)
    drawLine(colors.muted, Offset(12f, 93f), Offset(45f, 93f), 3f, StrokeCap.Round)
    drawLine(colors.muted.copy(.3f), Offset(10f, 105f), Offset(w - 10, 105f), 2f)
    drawLine(colors.accent, Offset(10f, 105f), Offset(center, 105f), 2f)
    if (style == DesktopStyle.CRYSTAL) drawCircle(colors.accent, 12f, Offset(center, 124f))
    for (side in listOf(-1, 1)) {
        drawLine(if (style == DesktopStyle.CRYSTAL) colors.background else colors.ink,
            Offset(center + 3 * side, 119f), Offset(center + 3 * side, 129f), 3f)
        drawCircle(colors.ink, 3f, Offset(center + 28 * side, 124f))
    }
}

private fun DrawScope.previewWidgets(pack: DesktopPack, night: Boolean, instrument: GtDial?, canvasW: Int, canvasH: Int,
                                     scene: ThemeScene) {
    val colors = pack.palette(night)
    for (slot in listOf(DesktopSlot.MAP, DesktopSlot.ALBUM, DesktopSlot.CLOCK, DesktopSlot.WEATHER,
        DesktopSlot.SPEED, DesktopSlot.COMPASS, DesktopSlot.LYRICS, DesktopSlot.MUSIC, DesktopSlot.DOCK)) {
        val widget = pack.widgets[slot] ?: continue
        val rect = widget.rect(canvasW, canvasH)
        val w = rect.width.toFloat()
        val h = rect.height.toFloat()
        translate(rect.x.toFloat(), rect.y.toFloat()) {
            clipRect(0f, 0f, w, h) {
                val unit = if (pack.supportsPortrait) 1f / 3 else canvasW / 1280f
                val corner = CornerRadius(widget.radius * unit)
                val material = widget.material?.let { PanelPaint(it, Size(w, h), night, widget.radius, unit) }
                if (material != null) material.behind(this)
                else drawRoundRect(widget.panelTint(night), size = Size(w, h), cornerRadius = corner)
                if (widget.gtDial && instrument != null) {
                    instrument.draw(this, w, h, slot, if (slot == DesktopSlot.SPEED) 68 else 45, widget.font)
                } else when (slot) {
                    DesktopSlot.MAP -> previewRoute(night, w / 2f, h, w)
                    DesktopSlot.MUSIC -> if (!pack.legacy && (pack.insetCover || widget.coverLayout.independent ||
                        widget.coverLayout.wantsLyrics || scene == ThemeScene.LYRICS)) {
                        previewTrack(pack, widget, night, w, h, scene == ThemeScene.LYRICS)
                    } else if (h < 102f) {
                        val side = minOf(h * .35f, w * .25f)
                        val start = Offset(w * .08f, h * .21f)
                        drawRoundRect(Brush.linearGradient(listOf(Color(0xFFFFAD72), Color(0xFF963766)),
                            start, start + Offset(side, side)), start, Size(side, side), CornerRadius(3f))
                        val left = start.x + side + w * .05f
                        drawLine(colors.ink, Offset(left, h * .32f), Offset(w * .78f, h * .32f), 3f, StrokeCap.Round)
                        drawLine(colors.muted, Offset(left, h * .46f), Offset(w * .6f, h * .46f), 2f, StrokeCap.Round)
                        drawLine(colors.accent, Offset(w * .08f, h * .66f), Offset(w * .86f, h * .66f), 1.4f)
                        for (i in 1..3) drawCircle(colors.ink, 2f, Offset(i * w / 4f, h * .84f))
                    } else {
                        val factor = minOf(w / 109f, h / 150f)
                        translate((w - 109f * factor) / 2, (h - 150f * factor) / 2) {
                            scale(factor, pivot = Offset.Zero) { previewPlayer(pack.style, night, 109f, pack) }
                        }
                    }
                    DesktopSlot.DOCK -> if (pack.api == 3 && pack.horizontalDock) {
                        previewDock(pack, widget, night, w, h)
                    } else repeat(5) { i ->
                        val f = (i + .5f) / 5f
                        val p = if (pack.horizontalDock) Offset(w * f, h / 2) else Offset(w / 2, h * f)
                        drawCircle(listOf(colors.accent, Color(0xFF19AE81), Color(0xFFED764F),
                            Color(0xFF517DFF), colors.ink)[i], minOf(w, h) * .29f, p)
                        drawCircle(Color.White, minOf(w, h) * .10f, p)
                    }
                    DesktopSlot.ALBUM -> {
                        drawRoundRect(Brush.linearGradient(listOf(Color(0xFFFFBB84), Color(0xFF24697E)),
                            Offset.Zero, Offset(w, h)), size = Size(w, h), cornerRadius = corner)
                        drawCircle(Color.White, minOf(w,h) * .13f, Offset(w * .6f, h * .34f))
                    }
                    else -> {
                        val icons = slot == DesktopSlot.WEATHER && widget.icons
                        val dial = slot == DesktopSlot.COMPASS
                        if (dial) drawCompassDial(Offset(w / 2, h / 2), minOf(w, h) * .86f, colors.ink, colors.accent, 45)
                        if (icons) {
                            val step = w / widget.days
                            repeat(widget.days) { i ->
                                val code = when (i % 3) { 0 -> 0; 1 -> 2; else -> 61 }
                                weatherSymbol(code, night, step * (i + .5f), h * .32f, minOf(step, h) * .55f)
                            }
                        }
                        val label = when (slot) {
                            DesktopSlot.CLOCK -> "09:41"
                            DesktopSlot.SPEED -> "68"
                            DesktopSlot.COMPASS -> "45°"
                            DesktopSlot.WEATHER -> when (widget.days) {
                                3 -> "23°   25°   26°"
                                7 -> "23°  25°  26°  22°  21°  25°  24°"
                                else -> "23°C"
                            }
                            else -> "♪  HyperCar"
                        }
                        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            color = colors.ink.toArgb()
                            textSize = if (dial) minOf(w, h) * .18f else minOf(h * .5f, w / label.length) * widget.font / 100
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        drawContext.canvas.nativeCanvas.drawText(label, w / 2,
                            h * (if (icons) .79f else .5f) - (paint.ascent() + paint.descent()) / 2, paint)
                    }
                }
                if (material != null) material.rim(this)
                else if (widget.border > 0) drawRoundRect(colors.accent.copy(.5f), size = Size(w, h),
                    cornerRadius = corner, style = Stroke(widget.border * .5f))
            }
        }
    }
}

private fun DrawScope.previewRoute(night: Boolean, center: Float, height: Float, width: Float = 360f) {
    drawRect(if (night) Color(0xFF202938) else Color(0xFFDAE4E9), size = Size(width, height))
    val road = if (night) Color(0xFF3D475A) else Color.White
    val skew = height * .42f
    for (i in 0..((width + skew) / 29f).toInt())
        drawLine(road, Offset(i * 29f, 0f), Offset(i * 29f - skew, height), 3f)
    for (i in -3..(height / 25f).toInt())
        drawLine(road, Offset(0f, i * 25f), Offset(width, i * 25f + width * .18f), 3f)
    translate(left = center) {
        drawLine(if (night) Color(0xFF134469) else Color(0xFF99D5F9), Offset(35f, height + 7f), Offset(135f, 28f), 17f)
        val route = Path().apply {
            moveTo(-22f, height + 15f)
            lineTo(18f, height * .45f)
            lineTo(-38f, height * .39f)
            lineTo(-11f, -5f)
        }
        drawPath(route, Color.White, style = Stroke(8f))
        drawPath(route, Color(0xFF1673EB), style = Stroke(5f))
        drawCircle(Color.White, 10f, Offset(0f, height * .74f))
        drawCircle(Color(0xFF1673EB), 7f, Offset(0f, height * .74f))
    }
}
