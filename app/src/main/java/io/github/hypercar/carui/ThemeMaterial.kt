package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color
import org.json.JSONObject

internal data class ThemeFill(
    val type: String, val colors: List<Color>, val night: List<Color>, val opacity: Int,
    val angle: Int, val centerX: Int, val centerY: Int, val radius: Int,
)

internal data class PanelMaterial(
    val background: ThemeFill, val radius: Int, val border: ThemeFill?, val width: Float,
    val blur: Int, val refraction: Float, val angle: Int, val highlight: Float,
    val glow: Color?, val glowRadius: Int, val shadow: Int, val texture: String,
    val motion: String?, val speed: Int,
    val sweepWidth: Int = 38, val sweepIntensity: Float = .13f,
)

internal data class ThemePicture(val name: String, val sha256: String, val bytes: Int)
internal data class WallpaperLayer(val fill: ThemeFill? = null, val picture: ThemePicture? = null)
internal data class ThemeWallpaper(val day: WallpaperLayer, val night: WallpaperLayer) {
    val pictures = listOfNotNull(day.picture, night.picture).distinct().also {
        require(it.distinctBy { p -> p.name }.size == it.size)
    }
    fun layer(dark: Boolean) = if (dark) night else day
}

internal object MaterialFormat {
    private val id = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,39}")
    private val hex = Regex("#[a-fA-F0-9]{6}([a-fA-F0-9]{2})?")
    private val imageName = Regex("[a-zA-Z0-9_-]{1,48}\\.(jpg|jpeg|png|webp)")
    private fun JSONObject.only(vararg keys: String) = require(keys().asSequence().all { it in keys })
    private fun JSONObject.num(key: String, range: IntRange, fallback: Int) =
        if (has(key)) (get(key) as Int).also { require(it in range) } else fallback
    private fun JSONObject.scalar(key: String, max: Double, fallback: Float) =
        if (has(key)) (get(key) as Number).toDouble().also { require(it in 0.0..max) }.toFloat() else fallback

    private fun color(text: String): Color {
        require(hex.matches(text))
        return Color(text.substring(1, 7).toInt(16) or
            ((if (text.length == 9) text.substring(7).toInt(16) else 255) shl 24))
    }

    private fun JSONObject.palette(key: String): List<Color> {
        val array = getJSONArray(key)
        require(array.length() in 1..6)
        return List(array.length()) { color(array.get(it) as String) }
    }

    private fun fill(o: JSONObject, edge: Boolean = false): ThemeFill = with(o) {
        only("type", "color", "colors", "nightColor", "nightColors", "angle", "centerX", "centerY", "radius", "opacity", "width")
        require(edge || !has("width"))
        require(has("color") xor has("colors"))
        require(!(has("nightColor") && has("nightColors")))
        val colors = if (has("color")) listOf(color(get("color") as String)) else palette("colors")
        val night = when {
            has("nightColors") -> palette("nightColors")
            has("nightColor") -> listOf(color(get("nightColor") as String))
            else -> colors
        }
        val type = opt("type") ?: if (colors.size == 1) "solid" else "linear"
        require(colors.size == night.size && type in listOf("solid", "linear", "radial"))
        require((type == "solid") == (colors.size == 1))
        ThemeFill(type as String, colors, night, num("opacity", 0..100, 100), num("angle", 0..360, 0),
            num("centerX", 0..100, 50), num("centerY", 0..100, 50), num("radius", 1..200, 80))
    }

    fun wallpaper(o: JSONObject): ThemeWallpaper {
        o.only("day", "night")
        fun layer(item: JSONObject): WallpaperLayer {
            if (!item.has("image")) return WallpaperLayer(fill = fill(item))
            item.only("image", "sha256", "bytes")
            val name = item.get("image") as String
            val hash = item.get("sha256") as String
            require(imageName.matches(name) && Regex("[a-f0-9]{64}").matches(hash))
            val bytes = item.get("bytes") as Int
            require(bytes in 1..ThemeArchive.MAX_IMAGE)
            return WallpaperLayer(picture = ThemePicture(name, hash, bytes))
        }
        val day = layer(o.getJSONObject("day"))
        return ThemeWallpaper(day, if (o.has("night")) layer(o.getJSONObject("night")) else day)
    }

    fun parse(o: JSONObject): Map<String, PanelMaterial> {
        require(o.length() in 1..16)
        return o.keys().asSequence().associate { name ->
            require(id.matches(name))
            val item = o.getJSONObject(name)
            item.only("background", "radius", "border", "blur", "refraction", "highlight", "innerGlow",
                "shadow", "texture", "motion", "speed", "sweepWidth", "sweepIntensity")
            val rim = if (item.has("border")) item.getJSONObject("border") else null
            val shine = if (item.has("highlight")) item.getJSONObject("highlight") else null
            shine?.only("angle", "intensity")
            val glow = if (item.has("innerGlow")) item.getJSONObject("innerGlow") else null
            glow?.only("radius", "color")
            val texture = (item.opt("texture") ?: "none") as String
            require(texture in listOf("none", "grain", "brushed"))
            val motion = item.opt("motion") as String?
            require(motion == null || motion == "sweep" || motion == "pulse")
            name to PanelMaterial(fill(item.getJSONObject("background")), item.num("radius", 0..48, 20),
                rim?.let { fill(it, true) }, rim?.scalar("width", 4.0, 1f) ?: 0f,
                item.num("blur", 0..32, 0), item.scalar("refraction", 1.0, 0f),
                shine?.num("angle", 0..360, 90) ?: 90, shine?.scalar("intensity", 1.0, .25f) ?: 0f,
                glow?.let { color(it.get("color") as String) }, glow?.num("radius", 1..24, 8) ?: 0,
                item.num("shadow", 0..16, 0), texture, motion, item.num("speed", 1..4, 1),
                item.num("sweepWidth", 5..100, 38), item.scalar("sweepIntensity", 1.0, .13f))
        }
    }
}
