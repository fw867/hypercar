package io.github.hypercar.carui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle as LabelStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import java.time.Instant
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
private fun sky(code: Int) = carString(when (code) {
    0, 1 -> R.string.theme_clear_sky
    2, 3 -> R.string.theme_clouds
    45, 48 -> R.string.theme_fog
    in 71..77, 85, 86 -> R.string.theme_snow
    95, 96, 99 -> R.string.theme_thunder
    else -> R.string.theme_rain
})

internal fun DrawScope.weatherSymbol(code: Int, night: Boolean, x: Float, y: Float, diameter: Float) {
    val sun = if (night) Color(0xFFFFD568) else Color(0xFFEC880B)
    val cloud = if (night) Color(0xFFCCDFEF) else Color(0xFF496B8F)
    val rain = if (night) Color(0xFF6ACFFF) else Color(0xFF1561B2)
    translate(x, y) {
        scale(diameter / 32f, pivot = Offset.Zero) {
            if (code in 0..2) {
                val center = if (code == 0) Offset.Zero else Offset(-5f, -5f)
                val r = if (code == 0) 8f else 5f
                drawCircle(sun, r, center)
                for (i in 0..7) {
                    val dir = Offset(sunX[i], sunX[(i + 6) % 8])
                    drawLine(sun, center + dir * (r + 3), center + dir * (r + 5), 2f, StrokeCap.Round)
                }
            }
            if (code == 0) return@scale
            val base = if (code <= 3) 5f else -1f
            drawCircle(cloud, 7.5f, Offset(1f, base - 4))
            drawLine(cloud, Offset(-9f, base), Offset(9f, base), 11f, StrokeCap.Round)
            when (code) {
                in 1..3 -> Unit
                45, 48 -> for (v in listOf(8f, 12f))
                    drawLine(cloud, Offset(-10f, v), Offset(10f, v), 2f, StrokeCap.Round)
                in 71..77, 85, 86 -> for (u in -7..7 step 7)
                    drawCircle(rain, 2f, Offset(u.toFloat(), if (u == 0) 13f else 9f))
                95, 96, 99 -> {
                    drawLine(sun, Offset(1f, 5f), Offset(-3f, 10f), 3f)
                    drawLine(sun, Offset(-4f, 10f), Offset(4f, 10f), 3f)
                    drawLine(sun, Offset(3f, 10f), Offset(-1f, 15f), 3f)
                }
                else -> for (u in -7..7 step 7)
                    drawLine(rain, Offset(u + 1f, 8f), Offset(u - 1f, 13f), 2.5f, StrokeCap.Round)
            }
        }
    }
}

private val sunX = floatArrayOf(1f, .707f, 0f, -.707f, -1f, -.707f, 0f, .707f)

@Composable
private fun IconForecast(daily: List<ForecastDay>, days: Int, scale: Float) {
    val night = CarDark
    val halo = Shadow(if (night) Color.Black else Color.White, blurRadius = 4f)
    BoxWithConstraints(Modifier.fillMaxSize().padding(end = 16.dp), contentAlignment = Alignment.Center) {
        val w = maxWidth.value / days
        val h = maxHeight.value
        val font = minOf(16f * scale, h * .22f, w / 5.2f)
        val icon = minOf(h * .42f, 38f, w * .78f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            daily.forEachIndexed { index, day ->
                val label = if (index == 0) carString(R.string.theme_today)
                    else day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
                val condition = sky(day.code)
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    val style = LabelStyle(color = CarInk, fontSize = font.sp, lineHeight = (font * 1.2f).sp,
                        fontWeight = FontWeight.Medium, shadow = halo)
                    Text(label, style = style, maxLines = 1)
                    Canvas(Modifier.size(icon.dp).semantics { contentDescription = condition }) {
                        weatherSymbol(day.code, night, center.x, center.y, size.minDimension)
                    }
                    val range = "${day.low}°/${day.high}°"
                    Text(range, style = style.copy(fontSize = minOf(font, w / (.62f * range.length)).sp), maxLines = 1)
                }
            }
        }
    }
}

internal fun WidgetBox.showIcons(width: Float, height: Float) = icons && width >= days * 36 + 16 && height >= 36

