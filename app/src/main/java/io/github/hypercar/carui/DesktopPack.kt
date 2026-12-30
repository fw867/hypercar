package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.roundToInt

internal enum class DesktopSlot { MAP, DOCK, MUSIC, APP, CLOCK, WEATHER, ALBUM, LYRICS, COMPASS, SPEED }
internal enum class PanelFinish { GLASS, MATTE, SOLID, CLEAR }

internal data class DesktopSelection(val style: DesktopStyle = DesktopStyle.LIQUID, val pack: DesktopPack? = null,
    val photo: String? = null) {
    fun matches(candidate: DesktopPack) = if (pack != null) pack == candidate
        else candidate.id == style.id && candidate.version == 1 && candidate.style == style

    val fixed get() = pack != null && !pack.canCollapse(DesktopSlot.MUSIC) && !pack.canCollapse(DesktopSlot.APP) &&
        !pack.canCollapse(DesktopSlot.MUSIC, true) && !pack.canCollapse(DesktopSlot.APP, true)
}

/** Called inside the caster lifecycle mutex. Encoder recovery keeps the same ticket. */
internal class SessionTheme {
    private var ticket: Long? = null
    @Volatile var active = DesktopSelection()
        private set

    fun begin(connection: Long, selection: DesktopSelection) {
        if (ticket == connection) return
        active = selection
        ticket = connection
    }
}

internal data class CollapseHandle(val visible: Boolean, val box: DisplayRect?, val collapsedBox: DisplayRect?)

internal fun DisplayRect.inCanvas(w: Int, h: Int): DisplayRect {
    fun edge(value: Int, length: Int) = (value * length.toLong() / 1000).toInt()
    val l = edge(x, w)
    val t = edge(y, h)
    return DisplayRect(l, t, (edge(right, w) - l).coerceAtLeast(1), (edge(bottom, h) - t).coerceAtLeast(1))
}

internal data class DockOptions(
    val gap: Int = 0, val alignment: String = "start", val iconSpacing: Int? = null,
    val iconRadius: Int? = null, val iconFrame: Boolean = true, val iconFit: String = "crop",
    val statusWidth: Int = 0, val dividerSpacing: Int = 8, val dividerHeight: Int = 30,
    val horizontalPadding: Int = 12,
)

internal data class CoverLayout(
    val size: Int = 0, val horizontal: String = "start", val vertical: String = "center",
    val coverPosition: String = "auto", val textAlign: String = "auto",
    val trackLayout: String = "title_artist", val lyricsHeader: Boolean = false,
) {
    fun showHeader(spaceDp: Float) = lyricsHeader && spaceDp >= 112f
    fun inline(spaceDp: Float) = coverPosition == "left" || spaceDp < 68f + (size.takeIf { it > 0 } ?: 108)
    val independent get() = coverPosition == "left" || textAlign != "auto"
    val wantsLyrics get() = trackLayout != "title_artist"
    fun centered(inset: Boolean) = textAlign == "center" || textAlign == "auto" && inset && horizontal == "center"
}

// Standard-density preview of the native card. The receiver uses measured
// constraints so a larger system font can still reduce the space available.
internal object MusicCardSpace {
    fun compact(heightDp: Float) = heightDp < 328f
    fun padding(compact: Boolean) = if (compact) 8 else 18
    const val APP_ROW = 36
    const val CONTROLS = 52
    const val TIME_LINE = 14
    const val PROGRESS = 27 + TIME_LINE + 10
    fun available(heightDp: Float) =
        (heightDp - padding(compact(heightDp)) * 2 - APP_ROW - PROGRESS - CONTROLS).coerceAtLeast(0f)
}

internal data class PageOptions(
    val followSideDock: Boolean, val marginTop: Int, val marginBottom: Int, val marginRight: Int,
    val material: PanelMaterial?,
)

internal data class WidgetBox(
    val x: Int, val y: Int, val width: Int, val height: Int,
    val finish: PanelFinish, val radius: Int, val opacity: Int, val border: Int,
    val day: Color, val night: Color, val font: Int,
    val collapseHandle: CollapseHandle? = null, val days: Int = 1, val icons: Boolean = false,
    val gtDial: Boolean = false,
    val portraitBox: DisplayRect? = null,
    val material: PanelMaterial? = null,
    val buttonSize: Int = 60,
    val dockOptions: DockOptions = DockOptions(),
    val coverLayout: CoverLayout = CoverLayout(),
) {
    val bounds get() = DisplayRect(x, y, width, height)
    fun bounds(portrait: Boolean) = if (portrait && portraitBox != null) portraitBox else bounds
    fun rect(w: Int, h: Int) = bounds(h > w).inCanvas(w, h)
}

