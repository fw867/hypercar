package io.github.hypercar.ui.screens

import android.Manifest
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import io.github.hypercar.carui.ThemeWeather
import io.github.hypercar.carui.WeatherChoice
import io.github.hypercar.carui.WeatherCity
import io.github.hypercar.ui.theme.TextPrimary
import kotlinx.coroutines.ensureActive
import java.time.Instant

@Composable
internal fun WeatherSettings() {
    val context = LocalContext.current.applicationContext
    val selected by ThemeWeather.choice.collectAsStateWithLifecycle()
    val data by ThemeWeather.forecast.collectAsStateWithLifecycle()
    val city = data?.city?.takeIf { it.isNotBlank() }
    val label = when (val source = selected) {
        WeatherChoice.Off -> stringResource(R.string.theme_no_weather)
        WeatherChoice.Follow -> listOfNotNull(stringResource(R.string.theme_follow), city).joinToString(" · ")
        is WeatherChoice.Manual -> source.city.label
    }
    var open by remember { mutableStateOf(false) }
    SettingsSelectionRow(label, { open = true }, caption = stringResource(R.string.theme_weather)) {
        Icon(Icons.Rounded.Cloud, null, tint = TextPrimary)
    }
    if (!open) return
    var search by remember { mutableStateOf("") }
    var requested by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<WeatherCity>?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    fun choose(source: WeatherChoice) {
        requested = null
        results = null
        denied = false
        if (source == selected && !refreshing) retry++
        else ThemeWeather.choose(context, source)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) choose(WeatherChoice.Follow) else denied = true
    }
    LaunchedEffect(selected, retry) {
        refreshing = true
        ThemeWeather.refresh(context, retry = true)
        refreshing = false
    }
    LaunchedEffect(requested) {
        val term = requested ?: return@LaunchedEffect
        val matches = runCatching { ThemeWeather.search(context, term) }.getOrDefault(emptyList())
        ensureActive()
        if (requested == term) {
            results = matches
            requested = null
        }
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text(stringResource(R.string.theme_weather)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.theme_forecast_hint), style = MaterialTheme.typography.bodySmall)
                Text(label, style = MaterialTheme.typography.titleSmall)
                val current = data?.takeIf { it.days(1, Instant.now()).isNotEmpty() }
                when {
                    denied -> Text(stringResource(R.string.theme_weather_error))
                    selected == WeatherChoice.Off -> Text(stringResource(R.string.theme_weather_off))
                    refreshing -> Text(stringResource(R.string.theme_weather_wait))
                    current == null -> {
                        Text(stringResource(R.string.theme_weather_error))
                        TextButton(onClick = { retry++ }) { Text(stringResource(R.string.theme_weather_retry)) }
                    }
                    else -> {
                        val time = DateFormat.getTimeFormat(context).format(java.util.Date.from(current.updated))
                        Text("${current.current(Instant.now()) ?: "—"}°C  ·  $time")
                        current.days(7, Instant.now()).forEach { day ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${day.date.monthValue}/${day.date.dayOfMonth}")
                                Text("${day.low}° / ${day.high}°")
                                Text(day.rainPercent?.let { "$it%" } ?: "—")
                            }
                        }
                    }
                }
                OutlinedButton(onClick = {
                    if (ThemeWeather.allowed(context)) choose(WeatherChoice.Follow)
                    else permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.theme_follow)) }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(search, { search = it.take(64); results = null; requested = null },
                        Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.theme_city)) })
                    TextButton(onClick = { requested = search.trim() },
                        enabled = search.trim().length >= 2 && requested == null) {
                        Text(if (requested == null) stringResource(R.string.theme_search) else "…")
                    }
                }
                if (results?.isEmpty() == true) Text(stringResource(R.string.theme_city_none))
                results.orEmpty().forEach { place ->
                    TextButton(onClick = { choose(WeatherChoice.Manual(place)) }) { Text(place.label) }
                }
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) {
                        withLink(LinkAnnotation.Url("https://open-meteo.com/")) { append("Open-Meteo") }
                        append("  ·  ")
                        withLink(LinkAnnotation.Url("https://www.geonames.org/")) { append("GeoNames") }
                        append("  ·  ")
                        withLink(LinkAnnotation.Url("https://creativecommons.org/licenses/by/4.0/")) { append("CC BY 4.0") }
                    }
                }, style = MaterialTheme.typography.labelMedium)
                Text(stringResource(R.string.theme_units), style = MaterialTheme.typography.labelSmall)
            }
        },
        dismissButton = { TextButton(onClick = { choose(WeatherChoice.Off) }) {
            Text(stringResource(R.string.theme_no_weather))
        } },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.ok)) } })
}
