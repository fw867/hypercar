package io.github.hypercar.ui.components

import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.ElectricScooter
import androidx.compose.material.icons.rounded.TwoWheeler
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.HeadUnitPicker
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.LocalAppPalette
import java.util.Locale

/** Local vector badges: shared by settings and home, with a fallback for future remote profiles. */
@Composable
fun CarBrandBadge(badgeKey: String, label: String, modifier: Modifier = Modifier, size: Dp = 44.dp, framed: Boolean = true) {
    val identity = badgeKey.lowercase(Locale.ROOT)
    val brand = when {
        badgeKey == ElectricVehicleProfile.Yadea.id -> "Yadea"
        "bmw" in identity || "宝马" in identity -> "BMW"
        "mercedes" in identity || "奔驰" in identity -> "Mercedes-Benz"
        "audi" in identity || "奥迪" in identity -> "Audi"
        "volkswagen" in identity || "大众" in identity -> "Volkswagen"
        "citroen" in identity || "citroën" in identity || "雪铁龙" in identity -> "Citroën"
        "toyota" in identity || "丰田" in identity -> "Toyota"
        "lincoln" in identity || "林肯" in identity -> "Lincoln"
        "honda" in identity || "本田" in identity -> "Honda"
        "hyundai" in identity || "现代" in identity -> "Hyundai"
        "cadillac" in identity || "凯迪拉克" in identity -> "Cadillac"
        "chery" in identity || "奇瑞" in identity -> "Chery"
        "lantonda" in identity || "联安通达" in identity -> "Lantonda"
        "winplay" in identity || "diplay" in identity -> "desktop"
        else -> "generic"
    }
    val icon = when {
        badgeKey == HeadUnitPicker.BROWSER_BADGE -> ImageVector.vectorResource(R.drawable.ic_browser_projection)
        badgeKey == HeadUnitPicker.ELECTRIC_VEHICLE_GROUP -> Icons.Rounded.ElectricScooter
        badgeKey == HeadUnitProfiles.MOTORCYCLE_ID -> Icons.Rounded.TwoWheeler
        brand == "desktop" -> Icons.Rounded.DesktopWindows
        brand == "generic" -> Icons.Rounded.DirectionsCar
        else -> null
    }
    val dark = LocalAppPalette.current.dark
    val frame = if (framed) Modifier.background(
        if (icon != null) SurfaceInset else Color(0xFF17202C), RoundedCornerShape(12.dp))
        .border(1.dp, StrokeGlass.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
        .padding(if (brand == "Lantonda") 3.dp else 6.dp) else Modifier
    val description = if (icon != null) label else stringResource(
        R.string.phone_brand_logo, if (brand == "Yadea") stringResource(R.string.phone_brand_yadea) else brand,
    )
    Box(
        modifier.size(size).then(frame).semantics {
            contentDescription = description
        },
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            Icon(icon,
                contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(size * 0.54f))
        } else if (brand == "BMW") {
            Image(painterResource(if (framed || dark) R.drawable.ic_brand_bmw_light else R.drawable.ic_brand_bmw),
                contentDescription = null, modifier = Modifier.size(size))
        } else if (brand == "Yadea") {
            Image(painterResource(R.drawable.ic_brand_yadea), contentDescription = null,
                modifier = Modifier.size(size * 0.68f))
        } else if (brand == "Cadillac") {
            Image(painterResource(R.drawable.ic_brand_cadillac), contentDescription = null,
                modifier = Modifier.size(size * 0.78f),
                colorFilter = ColorFilter.tint(if (framed || dark) Color.White else Color.Black))
        } else if (brand == "Chery") {
            Image(painterResource(R.drawable.ic_brand_chery), contentDescription = null,
                modifier = Modifier.size(size * 0.86f),
                colorFilter = ColorFilter.tint(if (framed || dark) Color.White else Color.Black))
        } else if (brand == "Lantonda") {
            Image(painterResource(R.drawable.ic_brand_lantonda), contentDescription = null,
                modifier = Modifier.size(size),
                colorFilter = if (framed || dark) ColorFilter.tint(Color(0xFF9FCFFF)) else null)
        } else {
            Canvas(Modifier.size(size)) {
                val chrome = if (framed || dark) listOf(Color(0xFFF9FAFC), Color(0xFF8E9AA9), Color(0xFFE6EBF2))
                    else listOf(Color(0xFF263748), Color(0xFF7B8D9D), Color(0xFF33485C))
                val silver = Brush.linearGradient(chrome, Offset.Zero, Offset(64f, 64f))
                withTransform({ scale(this@Canvas.size.width / 64f, this@Canvas.size.height / 64f, Offset.Zero) }) {
                    when (brand) {
                        "Mercedes-Benz" -> {
                            drawCircle(silver, 28f, Offset(32f, 32f), style = Stroke(3f))
                            listOf(Offset(32f, 5f), Offset(8.6f, 45.5f), Offset(55.4f, 45.5f)).forEach { tip ->
                                val dx = tip.x - 32f; val dy = tip.y - 32f
                                val blade = Path().apply {
                                    moveTo(tip.x, tip.y); lineTo(32f - dy * 0.095f, 32f + dx * 0.095f)
                                    lineTo(32f - dx * 0.12f, 32f - dy * 0.12f)
                                    lineTo(32f + dy * 0.095f, 32f - dx * 0.095f); close()
                                }
                                drawPath(blade, silver)
                            }
                        }
                        "Audi" -> {
                            for (x in listOf(12.5f, 25.5f, 38.5f, 51.5f)) {
                                drawCircle(Color(0xFF182331), 10.4f, Offset(x, 32f), style = Stroke(4f))
                                drawCircle(silver, 10.4f, Offset(x, 32f), style = Stroke(2.6f))
                            }
                        }
                        "Volkswagen" -> {
                            drawCircle(silver, 28f, Offset(32f, 32f), style = Stroke(3f))
                            val v = Path().apply { moveTo(20f, 10f); lineTo(32f, 32f); lineTo(44f, 10f) }
                            val w = Path().apply { moveTo(9f, 22f); lineTo(23f, 51f); lineTo(32f, 36f); lineTo(41f, 51f); lineTo(55f, 22f) }
                            drawPath(v, silver, style = Stroke(3.8f, cap = StrokeCap.Round))
                            drawPath(w, silver, style = Stroke(3.8f, cap = StrokeCap.Round))
                        }
                        "Citroën" -> {
                            val oval = Path().apply { addOval(Rect(9f, 3f, 55f, 61f)) }
                            clipPath(oval) {
                                for (offset in listOf(0f, 12f)) {
                                    val chevron = Path().apply {
                                        moveTo(4f, 34f + offset)
                                        lineTo(32f, 15f + offset)
                                        lineTo(60f, 34f + offset)
                                        lineTo(60f, 41f + offset)
                                        lineTo(32f, 22f + offset)
                                        lineTo(4f, 41f + offset)
                                        close()
                                    }
                                    drawPath(chevron, silver)
                                }
                            }
                            drawOval(silver, Offset(10.5f, 4.5f), Size(43f, 55f), style = Stroke(3f))
                        }
                        "Toyota" -> {
                            val stroke = Stroke(2.8f)
                            drawOval(silver, Offset(4f, 14f), Size(56f, 36f), style = stroke)
                            drawOval(silver, Offset(23f, 14f), Size(18f, 36f), style = stroke)
                            drawOval(silver, Offset(10f, 14f), Size(44f, 19f), style = stroke)
                        }
                        "Lincoln" -> {
                            val outline = Path().apply {
                                moveTo(23f, 13f)
                                quadraticTo(32f, 10f, 41f, 13f)
                                quadraticTo(45f, 32f, 41f, 51f)
                                quadraticTo(32f, 54f, 23f, 51f)
                                quadraticTo(19f, 32f, 23f, 13f)
                                close()
                            }
                            drawPath(outline, silver, style = Stroke(2.5f))
                            val compass = Path().apply {
                                moveTo(32f, 3f)
                                lineTo(34.6f, 29.1f)
                                lineTo(50f, 32f)
                                lineTo(34.6f, 34.9f)
                                lineTo(32f, 61f)
                                lineTo(29.4f, 34.9f)
                                lineTo(14f, 32f)
                                lineTo(29.4f, 29.1f)
                                close()
                            }
                            drawPath(compass, silver)
                        }
                        "Honda" -> {
                            val outline = Path().apply {
                                moveTo(14f, 12f)
                                quadraticTo(32f, 9f, 50f, 12f)
                                quadraticTo(58f, 13f, 57f, 24f)
                                lineTo(54f, 44f)
                                quadraticTo(53f, 51f, 46f, 52f)
                                quadraticTo(32f, 54f, 18f, 52f)
                                quadraticTo(11f, 51f, 10f, 44f)
                                lineTo(7f, 24f)
                                quadraticTo(6f, 13f, 14f, 12f)
                                close()
                            }
                            val h = Path().apply {
                                moveTo(15f, 17f)
                                lineTo(23f, 17f)
                                lineTo(26f, 30f)
                                quadraticTo(32f, 31f, 38f, 30f)
                                lineTo(41f, 17f)
                                lineTo(49f, 17f)
                                lineTo(44f, 47f)
                                lineTo(37f, 47f)
                                lineTo(36f, 38f)
                                quadraticTo(32f, 37f, 28f, 38f)
                                lineTo(27f, 47f)
                                lineTo(20f, 47f)
                                close()
                            }
                            drawPath(outline, silver, style = Stroke(2.5f))
                            drawPath(h, silver)
                        }
                        "Hyundai" -> {
                            val oval = Path().apply { addOval(Rect(4f, 14f, 60f, 50f)) }
                            clipPath(oval) {
                                // Iconic slanted italic H inside horizontal oval (180-degree symmetric).
                                val h = Path().apply {
                                    moveTo(23.5f, 13f)
                                    lineTo(31f, 13f)
                                    quadraticTo(27.5f, 22f, 26f, 28.5f)
                                    quadraticTo(33.5f, 27.5f, 40.5f, 22f)
                                    lineTo(44.5f, 13f)
                                    lineTo(52f, 13f)
                                    quadraticTo(45f, 32f, 40.5f, 51f)
                                    lineTo(33f, 51f)
                                    quadraticTo(36.5f, 42f, 38f, 35.5f)
                                    quadraticTo(30.5f, 36.5f, 23.5f, 42f)
                                    lineTo(19.5f, 51f)
                                    lineTo(12f, 51f)
                                    quadraticTo(19f, 32f, 23.5f, 13f)
                                    close()
                                }
                                drawPath(h, silver)
                            }
                            drawOval(silver, Offset(4f, 14f), Size(56f, 36f), style = Stroke(3f))
                        }
                    }
                }
            }
        }
    }
}