internal data class DesktopPack(
    val id: String, val name: String, val author: String, val version: Int,
    val description: String, val style: DesktopStyle,
    val widgets: Map<DesktopSlot, WidgetBox> = emptyMap(),
    val horizontalDock: Boolean = false, val insetCover: Boolean = style == DesktopStyle.MINIMAL,
    val dayAccent: Color = style.day.accent, val nightAccent: Color = style.night.accent,
    val illustrations: List<ThemeIllustration> = emptyList(),
    val wallpaper: ThemeWallpaper? = null,
    val sideDock: WidgetBox? = null,
    val page: PageOptions? = null, val api: Int = 1,
) {
    val legacy get() = api < 3
    val supportsPortrait get() = widgets[DesktopSlot.MAP]?.portraitBox != null
    // A native split has no fixed coordinates. Keep API 1 catalogs readable by older clients.
    // The id selects geometry only, never the theme's source or import permissions.
    val classicSplit get() = widgets.isEmpty() && (id == "classic_split" || id.startsWith("photo_classic_split_"))
    internal val simplifyHome = ThemeRenderBudget.exceeds(widgets, illustrations)
    internal val simplifySidebar = sideDock != null &&
        ThemeRenderBudget.exceeds(mapOf(DesktopSlot.DOCK to sideDock), emptyList(), page)
    val simplifiedEffects get() = simplifyHome || simplifySidebar

    fun canCollapse(slot: DesktopSlot, portrait: Boolean = false): Boolean {
        if (slot != DesktopSlot.MUSIC && slot != DesktopSlot.APP) return false
        val pane = widgets[slot] ?: return !classicSplit
        return pane.collapseHandle?.visible ?:
            (pane.bounds(portrait).intersect(widgets.getValue(DesktopSlot.MAP).bounds(portrait)) != null)
    }

    fun palette(dark: Boolean): DesktopPalette {
        val base = style.palette(dark)
        val accent = if (dark) nightAccent else dayAccent
        return if (accent == base.accent) base else base.copy(accent = accent, dockAccent = accent)
    }

    // Keep the standard host layout for legacy themes and tiny receivers. One conversion
    // from normalized coordinates into the actual safe rectangle feeds rendering and input.
    fun resolve(w: Int, h: Int, density: Float): Map<DesktopSlot, DisplayRect> {
        if (widgets.isEmpty() || w <= 0 || h <= 0 || !density.isFinite() || density <= 0) return emptyMap()
        val boxes = widgets.mapValues { it.value.rect(w, h) }
        fun fits(slot: DesktopSlot, width: Int, height: Int): Boolean {
            val rect = boxes.getValue(slot)
            return rect.width >= width * density && rect.height >= height * density
        }
        val button = widgets.getValue(DesktopSlot.DOCK).buttonSize
        if (!fits(DesktopSlot.MUSIC, 210, 212) ||
            !fits(DesktopSlot.APP, 200, 164) ||
            !fits(DesktopSlot.DOCK, if (horizontalDock) 240 else maxOf(86, button),
                if (horizontalDock) maxOf(68, button) else 200)) return emptyMap()
        val dock = boxes.getValue(DesktopSlot.DOCK)
        // Only the map can be a full-bleed background behind the Dock.
        if (boxes.any { (slot, rect) ->
            slot != DesktopSlot.DOCK && slot != DesktopSlot.MAP && dock.intersect(rect) != null
        }) return emptyMap()
        for (pane in listOf(DesktopSlot.MUSIC, DesktopSlot.APP)) {
            if (boxes.usableMap(density, pane) == null) return emptyMap()
        }
        return boxes
    }
}

internal data class ThemeListing(val pack: DesktopPack, val size: Int, val digest: String) {
    fun verify(bytes: ByteArray): DesktopPack {
        require(bytes.size == size && ThemeFormat.hash(bytes) == digest)
        return ThemeFormat.parse(bytes).also { require(it == pack) }
    }
}