@Composable
internal fun ForecastWidget(look: WidgetBox) {
    val days = look.days
    val font = look.font
    val context = LocalContext.current.applicationContext
    val choice by ThemeWeather.choice.collectAsStateWithLifecycle()
    val forecast by ThemeWeather.forecast.collectAsStateWithLifecycle()
    val sample by DesktopWeather.current.collectAsStateWithLifecycle()
    val now by produceState(Instant.now(), choice, forecast, sample) {
        while (true) {
            value = Instant.now()
            delay(60_000)
        }
    }
    LaunchedEffect(choice) {
        if (choice != WeatherChoice.Off) while (true) {
            ThemeWeather.refresh(context)
            delay(ThemeWeather.nextRefreshDelay())
        }
    }
    val data = forecast
    val daily = data?.days(days, now).orEmpty()
    BoxWithConstraints(Modifier.fillMaxSize().padding(3.dp), contentAlignment = Alignment.Center) {
        val w = maxWidth.value
        val h = maxHeight.value
        val scale = font / 100f
        if (data == null || daily.isEmpty() || choice == WeatherChoice.Off) {
            val value = sample?.takeIf { choice == WeatherChoice.Off && now.toEpochMilli() - it.posted in 0..3_600_000 }
            Text(value?.let { "${it.temperature}°C" } ?: "—°C", color = CarInk,
                fontSize = (minOf(32f, w / 3.6f, h * .46f) * scale).sp, maxLines = 1)
        } else {
            val today = daily.first()
            val temp = data.current(now)
            val city = data.city.ifBlank { carString(R.string.theme_nearby) }
            val multi = days > 1 && w >= days * 56 && h >= 90
            var credits by remember { mutableStateOf(false) }
            LaunchedEffect(credits) {
                if (credits) {
                    delay(6000)
                    credits = false
                }
            }
            if (credits) {
                Column(Modifier.fillMaxSize().clickable { credits = false },
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("open-meteo.com", color = CarInk, fontSize = minOf(16f, w / 9).sp, maxLines = 1)
                    Text("CC BY 4.0", color = CarMuted, fontSize = minOf(13f, w / 10).sp, maxLines = 1)
                }
                return@BoxWithConstraints
            }
            if (look.showIcons(w, h)) {
                IconForecast(daily, days, scale)
            } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val text = if (temp == null) "${today.low}° / ${today.high}°" else "$temp°C"
                val headlineSize = (minOf(24f, (w - 20).coerceAtLeast(1f) / 7, h * .31f) * scale).sp
                Row(Modifier.fillMaxWidth().padding(end = 18.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center) {
                    if (h >= 42 && temp != null) Text(city, Modifier.weight(1f, fill = false).padding(end = 4.dp),
                        color = CarInk, overflow = TextOverflow.Ellipsis, fontSize = headlineSize, maxLines = 1)
                    Text(text, color = CarInk, fontWeight = FontWeight.SemiBold, fontSize = headlineSize, maxLines = 1)
                }
                if (multi) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        val size = (minOf(17f, w / days / 5, h * .16f) * scale).sp
                        daily.forEachIndexed { index, day ->
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(if (index == 0) carString(R.string.theme_today)
                                    else day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                                    color = CarMuted, fontSize = size, maxLines = 1)
                                Text(sky(day.code), color = CarInk, fontSize = size, maxLines = 1)
                                Text("${day.low}°/${day.high}°", color = CarInk, fontSize = size, maxLines = 1)
                                if (h > 128 && day.rainPercent != null)
                                    Text("${day.rainPercent}%", color = CarMuted, fontSize = size, maxLines = 1)
                            }
                        }
                    }
                } else if (h >= 42) {
                    val condition = sky(if (temp == null) today.code else data.code)
                    val detail = if (temp == null) condition else "$condition  ${today.low}°/${today.high}°"
                    Text(detail, color = CarMuted, fontSize = (minOf(17f, w / 8, h * .24f) * scale).sp, maxLines = 1)
                }
            }
            Box(Modifier.align(Alignment.TopEnd).size(32.dp).clickable(
                onClickLabel = "Open-Meteo · https://open-meteo.com/") { credits = true },
                contentAlignment = Alignment.TopEnd) {
                Icon(Icons.Outlined.Info, "Open-Meteo · CC BY 4.0", tint = CarMuted,
                    modifier = Modifier.padding(2.dp).size(14.dp))
            }
        }
    }
}
