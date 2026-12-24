package io.github.hypercar.carui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.hypercar.R

internal fun musicCardTarget(
    mode: MusicCardMode, fixed: String, player: String,
    players: List<MusicApps.Entry>, videos: List<MusicApps.Entry>, custom: List<MusicApps.Entry>,
    limits: UiLimits, dialer: String?,
): MusicApps.Entry? {
    if (mode != MusicCardMode.PROJECTION || limits.musicLists) return null
    val pkg = fixed.ifBlank { player }
    if (pkg.isBlank() || MapProvider.entries.any { it.packageName == pkg } ||
        !limits.allowsProjection(pkg, dialer)) return null
    // A media session by itself is not permission to project an arbitrary application.
    return players.firstOrNull { it.packageName == pkg }
        ?: if (fixed.isBlank()) null else (videos + custom).firstOrNull { it.packageName == pkg }
}

internal fun musicCardCandidates(
    players: List<MusicApps.Entry>, videos: List<MusicApps.Entry>, custom: List<MusicApps.Entry>,
): List<MusicApps.Entry> = (players + videos + custom)
    .filterNot { app -> MapProvider.entries.any { it.packageName == app.packageName } }
    .distinctBy { it.packageName }
    .sortedBy { it.label }

@Composable
internal fun rememberMusicCardCandidates(players: List<MusicApps.Entry>? = null): List<MusicApps.Entry> {
    val context = LocalContext.current
    val selected = CarUiSettings.projectionPackages
    return remember(context, selected, players) {
        musicCardCandidates(players ?: MusicApps.installed(context), ShortVideoApps.installed(context),
            ProjectionApps.installed(context, selected))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicCardModePicker(mutedColor: Color, candidates: List<MusicApps.Entry>) {
    val minChipHeight = 44.dp
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MusicCardMode.entries.forEach { mode ->
            FilterChip(
                selected = CarUiSettings.musicCardMode == mode,
                onClick = { CarUiSettings.updateMusicCardMode(mode) },
                label = { Text(carString(if (mode == MusicCardMode.INFO) R.string.car_music_info else R.string.car_music_project)) },
                modifier = Modifier.heightIn(min = minChipHeight),
            )
        }
    }
    if (CarUiSettings.musicCardMode == MusicCardMode.PROJECTION) {
        Text(
            carString(R.string.car_music_project_hint),
            color = mutedColor,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val current = CarUiSettings.musicCardProjectionPackage
            FilterChip(
                selected = current.isBlank(),
                onClick = { CarUiSettings.updateMusicCardProjectionPackage("") },
                label = { Text(carString(R.string.car_music_follow)) },
                modifier = Modifier.heightIn(min = minChipHeight),
            )
            candidates.forEach { app ->
                FilterChip(
                    selected = current == app.packageName,
                    onClick = { CarUiSettings.updateMusicCardProjectionPackage(app.packageName) },
                    label = { Text(app.label) },
                    modifier = Modifier.heightIn(min = minChipHeight),
                )
            }
        }
    }
}