internal object ThemeFormat {
    const val MAX_PACK = 32768
    const val MAX_INDEX = 512 * 1024
    private val identifier = Regex("[a-z][a-z0-9_-]{0,39}")
    private val rgb = Regex("#[a-fA-F0-9]{6}")
    private val digest = Regex("[a-f0-9]{64}")
    private val header = setOf("api", "id", "name", "author", "version", "description", "style",
        "widgets", "horizontalDock", "insetCover", "dayAccent", "nightAccent", "illustrations")
    private val fields = setOf("box", "portraitBox", "finish", "radius", "opacity", "border", "day", "night", "font")
    private val dockFields = fields + setOf("buttonSize", "iconSpacing", "iconRadius", "iconFrame", "iconFit")
    private val mandatory = setOf(DesktopSlot.MAP, DesktopSlot.MUSIC, DesktopSlot.DOCK, DesktopSlot.APP)

    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun JSONObject.only(allowed: Set<String>) = require(keys().asSequence().all { it in allowed })
    private fun JSONObject.text(key: String, limit: Int) = (get(key) as String).also { value ->
        require(value.isNotBlank() && value.length <= limit && value.none {
            it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
        })
    }
    private fun JSONObject.number(key: String, range: IntRange, default: Int? = null) =
        (if (!has(key) && default != null) default else get(key) as Int).also { require(it in range) }
    private fun JSONObject.flag(key: String, default: Boolean) = if (has(key)) get(key) as Boolean else default
    private fun JSONObject.color(key: String, fallback: Color, light: Boolean?): Color {
        if (!has(key)) return fallback
        val raw = text(key, 7)
        require(rgb.matches(raw))
        return Color(raw.drop(1).toInt(16) or (0xff shl 24)).also {
            if (light != null) require(if (light) it.luminance() >= .48f else it.luminance() <= .17f)
        }
    }

    private fun JSONObject.rect(key: String): DisplayRect {
        val bounds = getJSONArray(key)
        require(bounds.length() == 4)
        val (x, y, w, h) = List(4) { bounds.get(it) as Int }
        require(x in 0..999 && y in 0..999 && w in 1..(1000 - x) && h in 1..(1000 - y))
        return DisplayRect(x, y, w, h)
    }

    private fun widget(o: JSONObject, slot: DesktopSlot?, materials: Map<String, PanelMaterial>,
                       sidebar: Boolean = false, enhanced: Boolean = false): WidgetBox {
        val musicExtras = if (enhanced) setOf("coverPosition", "textAlign", "trackLayout", "lyricsHeader") else emptySet()
        val dockExtras = if (enhanced) setOf("dividerSpacing", "dividerHeight", "horizontalPadding") else emptySet()
        val allowed = when (slot) {
            DesktopSlot.APP -> fields + "collapseHandle"
            DesktopSlot.MUSIC -> fields + musicExtras + setOf("collapseHandle", "coverSize", "contentAlign", "contentVertical")
            DesktopSlot.WEATHER -> fields + setOf("days", "icons")
            DesktopSlot.SPEED, DesktopSlot.COMPASS -> fields + "dial"
            DesktopSlot.DOCK -> if (sidebar) dockFields - "font" + setOf("gap", "alignment") else dockFields + "statusWidth" + dockExtras
            null -> fields - "font"
            else -> fields
        }
        val material = if (o.has("material")) materials.getValue(o.text("material", 40)) else null
        o.only(if (material == null) allowed else
            (allowed - setOf("finish", "border", "opacity", "day", "night")) + "material")
        val (x, y, w, h) = o.rect("box")
        val handle = if (!o.has("collapseHandle")) null else o.getJSONObject("collapseHandle").run {
            only(setOf("visible", "box", "collapsedBox"))
            CollapseHandle(flag("visible", true), if (has("box")) rect("box") else null,
                if (has("collapsedBox")) rect("collapsedBox") else null)
        }
        val days = o.number("days", 1..7, 1).also { require(it == 1 || it == 3 || it == 7) }
        val gtDial = o.has("dial") && o.text("dial", 8).also { require(it == "standard" || it == "gt") } == "gt"
        val finish = if (o.has("finish")) PanelFinish.valueOf(o.text("finish", 10).uppercase()) else PanelFinish.GLASS
        val radius = o.number("radius", 0..48, material?.radius ?: if (slot == DesktopSlot.MAP) 0 else 20)
        return WidgetBox(x, y, w, h, finish, radius, o.number("opacity", 0..100, 86),
            o.number("border", 0..4, 1), o.color("day", Color(0xFFF4F8FF), true),
            o.color("night", Color(0xFF101926), false), o.number("font", 70..150, 100), handle, days, o.flag("icons", false), gtDial,
            if (o.has("portraitBox")) o.rect("portraitBox") else null, material,
            o.number("buttonSize", 48..88, 60),
            DockOptions(o.number("gap", 0..96, 0),
                o.choice("alignment", "start", "center", "end", "evenly"),
                if (o.has("iconSpacing")) o.number("iconSpacing", 0..36) else null,
                if (o.has("iconRadius")) o.number("iconRadius", 0..36) else null,
                o.flag("iconFrame", true), o.choice("iconFit", "crop", "fit"),
                o.number("statusWidth", 0..320, 0), o.number("dividerSpacing", 0..24, 8),
                o.number("dividerHeight", 0..64, 30), o.number("horizontalPadding", 0..24, 12)),
            CoverLayout(o.number("coverSize", 0..160, 0), o.choice("contentAlign", "start", "center"),
                o.choice("contentVertical", "center", "top", "bottom"),
                o.choice("coverPosition", "auto", "left"), o.choice("textAlign", "auto", "start", "center"),
                o.choice("trackLayout", "title_artist", "title_lyrics", "lyrics_title"), o.flag("lyricsHeader", false)))
    }

    private fun JSONObject.choice(key: String, default: String, vararg alternatives: String) =
        if (!has(key)) default else text(key, 16).also { require(it == default || it in alternatives) }

    private fun illustrations(o: JSONObject, widgets: Map<DesktopSlot, WidgetBox>,
        materials: Map<String, PanelMaterial>): List<ThemeIllustration> {
        if (!o.has("illustrations")) return emptyList()
        val list = o.getJSONArray("illustrations")
        require(widgets.isNotEmpty() && list.length() in 1..4)
        var budget = 512
        return List(list.length()) { i ->
            val art = list.getJSONObject(i)
            art.only(setOf("panel", "viewBox", "layers"))
            val panel = widget(art.getJSONObject("panel"), null, materials)
            require(panel.portraitBox == null || widgets.getValue(DesktopSlot.MAP).portraitBox != null)
            for (slot in listOf(DesktopSlot.MAP, DesktopSlot.DOCK)) {
                require(panel.bounds.intersect(widgets.getValue(slot).bounds) == null)
                require(panel.bounds(true).intersect(widgets.getValue(slot).bounds(true)) == null)
            }
            val view = art.getJSONArray("viewBox")
            require(view.length() == 2)
            val (w, h) = List(2) { (view.get(it) as Int).also { n -> require(n in 1..2048) } }
            val layers = art.getJSONArray("layers")
            require(layers.length() in 1..48)
            ThemeIllustration(panel, w, h, List(layers.length()) { j ->
                val layer = layers.getJSONObject(j)
                layer.only(setOf("day", "night", "path"))
                require(layer.has("day"))
                val day = layer.color("day", Color.Transparent, null)
                val commands = parseDrawing(layer.text("path", 4096), w, h)
                budget -= commands.size
                require(budget >= 0)
                DrawingLayer(day, layer.color("night", day, null), commands)
            })
        }
    }

    private fun pack(o: JSONObject): DesktopPack {
        val api = o.number("api", 1..3)
        val extensions = setOf("materials", "wallpaper", "sideDock")
        o.only(when (api) {
            1 -> header
            2 -> header + extensions
            else -> header + extensions + "page"
        })
        if (api == 2) require(extensions.any(o::has))


        val materials = if (o.has("materials")) MaterialFormat.parse(o.getJSONObject("materials")) else emptyMap()
        val wallpaper = if (o.has("wallpaper")) MaterialFormat.wallpaper(o.getJSONObject("wallpaper")) else null
        val style = DesktopStyle.entries.first { it.id == o.text("style", 16) }
        val widgets = if (!o.has("widgets")) emptyMap() else {
            val obj = o.getJSONObject("widgets")
            obj.keys().asSequence().associate { key ->
                val slot = DesktopSlot.entries.first { it.name.lowercase() == key }
                slot to widget(obj.getJSONObject(key), slot, materials, enhanced = api == 3)
            }.also { require(it.keys.containsAll(mandatory)) }
        }
        val art = illustrations(o, widgets, materials)
        val sideDock = if (o.has("sideDock")) {
            require(widgets.isNotEmpty())
            widget(o.getJSONObject("sideDock"), DesktopSlot.DOCK, materials, sidebar = true)
        } else null
        val page = if (o.has("page")) {
            require(sideDock != null)
            val p = o.getJSONObject("page")
            p.only(setOf("followSideDock", "marginTop", "marginBottom", "marginRight", "material"))
            PageOptions(p.flag("followSideDock", true), p.number("marginTop", 0..150, 0),
                p.number("marginBottom", 0..150, 0), p.number("marginRight", 0..150, 0),
                if (p.has("material")) materials.getValue(p.text("material", 40)) else null)
        } else null
        val homePanels = widgets.values + art.map { it.panel }
        // The sidebar replaces the desktop, so it never runs concurrently with home effects.
        require(homePanels.count { it.material?.motion != null } <= 3)
        val panels = homePanels + listOfNotNull(sideDock)
        if (panels.any { it.portraitBox != null }) {
            require(mandatory.all { widgets.getValue(it).portraitBox != null })
        }
        require(materials.values.all { m -> page?.material === m || panels.any { it.material === m } })
        return DesktopPack(o.text("id", 40).also { require(identifier.matches(it)) },
            o.text("name", 32), o.text("author", 48), o.number("version", 1..999999),
            o.text("description", 180), style, widgets, o.flag("horizontalDock", false),
            o.flag("insetCover", style == DesktopStyle.MINIMAL),
            o.color("dayAccent", style.day.accent, false), o.color("nightAccent", style.night.accent, true),
            art, wallpaper, sideDock, page, api)
    }

    private fun document(bytes: ByteArray): JSONObject {
        require(bytes.size in 1..MAX_PACK)
        return readThemeJson(bytes)
    }

    // Migration only needs the reserved ID, even if an old widget has
    // since been retired. Never evaluate old materials or read their assets.
    data class SavedSelection(val id: String, val pack: DesktopPack?)

    fun savedSelection(bytes: ByteArray): SavedSelection {
        val obj = document(bytes)
        val api = obj.number("api", 1..3)
        val id = obj.text("id", 40).also { require(identifier.matches(it)) }
        return SavedSelection(id, if (api == 3) pack(obj) else null)
    }

    fun parse(bytes: ByteArray): DesktopPack {
        val obj = document(bytes)
        return try {
            pack(obj)
        } catch (error: Exception) {
            if ((obj.opt("api") as? Int ?: 0) in 1..2) throw LegacyThemeFormat()
            throw error
        }
    }

    fun catalog(bytes: ByteArray): List<ThemeListing> {
        require(bytes.size in 1..MAX_INDEX)
        val root = readThemeJson(bytes, catalog = true)
        root.only(setOf("api", "themes"))
        root.number("api", 1..1)
        val list = root.getJSONArray("themes")
        require(list.length() in 1..128)
        return List(list.length()) { index ->
            val entry = list.getJSONObject(index)
            entry.only(setOf("preview", "size", "sha256"))
            val preview = pack(entry.getJSONObject("preview"))
            require(preview.pictures.isEmpty())
            ThemeListing(preview, entry.number("size", 1..MAX_PACK),
                entry.text("sha256", 64).also { require(digest.matches(it)) })
        }.also { items -> require(items.distinctBy { it.pack.id }.size == items.size) }
    }
}

/** Fit with uniform scale. TextureView stays at the same physical buffer size for the session. */
internal data class MapFit(val scale: Float, val x: Int, val y: Int) {
    companion object {
        fun inside(sourceW: Int, sourceH: Int, viewport: DisplayRect): MapFit {
            val fit = inside(sourceW, sourceH, viewport.width, viewport.height)
            return fit.copy(x = viewport.x + fit.x, y = viewport.y + fit.y)
        }

        fun inside(sourceW: Int, sourceH: Int, w: Int, h: Int): MapFit {
            val scale = minOf(w.toFloat() / sourceW, h.toFloat() / sourceH)
            return MapFit(scale, ((w - sourceW * scale) / 2).roundToInt(), ((h - sourceH * scale) / 2).roundToInt())
        }
    }
}
